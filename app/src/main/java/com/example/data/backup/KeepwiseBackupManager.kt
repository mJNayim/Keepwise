package com.example.data.backup

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import com.example.data.repository.InventoryRestorePreview
import com.example.data.repository.InventoryRestoreResult
import com.example.data.storage.DocumentStorageManager
import com.example.worker.backup.BackupReminderScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class KeepwiseBackupManifest(
    val formatVersion: Int = 1,
    val schemaVersion: Int = 1,
    val exportedAtMillis: Long,
    val assets: List<AssetEntity>,
    val documents: List<DocumentEntity>,
    val portableSettings: PortableSettingsSnapshot? = null,
    val backupReminderFrequency: String? = null
)

data class BackupExportSummary(
    val assetCount: Int,
    val documentCount: Int,
    val archiveSizeBytes: Long,
    val includesSettings: Boolean = false
)

data class BackupImportSummary(
    val restoredAssetCount: Int,
    val restoredDocumentCount: Int,
    val verifiedFileCount: Int,
    val settingsRestored: Boolean = false
)

class PassphraseRequiredForBackupException : IllegalStateException(
    "This older encrypted backup requires its original passphrase."
)

data class StagedBackupArchive(
    val file: File,
    val summary: BackupExportSummary,
    val sha256Hex: String,
    internal val onCleanup: (() -> Unit)? = null
) {
    fun cleanup() {
        val callback = onCleanup
        if (callback != null) {
            callback.invoke()
        } else {
            file.delete()
        }
    }
}

data class FullBackupInspection(
    val manifest: KeepwiseBackupManifest,
    val archiveSizeBytes: Long,
    val hasPortableSettings: Boolean,
    internal val stagingDir: File? = null,
    internal val stagedDocSizes: Map<String, Long> = emptyMap(),
    internal val onCleanup: (() -> Unit)? = null
) {
    fun resolveStagedDocFile(sha256: String): File? {
        val dir = stagingDir ?: return null
        if (!STAGED_SHA256_REGEX.matches(sha256)) return null
        val docsCanonical = File(dir, "docs").canonicalFile
        val candidate = File(docsCanonical, sha256).canonicalFile
        val docsPrefix = docsCanonical.path + File.separator
        if (!candidate.path.startsWith(docsPrefix)) return null
        return candidate.takeIf { it.isFile }
    }

    fun cleanupStaging() {
        val callback = onCleanup
        if (callback != null) {
            callback.invoke()
        } else {
            stagingDir?.deleteRecursively()
        }
    }

    companion object {
        private val STAGED_SHA256_REGEX = Regex("^[a-f0-9]{64}$")
    }
}

class StagingLease internal constructor(
    val file: File,
    private val releaseAction: () -> Unit
) : java.io.Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            releaseAction()
        }
    }
}

/**
 * Passphrase-based portable `.hvbackup` authenticated encryption engine completely decoupled
 * from Android Keystore.
 *
 * Envelope format preserved for compatibility:
 * [8B magic "HVBAK001"][1B version=1][4B PBKDF2 iterations][16B salt][12B GCM IV][AES-256-GCM ciphertext + 16B tag]
 * Header bytes (magic + version + iterations + salt) are bound as GCM Associated Data (AAD).
 */
