package com.example.ui.camera

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID

/** A camera-only cache file and the FileProvider URI passed to the camera app. */
@ConsistentCopyVisibility
data class CameraCaptureFile internal constructor(
    val file: File,
    val contentUri: Uri
) {
    val path: String get() = file.absolutePath

    fun deleteSource() {
        file.delete()
    }
}

object CameraCaptureFiles {
    private const val DIRECTORY_NAME = "camera_photos"
    internal const val DEFAULT_STALE_CAPTURE_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L

    fun create(context: Context): CameraCaptureFile {
        val directory = cameraDirectory(context)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Unable to create camera cache directory.")
        }
        runCatching { cleanupStaleCaptures(context) }
        val file = File(directory, "photo_${UUID.randomUUID()}.jpg")
        return try {
            CameraCaptureFile(file, contentUri(context, file))
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    /** Creates a capture destination and removes it if starting the camera throws. */
    fun launch(context: Context, startCamera: (CameraCaptureFile) -> Unit): CameraCaptureFile {
        val capture = create(context)
        try {
            startCamera(capture)
        } catch (failure: Throwable) {
            capture.deleteSource()
            throw failure
        }
        return capture
    }

    /** Restores the URI from the path saved by the screen across activity recreation. */
    fun restore(context: Context, path: String): CameraCaptureFile {
        val directory = cameraDirectory(context).canonicalFile
        val file = File(path).canonicalFile
        require(file.parentFile == directory) { "Invalid camera capture path." }
        return CameraCaptureFile(file, contentUri(context, file))
    }

    /** Cancels the capture or delegates import and waits for its completion callback to clean up. */
    fun complete(
        context: Context,
        path: String,
        succeeded: Boolean,
        importAttachment: (Uri, () -> Unit) -> Unit
    ) {
        val capture = try {
            restore(context, path)
        } catch (failure: Throwable) {
            deleteIfInsideCameraDirectory(context, path)
            throw failure
        }
        if (!succeeded) {
            capture.deleteSource()
            return
        }
        try {
            importAttachment(capture.contentUri) { capture.deleteSource() }
        } catch (failure: Throwable) {
            capture.deleteSource()
            throw failure
        }
    }

    /** Clears the saved token before handling a result, making duplicate delivery a no-op. */
    fun consumeResult(
        context: Context,
        pendingPath: String?,
        succeeded: Boolean,
        clearPendingPath: () -> Unit,
        importAttachment: (Uri, () -> Unit) -> Unit
    ) {
        clearPendingPath()
        if (pendingPath != null) {
            complete(context, pendingPath, succeeded, importAttachment)
        }
    }

    fun cleanupStaleCaptures(
        context: Context,
        excludePaths: Set<String> = emptySet(),
        maxAgeMillis: Long = DEFAULT_STALE_CAPTURE_MAX_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val directory = cameraDirectory(context).canonicalFile
        if (!directory.isDirectory) return 0
        val cutoff = nowMillis - maxAgeMillis
        val excludedCanonical = excludePaths.mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }.toSet()
        var deleted = 0
        directory.listFiles()?.forEach { file ->
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return@forEach
            val isManagedPhoto = canonical.isFile &&
                canonical.parentFile == directory &&
                canonical.name.startsWith("photo_") &&
                canonical.name.endsWith(".jpg")
            if (isManagedPhoto && canonical.path !in excludedCanonical && canonical.lastModified() <= cutoff) {
                if (canonical.delete()) deleted++
            }
        }
        return deleted
    }

    private fun cameraDirectory(context: Context) = File(context.cacheDir, DIRECTORY_NAME)

    private fun deleteIfInsideCameraDirectory(context: Context, path: String) {
        runCatching {
            val directory = cameraDirectory(context).canonicalFile
            val file = File(path).canonicalFile
            if (file.parentFile == directory) file.delete()
        }
    }

    private fun contentUri(context: Context, file: File): Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )
}
