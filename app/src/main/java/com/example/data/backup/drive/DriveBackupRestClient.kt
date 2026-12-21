package com.example.data.backup.drive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
data class DriveRemoteFileMetadata(
    val id: String,
    val name: String = "",
    val size: String? = null,
    val createdTime: String? = null,
    val mimeType: String? = null,
    val trashed: Boolean = false,
    val sha256Checksum: String? = null,
    val appProperties: Map<String, String> = emptyMap()
)

sealed interface DriveRestResult<out T> {
    data class Success<T>(val value: T, val httpCode: Int) : DriveRestResult<T>
    data class Unauthorized(
        val reason: String? = null,
        val status: String? = null,
        val reasons: List<String> = emptyList()
    ) : DriveRestResult<Nothing>
    data class Forbidden(
        val reason: String?,
        val detail: String,
        val status: String? = null,
        val reasons: List<String> = emptyList(),
        val domains: List<String> = emptyList(),
        val retryAfterSeconds: Long? = null
    ) : DriveRestResult<Nothing>
    data class NotFound(val reason: String? = null) : DriveRestResult<Nothing>
    data class Conflict(val reason: String? = null) : DriveRestResult<Nothing>
    data class RetryableServerError(
        val httpCode: Int,
        val reason: String? = null,
        val status: String? = null,
        val retryAfterSeconds: Long? = null
    ) : DriveRestResult<Nothing>
    data class MalformedResponse(val httpCode: Int, val detail: String) : DriveRestResult<Nothing>
    data class OtherHttpError(
        val httpCode: Int,
        val detail: String,
        val reason: String? = null
    ) : DriveRestResult<Nothing>
    data class NetworkFailure(val detail: String) : DriveRestResult<Nothing>
}

@Serializable
private data class DriveAboutPayload(val user: DriveAboutUser? = null)

@Serializable
private data class DriveAboutUser(val emailAddress: String? = null)

@Serializable
private data class DriveListPayload(val files: List<DriveRemoteFileMetadata> = emptyList())

@Serializable
private data class DriveIdsPayload(val ids: List<String> = emptyList())

@Serializable
private data class DriveCreateFolderBody(
    val name: String,
    val mimeType: String,
    val appProperties: Map<String, String>
)

@Serializable
private data class DriveUploadMetadataBody(
    val id: String,
    val name: String,
    val mimeType: String,
    val parents: List<String>,
    val appProperties: Map<String, String>
)

@Serializable
private data class DriveApiErrorEnvelope(val error: DriveApiErrorBody? = null)

@Serializable
private data class DriveApiErrorBody(
    val code: Int? = null,
    val status: String? = null,
    val message: String? = null,
    val errors: List<DriveApiErrorEntry> = emptyList()
)

@Serializable
private data class DriveApiErrorEntry(
    val reason: String? = null,
    val domain: String? = null,
    val message: String? = null
)

data class DownloadedFileSummary(
    val file: File,
    val bytesWritten: Long,
    val sha256Hex: String
)

/**
 * Production Google Drive REST v3 client strictly using `drive.file` scope.
 * Uses streaming file-backed and chunked resumable transfers to avoid whole-archive buffering.
 * Never logs bearer tokens, passphrases, or backup contents.
 */
class DriveBackupRestClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val uploadBaseUrl: String = DEFAULT_UPLOAD_BASE_URL,
    private val resumableThresholdBytes: Long = DEFAULT_RESUMABLE_THRESHOLD_BYTES,
    private val resumableChunkSizeBytes: Int = DEFAULT_RESUMABLE_CHUNK_SIZE_BYTES
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun fetchAccountEmail(accessToken: String): DriveRestResult<String> = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/about?fields=user(emailAddress)"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        executeJson(req) { body ->
            val email = json.decodeFromString<DriveAboutPayload>(body).user?.emailAddress?.trim()
            if (email.isNullOrEmpty()) throw IllegalStateException("Google account email unavailable.")
            email
        }
    }

    suspend fun ensureBackupFolder(
        accessToken: String,
        cachedFolderId: String?
    ): DriveRestResult<String> = withContext(Dispatchers.IO) {
        if (!cachedFolderId.isNullOrBlank()) {
            when (val existing = getFileMetadata(accessToken, cachedFolderId)) {
                is DriveRestResult.Success -> if (!existing.value.trashed) {
                    return@withContext DriveRestResult.Success(existing.value.id, existing.httpCode)
                }
                is DriveRestResult.NotFound,
                is DriveRestResult.Conflict -> Unit
                is DriveRestResult.Unauthorized -> return@withContext existing
                is DriveRestResult.Forbidden -> return@withContext existing
                is DriveRestResult.RetryableServerError -> return@withContext existing
                is DriveRestResult.MalformedResponse -> return@withContext existing
                is DriveRestResult.OtherHttpError -> return@withContext existing
                is DriveRestResult.NetworkFailure -> return@withContext existing
            }
        }

        val queryUrl = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter(
                "q",
                "mimeType = '$FOLDER_MIME_TYPE' and trashed = false and appProperties has { key='$ROLE_KEY' and value='$ROLE_VALUE' }"
            )
            .addQueryParameter("pageSize", "10")
            .addQueryParameter("fields", "files(id,name,mimeType,trashed,appProperties)")
            .build()

        val listReq = Request.Builder()
            .url(queryUrl)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        when (val listRes = executeJson(listReq) { json.decodeFromString<DriveListPayload>(it) }) {
            is DriveRestResult.Success -> {
                val found = listRes.value.files.firstOrNull { !it.trashed }
                if (found != null) {
                    return@withContext DriveRestResult.Success(found.id, listRes.httpCode)
                }
            }
            is DriveRestResult.NotFound,
            is DriveRestResult.Conflict -> Unit
            is DriveRestResult.Unauthorized -> return@withContext listRes
            is DriveRestResult.Forbidden -> return@withContext listRes
            is DriveRestResult.RetryableServerError -> return@withContext listRes
            is DriveRestResult.MalformedResponse -> return@withContext listRes
            is DriveRestResult.OtherHttpError -> return@withContext listRes
            is DriveRestResult.NetworkFailure -> return@withContext listRes
        }

        val payload = json.encodeToString(
            DriveCreateFolderBody(
                name = BACKUP_FOLDER_NAME,
                mimeType = FOLDER_MIME_TYPE,
                appProperties = mapOf(ROLE_KEY to ROLE_VALUE)
            )
        ).toRequestBody(JSON_MEDIA_TYPE)

        val createReq = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/files?fields=id,name,mimeType,trashed")
            .header("Authorization", "Bearer $accessToken")
            .post(payload)
            .build()

        executeJson(createReq) { body ->
            json.decodeFromString<DriveRemoteFileMetadata>(body).id
        }
    }

    suspend fun generateFileId(accessToken: String): DriveRestResult<String> = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/files/generateIds?count=1&space=drive"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        executeJson(req) { body ->
            json.decodeFromString<DriveIdsPayload>(body).ids.firstOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Drive generateIds returned empty response.")
        }
    }

    suspend fun uploadBackupArchive(
        accessToken: String,
        folderId: String,
        fileId: String,
        fileName: String,
        archiveFile: File,
        sha256Hex: String,
        formatTag: String = FORMAT_HVZIP_V1
    ): DriveRestResult<DriveRemoteFileMetadata> = withContext(Dispatchers.IO) {
        require(archiveFile.isFile) { "Staged backup archive file does not exist." }
        val totalBytes = archiveFile.length()
        require(totalBytes > 0L) { "Staged backup archive file is empty." }

        val metadataJson = json.encodeToString(
            DriveUploadMetadataBody(
                id = fileId,
                name = fileName,
                mimeType = BACKUP_MIME_TYPE,
                parents = listOf(folderId),
                appProperties = mapOf(
                    PROP_ROLE to PROP_ROLE_BACKUP_ARCHIVE,
                    PROP_FULL_BACKUP to "true",
                    PROP_FORMAT to formatTag,
                    PROP_SHA256 to sha256Hex
                )
            )
        )

        if (totalBytes > resumableThresholdBytes) {
            uploadBackupArchiveResumable(
                accessToken = accessToken,
                metadataJson = metadataJson,
                archiveFile = archiveFile,
                totalBytes = totalBytes
            )
        } else {
            uploadBackupArchiveMultipartFile(
                accessToken = accessToken,
                metadataJson = metadataJson,
                archiveFile = archiveFile
            )
        }
    }

    private suspend fun uploadBackupArchiveMultipartFile(
        accessToken: String,
        metadataJson: String,
        archiveFile: File
    ): DriveRestResult<DriveRemoteFileMetadata> {
        val multipartBody = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(metadataJson.toRequestBody(JSON_MEDIA_TYPE))
            .addPart(archiveFile.asRequestBody(BACKUP_MEDIA_TYPE))
            .build()

        val req = Request.Builder()
            .url("${uploadBaseUrl.trimEnd('/')}/files?uploadType=multipart&fields=id,name,size,createdTime,mimeType,trashed,sha256Checksum,appProperties")
            .header("Authorization", "Bearer $accessToken")
            .post(multipartBody)
            .build()

        return executeJson(req) { body ->
            val meta = json.decodeFromString<DriveRemoteFileMetadata>(body)
            validateUploadedMetadata(meta)
            meta
        }
    }

    private sealed interface ResumableChunkStep {
        data class ContinueAt(val nextOffset: Long, val confirmedRange: Boolean) : ResumableChunkStep
        data class Completed(val metadata: DriveRemoteFileMetadata, val httpCode: Int) : ResumableChunkStep
        data object SessionExpired : ResumableChunkStep
        data class RecoverableFailure(val result: DriveRestResult<DriveRemoteFileMetadata>) : ResumableChunkStep
        data class TerminalFailure(val result: DriveRestResult<DriveRemoteFileMetadata>) : ResumableChunkStep
    }

    private suspend fun uploadBackupArchiveResumable(
        accessToken: String,
        metadataJson: String,
        archiveFile: File,
        totalBytes: Long
    ): DriveRestResult<DriveRemoteFileMetadata> {
        val chunkSize = alignResumableChunkSize(resumableChunkSizeBytes)
        var sessionRestarts = 0
        var sessionUri = when (val initRes = initiateResumableSession(accessToken, metadataJson, totalBytes)) {
            is DriveRestResult.Success -> initRes.value
            else -> return initRes.toFailureResult()
        }

        var offset = 0L
        var recoveryAttempts = 0
        var noProgressAttempts = 0

        while (offset < totalBytes) {
            currentCoroutineContext().ensureActive()
            val chunkLength = minOf(chunkSize.toLong(), totalBytes - offset).toInt()
            val endByte = offset + chunkLength - 1L
            val chunkReq = Request.Builder()
                .url(sessionUri)
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Range", "bytes $offset-$endByte/$totalBytes")
                .put(fileSliceRequestBody(archiveFile, offset, chunkLength))
                .build()

            when (val step = executeResumableStep(chunkReq, totalBytes)) {
                is ResumableChunkStep.Completed -> {
                    return DriveRestResult.Success(step.metadata, step.httpCode)
                }
                is ResumableChunkStep.ContinueAt -> {
                    if (step.confirmedRange && step.nextOffset > offset) {
                        offset = step.nextOffset
                        noProgressAttempts = 0
                        recoveryAttempts = 0
                    } else {
                        offset = step.nextOffset
                        noProgressAttempts++
                        if (noProgressAttempts > MAX_RESUMABLE_NO_PROGRESS_ATTEMPTS) {
                            val reason = if (step.confirmedRange) "resumableNoProgress" else "resumableRangeMissing"
                            return DriveRestResult.RetryableServerError(httpCode = 308, reason = reason)
                        }
                    }
                }
                ResumableChunkStep.SessionExpired -> {
                    if (sessionRestarts >= MAX_RESUMABLE_SESSION_RESTARTS) {
                        return DriveRestResult.NotFound("resumableSessionExpired")
                    }
                    sessionRestarts++
                    sessionUri = when (val reinit = initiateResumableSession(accessToken, metadataJson, totalBytes)) {
                        is DriveRestResult.Success -> reinit.value
                        else -> return reinit.toFailureResult()
                    }
                    offset = 0L
                    recoveryAttempts = 0
                    noProgressAttempts = 0
                }
                is ResumableChunkStep.RecoverableFailure -> {
                    var recovered = false
                    var lastRecoverResult: DriveRestResult<DriveRemoteFileMetadata> = step.result
                    while (recoveryAttempts < MAX_RESUMABLE_RECOVERY_ATTEMPTS) {
                        currentCoroutineContext().ensureActive()
                        recoveryAttempts++
                        when (val statusStep = queryResumableUploadStatus(accessToken, sessionUri, totalBytes)) {
                            is ResumableChunkStep.Completed -> {
                                return DriveRestResult.Success(statusStep.metadata, statusStep.httpCode)
                            }
                            is ResumableChunkStep.ContinueAt -> {
                                if (statusStep.nextOffset > offset) {
                                    noProgressAttempts = 0
                                } else if (!statusStep.confirmedRange || statusStep.nextOffset == offset) {
                                    noProgressAttempts++
                                    if (noProgressAttempts > MAX_RESUMABLE_NO_PROGRESS_ATTEMPTS) {
                                        return DriveRestResult.RetryableServerError(
                                            httpCode = 308,
                                            reason = if (statusStep.confirmedRange) "resumableNoProgress" else "resumableRangeMissing"
                                        )
                                    }
                                }
                                offset = statusStep.nextOffset
                                recovered = true
                                break
                            }
                            ResumableChunkStep.SessionExpired -> {
                                if (sessionRestarts >= MAX_RESUMABLE_SESSION_RESTARTS) {
                                    return DriveRestResult.NotFound("resumableSessionExpired")
                                }
                                sessionRestarts++
                                sessionUri = when (val reinit = initiateResumableSession(accessToken, metadataJson, totalBytes)) {
                                    is DriveRestResult.Success -> reinit.value
                                    else -> return reinit.toFailureResult()
                                }
                                offset = 0L
                                noProgressAttempts = 0
                                recovered = true
                                break
                            }
                            is ResumableChunkStep.RecoverableFailure -> {
                                lastRecoverResult = statusStep.result
                            }
                            is ResumableChunkStep.TerminalFailure -> return statusStep.result
                        }
                    }
                    if (!recovered) {
                        return lastRecoverResult
                    }
                }
                is ResumableChunkStep.TerminalFailure -> return step.result
            }
        }

        return DriveRestResult.OtherHttpError(0, "Resumable upload ended without completion metadata.")
    }

    private suspend fun initiateResumableSession(
        accessToken: String,
        metadataJson: String,
        totalBytes: Long
    ): DriveRestResult<String> {
        val initReq = Request.Builder()
            .url("${uploadBaseUrl.trimEnd('/')}/files?uploadType=resumable&fields=id,name,size,createdTime,mimeType,trashed,sha256Checksum,appProperties")
            .header("Authorization", "Bearer $accessToken")
            .header("X-Upload-Content-Type", BACKUP_MIME_TYPE)
            .header("X-Upload-Content-Length", totalBytes.toString())
            .post(metadataJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeCallCancellable(initReq) { response ->
            val code = response.code
            val rawBody = readBoundedErrorText(response)
            if (response.isSuccessful) {
                val location = response.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                if (location == null || location.toHttpUrlOrNull() == null) {
                    DriveRestResult.MalformedResponse(code, "Missing or invalid resumable upload session URI.")
                } else {
                    DriveRestResult.Success(location, code)
                }
            } else {
                classifyError(response, code, rawBody)
            }
        }
    }

    private suspend fun queryResumableUploadStatus(
        accessToken: String,
        sessionUri: String,
        totalBytes: Long
    ): ResumableChunkStep {
        val statusReq = Request.Builder()
            .url(sessionUri)
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Range", "bytes */$totalBytes")
            .put(emptyZeroLengthRequestBody())
            .build()
        return executeResumableStep(statusReq, totalBytes)
    }

    private suspend fun executeResumableStep(
        request: Request,
        totalBytes: Long
    ): ResumableChunkStep {
        val rawOutcome: Any = executeCallCancellable(request) { response ->
            val code = response.code
            when (code) {
                308 -> {
                    val rangeHeader = response.header("Range")?.trim()
                    if (rangeHeader.isNullOrEmpty()) {
                        // Drive API v3: 308 without Range means 0 bytes have been received so far.
                        ResumableChunkStep.ContinueAt(nextOffset = 0L, confirmedRange = false)
                    } else {
                        val confirmedEnd = parseCommittedRangeEnd(rangeHeader)
                        if (confirmedEnd == null || confirmedEnd < 0L || confirmedEnd >= totalBytes) {
                            ResumableChunkStep.TerminalFailure(
                                DriveRestResult.MalformedResponse(code, "Invalid resumable Range header.")
                            )
                        } else {
                            val nextOffset = confirmedEnd + 1L
                            if (nextOffset >= totalBytes) {
                                ResumableChunkStep.RecoverableFailure(
                                    DriveRestResult.RetryableServerError(308, reason = "resumableRangeCompleteOn308")
                                )
                            } else {
                                ResumableChunkStep.ContinueAt(nextOffset = nextOffset, confirmedRange = true)
                            }
                        }
                    }
                }
                200, 201 -> {
                    val rawBody = response.body?.string().orEmpty()
                    when (
                        val parsed = parseJsonResult(code, rawBody) { body ->
                            val meta = json.decodeFromString<DriveRemoteFileMetadata>(body)
                            validateUploadedMetadata(meta)
                            meta
                        }
                    ) {
                        is DriveRestResult.Success -> ResumableChunkStep.Completed(parsed.value, code)
                        else -> ResumableChunkStep.TerminalFailure(parsed)
                    }
                }
                404 -> ResumableChunkStep.SessionExpired
                in 500..599 -> ResumableChunkStep.RecoverableFailure(
                    classifyError<DriveRemoteFileMetadata>(response, code, readBoundedErrorText(response))
                )
                else -> ResumableChunkStep.TerminalFailure(
                    classifyError(response, code, readBoundedErrorText(response))
                )
            }
        }
        return when (rawOutcome) {
            is ResumableChunkStep -> rawOutcome
            is DriveRestResult.NetworkFailure -> ResumableChunkStep.RecoverableFailure(rawOutcome)
            is DriveRestResult<*> -> @Suppress("UNCHECKED_CAST") ResumableChunkStep.TerminalFailure(
                rawOutcome as DriveRestResult<DriveRemoteFileMetadata>
            )
            else -> ResumableChunkStep.TerminalFailure(
                DriveRestResult.OtherHttpError(0, "Unexpected resumable upload step outcome.")
            )
        }
    }

    private fun validateUploadedMetadata(meta: DriveRemoteFileMetadata) {
        if (meta.id.isBlank()) {
            throw IllegalStateException("Drive upload response missing file id.")
        }
        if (meta.trashed) {
            throw IllegalStateException("Drive upload returned trashed file metadata.")
        }
    }

    private fun alignResumableChunkSize(requestedBytes: Int): Int {
        val blocks = (requestedBytes / MIN_RESUMABLE_CHUNK_SIZE_BYTES).coerceAtLeast(1)
        return blocks * MIN_RESUMABLE_CHUNK_SIZE_BYTES
    }

    private fun emptyZeroLengthRequestBody(): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = 0L
        override fun writeTo(sink: BufferedSink) = Unit
    }

    private fun <T> DriveRestResult<*>.toFailureResult(): DriveRestResult<T> = when (this) {
        is DriveRestResult.Unauthorized -> this
        is DriveRestResult.Forbidden -> this
        is DriveRestResult.NotFound -> this
        is DriveRestResult.Conflict -> this
        is DriveRestResult.RetryableServerError -> this
        is DriveRestResult.MalformedResponse -> this
        is DriveRestResult.OtherHttpError -> this
        is DriveRestResult.NetworkFailure -> this
        is DriveRestResult.Success -> DriveRestResult.OtherHttpError(0, "Unexpected success state.")
    }

    private fun fileSliceRequestBody(file: File, offset: Long, length: Int): RequestBody {
        return object : RequestBody() {
            override fun contentType(): MediaType = BACKUP_MEDIA_TYPE
            override fun contentLength(): Long = length.toLong()
            override fun writeTo(sink: BufferedSink) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    val buf = ByteArray(STREAM_BUFFER_SIZE)
                    var remaining = length
                    while (remaining > 0) {
                        val toRead = minOf(buf.size, remaining)
                        val read = raf.read(buf, 0, toRead)
                        if (read == -1) {
                            throw EOFException("Unexpected EOF while streaming backup chunk.")
                        }
                        sink.write(buf, 0, read)
                        remaining -= read
                    }
                }
            }
        }
    }

    suspend fun getFileMetadata(
        accessToken: String,
        fileId: String
    ): DriveRestResult<DriveRemoteFileMetadata> = withContext(Dispatchers.IO) {
        val cleanId = fileId.trim()
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addPathSegment(cleanId)
            .addQueryParameter("fields", "id,name,size,createdTime,mimeType,trashed,sha256Checksum,appProperties")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        executeJson(req) { body ->
            json.decodeFromString<DriveRemoteFileMetadata>(body)
        }
    }

    suspend fun listBackupFiles(
        accessToken: String,
        folderId: String,
        pageSize: Int = 100
    ): DriveRestResult<List<DriveRemoteFileMetadata>> = withContext(Dispatchers.IO) {
        val cleanFolderId = folderId.trim()
        val escapedFolderId = cleanFolderId.replace("\\", "\\\\").replace("'", "\\'")
        val queryUrl = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", "'$escapedFolderId' in parents and trashed = false")
            .addQueryParameter("pageSize", pageSize.coerceIn(1, 1000).toString())
            .addQueryParameter("orderBy", "createdTime asc")
            .addQueryParameter("fields", "files(id,name,size,createdTime,mimeType,trashed,sha256Checksum,appProperties)")
            .build()

        val req = Request.Builder()
            .url(queryUrl)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        executeJson(req) { body ->
            json.decodeFromString<DriveListPayload>(body).files
        }
    }

    suspend fun downloadFileToFile(
        accessToken: String,
        fileId: String,
        destinationFile: File,
        maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
    ): DriveRestResult<DownloadedFileSummary> = withContext(Dispatchers.IO) {
        val cleanId = fileId.trim()
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addPathSegment(cleanId)
            .addQueryParameter("alt", "media")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        executeStreamToFile(req, destinationFile, maxBytes)
    }

    suspend fun deleteFile(
        accessToken: String,
        fileId: String
    ): DriveRestResult<Unit> = withContext(Dispatchers.IO) {
        val cleanId = fileId.trim()
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addPathSegment(cleanId)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .delete()
            .build()
        executeJson(req) { Unit }
    }

    private suspend inline fun <T> executeJson(
        request: Request,
        crossinline parser: (String) -> T
    ): DriveRestResult<T> {
        return executeCallCancellable(request) { response ->
            val code = response.code
            val rawBody = response.body?.string().orEmpty()
            if (response.isSuccessful) {
                parseJsonResult(code, rawBody, parser)
            } else {
                classifyError(response, code, rawBody)
            }
        }
    }

    private inline fun <T> parseJsonResult(
        code: Int,
        rawBody: String,
        parser: (String) -> T
    ): DriveRestResult<T> {
        return try {
            DriveRestResult.Success(parser(rawBody), code)
        } catch (e: SerializationException) {
            DriveRestResult.MalformedResponse(
                code,
                "Malformed $code response: ${DriveBackupLogSanitizer.sanitize(e.message)}"
            )
        } catch (e: IllegalArgumentException) {
            DriveRestResult.MalformedResponse(
                code,
                "Invalid $code response: ${DriveBackupLogSanitizer.sanitize(e.message)}"
            )
        } catch (e: IllegalStateException) {
            DriveRestResult.MalformedResponse(
                code,
                "Incomplete $code response: ${DriveBackupLogSanitizer.sanitize(e.message)}"
            )
        }
    }

    private suspend fun executeStreamToFile(
        request: Request,
        destinationFile: File,
        maxBytes: Long
    ): DriveRestResult<DownloadedFileSummary> {
        return try {
            executeCallCancellable(request) { response ->
                val code = response.code
                if (!response.isSuccessful) {
                    destinationFile.delete()
                    return@executeCallCancellable classifyError(response, code, readBoundedErrorText(response))
                }
                val body = response.body
                if (body == null) {
                    destinationFile.delete()
                    return@executeCallCancellable DriveRestResult.NetworkFailure("Empty download response body.")
                }
                val expectedLen = body.contentLength()
                val isGzip = response.header("Content-Encoding")?.equals("gzip", ignoreCase = true) == true
                if (!isGzip && expectedLen > maxBytes) {
                    destinationFile.delete()
                    return@executeCallCancellable DriveRestResult.OtherHttpError(
                        code,
                        "Remote backup exceeds safe download limit."
                    )
                }

                val digest = MessageDigest.getInstance("SHA-256")
                var bytesWritten = 0L
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                try {
                    body.byteStream().use { input ->
                        BufferedOutputStream(FileOutputStream(destinationFile), STREAM_BUFFER_SIZE).use { out ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buf)
                                if (read == -1) break
                                bytesWritten += read
                                if (bytesWritten > maxBytes) {
                                    throw SecurityException("Downloaded backup exceeds safe size limit.")
                                }
                                digest.update(buf, 0, read)
                                out.write(buf, 0, read)
                            }
                            out.flush()
                        }
                    }
                } catch (t: Throwable) {
                    destinationFile.delete()
                    throw t
                }
                if (!isGzip && expectedLen > 0L && bytesWritten != expectedLen) {
                    destinationFile.delete()
                    return@executeCallCancellable DriveRestResult.NetworkFailure("Downloaded backup stream was truncated.")
                }
                val shaHex = digest.digest().joinToString("") { b -> "%02x".format(Locale.US, b) }
                DriveRestResult.Success(
                    DownloadedFileSummary(
                        file = destinationFile,
                        bytesWritten = bytesWritten,
                        sha256Hex = shaHex
                    ),
                    code
                )
            }
        } catch (e: CancellationException) {
            destinationFile.delete()
            throw e
        } catch (s: SecurityException) {
            destinationFile.delete()
            DriveRestResult.OtherHttpError(0, DriveBackupLogSanitizer.sanitize(s.message))
        }
    }

    private suspend inline fun <R> executeCallCancellable(
        request: Request,
        crossinline onResponse: suspend (Response) -> R
    ): R {
        currentCoroutineContext().ensureActive()
        val call = httpClient.newCall(request)
        val completionHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                onResponse(response)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: IOException) {
            if (currentCoroutineContext()[Job]?.isCancelled == true) {
                throw CancellationException("Drive transfer cancelled.")
            }
            @Suppress("UNCHECKED_CAST")
            DriveRestResult.NetworkFailure(DriveBackupLogSanitizer.sanitize(e.message)) as R
        } catch (s: SecurityException) {
            throw s
        } catch (t: Throwable) {
            @Suppress("UNCHECKED_CAST")
            DriveRestResult.OtherHttpError(0, DriveBackupLogSanitizer.sanitize(t.message)) as R
        } finally {
            completionHandle?.dispose()
        }
    }

    private fun readBoundedErrorText(response: Response): String {
        return runCatching {
            val stream = response.body?.byteStream() ?: return ""
            val buf = ByteArray(4096)
            val acc = StringBuilder()
            var remaining = MAX_ERROR_BODY_BYTES
            while (remaining > 0) {
                val read = stream.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                acc.append(String(buf, 0, read, Charsets.UTF_8))
                remaining -= read
            }
            acc.toString()
        }.getOrDefault("")
    }

    private fun parseCommittedRangeEnd(rangeHeader: String?): Long? {
        if (rangeHeader.isNullOrBlank()) return null
        val match = RESUMABLE_RANGE_REGEX.find(rangeHeader) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun <T> classifyError(
        response: Response,
        code: Int,
        rawBody: String
    ): DriveRestResult<T> {
        val parsedError = runCatching {
            json.decodeFromString<DriveApiErrorEnvelope>(rawBody).error
        }.getOrNull()
        val reasons = parsedError?.errors.orEmpty()
            .mapNotNull { it.reason?.trim()?.takeIf { r -> r.isNotEmpty() } }
            .distinct()
        val domains = parsedError?.errors.orEmpty()
            .mapNotNull { it.domain?.trim()?.takeIf { d -> d.isNotEmpty() } }
            .distinct()
        val reason = reasons.firstOrNull()
        val status = parsedError?.status?.trim()?.takeIf { it.isNotEmpty() }
        val retryAfterSeconds = parseRetryAfterSeconds(response.header("Retry-After"))
        val message = DriveBackupLogSanitizer.sanitize(parsedError?.message ?: rawBody)

        return when (code) {
            401 -> DriveRestResult.Unauthorized(reason, status, reasons)
            403 -> DriveRestResult.Forbidden(reason, message, status, reasons, domains, retryAfterSeconds)
            404 -> DriveRestResult.NotFound(reason)
            409 -> DriveRestResult.Conflict(reason)
            408, 429, in 500..599 -> DriveRestResult.RetryableServerError(
                httpCode = code,
                reason = reason,
                status = status,
                retryAfterSeconds = retryAfterSeconds
            )
            else -> DriveRestResult.OtherHttpError(code, message, reason)
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://www.googleapis.com/drive/v3"
        const val DEFAULT_UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3"
        const val BACKUP_FOLDER_NAME = "Keepwise Backups"
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val BACKUP_MIME_TYPE = "application/octet-stream"
        const val PROP_ROLE = "keepwiseRole"
        const val PROP_ROLE_BACKUP_ARCHIVE = "backup_archive"
        const val PROP_FULL_BACKUP = "keepwiseFullBackup"
        const val PROP_FORMAT = "keepwiseFormat"
        const val FORMAT_HVZIP_V1 = "hvzip_v1"
        const val FORMAT_HVBAK_LEGACY = "hvbak_v1"
        const val PROP_SHA256 = "keepwiseSha256"
        private const val ROLE_KEY = "keepwiseRole"
        private const val ROLE_VALUE = "backup_root"
        private const val MAX_RETRY_AFTER_SECONDS = 3600L
        private const val STREAM_BUFFER_SIZE = 8 * 1024
        private const val MAX_ERROR_BODY_BYTES = 64 * 1024
        const val DEFAULT_RESUMABLE_THRESHOLD_BYTES = 5L * 1024L * 1024L
        const val DEFAULT_RESUMABLE_CHUNK_SIZE_BYTES = 2 * 1024 * 1024
        private const val MIN_RESUMABLE_CHUNK_SIZE_BYTES = 256 * 1024
        private const val MAX_RESUMABLE_RECOVERY_ATTEMPTS = 3
        private const val MAX_RESUMABLE_NO_PROGRESS_ATTEMPTS = 2
        private const val MAX_RESUMABLE_SESSION_RESTARTS = 1
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 270L * 1024L * 1024L
        private val RESUMABLE_RANGE_REGEX = Regex("""bytes=0-(\d+)""")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val BACKUP_MEDIA_TYPE = "application/octet-stream".toMediaType()

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString(separator = "") { b -> "%02x".format(Locale.US, b) }
        }

        fun matchesVerifiedArchive(
            remoteFile: DriveRemoteFileMetadata,
            expectedSizeBytes: Long,
            expectedSha256: String
        ): Boolean {
            if (remoteFile.trashed) return false
            val remoteSize = remoteFile.size?.toLongOrNull() ?: return false
            if (remoteSize != expectedSizeBytes) return false
            val serverHash = remoteFile.sha256Checksum?.trim()?.takeIf { it.isNotEmpty() }
            val propHash = remoteFile.appProperties[PROP_SHA256]?.trim()?.takeIf { it.isNotEmpty() }
            if (serverHash == null && propHash == null) return false
            if (serverHash != null && !serverHash.equals(expectedSha256, ignoreCase = true)) return false
            if (propHash != null && !propHash.equals(expectedSha256, ignoreCase = true)) return false
            return true
        }

        fun isVerifiedBackupMetadata(file: DriveRemoteFileMetadata): Boolean {
            if (file.trashed) return false
            val isArchive = file.appProperties[PROP_ROLE] == PROP_ROLE_BACKUP_ARCHIVE ||
                file.name.endsWith(".hvbackup", ignoreCase = true)
            if (!isArchive) return false
            val remoteSize = file.size?.toLongOrNull() ?: return false
            if (remoteSize <= 0L) return false
            val hasChecksum = !file.sha256Checksum.isNullOrBlank() ||
                !file.appProperties[PROP_SHA256].isNullOrBlank()
            return hasChecksum
        }

        fun parseCreatedMillis(createdTime: String?): Long {
            val raw = createdTime?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
            return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
        }

        fun selectBackupsToPrune(
            files: List<DriveRemoteFileMetadata>,
            protectedNewFileId: String,
            maxRetained: Int = 6
        ): List<DriveRemoteFileMetadata> {
            val cap = maxOf(1, maxRetained)
            val verifiedBackups = files.filter(::isVerifiedBackupMetadata)
            if (verifiedBackups.none { it.id == protectedNewFileId }) {
                return emptyList()
            }
            val excessCount = (verifiedBackups.size - cap).coerceAtLeast(0)
            if (excessCount == 0) return emptyList()

            val sortedOldestFirst = verifiedBackups.sortedWith(
                compareBy<DriveRemoteFileMetadata>(
                    { parseCreatedMillis(it.createdTime) },
                    { it.name },
                    { it.id }
                )
            )
            return sortedOldestFirst
                .asSequence()
                .filter { it.id != protectedNewFileId }
                .take(excessCount)
                .toList()
        }

        internal fun parseRetryAfterSeconds(
            headerValue: String?,
            nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
        ): Long? {
            val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            trimmed.toLongOrNull()?.let { delta ->
                return if (delta >= 0L) delta.coerceAtMost(MAX_RETRY_AFTER_SECONDS) else null
            }
            return runCatching {
                val targetEpochSeconds = ZonedDateTime
                    .parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .epochSecond
                (targetEpochSeconds - nowEpochSeconds).coerceIn(0L, MAX_RETRY_AFTER_SECONDS)
            }.getOrNull()
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
