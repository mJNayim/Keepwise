package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.storage.DocumentStorageManager
import com.example.ui.camera.CameraCaptureFiles
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    instrumentedPackages = ["androidx.core.content"],
    shadows = [CameraCaptureFileTest.ShadowSimplePathStrategy::class]
)
class CameraCaptureFileTest {
    @Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy")
    class ShadowSimplePathStrategy {
        @Implementation
        fun belongsToRoot(path: String, rootPath: String): Boolean {
            val p = path.replace('\\', '/')
            val r = rootPath.replace('\\', '/')
            val prefix = if (r.endsWith('/')) r else "$r/"
            return p.startsWith(prefix)
        }
    }

    private lateinit var context: Context
    private lateinit var storage: DocumentStorageManager

    @Before fun setUp() {
        val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
        field.isAccessible = true
        (field.get(null) as? MutableMap<*, *>)?.clear()
        context = ApplicationProvider.getApplicationContext()
        storage = DocumentStorageManager(context)
    }

    @After fun tearDown() {
        runBlocking {
            storage.clearAllStoredFiles()
            File(context.cacheDir, "camera_photos").deleteRecursively()
        }
    }

    @Test fun `capture names are UUID based and unique`() {
        val first = CameraCaptureFiles.create(context)
        val second = CameraCaptureFiles.create(context)

        assertNotEquals(first.file.name, second.file.name)
        assertTrue(first.file.name.matches(Regex("photo_[0-9a-fA-F-]{36}\\.jpg")))
        assertEquals(File(context.cacheDir, "camera_photos").canonicalFile, first.file.parentFile!!.canonicalFile)
        assertTrue(first.contentUri.toString().startsWith("content://"))
    }

    @Test fun `camera cancellation deletes temporary source`() {
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("camera bytes")

        CameraCaptureFiles.complete(context, capture.path, succeeded = false) { _, _ ->
            fail("Cancelled captures must not be imported")
        }

        assertFalse(capture.file.exists())
    }

    @Test fun `camera launch failure deletes newly created source`() {
        var captureFile: File? = null
        val failure = runCatching {
            CameraCaptureFiles.launch(context) { capture ->
                captureFile = capture.file
                capture.file.writeText("partial camera output")
                throw IOException("camera unavailable")
            }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertNotNull(captureFile)
        assertFalse(captureFile!!.exists())
    }

    @Test fun `successful import finishes before camera source is deleted and permanent file survives`() {
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("same content")
        var importerFinished = false
        var sourceExistedAtCompletion = false
        var importedHash: String? = null

        CameraCaptureFiles.complete(context, capture.path, succeeded = true) { uri, completed ->
            val imported = runBlocking { storage.importFromUri(uri) }
            importedHash = imported.sha256
            assertTrue(capture.file.exists())
            assertTrue(storage.resolveSafeStoredFile(imported.sha256).exists())
            importerFinished = true
            completed()
            sourceExistedAtCompletion = capture.file.exists()
        }

        assertTrue(importerFinished)
        assertFalse(sourceExistedAtCompletion)
        assertFalse(capture.file.exists())
        assertEquals("same content", storage.resolveSafeStoredFile(importedHash!!).readText())
    }

    @Test fun `import failure deletes camera source`() {
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("camera bytes")

        val failure = runCatching {
            CameraCaptureFiles.complete(context, capture.path, succeeded = true) { _, completed ->
                try {
                    throw IOException("import failed")
                } finally {
                    completed()
                }
            }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertFalse(capture.file.exists())
    }

    @Test fun `saved path restores the same capture URI after recreation`() {
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("pending result")

        val restored = CameraCaptureFiles.restore(context, capture.path)

        assertEquals(capture.path, restored.path)
        assertEquals(capture.contentUri, restored.contentUri)
        assertTrue(restored.file.exists())
    }

    @Test fun `consuming a restored result clears its token before import and prevents duplicate import`() {
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("once")
        var pendingPath: String? = capture.path
        var importCount = 0
        var finishImport: (() -> Unit)? = null
        val import: (android.net.Uri, () -> Unit) -> Unit = { _, completed ->
            assertNull("Pending path must be cleared before importing", pendingPath)
            importCount++
            finishImport = completed
        }

        CameraCaptureFiles.consumeResult(context, pendingPath, true, { pendingPath = null }, import)
        CameraCaptureFiles.consumeResult(context, pendingPath, true, { pendingPath = null }, import)

        assertEquals(1, importCount)
        assertTrue(capture.file.exists())
        finishImport!!.invoke()
        assertFalse(capture.file.exists())
    }

    @Test fun `stale camera cleanup deletes abandoned old captures while preserving active and permanent files`() {
        val nowMillis = 2_000_000_000_000L
        val oldCapture = CameraCaptureFiles.create(context)
        val activeCapture = CameraCaptureFiles.create(context)
        val pinnedOldCapture = CameraCaptureFiles.create(context)
        oldCapture.file.writeText("abandoned photo")
        oldCapture.file.setLastModified(nowMillis - 25L * 60L * 60L * 1000L)
        activeCapture.file.writeText("active photo")
        activeCapture.file.setLastModified(nowMillis - 10_000L)
        pinnedOldCapture.file.writeText("pinned photo")
        pinnedOldCapture.file.setLastModified(nowMillis - 30L * 60L * 60L * 1000L)
        val permanentSha = runBlocking { storage.writeVerifiedBytes("permanent attachment".toByteArray()) }
        val permanentFile = storage.resolveSafeStoredFile(permanentSha)

        val deletedCount = CameraCaptureFiles.cleanupStaleCaptures(
            context = context,
            excludePaths = setOf(pinnedOldCapture.path),
            nowMillis = nowMillis
        )

        assertEquals(1, deletedCount)
        assertFalse(oldCapture.file.exists())
        assertTrue(activeCapture.file.exists())
        assertTrue(pinnedOldCapture.file.exists())
        assertTrue(permanentFile.exists())
    }

    @Test fun `stale temp cleanup deletes expired staging files and preserves recent and permanent files`() {
        val nowMillis = 2_000_000_000_000L
        val permanentSha = runBlocking { storage.writeVerifiedBytes("committed payload".toByteArray()) }
        val permanentFile = storage.resolveSafeStoredFile(permanentSha)
        val docsDir = permanentFile.parentFile!!
        val oldTemp = File(docsDir, ".tmp_old_abandoned").apply {
            writeText("stale partial stream")
            setLastModified(nowMillis - 25L * 60L * 60L * 1000L)
        }
        val recentTemp = File(docsDir, ".tmp_recent_active").apply {
            writeText("active stream")
            setLastModified(nowMillis - 5_000L)
        }

        val deletedCount = runBlocking { storage.cleanupStaleTempFiles(nowMillis = nowMillis) }

        assertEquals(1, deletedCount)
        assertFalse(oldTemp.exists())
        assertTrue(recentTemp.exists())
        assertTrue(permanentFile.exists())
    }
}