class KeepwiseBackupManager(
    private val context: Context,
    private val repository: AssetRepository,
    private val fileManager: DocumentStorageManager,
    private val preferences: KeepwisePreferences? = null,
    private val backupReminderScheduler: BackupReminderScheduler? = null,
    private val onAfterSettingsRestore: (suspend () -> Unit)? = null,
    private val onAfterAlertsRestore: (suspend () -> Unit)? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val stagingRootDir: File
        get() = File(context.cacheDir, STAGING_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    fun acquireTempWorkFile(prefix: String, suffix: String = ".tmp"): StagingLease {
        val (file, releaser) = acquireProtectedStagingEntry(prefix, suffix, isDirectory = false)
        runCatching { pruneStaleStagingEntries() }
        return StagingLease(file, releaser)
    }

    internal fun acquireTempWorkDir(prefix: String): StagingLease {
        val (dir, releaser) = acquireProtectedStagingEntry(prefix, suffix = "", isDirectory = true)
        runCatching { pruneStaleStagingEntries() }
        return StagingLease(dir, releaser)
    }

    fun createTempWorkFile(prefix: String, suffix: String = ".tmp"): File {
        validateStagingSegment(prefix, allowEmpty = false)
        validateStagingSegment(suffix, allowEmpty = true)
        pruneStaleStagingEntries()
        val rootCanonical = stagingRootDir.canonicalFile
        val candidate = File(rootCanonical, "$prefix${UUID.randomUUID()}$suffix").canonicalFile
        val rootPrefix = rootCanonical.path + File.separator
        require(candidate.parentFile == rootCanonical && candidate.path.startsWith(rootPrefix)) {
            "Invalid staging file path."
        }
        return candidate
    }

    fun pruneStaleStagingEntries(
        maxAgeMillis: Long = STALE_STAGING_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        if (maxAgeMillis < 0L || nowMillis <= 0L) return 0
        val cutoff = nowMillis - maxAgeMillis
        if (cutoff <= 0L) return 0

        val rootCanonical = runCatching { stagingRootDir.canonicalFile }.getOrNull() ?: return 0
        if (!rootCanonical.isDirectory || isSymbolicLinkOrUncertain(rootCanonical)) return 0
        val rootPrefix = rootCanonical.path + File.separator
        val entries = rootCanonical.listFiles() ?: return 0

        var deletedCount = 0
        for (entry in entries) {
            if (isSymbolicLinkOrUncertain(entry)) continue
            val canonical = runCatching { entry.canonicalFile }.getOrNull() ?: continue
            val confined = canonical.parentFile == rootCanonical &&
                canonical.path.startsWith(rootPrefix) &&
                canonical.name == entry.name
            if (!confined) continue
            if (!isManagedStagingEntry(canonical)) continue

            val canonicalKey = canonical.path
            val protectedNow = synchronized(stagingLock) { activeStagingEntries.containsKey(canonicalKey) }
            if (protectedNow) continue

            val latestActivity = computeConservativeLatestModifiedMillis(canonical) ?: continue
            if (latestActivity >= cutoff) continue

            val claimed = synchronized(stagingLock) {
                canonical.exists() &&
                    !activeStagingEntries.containsKey(canonicalKey) &&
                    inFlightDeletions.add(canonicalKey)
            }
            if (!claimed) continue
            try {
                if (canonical.deleteRecursively()) {
                    deletedCount++
                }
            } finally {
                synchronized(stagingLock) {
                    inFlightDeletions.remove(canonicalKey)
                }
            }
        }
        return deletedCount
    }

    internal fun isStagingEntryProtected(entry: File): Boolean {
        val canonicalKey = runCatching { entry.canonicalPath }.getOrNull() ?: return false
        return synchronized(stagingLock) {
            activeStagingEntries.containsKey(canonicalKey)
        }
    }

    internal fun activeProtectedStagingCount(): Int = synchronized(stagingLock) {
        activeStagingEntries.size
    }

    private fun acquireProtectedStagingEntry(
        prefix: String,
        suffix: String,
        isDirectory: Boolean
    ): Pair<File, () -> Unit> {
        validateStagingSegment(prefix, allowEmpty = false)
        validateStagingSegment(suffix, allowEmpty = true)

        val rootCanonical = stagingRootDir.canonicalFile
        require(rootCanonical.isDirectory && !isSymbolicLinkOrUncertain(rootCanonical)) {
            "Staging root directory is unavailable."
        }
        val rootPrefix = rootCanonical.path + File.separator
        val targetCanonical = File(rootCanonical, "$prefix${UUID.randomUUID()}$suffix").canonicalFile
        require(targetCanonical.parentFile == rootCanonical && targetCanonical.path.startsWith(rootPrefix)) {
            "Staging path confinement violation."
        }
        val key = targetCanonical.path

        synchronized(stagingLock) {
            activeStagingEntries[key] = (activeStagingEntries[key] ?: 0) + 1
            try {
                if (isDirectory) {
                    if (!targetCanonical.exists() && !targetCanonical.mkdirs()) {
                        throw IllegalStateException("Could not create staging directory.")
                    }
                } else if (!targetCanonical.exists()) {
                    targetCanonical.createNewFile()
                }
            } catch (t: Throwable) {
                releaseStagingKeyLocked(key)
                throw t
            }
        }

        val released = AtomicBoolean(false)
        val releaser: () -> Unit = {
            if (released.compareAndSet(false, true)) {
                releaseAndDeleteStagingEntry(targetCanonical)
            }
        }
        return targetCanonical to releaser
    }

    private fun releaseAndDeleteStagingEntry(targetCanonical: File) {
        val key = targetCanonical.path
        val rootCanonical = runCatching { stagingRootDir.canonicalFile }.getOrNull()
        val confined = rootCanonical != null &&
            targetCanonical.parentFile == rootCanonical &&
            targetCanonical.path.startsWith(rootCanonical.path + File.separator)

        val canDelete = synchronized(stagingLock) {
            val remaining = releaseStagingKeyLocked(key)
            remaining == 0 && confined && !isSymbolicLinkOrUncertain(targetCanonical) && inFlightDeletions.add(key)
        }
        if (!canDelete) return
        try {
            targetCanonical.deleteRecursively()
        } finally {
            synchronized(stagingLock) {
                inFlightDeletions.remove(key)
            }
        }
    }

    private fun releaseStagingKeyLocked(key: String): Int {
        val current = activeStagingEntries[key] ?: return 0
        return if (current <= 1) {
            activeStagingEntries.remove(key)
            0
        } else {
            val next = current - 1
            activeStagingEntries[key] = next
            next
        }
    }

    private fun validateStagingSegment(segment: String, allowEmpty: Boolean) {
        if (!allowEmpty) {
            require(segment.isNotBlank()) { "Staging entry prefix must not be blank." }
        }
        require(
            !segment.contains('/') &&
                !segment.contains('\\') &&
                !segment.contains("..") &&
                !segment.contains('\u0000')
        ) {
            "Invalid staging entry segment."
        }
    }

    private fun isSymbolicLinkOrUncertain(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    private fun isManagedStagingEntry(canonical: File): Boolean {
        val name = canonical.name
        if (canonical.isDirectory) {
            if (!name.startsWith(RESTORE_STAGE_PREFIX)) return false
            return isValidUuid(name.removePrefix(RESTORE_STAGE_PREFIX))
        }
        if (!canonical.isFile) return false
        return MANAGED_STAGING_FILE_SPECS.any { (prefix, suffix) ->
            name.startsWith(prefix) &&
                name.endsWith(suffix) &&
                name.length > prefix.length + suffix.length &&
                isValidUuid(name.substring(prefix.length, name.length - suffix.length))
        }
    }

    private fun isValidUuid(raw: String): Boolean {
        if (raw.length != 36) return false
        return runCatching { UUID.fromString(raw).toString().equals(raw, ignoreCase = true) }
            .getOrDefault(false)
    }

    private fun computeConservativeLatestModifiedMillis(entry: File): Long? {
        if (isSymbolicLinkOrUncertain(entry)) return null
        val rootMtime = runCatching { entry.lastModified() }.getOrNull() ?: return null
        if (rootMtime <= 0L) return null
        if (entry.isFile) return rootMtime
        if (!entry.isDirectory) return null

        var latest = rootMtime
        val entryPrefix = entry.path + File.separator
        val queue = ArrayDeque<File>()
        queue.addLast(entry)
        var inspectedCount = 0
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return null
            for (child in children) {
                inspectedCount++
                if (inspectedCount > MAX_STAGING_INSPECT_ENTRIES) return null
                if (isSymbolicLinkOrUncertain(child)) return null
                val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: return null
                if (!childCanonical.path.startsWith(entryPrefix) || childCanonical.name != child.name) {
                    return null
                }
                val mtime = runCatching { childCanonical.lastModified() }.getOrNull() ?: return null
                if (mtime <= 0L) return null
                if (mtime > latest) latest = mtime
                if (childCanonical.isDirectory) {
                    queue.addLast(childCanonical)
                }
            }
        }
        return latest
    }

    suspend fun exportPortableToUri(
        destinationUri: Uri
    ): BackupExportSummary = withContext(Dispatchers.IO) {
        val output = context.contentResolver.openOutputStream(destinationUri)
            ?: throw IllegalStateException("Could not open destination file for backup.")
        output.use { stream ->
            exportPortableToStream(stream)
        }
    }

    suspend fun exportPortableToStream(
        outputStream: OutputStream
    ): BackupExportSummary = withContext(Dispatchers.IO) {
        val manifest = captureManifestSnapshot()
        acquireTempWorkFile("export_zip_", ".zip").use { zipLease ->
            val zipTempFile = zipLease.file
            val (zipSha256, zipSizeBytes) = buildZipToTempFile(manifest, zipTempFile)
            val dataOut = DataOutputStream(outputStream)
            dataOut.write(PORTABLE_MAGIC_BYTES)
            dataOut.writeByte(FORMAT_VERSION.toInt())
            dataOut.write(zipSha256)
            streamFileToOutput(zipTempFile, outputStream)
            outputStream.flush()

            BackupExportSummary(
                assetCount = manifest.assets.size,
                documentCount = manifest.documents.size,
                archiveSizeBytes = PORTABLE_HEADER_BYTES + zipSizeBytes,
                includesSettings = manifest.portableSettings != null
            )
        }
    }

    /**
     * Streams a complete passphrase-free `HVZIP001` archive directly into a temporary file,
     * computing its SHA-256 digest incrementally without loading the archive into memory.
     * Callers are responsible for calling [StagedBackupArchive.cleanup] in a `finally` block.
     */
    suspend fun createStagedPortableArchive(): StagedBackupArchive = withContext(Dispatchers.IO) {
        val manifest = captureManifestSnapshot()
        val archiveLease = acquireTempWorkFile("drive_pkg_", ".hvbackup")
        val archiveTempFile = archiveLease.file
        try {
            return@withContext acquireTempWorkFile("drive_zip_", ".zip").use { zipLease ->
                val zipTempFile = zipLease.file
                val (zipSha256, innerSizeBytes) = buildZipToTempFile(manifest, zipTempFile)
                val envelopeDigest = MessageDigest.getInstance("SHA-256")
                BufferedOutputStream(FileOutputStream(archiveTempFile), STREAM_BUFFER_SIZE).use { bufferedOut ->
                    val digestOut = DigestOutputStream(bufferedOut, envelopeDigest)
                    val dataOut = DataOutputStream(digestOut)
                    dataOut.write(PORTABLE_MAGIC_BYTES)
                    dataOut.writeByte(FORMAT_VERSION.toInt())
                    dataOut.write(zipSha256)
                    streamFileToOutput(zipTempFile, digestOut)
                    dataOut.flush()
                }
                val summary = BackupExportSummary(
                    assetCount = manifest.assets.size,
                    documentCount = manifest.documents.size,
                    archiveSizeBytes = PORTABLE_HEADER_BYTES + innerSizeBytes,
                    includesSettings = manifest.portableSettings != null
                )
                val archiveSha256 = envelopeDigest.digest().joinToString("") { "%02x".format(Locale.US, it) }
                StagedBackupArchive(
                    file = archiveTempFile,
                    summary = summary,
                    sha256Hex = archiveSha256,
                    onCleanup = { archiveLease.close() }
                )
            }
        } catch (t: Throwable) {
            archiveLease.close()
            throw t
        }
    }

    suspend fun exportToUri(
        destinationUri: Uri,
        passphrase: CharArray
    ): BackupExportSummary = withContext(Dispatchers.IO) {
        val output = context.contentResolver.openOutputStream(destinationUri)
            ?: throw IllegalStateException("Could not open destination file for backup.")
        output.use { stream ->
            exportToStream(stream, passphrase)
        }
    }

    suspend fun exportToStream(
        outputStream: OutputStream,
        passphrase: CharArray
    ): BackupExportSummary = withContext(Dispatchers.IO) {
        validatePassphrase(passphrase)
        val manifest = captureManifestSnapshot()
        acquireTempWorkFile("export_enc_zip_", ".zip").use { zipLease ->
            val zipTempFile = zipLease.file
            buildZipToTempFile(manifest, zipTempFile)
            val totalWritten = encryptFileToStream(
                zipFile = zipTempFile,
                outputStream = outputStream,
                passphrase = passphrase
            )
            BackupExportSummary(
                assetCount = manifest.assets.size,
                documentCount = manifest.documents.size,
                archiveSizeBytes = totalWritten,
                includesSettings = manifest.portableSettings != null
            )
        }
    }

    private suspend fun captureManifestSnapshot(): KeepwiseBackupManifest {
        val assets = repository.getAllAssetsSnapshot()
        val documents = repository.getAllDocumentsSnapshot()
        val settingsState = preferences?.getSnapshot()
        val portableSettings = settingsState?.let(PortableSettingsSnapshot::fromSettingsState)
        return KeepwiseBackupManifest(
            formatVersion = FORMAT_VERSION.toInt(),
            schemaVersion = CURRENT_SCHEMA_VERSION,
            exportedAtMillis = System.currentTimeMillis(),
            assets = assets,
            documents = documents,
            portableSettings = portableSettings,
            backupReminderFrequency = settingsState?.backupReminderFrequency?.name
        )
    }

    suspend fun inspectFullBackupFile(
        sourceFile: File,
        passphrase: CharArray? = null
    ): FullBackupInspection = withContext(Dispatchers.IO) {
        require(sourceFile.isFile) { "Backup file does not exist." }
        BufferedInputStream(FileInputStream(sourceFile), STREAM_BUFFER_SIZE).use { stream ->
            inspectFullBackupStream(stream, passphrase)
        }
    }

    suspend fun inspectFullBackupStream(
        inputStream: InputStream,
        passphrase: CharArray? = null
    ): FullBackupInspection = withContext(Dispatchers.IO) {
        val buffered = if (inputStream is BufferedInputStream) {
            inputStream
        } else {
            BufferedInputStream(inputStream, STREAM_BUFFER_SIZE)
        }
        val magic = readExactMagicOrThrow(buffered)
        val stagingLease = acquireTempWorkDir(RESTORE_STAGE_PREFIX)
        val stagingDir = stagingLease.file
        val zipTempFile = File(stagingDir, "decoded_archive.zip")

        try {
            val archiveSizeBytes = when {
                magic.contentEquals(PORTABLE_MAGIC_BYTES) ->
                    decodePortableStreamToFile(buffered, zipTempFile)
                magic.contentEquals(MAGIC_BYTES) -> {
                    if (passphrase == null || passphrase.isEmpty()) {
                        throw PassphraseRequiredForBackupException()
                    }
                    decryptLegacyStreamToFile(buffered, passphrase, zipTempFile)
                }
                else -> throw IllegalArgumentException(
                    "Unrecognized file format. Please select a valid Keepwise backup file."
                )
            }
            val (manifest, stagedDocSizes) = extractVerifiedZipToStaging(zipTempFile, stagingDir)
            validateManifestConsistency(manifest, stagedDocSizes, stagingDir)
            zipTempFile.delete()

            FullBackupInspection(
                manifest = manifest,
                archiveSizeBytes = archiveSizeBytes,
                hasPortableSettings = manifest.portableSettings != null,
                stagingDir = stagingDir,
                stagedDocSizes = stagedDocSizes,
                onCleanup = { stagingLease.close() }
            )
        } catch (t: Throwable) {
            stagingLease.close()
            throw t
        } finally {
            zipTempFile.delete()
        }
    }

    suspend fun inspectFullBackupUri(
        sourceUri: Uri,
        passphrase: CharArray? = null
    ): FullBackupInspection = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(sourceUri)
            ?: throw IllegalStateException("Could not open selected backup file.")
        input.use { stream ->
            inspectFullBackupStream(stream, passphrase)
        }
    }

    suspend fun importFromUri(
        sourceUri: Uri,
        passphrase: CharArray? = null,
        replaceExisting: Boolean,
        restoreSettings: Boolean = replaceExisting
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(sourceUri)
            ?: throw IllegalStateException("Could not open selected backup file.")
        input.use { stream ->
            importFromStream(stream, passphrase, replaceExisting, restoreSettings)
        }
    }

    suspend fun importFromStream(
        inputStream: InputStream,
        passphrase: CharArray? = null,
        replaceExisting: Boolean,
        restoreSettings: Boolean = replaceExisting
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        val inspected = inspectFullBackupStream(inputStream, passphrase)
        try {
            applyVerifiedFullBackup(inspected, replaceExisting, restoreSettings)
        } finally {
            inspected.cleanupStaging()
        }
    }

    suspend fun applyVerifiedFullBackup(
        inspected: FullBackupInspection,
        replaceExisting: Boolean,
        restoreSettings: Boolean = replaceExisting
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        val manifest = inspected.manifest
        val newlyWrittenHashes = mutableListOf<String>()
        var verifiedCount = 0
        var deferredOrphanHashes: List<String> = emptyList()
        var dbCommitted = false
        var settingsApplied = false

        val previousAssets = repository.getAllAssetsSnapshot()
        val previousDocuments = repository.getAllDocumentsSnapshot()
        val previousSettings = if (restoreSettings && manifest.portableSettings != null && preferences != null) {
            preferences.getSnapshot()
        } else {
            null
        }

        try {
            for (doc in manifest.documents) {
                currentCoroutineContext().ensureActive()
                val stagedFile = inspected.resolveStagedDocFile(doc.sha256)
                    ?: throw SecurityException("Backup is missing binary payload for ${doc.displayName}.")
                val existedBefore = runCatching {
                    fileManager.resolveSafeStoredFile(doc.sha256).exists()
                }.getOrDefault(false)
                fileManager.writeVerifiedFile(stagedFile, expectedSha256 = doc.sha256)
                if (!existedBefore) {
                    newlyWrittenHashes.add(doc.sha256)
                }
                verifiedCount++
            }

            // Keep existing attachment files intact until DB, settings, and alert restoration commit.
            deferredOrphanHashes = repository.restoreBackupSnapshotDeferredCleanup(
                assets = manifest.assets,
                documents = manifest.documents,
                replaceExisting = replaceExisting
            )
            dbCommitted = true

            if (restoreSettings && manifest.portableSettings != null && preferences != null) {
                val sanitizedSettings = sanitizePortableSettings(manifest.portableSettings)
                preferences.applyPortableSettings(sanitizedSettings)
                settingsApplied = true
                manifest.backupReminderFrequency?.let { freqRaw ->
                    val freq = BackupReminderFrequency.fromStored(freqRaw)
                    preferences.setBackupReminderFrequency(freq)
                    backupReminderScheduler?.updateSchedule(freq)
                }
                onAfterSettingsRestore?.invoke()
                try {
                    repository.rescheduleAllAlerts(preferences.getSnapshot())
                } catch (e: IllegalStateException) {
                    if (e.message?.contains("is required to confirm alert rescheduling") != true) {
                        throw e
                    }
                }
                onAfterAlertsRestore?.invoke()
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                if (settingsApplied && previousSettings != null && preferences != null) {
                    runCatching {
                        preferences.applyPortableSettings(PortableSettingsSnapshot.fromSettingsState(previousSettings))
                        preferences.setBackupReminderFrequency(previousSettings.backupReminderFrequency)
                    }
                }
                if (dbCommitted) {
                    runCatching {
                        repository.restoreBackupSnapshotDeferredCleanup(
                            assets = previousAssets,
                            documents = previousDocuments,
                            replaceExisting = true
                        )
                    }
                }
                val rollbackRetainedHashes = previousDocuments.map { it.sha256 }.toSet()
                for (hash in newlyWrittenHashes) {
                    if (hash !in rollbackRetainedHashes) {
                        runCatching { fileManager.deleteStoredFile(hash) }
                    }
                }
            }
            throw t
        }

        if (deferredOrphanHashes.isNotEmpty()) {
            repository.cleanupOrphanAttachmentFiles(deferredOrphanHashes)
        }
        inspected.cleanupStaging()

        BackupImportSummary(
            restoredAssetCount = manifest.assets.size,
            restoredDocumentCount = manifest.documents.size,
            verifiedFileCount = verifiedCount,
            settingsRestored = settingsApplied
        )
    }

    private fun validateManifestConsistency(
        manifest: KeepwiseBackupManifest,
        stagedDocSizes: Map<String, Long>,
        stagingDir: File
    ) {
        if (manifest.formatVersion != FORMAT_VERSION.toInt()) {
            throw IllegalArgumentException("Unsupported backup format version: ${manifest.formatVersion}")
        }
        if (manifest.schemaVersion !in 1..CURRENT_SCHEMA_VERSION) {
            throw IllegalArgumentException("Unsupported backup schema version: ${manifest.schemaVersion}")
        }
        val stagedDocsCanonical = File(stagingDir, "docs").canonicalFile
        val docsPrefix = stagedDocsCanonical.path + File.separator
        if (manifest.assets.size > MAX_MANIFEST_ASSETS) {
            throw SecurityException("Backup manifest contains too many items.")
        }
        if (manifest.documents.size > MAX_MANIFEST_DOCUMENTS) {
            throw SecurityException("Backup manifest contains too many documents.")
        }
        val assetIds = HashSet<String>(manifest.assets.size)
        for (asset in manifest.assets) {
            require(asset.id.isNotBlank()) { "Backup contains an item with an empty identifier." }
            require(assetIds.add(asset.id)) { "Backup contains duplicate item identifier." }
        }
        val docIds = HashSet<String>(manifest.documents.size)
        for (doc in manifest.documents) {
            require(doc.id.isNotBlank()) { "Backup contains a document with an empty identifier." }
            require(docIds.add(doc.id)) { "Backup contains duplicate document identifier." }
            require(doc.assetId in assetIds) { "Backup document references a missing item." }
            val actualSize = stagedDocSizes[doc.sha256]
                ?: throw SecurityException("Backup is missing binary payload for ${doc.displayName}.")
            val stagedFile = File(stagedDocsCanonical, doc.sha256).canonicalFile
            if (!stagedFile.path.startsWith(docsPrefix) || !stagedFile.isFile) {
                throw SecurityException("Backup is missing binary payload for ${doc.displayName}.")
            }
            if (doc.sizeBytes > 0L && actualSize != doc.sizeBytes) {
                throw SecurityException("Document size mismatch detected for ${doc.displayName}.")
            }
        }
    }

    private fun sanitizePortableSettings(raw: PortableSettingsSnapshot): PortableSettingsSnapshot {
        val allowedThemes = setOf("SYSTEM", "LIGHT", "DARK", "AMOLED")
        val safeTheme = if (raw.theme in allowedThemes) raw.theme else "SYSTEM"
        val safeDateFormat = raw.dateFormat.trim().takeIf { it.isNotEmpty() } ?: "dd/MM/yyyy"
        val safeCurrency = raw.defaultCurrency.trim().takeIf { it.isNotEmpty() } ?: "BDT"
        val safeLanguage = raw.language.trim().takeIf { it.isNotEmpty() } ?: "English (US)"
        return raw.copy(
            theme = safeTheme,
            dateFormat = safeDateFormat,
            defaultCurrency = safeCurrency,
            language = safeLanguage,
            alertLeadDays = raw.alertLeadDays.coerceIn(1, 365)
        )
    }

    suspend fun prepareInventoryBackup(
        nowMillis: Long = System.currentTimeMillis()
    ): PreparedInventoryBackup = withContext(Dispatchers.IO) {
        val assets = repository.getAllAssetsSnapshot()
        InventoryBackupCodec.prepare(assets = assets, nowMillis = nowMillis)
    }

    suspend fun writePreparedInventoryBackup(
        destinationUri: Uri,
        prepared: PreparedInventoryBackup
    ): InventoryExportResult = withContext(Dispatchers.IO) {
        val output = context.contentResolver.openOutputStream(destinationUri)
            ?: throw IllegalStateException("Could not open destination file for backup.")
        output.use { stream ->
            InventoryBackupCodec.writeToStream(stream, prepared.payloadBytes)
        }
        val (displayName, providerSize) = resolveDisplayNameAndSize(
            uri = destinationUri,
            fallbackName = prepared.suggestedFileName,
            fallbackSizeBytes = prepared.payloadBytes.size.toLong()
        )
        InventoryExportResult(
            fileName = displayName,
            itemCount = prepared.itemCount,
            sizeBytes = providerSize,
            exportedAtMillis = prepared.exportedAtMillis
        )
    }

    suspend fun exportInventoryToStream(
        outputStream: OutputStream,
        nowMillis: Long = System.currentTimeMillis()
    ): InventoryExportResult = withContext(Dispatchers.IO) {
        val prepared = prepareInventoryBackup(nowMillis = nowMillis)
        InventoryBackupCodec.writeToStream(outputStream, prepared.payloadBytes)
        InventoryExportResult(
            fileName = prepared.suggestedFileName,
            itemCount = prepared.itemCount,
            sizeBytes = prepared.payloadBytes.size.toLong(),
            exportedAtMillis = prepared.exportedAtMillis
        )
    }

    suspend fun inspectBackupUri(sourceUri: Uri): BackupInspectionResult = withContext(Dispatchers.IO) {
        val (displayName, reportedSize) = resolveDisplayNameAndSize(
            uri = sourceUri,
            fallbackName = sourceUri.lastPathSegment ?: "backup",
            fallbackSizeBytes = -1L
        )
        if (reportedSize == 0L) {
            throw IllegalArgumentException("The selected backup file is empty.")
        }

        val rawStream = context.contentResolver.openInputStream(sourceUri)
            ?: throw IllegalStateException("Could not open selected backup file.")
        rawStream.use { stream ->
            val buffered = BufferedInputStream(stream, 16 * 1024)
            buffered.mark(32)
            val kind = InventoryBackupCodec.peekBackupKind(buffered)
            buffered.reset()
            when (kind) {
                BackupArchiveKind.FULL_ENCRYPTED -> BackupInspectionResult.FullEncrypted(
                    uri = sourceUri,
                    displayName = displayName,
                    sizeBytes = reportedSize
                )
                BackupArchiveKind.FULL_UNPROTECTED -> BackupInspectionResult.FullUnprotected(
                    uri = sourceUri,
                    displayName = displayName,
                    sizeBytes = reportedSize
                )
                BackupArchiveKind.INVENTORY_ONLY -> {
                    val inspection = InventoryBackupCodec.decodeAndValidate(buffered)
                    BackupInspectionResult.InventoryOnly(
                        uri = sourceUri,
                        displayName = displayName,
                        sizeBytes = if (reportedSize > 0L) reportedSize else (InventoryBackupCodec.HEADER_SIZE_BYTES + inspection.payloadLengthBytes).toLong(),
                        inspection = inspection
                    )
                }
            }
        }
    }

    suspend fun previewInventoryRestore(assets: List<AssetEntity>): InventoryRestorePreview {
        return repository.previewInventoryRestore(assets)
    }

    suspend fun importInventoryFromUri(
        sourceUri: Uri,
        replaceExisting: Boolean
    ): InventoryRestoreResult = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(sourceUri)
            ?: throw IllegalStateException("Could not open selected inventory backup file.")
        input.use { stream ->
            importInventoryFromStream(stream, replaceExisting)
        }
    }

    suspend fun importInventoryFromStream(
        inputStream: InputStream,
        replaceExisting: Boolean
    ): InventoryRestoreResult = withContext(Dispatchers.IO) {
        val inspection = InventoryBackupCodec.decodeAndValidate(inputStream)
        repository.restoreInventoryOnlySnapshot(
            assets = inspection.manifest.assets,
            replaceExisting = replaceExisting
        )
    }

    suspend fun applyValidatedInventoryRestore(
        assets: List<AssetEntity>,
        replaceExisting: Boolean
    ): InventoryRestoreResult = repository.restoreInventoryOnlySnapshot(
        assets = assets,
        replaceExisting = replaceExisting
    )

    private fun resolveDisplayNameAndSize(
        uri: Uri,
        fallbackName: String,
        fallbackSizeBytes: Long
    ): Pair<String, Long> {
        var resolvedName = fallbackName
        var resolvedSize = fallbackSizeBytes
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        val candidate = cursor.getString(nameIdx)?.trim()
                        if (!candidate.isNullOrEmpty()) {
                            resolvedName = candidate.substringAfterLast('/').substringAfterLast('\\')
                        }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        val candidateSize = cursor.getLong(sizeIdx)
                        if (candidateSize >= 0L) {
                            resolvedSize = candidateSize
                        }
                    }
                }
            }
        }
        return resolvedName to resolvedSize
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun buildZipToTempFile(
        manifest: KeepwiseBackupManifest,
        zipTempFile: File
    ): Pair<ByteArray, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        var totalUncompressedBytes = 0L
        val zipSize = BufferedOutputStream(FileOutputStream(zipTempFile), STREAM_BUFFER_SIZE).use { buffered ->
            val countingOut = CountingOutputStream(buffered)
            val digestOut = DigestOutputStream(countingOut, digest)
            ZipOutputStream(digestOut).use { zip ->
                currentCoroutineContext().ensureActive()
                zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                val manifestCounter = CountingOutputStream(NonClosingOutputStream(zip))
                json.encodeToStream(manifest, manifestCounter)
                zip.closeEntry()
                if (manifestCounter.bytesWritten > MAX_MANIFEST_BYTES) {
                    throw SecurityException("Backup manifest exceeds safe size limit.")
                }
                totalUncompressedBytes += manifestCounter.bytesWritten

                val uniqueHashes = manifest.documents.map { it.sha256 }.distinct()
                for (sha256 in uniqueHashes) {
                    currentCoroutineContext().ensureActive()
                    val docFile = fileManager.resolveSafeStoredFile(sha256)
                    if (!docFile.isFile) {
                        throw IllegalStateException("Attachment file missing from storage for checksum ${sha256.take(12)}.")
                    }
                    val docLen = docFile.length()
                    if (docLen > MAX_SINGLE_ENTRY_BYTES) {
                        throw SecurityException("Attachment file exceeds safe single-entry backup limit.")
                    }
                    totalUncompressedBytes += docLen
                    if (totalUncompressedBytes > MAX_TOTAL_BACKUP_BYTES) {
                        throw SecurityException("Backup archive exceeds safe size limit.")
                    }
                    zip.putNextEntry(ZipEntry("$DOCS_PREFIX$sha256"))
                    fileManager.copyStoredFileToStream(sha256, zip)
                    zip.closeEntry()
                }
            }
            if (countingOut.bytesWritten > MAX_ARCHIVE_ENVELOPE_BYTES) {
                throw SecurityException("Backup archive exceeds safe size limit.")
            }
            countingOut.bytesWritten
        }
        return digest.digest() to zipSize
    }

    private suspend fun streamFileToOutput(source: File, outputStream: OutputStream): Long {
        var totalCopied = 0L
        BufferedInputStream(FileInputStream(source), STREAM_BUFFER_SIZE).use { input ->
            val buf = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buf)
                if (read == -1) break
                outputStream.write(buf, 0, read)
                totalCopied += read
            }
        }
        return totalCopied
    }

    private suspend fun encryptFileToStream(
        zipFile: File,
        outputStream: OutputStream,
        passphrase: CharArray,
        iterations: Int = PBKDF2_ITERATIONS
    ): Long {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }

        val key = deriveAesKey(passphrase, salt, iterations)
        val header = buildHeaderBytes(FORMAT_VERSION, iterations, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header)

        outputStream.write(header)
        outputStream.write(iv)
        var totalWritten = (header.size + iv.size).toLong()

        val inBuf = ByteArray(STREAM_BUFFER_SIZE)
        val outBuf = ByteArray(cipher.getOutputSize(STREAM_BUFFER_SIZE))
        BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(inBuf)
                if (read == -1) break
                val produced = cipher.update(inBuf, 0, read, outBuf)
                if (produced > 0) {
                    outputStream.write(outBuf, 0, produced)
                    totalWritten += produced
                }
            }
        }
        val finalBytes = cipher.doFinal()
        if (finalBytes.isNotEmpty()) {
            outputStream.write(finalBytes)
            totalWritten += finalBytes.size
        }
        outputStream.flush()
        return totalWritten
    }

    private fun readExactMagicOrThrow(inputStream: InputStream): ByteArray {
        val buf = ByteArray(MAGIC_BYTES.size)
        var offset = 0
        while (offset < buf.size) {
            val read = inputStream.read(buf, offset, buf.size - offset)
            if (read == -1) break
            offset += read
        }
        if (offset == 0) {
            throw IllegalArgumentException("The selected backup file is empty.")
        }
        if (offset < buf.size) {
            throw IllegalArgumentException("Invalid or truncated backup file.")
        }
        return buf
    }

    private suspend fun decodePortableStreamToFile(
        streamAfterMagic: InputStream,
        zipOutFile: File
    ): Long {
        val dis = DataInputStream(streamAfterMagic)
        val version: Byte
        val expectedChecksum = ByteArray(PORTABLE_CHECKSUM_BYTES)
        try {
            version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported backup format version: $version")
            }
            dis.readFully(expectedChecksum)
        } catch (e: EOFException) {
            throw IllegalArgumentException("Invalid or truncated backup file.", e)
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var zipBytesRead = 0L
        BufferedOutputStream(FileOutputStream(zipOutFile), STREAM_BUFFER_SIZE).use { out ->
            val buf = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = dis.read(buf)
                if (read == -1) break
                zipBytesRead += read
                if (zipBytesRead > MAX_ARCHIVE_ENVELOPE_BYTES) {
                    throw SecurityException("Backup archive exceeds safe size limit.")
                }
                digest.update(buf, 0, read)
                out.write(buf, 0, read)
            }
            out.flush()
        }
        if (zipBytesRead <= 0L) {
            throw IllegalArgumentException("Invalid or truncated backup file.")
        }
        val actualChecksum = digest.digest()
        if (!MessageDigest.isEqual(expectedChecksum, actualChecksum)) {
            throw SecurityException("Backup file checksum failed; the file may be incomplete or corrupted.")
        }
        return PORTABLE_HEADER_BYTES + zipBytesRead
    }

    private suspend fun decryptLegacyStreamToFile(
        streamAfterMagic: InputStream,
        passphrase: CharArray,
        zipOutFile: File
    ): Long {
        val dis = DataInputStream(streamAfterMagic)
        val version: Byte
        val iterations: Int
        val salt = ByteArray(SALT_BYTES)
        val iv = ByteArray(IV_BYTES)
        try {
            version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported backup format version: $version")
            }
            iterations = dis.readInt()
            if (iterations < 10_000 || iterations > 2_000_000) {
                throw SecurityException("Invalid key derivation iteration count in backup header.")
            }
            dis.readFully(salt)
            dis.readFully(iv)
        } catch (e: EOFException) {
            throw IllegalArgumentException("Invalid or truncated .hvbackup file.", e)
        }

        val header = buildHeaderBytes(version, iterations, salt)
        val key = deriveAesKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header)

        var ciphertextBytesRead = 0L
        var decryptedBytesWritten = 0L
        val inBuf = ByteArray(STREAM_BUFFER_SIZE)
        val outBuf = ByteArray(cipher.getOutputSize(STREAM_BUFFER_SIZE))

        BufferedOutputStream(FileOutputStream(zipOutFile), STREAM_BUFFER_SIZE).use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = dis.read(inBuf)
                if (read == -1) break
                ciphertextBytesRead += read
                if (ciphertextBytesRead > MAX_ARCHIVE_ENVELOPE_BYTES + GCM_TAG_BYTES) {
                    throw SecurityException("Backup archive exceeds safe size limit.")
                }
                val produced = cipher.update(inBuf, 0, read, outBuf)
                if (produced > 0) {
                    decryptedBytesWritten += produced
                    if (decryptedBytesWritten > MAX_TOTAL_BACKUP_BYTES + MAX_MANIFEST_BYTES) {
                        throw SecurityException("Backup archive exceeds safe size limit.")
                    }
                    out.write(outBuf, 0, produced)
                }
            }
            if (ciphertextBytesRead < GCM_TAG_BYTES) {
                throw IllegalArgumentException("Invalid or truncated .hvbackup file.")
            }
            val finalBytes = try {
                cipher.doFinal()
            } catch (_: AEADBadTagException) {
                throw SecurityException("Incorrect passphrase or backup file was tampered with.")
            }
            if (finalBytes.isNotEmpty()) {
                decryptedBytesWritten += finalBytes.size
                if (decryptedBytesWritten > MAX_TOTAL_BACKUP_BYTES + MAX_MANIFEST_BYTES) {
                    throw SecurityException("Backup archive exceeds safe size limit.")
                }
                out.write(finalBytes)
            }
            out.flush()
        }

        return (header.size + iv.size).toLong() + ciphertextBytesRead
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun extractVerifiedZipToStaging(
        zipFile: File,
        stagingDir: File
    ): Pair<KeepwiseBackupManifest, Map<String, Long>> {
        var manifest: KeepwiseBackupManifest? = null
        val stagedDocSizes = mutableMapOf<String, Long>()
        var totalExtractedBytes = 0L
        val docsDir = File(stagingDir, "docs").apply { mkdirs() }
        val docsCanonical = docsDir.canonicalFile
        val docsPrefix = docsCanonical.path + File.separator

        try {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE)).use { zis ->
                var entryCount = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ARCHIVE_ENTRIES) {
                        throw SecurityException("Backup archive exceeds safe entry count limit.")
                    }
                    if (entry.isDirectory) {
                        throw SecurityException("Unexpected directory entry in backup archive.")
                    }
                    val name = entry.name

                    // Strictly block Zip Slip / directory traversal and unexpected entries
                    if (name.length > MAX_ENTRY_NAME_LENGTH || name.contains("..") || name.startsWith("/") || name.startsWith("\\") || name.indexOf('\u0000') >= 0) {
                        throw SecurityException("Unsafe archive entry path rejected: $name")
                    }

                    when {
                        name == MANIFEST_ENTRY -> {
                            if (manifest != null) {
                                throw SecurityException("Duplicate manifest entry in backup archive.")
                            }
                            val remainingAllowed = (MAX_TOTAL_BACKUP_BYTES - totalExtractedBytes).coerceAtLeast(0L)
                            val bounded = BoundedNonClosingInputStream(zis, minOf(MAX_MANIFEST_BYTES, remainingAllowed))
                            manifest = json.decodeFromStream<KeepwiseBackupManifest>(bounded)
                            totalExtractedBytes += bounded.bytesRead
                        }
                        name.startsWith(DOCS_PREFIX) -> {
                            val sha256 = name.removePrefix(DOCS_PREFIX)
                            if (!SHA256_REGEX.matches(sha256)) {
                                throw SecurityException("Invalid document hash entry in backup: $sha256")
                            }
                            if (stagedDocSizes.containsKey(sha256)) {
                                throw SecurityException("Duplicate document entry in backup archive: $sha256")
                            }
                            val destFile = File(docsCanonical, sha256).canonicalFile
                            if (!destFile.path.startsWith(docsPrefix)) {
                                throw SecurityException("Unsafe archive entry path rejected: $name")
                            }
                            val remainingAllowed = (MAX_TOTAL_BACKUP_BYTES - totalExtractedBytes).coerceAtLeast(0L)
                            val maxForEntry = minOf(MAX_SINGLE_ENTRY_BYTES, remainingAllowed)
                            val (writtenBytes, actualSha) = streamZipEntryToFileWithDigest(zis, destFile, maxForEntry)
                            if (!actualSha.equals(sha256, ignoreCase = true)) {
                                throw SecurityException("Corrupted document payload detected in backup.")
                            }
                            totalExtractedBytes += writtenBytes
                            stagedDocSizes[sha256] = writtenBytes
                        }
                        else -> {
                            throw SecurityException("Unexpected entry in backup archive: $name")
                        }
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: ZipException) {
            throw IllegalArgumentException("Backup archive is truncated or corrupted.", e)
        } catch (e: EOFException) {
            throw IllegalArgumentException("Backup archive is truncated or corrupted.", e)
        }

        val parsedManifest = manifest
            ?: throw IllegalArgumentException("Backup archive is missing manifest entry ($MANIFEST_ENTRY).")
        return parsedManifest to stagedDocSizes
    }

    private suspend fun streamZipEntryToFileWithDigest(
        input: InputStream,
        destFile: File,
        maxBytes: Long
    ): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buf = ByteArray(STREAM_BUFFER_SIZE)
        BufferedOutputStream(FileOutputStream(destFile), STREAM_BUFFER_SIZE).use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw SecurityException("Archive entry exceeds safe extraction size.")
                }
                digest.update(buf, 0, read)
                out.write(buf, 0, read)
            }
            out.flush()
        }
        val shaHex = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
        return total to shaHex
    }

    private class CountingOutputStream(
        private val delegate: OutputStream
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    private class NonClosingOutputStream(
        private val delegate: OutputStream
    ) : OutputStream() {
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() {
            // Keep underlying ZipOutputStream open across entry serialization.
        }
    }

    private class BoundedNonClosingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                bytesRead++
                if (bytesRead > maxBytes) {
                    throw SecurityException("Archive entry exceeds safe extraction size.")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                if (bytesRead > maxBytes) {
                    throw SecurityException("Archive entry exceeds safe extraction size.")
                }
            }
            return n
        }

        override fun close() {
            // Keep underlying ZipInputStream open for subsequent entries.
        }
    }

    companion object {
        private val MAGIC_BYTES = "HVBAK001".toByteArray(Charsets.US_ASCII)
        private val PORTABLE_MAGIC_BYTES = "HVZIP001".toByteArray(Charsets.US_ASCII)
        private const val FORMAT_VERSION: Byte = 1
        private const val PORTABLE_CHECKSUM_BYTES = 32
        private const val PORTABLE_HEADER_BYTES = 8L + 1L + 32L
        const val CURRENT_SCHEMA_VERSION: Int = 2
        private const val PBKDF2_ITERATIONS = 210_000
        private const val SALT_BYTES = 16
        private const val IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val KEY_BITS = 256
        private const val GCM_TAG_BITS = 128
        private const val STREAM_BUFFER_SIZE = 8 * 1024
        private const val STAGING_DIR_NAME = "keepwise_backup_staging"
        private const val RESTORE_STAGE_PREFIX = "restore_stage_"
        private const val STALE_STAGING_AGE_MILLIS = 2L * 60L * 60L * 1000L
        private const val MAX_STAGING_INSPECT_ENTRIES = 10_000
        private val MANAGED_STAGING_FILE_SPECS = listOf(
            "export_zip_" to ".zip",
            "export_enc_zip_" to ".zip",
            "drive_zip_" to ".zip",
            "drive_pkg_" to ".hvbackup",
            "drive_download_" to ".hvbackup"
        )
        private val stagingLock = Any()
        private val activeStagingEntries = HashMap<String, Int>()
        private val inFlightDeletions = HashSet<String>()
        // Retained archive manifest filename for `.hvbackup` backward compatibility
        private const val MANIFEST_ENTRY = "vault_manifest.json"
        private const val DOCS_PREFIX = "docs/"
        private const val MAX_MANIFEST_BYTES = 20L * 1024L * 1024L
        private const val MAX_SINGLE_ENTRY_BYTES = 50L * 1024L * 1024L
        private const val MAX_TOTAL_BACKUP_BYTES = 250L * 1024L * 1024L
        private const val MAX_ARCHIVE_ENVELOPE_BYTES = MAX_TOTAL_BACKUP_BYTES + MAX_MANIFEST_BYTES
        internal const val MAX_ARCHIVE_ENTRIES = 10_000
        internal const val MAX_ENTRY_NAME_LENGTH = 256
        internal const val MAX_MANIFEST_ASSETS = 50_000
        internal const val MAX_MANIFEST_DOCUMENTS = 10_000
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")

        fun isPortableUnprotectedEnvelope(bytes: ByteArray): Boolean =
            bytes.size >= PORTABLE_MAGIC_BYTES.size &&
                bytes.copyOfRange(0, PORTABLE_MAGIC_BYTES.size).contentEquals(PORTABLE_MAGIC_BYTES)

        fun isLegacyEncryptedEnvelope(bytes: ByteArray): Boolean =
            bytes.size >= MAGIC_BYTES.size &&
                bytes.copyOfRange(0, MAGIC_BYTES.size).contentEquals(MAGIC_BYTES)

        fun encodePortableEnvelope(zipBytes: ByteArray): ByteArray {
            val checksum = MessageDigest.getInstance("SHA-256").digest(zipBytes)
            val baos = ByteArrayOutputStream(PORTABLE_MAGIC_BYTES.size + 1 + PORTABLE_CHECKSUM_BYTES + zipBytes.size)
            DataOutputStream(baos).use { out ->
                out.write(PORTABLE_MAGIC_BYTES)
                out.writeByte(FORMAT_VERSION.toInt())
                out.write(checksum)
                out.write(zipBytes)
            }
            return baos.toByteArray()
        }

        fun decodePortableEnvelope(envelope: ByteArray): ByteArray {
            val minSize = PORTABLE_MAGIC_BYTES.size + 1 + PORTABLE_CHECKSUM_BYTES + 1
            if (envelope.size < minSize) {
                throw IllegalArgumentException("Invalid or truncated backup file.")
            }
            val dis = DataInputStream(ByteArrayInputStream(envelope))
            val magic = ByteArray(PORTABLE_MAGIC_BYTES.size)
            dis.readFully(magic)
            if (!magic.contentEquals(PORTABLE_MAGIC_BYTES)) {
                throw IllegalArgumentException("Unrecognized backup file format.")
            }
            val version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported backup format version: $version")
            }
            val expectedChecksum = ByteArray(PORTABLE_CHECKSUM_BYTES).also { dis.readFully(it) }
            val zipBytes = dis.readBytes()
            val actualChecksum = MessageDigest.getInstance("SHA-256").digest(zipBytes)
            if (!MessageDigest.isEqual(expectedChecksum, actualChecksum)) {
                throw SecurityException("Backup file checksum failed; the file may be incomplete or corrupted.")
            }
            return zipBytes
        }

        fun validatePassphrase(passphrase: CharArray) {
            require(passphrase.size >= 8) {
                "Backup passphrase must be at least 8 characters long."
            }
        }

        fun encryptEnvelope(
            plaintext: ByteArray,
            passphrase: CharArray,
            iterations: Int = PBKDF2_ITERATIONS
        ): ByteArray {
            val random = SecureRandom()
            val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }

            val key = deriveAesKey(passphrase, salt, iterations)
            val header = buildHeaderBytes(FORMAT_VERSION, iterations, salt)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)

            val baos = ByteArrayOutputStream(header.size + iv.size + ciphertext.size)
            DataOutputStream(baos).use { out ->
                out.write(header)
                out.write(iv)
                out.write(ciphertext)
            }
            return baos.toByteArray()
        }

        fun decryptEnvelope(
            envelope: ByteArray,
            passphrase: CharArray
        ): ByteArray {
            val minSize = MAGIC_BYTES.size + 1 + 4 + SALT_BYTES + IV_BYTES + 16
            if (envelope.size < minSize) {
                throw IllegalArgumentException("Invalid or truncated .hvbackup file.")
            }

            val dis = DataInputStream(ByteArrayInputStream(envelope))
            val magic = ByteArray(MAGIC_BYTES.size)
            dis.readFully(magic)
            if (!magic.contentEquals(MAGIC_BYTES)) {
                throw IllegalArgumentException("Unrecognized file format. Please select a valid .hvbackup file.")
            }

            val version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported backup format version: $version")
            }

            val iterations = dis.readInt()
            if (iterations < 10_000 || iterations > 2_000_000) {
                throw SecurityException("Invalid key derivation iteration count in backup header.")
            }

            val salt = ByteArray(SALT_BYTES).also { dis.readFully(it) }
            val iv = ByteArray(IV_BYTES).also { dis.readFully(it) }
            val ciphertext = dis.readBytes()

            val header = buildHeaderBytes(version, iterations, salt)
            val key = deriveAesKey(passphrase, salt, iterations)

            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(header)
                cipher.doFinal(ciphertext)
            } catch (_: AEADBadTagException) {
                throw SecurityException("Incorrect passphrase or backup file was tampered with.")
            }
        }

        private fun buildHeaderBytes(version: Byte, iterations: Int, salt: ByteArray): ByteArray {
            return ByteBuffer.allocate(MAGIC_BYTES.size + 1 + 4 + salt.size)
                .put(MAGIC_BYTES)
                .put(version)
                .putInt(iterations)
                .put(salt)
                .array()
        }

        private fun deriveAesKey(
            passphrase: CharArray,
            salt: ByteArray,
            iterations: Int
        ): SecretKeySpec {
            val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val rawKey = factory.generateSecret(spec).encoded
            spec.clearPassword()
            return try {
                SecretKeySpec(rawKey, "AES")
            } finally {
                rawKey.fill(0)
            }
        }
    }
}
