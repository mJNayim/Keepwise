package com.example.data.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

data class ImportedDocumentFile(
    val displayName: String,
    val mimeType: String,
    val sha256: String,
    val sizeBytes: Long
)

sealed interface IntegrityCheckResult {
    data class Verified(val sha256: String, val sizeBytes: Long) : IntegrityCheckResult
    data class Missing(val expectedSha256: String) : IntegrityCheckResult
    data class HashMismatch(val expectedSha256: String, val actualSha256: String) : IntegrityCheckResult
    data class SizeMismatch(val expectedBytes: Long, val actualBytes: Long) : IntegrityCheckResult
}

/**
 * Manages content-addressed documents inside internal `files/vault_docs/`.
 * Streams SAF URIs directly with SHA-256 deduplication, strict canonical path confinement,
 * integrity inspection, and scoped FileProvider URI resolution.
 */
class DocumentStorageManager(
    private val context: Context
) {
    private val holdLock = Any()
    private val activeHashHolds = HashMap<String, Int>()
    private val fileMutationMutex = Mutex()

    fun acquireHashHold(sha256: String) {
        synchronized(holdLock) {
            activeHashHolds[sha256] = (activeHashHolds[sha256] ?: 0) + 1
        }
    }

    fun releaseHashHold(sha256: String) {
        synchronized(holdLock) {
            val count = activeHashHolds[sha256] ?: return
            if (count <= 1) {
                activeHashHolds.remove(sha256)
            } else {
                activeHashHolds[sha256] = count - 1
            }
        }
    }

    fun isHashHeld(sha256: String): Boolean = synchronized(holdLock) {
        (activeHashHolds[sha256] ?: 0) > 0
    }

    fun acquireHashHoldIfFileExists(sha256: String): Boolean {
        val file = try {
            resolveSafeStoredFile(sha256)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return synchronized(holdLock) {
            if (!file.isFile) return@synchronized false
            activeHashHolds[sha256] = (activeHashHolds[sha256] ?: 0) + 1
            true
        }
    }

    private val docsDir: File
        get() = File(context.filesDir, STORAGE_DOCS_DIR).apply {
            if (!exists()) mkdirs()
        }

    fun resolveSafeStoredFile(sha256: String): File {
        require(SHA256_REGEX.matches(sha256)) {
            "Invalid SHA-256 document identifier"
        }
        val baseCanonical = docsDir.canonicalFile
        val candidate = File(baseCanonical, sha256).canonicalFile
        val basePathWithSep = baseCanonical.path + File.separator
        require(candidate.path.startsWith(basePathWithSep)) {
            "Path confinement violation detected"
        }
        return candidate
    }

    suspend fun importFromUri(
        uri: Uri,
        acquireHold: Boolean = false,
        onHoldAcquired: ((String) -> Unit)? = null
    ): ImportedDocumentFile = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val displayName = resolveDisplayName(uri)
        val mimeType = resolver.getType(uri) ?: inferMimeType(displayName)

        val tempFile = File(docsDir, ".tmp_${UUID.randomUUID()}")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        var committedSha256: String? = null
        var holdAcquired = false

        try {
            val input = resolver.openInputStream(uri)
                ?: throw IllegalStateException("Unable to open selected document stream.")
            input.use { stream ->
                FileOutputStream(tempFile).use { out ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read == -1) break
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                        totalBytes += read
                    }
                    out.flush()
                }
            }

            if (totalBytes == 0L) {
                throw IllegalArgumentException("Selected file is empty.")
            }

            val sha256 = digest.digest().toHexString()
            committedSha256 = sha256
            val targetFile = resolveSafeStoredFile(sha256)

            fileMutationMutex.withLock {
                if (targetFile.exists() && targetFile.length() == totalBytes) {
                    tempFile.delete()
                } else {
                    commitTempFile(tempFile, targetFile)
                }
                if (acquireHold) {
                    acquireHashHold(sha256)
                    holdAcquired = true
                    onHoldAcquired?.invoke(sha256)
                }
            }

            ImportedDocumentFile(
                displayName = displayName,
                mimeType = mimeType,
                sha256 = sha256,
                sizeBytes = totalBytes
            )
        } catch (t: Throwable) {
            tempFile.delete()
            if (holdAcquired) {
                committedSha256?.let(::releaseHashHold)
            }
            throw t
        }
    }

    suspend fun writeVerifiedBytes(
        bytes: ByteArray,
        expectedSha256: String? = null
    ): String = withContext(Dispatchers.IO) {
        val computedSha256 = computeSha256(bytes)
        if (expectedSha256 != null && !expectedSha256.equals(computedSha256, ignoreCase = true)) {
            throw SecurityException(
                "Integrity verification failed during restore: expected $expectedSha256, got $computedSha256"
            )
        }
        val target = resolveSafeStoredFile(computedSha256)
        val tempFile = File(docsDir, ".tmp_${UUID.randomUUID()}")
        try {
            FileOutputStream(tempFile).use { it.write(bytes) }
            fileMutationMutex.withLock {
                if (target.exists() && target.length() == bytes.size.toLong()) {
                    tempFile.delete()
                } else {
                    commitTempFile(tempFile, target)
                }
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
        computedSha256
    }

    /**
     * Streams content from [sourceFile] into content-addressed storage using a bounded buffer,
     * verifying its SHA-256 incrementally before committing atomically.
     */
    suspend fun writeVerifiedFile(
        sourceFile: File,
        expectedSha256: String? = null
    ): String = withContext(Dispatchers.IO) {
        require(sourceFile.isFile) { "Staged document payload file does not exist." }
        FileInputStream(sourceFile).use { input ->
            writeVerifiedStream(input, expectedSha256).first
        }
    }

    /**
     * Streams content from [inputStream] into a temporary file while calculating SHA-256,
     * rejecting streams exceeding [maxBytes] or failing [expectedSha256] verification.
     */
    suspend fun writeVerifiedStream(
        inputStream: InputStream,
        expectedSha256: String? = null,
        maxBytes: Long = Long.MAX_VALUE
    ): Pair<String, Long> = withContext(Dispatchers.IO) {
        val tempFile = File(docsDir, ".tmp_${UUID.randomUUID()}")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        try {
            FileOutputStream(tempFile).use { out ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = inputStream.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        throw SecurityException("Document payload exceeds safe size limit.")
                    }
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
            val computedSha256 = digest.digest().toHexString()
            if (expectedSha256 != null && !expectedSha256.equals(computedSha256, ignoreCase = true)) {
                throw SecurityException(
                    "Integrity verification failed during restore: expected $expectedSha256, got $computedSha256"
                )
            }
            val target = resolveSafeStoredFile(computedSha256)
            fileMutationMutex.withLock {
                if (target.exists() && target.length() == totalBytes) {
                    tempFile.delete()
                } else {
                    commitTempFile(tempFile, target)
                }
            }
            computedSha256 to totalBytes
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    /**
     * Copies a stored attachment file directly to [outputStream] using a fixed 8 KB buffer
     * without loading the entire file into memory.
     */
    suspend fun copyStoredFileToStream(
        sha256: String,
        outputStream: OutputStream
    ): Long = withContext(Dispatchers.IO) {
        val file = resolveSafeStoredFile(sha256)
        if (!file.exists() || !file.isFile) {
            throw IllegalStateException("Attachment file missing from storage for checksum ${sha256.take(12)}.")
        }
        var totalCopied = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                outputStream.write(buffer, 0, read)
                totalCopied += read
            }
        }
        totalCopied
    }

    private fun commitTempFile(tempFile: File, target: File) {
        if (target.exists()) target.delete()
        if (!tempFile.renameTo(target)) {
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
        }
    }

    suspend fun readStoredFileBytes(sha256: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = resolveSafeStoredFile(sha256)
        if (!file.exists()) return@withContext null
        file.readBytes()
    }

    suspend fun verifyIntegrity(
        sha256: String,
        expectedSizeBytes: Long
    ): IntegrityCheckResult = withContext(Dispatchers.IO) {
        val file = try {
            resolveSafeStoredFile(sha256)
        } catch (_: IllegalArgumentException) {
            return@withContext IntegrityCheckResult.Missing(sha256)
        }

        if (!file.exists()) {
            return@withContext IntegrityCheckResult.Missing(sha256)
        }

        val actualSize = file.length()
        if (actualSize != expectedSizeBytes) {
            return@withContext IntegrityCheckResult.SizeMismatch(
                expectedBytes = expectedSizeBytes,
                actualBytes = actualSize
            )
        }

        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        val actualSha256 = digest.digest().toHexString()
        if (!actualSha256.equals(sha256, ignoreCase = true)) {
            IntegrityCheckResult.HashMismatch(expectedSha256 = sha256, actualSha256 = actualSha256)
        } else {
            IntegrityCheckResult.Verified(sha256 = actualSha256, sizeBytes = actualSize)
        }
    }

    suspend fun deleteStoredFile(sha256: String): Boolean = withContext(Dispatchers.IO) {
        val file = try {
            resolveSafeStoredFile(sha256)
        } catch (_: IllegalArgumentException) {
            return@withContext false
        }
        fileMutationMutex.withLock {
            synchronized(holdLock) {
                if (isHashHeld(sha256)) return@withLock false
                if (file.exists()) file.delete() else false
            }
        }
    }

    suspend fun deleteStoredFileIfUnreferenced(
        sha256: String,
        canDelete: suspend () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val file = try {
            resolveSafeStoredFile(sha256)
        } catch (_: IllegalArgumentException) {
            return@withContext false
        }
        fileMutationMutex.withLock {
            if (isHashHeld(sha256)) return@withLock false
            if (!canDelete()) return@withLock false
            synchronized(holdLock) {
                if (isHashHeld(sha256)) return@withLock false
                if (file.exists()) file.delete() else false
            }
        }
    }

    suspend fun cleanupStaleTempFiles(
        maxAgeMillis: Long = DEFAULT_STALE_TEMP_MAX_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): Int = withContext(Dispatchers.IO) {
        val cutoff = nowMillis - maxAgeMillis
        var deletedCount = 0
        docsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(".tmp_") && file.lastModified() <= cutoff) {
                if (file.delete()) deletedCount++
            }
        }
        deletedCount
    }

    suspend fun clearAllStoredFiles() = withContext(Dispatchers.IO) {
        docsDir.listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }
    }

    fun getFileProviderUri(sha256: String): Uri {
        val file = resolveSafeStoredFile(sha256)
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    suspend fun calculateTotalStorageBytes(): Long = withContext(Dispatchers.IO) {
        docsDir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".tmp_") }
            ?.sumOf { it.length() }
            ?: 0L
    }

    private fun resolveDisplayName(uri: Uri): String {
        val fallback = "document_${System.currentTimeMillis()}"
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                val raw = cursor.getString(idx)?.trim()
                if (!raw.isNullOrEmpty()) {
                    return raw.substringAfterLast('/').substringAfterLast('\\').take(120)
                }
            }
        }
        return fallback
    }

    private fun inferMimeType(displayName: String): String {
        return when (displayName.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    companion object {
        // Retained directory path (`files/vault_docs/`) so existing user attachments remain accessible
        const val STORAGE_DOCS_DIR = "vault_docs"
        private const val STREAM_BUFFER_SIZE = 8 * 1024
        private const val DEFAULT_STALE_TEMP_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")

        fun computeSha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        private fun ByteArray.toHexString(): String =
            joinToString(separator = "") { byte -> "%02x".format(byte) }
    }
}
