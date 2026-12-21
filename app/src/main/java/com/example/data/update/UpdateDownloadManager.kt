package com.example.data.update

import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

sealed interface DownloadResult {
    data class Success(val file: File, val bytesWritten: Long) : DownloadResult
    data class Failure(val reason: UpdateFailureReason, val detail: String? = null) : DownloadResult
    data object AlreadyRunning : DownloadResult
}

class UpdateDownloadManager(
    private val updatesDir: File,
    private val httpClient: OkHttpClient = defaultDownloadClient(),
    private val maxApkBytes: Long = UpdateConstants.MAX_APK_BYTES,
    private val strictHostValidation: Boolean = true
) {
    private val downloadMutex = Mutex()

    fun partFile(): File = File(updatesDir, UpdateConstants.TEMP_PART_FILENAME)
    fun readyApkFile(): File = File(updatesDir, UpdateConstants.READY_APK_FILENAME)

    fun cleanupTempFiles(includeReadyApk: Boolean = false) {
        runCatching {
            val part = partFile()
            if (part.exists()) part.delete()
            if (includeReadyApk) {
                val ready = readyApkFile()
                if (ready.exists()) ready.delete()
            }
        }
    }

    suspend fun downloadApk(
        url: String,
        expectedSizeHint: Long,
        onProgress: (DownloadProgress) -> Unit
    ): DownloadResult {
        if (!downloadMutex.tryLock()) {
            return DownloadResult.AlreadyRunning
        }
        try {
            return withContext(Dispatchers.IO) {
                executeDownload(url, expectedSizeHint, onProgress)
            }
        } finally {
            downloadMutex.unlock()
        }
    }

    private suspend fun executeDownload(
        rawUrl: String,
        expectedSizeHint: Long,
        onProgress: (DownloadProgress) -> Unit
    ): DownloadResult {
        if (expectedSizeHint > maxApkBytes) {
            return DownloadResult.Failure(
                UpdateFailureReason.DOWNLOAD_TOO_LARGE,
                "Declared APK size $expectedSizeHint exceeds safe limit $maxApkBytes"
            )
        }

        val initialUrl = if (strictHostValidation) {
            UpdateUrlValidator.validateInitialAssetUrl(rawUrl)
                ?: return DownloadResult.Failure(
                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                    "APK URL rejected by host/HTTPS policy"
                )
        } else {
            rawUrl.toHttpUrlOrNull()
                ?: return DownloadResult.Failure(
                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                    "Invalid APK URL"
                )
        }

        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return DownloadResult.Failure(
                UpdateFailureReason.DOWNLOAD_INTERRUPTED,
                "Could not prepare private update storage"
            )
        }

        val tempPart = partFile()
        val finalFile = readyApkFile()
        cleanupTempFiles(includeReadyApk = true)

        var currentUrl = initialUrl
        var redirects = 0

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val request = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", "Keepwise-Android/${BuildConfig.VERSION_NAME}")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val body = response.body
                                ?: return DownloadResult.Failure(
                                    UpdateFailureReason.DOWNLOAD_INTERRUPTED,
                                    "Empty download body"
                                )
                            val contentLength = body.contentLength().takeIf { it > 0L }
                            if (contentLength != null && contentLength > maxApkBytes) {
                                return DownloadResult.Failure(
                                    UpdateFailureReason.DOWNLOAD_TOO_LARGE,
                                    "Content-Length $contentLength exceeds safe limit $maxApkBytes"
                                )
                            }
                            val totalHint = contentLength ?: expectedSizeHint.takeIf { it > 0L }
                            var bytesWritten = 0L
                            var lastReportBytes = 0L
                            val buffer = ByteArray(16 * 1024)

                            BufferedOutputStream(FileOutputStream(tempPart), 32 * 1024).use { output ->
                                body.byteStream().use { input ->
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        bytesWritten += read
                                        if (bytesWritten > maxApkBytes) {
                                            cleanupTempFiles(includeReadyApk = true)
                                            return DownloadResult.Failure(
                                                UpdateFailureReason.DOWNLOAD_TOO_LARGE,
                                                "Download stream exceeded safe limit $maxApkBytes"
                                            )
                                        }
                                        output.write(buffer, 0, read)
                                        if (bytesWritten - lastReportBytes >= 64 * 1024 ||
                                            (totalHint != null && bytesWritten >= totalHint)
                                        ) {
                                            lastReportBytes = bytesWritten
                                            onProgress(DownloadProgress(bytesWritten, totalHint))
                                        }
                                    }
                                    output.flush()
                                }
                            }

                            if (bytesWritten <= 0L) {
                                cleanupTempFiles(includeReadyApk = true)
                                return DownloadResult.Failure(
                                    UpdateFailureReason.DOWNLOAD_INTERRUPTED,
                                    "Downloaded file is empty"
                                )
                            }
                            if (contentLength != null && bytesWritten != contentLength) {
                                cleanupTempFiles(includeReadyApk = true)
                                return DownloadResult.Failure(
                                    UpdateFailureReason.DOWNLOAD_INTERRUPTED,
                                    "Incomplete download: expected $contentLength bytes, got $bytesWritten"
                                )
                            }

                            if (finalFile.exists()) finalFile.delete()
                            if (!tempPart.renameTo(finalFile)) {
                                tempPart.copyTo(finalFile, overwrite = true)
                                tempPart.delete()
                            }
                            onProgress(DownloadProgress(bytesWritten, bytesWritten))
                            return DownloadResult.Success(finalFile, bytesWritten)
                        }
                        301, 302, 303, 307, 308 -> {
                            if (redirects >= UpdateConstants.MAX_DOWNLOAD_REDIRECTS) {
                                return DownloadResult.Failure(
                                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                    "Too many redirects while downloading APK"
                                )
                            }
                            val location = response.header("Location")
                                ?: return DownloadResult.Failure(
                                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                    "Redirect missing Location header"
                                )
                            val nextUrl = if (strictHostValidation) {
                                UpdateUrlValidator.validateRedirectAssetUrl(location, currentUrl)
                                    ?: return DownloadResult.Failure(
                                        UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                        "Redirect host or scheme rejected"
                                    )
                            } else {
                                currentUrl.resolve(location)
                                    ?: return DownloadResult.Failure(
                                        UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                        "Invalid redirect Location"
                                    )
                            }
                            currentUrl = nextUrl
                            redirects++
                        }
                        403, 429 -> return DownloadResult.Failure(
                            UpdateFailureReason.RATE_LIMITED,
                            "HTTP ${response.code}"
                        )
                        404 -> return DownloadResult.Failure(
                            UpdateFailureReason.MISSING_APK_ASSET,
                            "HTTP 404"
                        )
                        else -> return DownloadResult.Failure(
                            UpdateFailureReason.NETWORK_ERROR,
                            "HTTP ${response.code}"
                        )
                    }
                }
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                cleanupTempFiles(includeReadyApk = true)
            }
            throw cancel
        } catch (ex: SocketTimeoutException) {
            cleanupTempFiles(includeReadyApk = true)
            return DownloadResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: InterruptedIOException) {
            cleanupTempFiles(includeReadyApk = true)
            return DownloadResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: IOException) {
            cleanupTempFiles(includeReadyApk = true)
            return DownloadResult.Failure(UpdateFailureReason.DOWNLOAD_INTERRUPTED, ex.message)
        }
    }

    companion object {
        fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
