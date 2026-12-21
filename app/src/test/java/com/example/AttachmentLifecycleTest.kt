package com.example

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.ui.camera.CameraCaptureFiles
import com.example.domain.model.DocumentType
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.theme.KeepwiseTheme
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    instrumentedPackages = ["androidx.core.content"],
    shadows = [AttachmentLifecycleTest.ShadowSimplePathStrategy::class]
)
class AttachmentLifecycleTest {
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

    @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var db: KeepwiseDatabase
    private lateinit var files: DocumentStorageManager
    private lateinit var repo: AssetRepositoryImpl

    @Before fun setUp() {
        clearFileProviderCache()
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, KeepwiseDatabase::class.java)
            .allowMainThreadQueries().build()
        files = DocumentStorageManager(context)
        repo = AssetRepositoryImpl(databaseProvider = { db }, fileManager = files)
    }

    @After fun tearDown() {
        runBlocking {
            db.close()
            files.clearAllStoredFiles()
        }
    }

    private fun clearFileProviderCache() {
        val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
        field.isAccessible = true
        (field.get(null) as? MutableMap<*, *>)?.clear()
    }

    private fun source(content: String): Pair<File, String> {
        val bytes = content.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = File(context.cacheDir, "attachment-${System.nanoTime()}.pdf").apply { writeBytes(bytes) }
        return file to hash
    }

    private fun waitFor(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!predicate() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for operation", predicate())
    }

    private fun addAttachment(vm: ItemFormViewModel, file: File) {
        vm.attachDocument(Uri.fromFile(file), DocumentType.RECEIPT)
        waitFor { !vm.uiState.value.isAttachingDocument }
        assertEquals(1, vm.uiState.value.documents.size)
    }

    private fun seedReference(assetId: String, docId: String, hash: String, file: File) = runBlocking {
        files.resolveSafeStoredFile(hash).apply { parentFile?.mkdirs(); writeBytes(file.readBytes()) }
        db.assetDao().upsertAsset(AssetEntity(id = assetId, name = assetId))
        db.documentDao().upsertDocument(DocumentEntity(
            id = docId, assetId = assetId, displayName = "shared.pdf", mimeType = "application/pdf",
            sha256 = hash, sizeBytes = file.length(), docType = DocumentType.RECEIPT.name,
            addedAtMillis = 1L
        ))
    }

    @Test fun `new item attachment saves asset and document`() {
        val (file, _) = source("attached")
        val vm = ItemFormViewModel(repo, null, files)
        vm.onNameChanged("Lamp")
        addAttachment(vm, file)
        vm.saveAsset()
        waitFor { vm.uiState.value.savedAssetId != null }
        val id = vm.uiState.value.savedAssetId!!
        assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(id).size })
        var discarded = false
        vm.discardNewItemDraft { discarded = it }
        waitFor { discarded }
        assertNotNull(runBlocking { repo.getAsset(id) })
    }

    @Test fun `removing new draft attachment cleans only unreferenced bytes`() {
        val (file, hash) = source("remove")
        val vm = ItemFormViewModel(repo, null, files)
        addAttachment(vm, file)
        val stagedFile = files.resolveSafeStoredFile(hash)
        vm.removeDocument(vm.uiState.value.documents.single().id)
        waitFor { vm.uiState.value.documents.isEmpty() }
        waitFor { !stagedFile.exists() }

        val (sharedSource, sharedHash) = source("shared")
        seedReference("existing", "existing-doc", sharedHash, sharedSource)
        val vm2 = ItemFormViewModel(repo, null, files)
        addAttachment(vm2, sharedSource)
        val sameFile = files.resolveSafeStoredFile(sharedHash)
        vm2.removeDocument(vm2.uiState.value.documents.single().id)
        waitFor { vm2.uiState.value.documents.isEmpty() }
        assertTrue(sameFile.exists())
    }

    @Test fun `explicit draft discard cleans staged content`() {
        val (file, hash) = source("discard")
        val vm = ItemFormViewModel(repo, null, files)
        addAttachment(vm, file)
        val staged = files.resolveSafeStoredFile(hash)
        // A retained ViewModel/configuration transition is not an explicit discard event.
        assertTrue(staged.exists())
        var completed = false
        vm.discardNewItemDraft { completed = it }
        waitFor { completed }
        assertFalse(staged.exists())
    }

    @Test fun `configuration recreation retains active draft without cleanup`() {
        val (file, hash) = source("configuration")
        val vm = ItemFormViewModel(repo, null, files)
        addAttachment(vm, file)
        val staged = files.resolveSafeStoredFile(hash)
        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(viewModel = vm, onNavigateBack = {}, onSaved = {})
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.activityRule.scenario.recreate()
        composeTestRule.waitForIdle()
        assertEquals(1, vm.uiState.value.documents.size)
        assertTrue(staged.exists())
    }

    @Test fun `discard after failed attachment persistence deletes only the draft-created item`() {
        val (file, hash) = source("partial-save")
        seedReference("other-owner", "other-owner-doc", hash, file)
        val vm = ItemFormViewModel(repo, null, files)
        vm.onNameChanged("Draft item")
        addAttachment(vm, file)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        vm.saveAsset()
        waitFor { !vm.uiState.value.isSaving && !vm.uiState.value.saveError.isNullOrBlank() }
        val partialId = vm.uiState.value.assetId
        assertNotNull(runBlocking { repo.getAsset(partialId) })
        assertTrue(files.resolveSafeStoredFile(hash).exists())

        var discarded = false
        vm.discardNewItemDraft { discarded = it }
        waitFor { discarded }
        assertNull(runBlocking { repo.getAsset(partialId) })
        assertEquals(1, runBlocking { db.documentDao().countBySha256(hash) })
        assertTrue(files.resolveSafeStoredFile(hash).exists())
    }

    @Test fun `discarding edit form never deletes the existing item`() {
        runBlocking { db.assetDao().upsertAsset(AssetEntity(id = "existing-edit", name = "Keep me")) }
        val vm = ItemFormViewModel(repo, "existing-edit", files)
        waitFor { !vm.uiState.value.isLoading }
        var discarded = false
        vm.discardNewItemDraft { discarded = it }
        waitFor { discarded }
        assertEquals("Keep me", runBlocking { repo.getAsset("existing-edit")?.asset?.name })
    }

    @Test fun `attachment row failure stays retryable and does not duplicate asset`() {
        val (file, _) = source("retry")
        val vm = ItemFormViewModel(repo, null, files)
        vm.onNameChanged("Desk")
        addAttachment(vm, file)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        vm.saveAsset()
        waitFor { !vm.uiState.value.isSaving && !vm.uiState.value.saveError.isNullOrBlank() }
        assertNull(vm.uiState.value.savedAssetId)
        val pendingId = vm.uiState.value.assetId
        assertNotNull(runBlocking { repo.getAsset(pendingId) })
        assertEquals(0, runBlocking { db.documentDao().getDocumentsForAsset(pendingId).size })

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_document_insert")
        vm.onNameChanged("Desk updated")
        vm.saveAsset()
        waitFor { vm.uiState.value.savedAssetId != null }
        assertEquals(pendingId, vm.uiState.value.savedAssetId)
        assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(pendingId).size })
        assertEquals("Desk updated", runBlocking { repo.getAsset(pendingId)?.asset?.name })
        assertEquals(1, runBlocking { db.assetDao().getAllAssetsSnapshot().count { it.id == pendingId } })
        val committedDocId = runBlocking { db.documentDao().getDocumentsForAsset(pendingId).single().id }
        vm.saveAsset()
        waitFor { !vm.uiState.value.isSaving }
        assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(pendingId).size })
        assertEquals(committedDocId, runBlocking { db.documentDao().getDocumentsForAsset(pendingId).single().id })
    }

    @Test fun `repository attach insert failure removes orphan and preserves another reference`() = runBlocking {
        val (unshared, unsharedHash) = source("unshared-failure")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        val failure = runCatching { repo.attachDocument("new", Uri.fromFile(unshared), DocumentType.RECEIPT) }.exceptionOrNull()
        assertNotNull(failure)
        assertFalse(files.resolveSafeStoredFile(unsharedHash).exists())
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_document_insert")

        val (shared, hash) = source("shared-failure")
        seedReference("other", "other-doc", hash, shared)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        assertNotNull(runCatching { repo.attachDocument("newer", Uri.fromFile(shared), DocumentType.RECEIPT) }.exceptionOrNull())
        assertTrue(files.resolveSafeStoredFile(hash).exists())
        assertEquals(1, db.documentDao().countBySha256(hash))
    }

    @Test fun `camera source is removed after viewmodel import failure completes`() {
        val assetId = "camera-import-failure"
        runBlocking { db.assetDao().upsertAsset(AssetEntity(id = assetId, name = "Camera item")) }
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("camera import failure")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        val vm = ItemFormViewModel(repo, assetId, files)
        waitFor { !vm.uiState.value.isLoading }
        var completed = false

        CameraCaptureFiles.complete(context, capture.path, succeeded = true) { uri, onCompleted ->
            vm.attachDocument(uri, DocumentType.PHOTO) {
                onCompleted()
                completed = true
            }
        }

        waitFor { completed }
        assertFalse(capture.file.exists())
        assertFalse(vm.uiState.value.isAttachingDocument)
        assertTrue(vm.uiState.value.attachmentMessage?.contains("injected") == true)
        assertEquals(0, runBlocking { db.documentDao().getDocumentsForAsset(assetId).size })
    }

    @Test fun `camera source cleanup waits for successful viewmodel attachment persistence`() {
        val assetId = "camera-import-success"
        runBlocking { db.assetDao().upsertAsset(AssetEntity(id = assetId, name = "Camera item")) }
        val capture = CameraCaptureFiles.create(context)
        capture.file.writeText("camera import success")
        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest(capture.file.readBytes()).joinToString("") { "%02x".format(it) }
        val vm = ItemFormViewModel(repo, assetId, files)
        waitFor { !vm.uiState.value.isLoading }
        var completed = false

        CameraCaptureFiles.complete(context, capture.path, succeeded = true) { uri, onCompleted ->
            vm.attachDocument(uri, DocumentType.PHOTO) {
                assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(assetId).size })
                assertTrue(files.resolveSafeStoredFile(expectedHash).exists())
                assertTrue(capture.file.exists())
                onCompleted()
                completed = true
            }
        }

        waitFor { completed }
        assertFalse(capture.file.exists())
        assertTrue(files.resolveSafeStoredFile(expectedHash).exists())
    }

    @Test fun `editing attachment removal preserves shared file until final reference`() = runBlocking {
        val (source, hash) = source("two-refs")
        seedReference("one", "one-doc", hash, source)
        db.assetDao().upsertAsset(AssetEntity(id = "two", name = "two"))
        db.documentDao().upsertDocument(DocumentEntity(
            id = "two-doc", assetId = "two", displayName = "shared.pdf", mimeType = "application/pdf",
            sha256 = hash, sizeBytes = source.length(), docType = DocumentType.RECEIPT.name, addedAtMillis = 2L
        ))
        val sharedFile = files.resolveSafeStoredFile(hash)
        repo.deleteDocument("one-doc")
        assertTrue(sharedFile.exists())
        assertEquals(1, db.documentDao().countBySha256(hash))
        repo.deleteDocument("two-doc")
        assertFalse(sharedFile.exists())
    }

    @Test fun `duplicate staged attachment removal preserves shared file until final reference is removed`() {
        val (file, hash) = source("duplicate-staged")
        val vm = ItemFormViewModel(repo, null, files)
        vm.onNameChanged("Camera Kit")
        vm.attachDocument(Uri.fromFile(file), DocumentType.RECEIPT)
        waitFor { !vm.uiState.value.isAttachingDocument }
        vm.attachDocument(Uri.fromFile(file), DocumentType.WARRANTY_CARD)
        waitFor { !vm.uiState.value.isAttachingDocument }
        assertEquals(2, vm.uiState.value.documents.size)

        val storedFile = files.resolveSafeStoredFile(hash)
        val firstId = vm.uiState.value.documents.first().id
        val secondId = vm.uiState.value.documents.last().id

        vm.removeDocument(firstId)
        waitFor { vm.uiState.value.documents.size == 1 }
        assertTrue("Permanent file must survive while second staged attachment references it", storedFile.exists())

        vm.removeDocument(secondId)
        waitFor { vm.uiState.value.documents.isEmpty() }
        waitFor { !storedFile.exists() }
    }

    @Test fun `active staged draft protects shared file from concurrent committed deletion`() {
        val (sharedSource, sharedHash) = source("shared-across-committed-and-draft")
        seedReference("committed-item", "committed-doc", sharedHash, sharedSource)
        val storedFile = files.resolveSafeStoredFile(sharedHash)

        val vm = ItemFormViewModel(repo, null, files)
        vm.onNameChanged("New Draft Item")
        addAttachment(vm, sharedSource)

        runBlocking { repo.deleteDocument("committed-doc") }
        assertEquals(0, runBlocking { db.documentDao().countBySha256(sharedHash) })
        assertTrue("Staged draft hold must protect file after committed doc deletion", storedFile.exists())

        vm.saveAsset()
        waitFor { vm.uiState.value.savedAssetId != null }
        val savedId = vm.uiState.value.savedAssetId!!
        assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(savedId).size })
        assertTrue(storedFile.exists())
    }

    @Test fun `process death restores new draft attachments and partial save ownership via SavedStateHandle`() {
        val (file, hash) = source("process-death-draft")
        val savedState = SavedStateHandle()
        val vmBeforeDeath = ItemFormViewModel(repo, null, files, savedStateHandle = savedState)
        vmBeforeDeath.onNameChanged("Washer")
        addAttachment(vmBeforeDeath, file)

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_document_insert BEFORE INSERT ON documents BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        vmBeforeDeath.saveAsset()
        waitFor { !vmBeforeDeath.uiState.value.isSaving && !vmBeforeDeath.uiState.value.saveError.isNullOrBlank() }
        val pendingAssetId = vmBeforeDeath.uiState.value.assetId
        assertNotNull(runBlocking { repo.getAsset(pendingAssetId) })

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_document_insert")

        // Simulate process death & recreation with the preserved SavedStateHandle
        val vmRestored = ItemFormViewModel(repo, null, files, savedStateHandle = savedState)
        assertEquals(pendingAssetId, vmRestored.uiState.value.assetId)
        assertEquals("Washer", vmRestored.uiState.value.name)
        assertEquals(1, vmRestored.uiState.value.documents.size)
        assertEquals(hash, vmRestored.uiState.value.documents.single().sha256)

        vmRestored.saveAsset()
        waitFor { vmRestored.uiState.value.savedAssetId != null }
        assertEquals(pendingAssetId, vmRestored.uiState.value.savedAssetId)
        assertEquals(1, runBlocking { db.assetDao().getAllAssetsSnapshot().count { it.id == pendingAssetId } })
        assertEquals(1, runBlocking { db.documentDao().getDocumentsForAsset(pendingAssetId).size })
        assertTrue(files.resolveSafeStoredFile(hash).exists())
    }

    @Test fun `active hash hold blocks orphan cleanup until explicitly released`() = runBlocking {
        val (_, hash) = source("inflight-hold")
        val storedSha = files.writeVerifiedBytes("inflight-hold".toByteArray())
        assertEquals(hash, storedSha)
        val storedFile = files.resolveSafeStoredFile(storedSha)

        files.acquireHashHold(storedSha)
        repo.cleanupOrphanAttachmentFiles(listOf(storedSha))
        assertTrue("Held file must not be deleted even with zero DB rows", storedFile.exists())

        files.releaseHashHold(storedSha)
        repo.cleanupOrphanAttachmentFiles(listOf(storedSha))
        assertFalse("Unheld orphan file must be deleted cleanly", storedFile.exists())
    }

    @Test fun `deleteStoredFileIfUnreferenced re-checks hold acquired during database check`() = runBlocking {
        val (_, hash) = source("toctou-race")
        val storedSha = files.writeVerifiedBytes("toctou-race".toByteArray())
        assertEquals(hash, storedSha)
        val storedFile = files.resolveSafeStoredFile(storedSha)

        val deletedDuringHold = files.deleteStoredFileIfUnreferenced(storedSha) {
            assertTrue(files.acquireHashHoldIfFileExists(storedSha))
            true
        }

        assertFalse("Deletion must abort when a hold is acquired mid-check", deletedDuringHold)
        assertTrue(files.isHashHeld(storedSha))
        assertTrue(storedFile.exists())

        files.releaseHashHold(storedSha)
        val deletedAfterRelease = files.deleteStoredFileIfUnreferenced(storedSha) { true }
        assertTrue(deletedAfterRelease)
        assertFalse(storedFile.exists())
    }

    @Test fun `post-commit cancellation releases hold and preserves concurrently held file`() = runBlocking {
        val (unshared, unsharedHash) = source("cancel-post-commit-unshared")
        var heldUnshared: String? = null
        val job1 = launch {
            try {
                files.importFromUri(Uri.fromFile(unshared), acquireHold = true) { sha ->
                    heldUnshared = sha
                    cancel()
                }
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    heldUnshared?.let { sha ->
                        files.releaseHashHold(sha)
                        repo.cleanupOrphanAttachmentFiles(listOf(sha))
                    }
                }
            }
        }
        job1.join()
        assertEquals(unsharedHash, heldUnshared)
        assertFalse(files.isHashHeld(unsharedHash))
        assertFalse(files.resolveSafeStoredFile(unsharedHash).exists())

        val (shared, sharedHash) = source("cancel-post-commit-shared")
        val concurrentSha = files.writeVerifiedBytes("cancel-post-commit-shared".toByteArray())
        assertEquals(sharedHash, concurrentSha)
        files.acquireHashHold(sharedHash)
        var heldShared: String? = null
        val job2 = launch {
            try {
                files.importFromUri(Uri.fromFile(shared), acquireHold = true) { sha ->
                    heldShared = sha
                    cancel()
                }
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    heldShared?.let { sha ->
                        files.releaseHashHold(sha)
                        repo.cleanupOrphanAttachmentFiles(listOf(sha))
                    }
                }
            }
        }
        job2.join()
        assertTrue("Concurrent hold must stay active", files.isHashHeld(sharedHash))
        assertTrue("Concurrent file must survive sibling cancellation", files.resolveSafeStoredFile(sharedHash).exists())
        files.releaseHashHold(sharedHash)
    }

    @Test fun `factory supplies SavedStateHandle and edit mode never restores new draft state`() {
        runBlocking { db.assetDao().upsertAsset(AssetEntity(id = "edit-target", name = "Existing Item")) }
        val (file, _) = source("draft-isolation")
        val factory = ItemFormViewModel.factory(repo, null, files)
        val vmFromFactory = ViewModelProvider(
            composeTestRule.activity,
            factory
        )["draft-factory-test", ItemFormViewModel::class.java]
        vmFromFactory.onNameChanged("Draft Only")
        addAttachment(vmFromFactory, file)
        val savedBundle = android.os.Bundle()
        composeTestRule.activity.savedStateRegistry.performSave(savedBundle)
        fun android.os.Bundle.containsAssetId(target: String): Boolean = keySet().any { key ->
            @Suppress("DEPRECATION")
            when (val value = get(key)) {
                is android.os.Bundle -> value.containsAssetId(target)
                is String -> value == target
                is List<*> -> value.any { elem ->
                    when (elem) {
                        is android.os.Bundle -> elem.containsAssetId(target)
                        is String -> elem == target
                        else -> false
                    }
                }
                else -> false
            }
        }
        assertTrue(
            "Expected savedState to contain draft assetId; top keys=${savedBundle.keySet()}",
            savedBundle.containsAssetId(vmFromFactory.uiState.value.assetId)
        )

        val sharedDraftHandle = SavedStateHandle()
        val vmDraft = ItemFormViewModel(repo, null, files, savedStateHandle = sharedDraftHandle)
        vmDraft.onNameChanged("Leaked Draft")
        addAttachment(vmDraft, file)

        val vmEdit = ItemFormViewModel(repo, "edit-target", files, savedStateHandle = sharedDraftHandle)
        waitFor { !vmEdit.uiState.value.isLoading }
        assertTrue(vmEdit.uiState.value.isEditing)
        assertEquals("Existing Item", vmEdit.uiState.value.name)
        assertTrue(vmEdit.uiState.value.documents.isEmpty())
    }
}
