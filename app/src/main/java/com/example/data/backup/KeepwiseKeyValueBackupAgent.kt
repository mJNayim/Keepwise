package com.example.data.backup

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

internal data class KvAgentStateRecord(
    val sha256Hex: String,
    val generation: Long,
    val generationEpoch: Long
)

internal interface KvBackupOutput {
    val quotaBytes: Long?
        get() = null

    val transportFlags: Int?
        get() = null

    fun writeEntityHeader(key: String, dataSize: Int): Int
    fun writeEntityData(data: ByteArray, size: Int): Int
}

internal interface KvRestoreInput {
    fun readNextHeader(): Boolean
    val key: String?
    val dataSize: Int
    fun readEntityData(data: ByteArray, offset: Int, size: Int): Int
    fun skipEntityData()
}

private class AndroidKvBackupOutput(private val delegate: BackupDataOutput) : KvBackupOutput {
    override val quotaBytes: Long?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) delegate.quota else null

    override val transportFlags: Int?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) delegate.transportFlags else null

    override fun writeEntityHeader(key: String, dataSize: Int): Int =
        delegate.writeEntityHeader(key, dataSize)

    override fun writeEntityData(data: ByteArray, size: Int): Int =
        delegate.writeEntityData(data, size)
}

private class AndroidKvRestoreInput(private val delegate: BackupDataInput) : KvRestoreInput {
    override fun readNextHeader(): Boolean = delegate.readNextHeader()
    override val key: String? get() = delegate.key
    override val dataSize: Int get() = delegate.dataSize
    override fun readEntityData(data: ByteArray, offset: Int, size: Int): Int =
        delegate.readEntityData(data, offset, size)

    override fun skipEntityData() = delegate.skipEntityData()
}

/**
 * Production Android Key-Value [BackupAgent] for Keepwise.
 *
 * Isolation & security invariants:
 * - Never initializes or touches Room, SQLCipher, Android Keystore, Tink, or WorkManager.
 * - Reads only a previously validated portable snapshot from `files/cloud_backup/inventory_snapshot.kwab`.
 * - Enforces `canPublishToCloud`, synthetic-data isolation, and dynamic `BackupDataOutput.quota`
 *   with a conservative operational ceiling below transport quota.
 * - On restore, validates the incoming entity completely before atomically staging into
 *   `files/cloud_backup/`, deferring DB/Keystore/WorkManager initialization to normal startup.
 */
class KeepwiseKeyValueBackupAgent : BackupAgent() {

    private val snapshotFile: File
        get() = File(
            File(applicationContext.filesDir, CloudBackupSnapshotManager.BACKUP_DIR_NAME),
            CloudBackupSnapshotManager.SNAPSHOT_FILE_NAME
        )

    private val stagingDir: File
        get() = File(applicationContext.filesDir, CloudBackupSnapshotManager.STAGING_DIR_NAME)
            .apply { if (!exists()) mkdirs() }

    override fun onBackup(
        oldState: ParcelFileDescriptor?,
        data: BackupDataOutput?,
        newState: ParcelFileDescriptor?
    ) {
        if (data == null || newState == null) return
        performBackup(
            oldState = oldState,
            data = AndroidKvBackupOutput(data),
            newState = newState
        )
    }

    override fun onRestore(
        data: BackupDataInput?,
        appVersionCode: Int,
        newState: ParcelFileDescriptor?
    ) {
        onRestore(data, appVersionCode.toLong(), newState)
    }

    override fun onRestore(
        data: BackupDataInput?,
        appVersionCode: Long,
        newState: ParcelFileDescriptor?
    ) {
        if (data == null) return
        performRestore(
            data = AndroidKvRestoreInput(data),
            appVersionCode = appVersionCode,
            newState = newState
        )
    }

    override fun onQuotaExceeded(backupDataBytes: Long, quotaBytes: Long) {
        handleQuotaExceeded(backupDataBytes, quotaBytes)
    }

    internal fun attachContextForTesting(base: Context) {
        attachBaseContext(base)
    }

    internal fun handleQuotaExceeded(backupDataBytes: Long, quotaBytes: Long) {
        val safeQuota = if (quotaBytes > 0L) computeEffectiveEntityCeilingBytes(quotaBytes) else CONSERVATIVE_OPERATIONAL_CEILING_BYTES
        CloudBackupLocalStateStore(applicationContext).recordKvQuotaExceeded(
            attemptedBytes = backupDataBytes,
            quotaBytes = safeQuota,
            reportedTransportQuotaBytes = quotaBytes.takeIf { it > 0L }
        )
    }

    internal data class KvBackupDiagnosticReport(
        val invokedAtMillis: Long,
        val rawTransportFlags: Int?,
        val cseFlagPresent: Boolean,
        val d2dFlagPresent: Boolean,
        val policyAllowed: Boolean,
        val policyReason: String,
        val cloudPublicationAuthorized: Boolean,
        val canPublishToCloud: Boolean,
        val entitiesEmitted: Int,
        val deletionHeadersEmitted: Int,
        val pendingRetryBefore: Boolean,
        val pendingRetryAfter: Boolean,
        val outcome: String
    ) {
        fun toLogLine(): String =
            "ts=$invokedAtMillis flags=${rawTransportFlags ?: "null"} " +
                "cse=$cseFlagPresent d2d=$d2dFlagPresent " +
                "policyAllowed=$policyAllowed reason=\"$policyReason\" " +
                "authorized=$cloudPublicationAuthorized canPublish=$canPublishToCloud " +
                "entities=$entitiesEmitted deletionHeaders=$deletionHeadersEmitted " +
                "pendingRetry=$pendingRetryBefore->$pendingRetryAfter outcome=$outcome"
    }

    internal fun performBackup(
        oldState: ParcelFileDescriptor?,
        data: KvBackupOutput,
        newState: ParcelFileDescriptor,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): KvBackupDiagnosticReport {
        val invokedAtMillis = clockMillis().coerceAtLeast(1L)
        val rawTransportFlags = data.transportFlags
        val transportDecision = evaluateTransportPolicy(rawTransportFlags)
        val cseFlagPresent = rawTransportFlags != null &&
            (rawTransportFlags and FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED) != 0
        val d2dFlagPresent = rawTransportFlags != null &&
            (rawTransportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER) != 0

        val priorState = readAgentState(oldState)
        val stateStore = CloudBackupLocalStateStore(applicationContext)
        val localState = stateStore.read()
        val pendingRetryBefore = localState.pendingBackupRequestRetry
        val reportedQuota = data.quotaBytes?.takeIf { it > 0L }
        if (reportedQuota != null) {
            stateStore.recordTransportQuota(reportedQuota)
        }
        val effectiveCeiling = computeEffectiveEntityCeilingBytes(reportedQuota)

        val file = snapshotFile

        fun finishWithReport(
            entitiesEmitted: Int,
            outcome: String
        ): KvBackupDiagnosticReport {
            val report = KvBackupDiagnosticReport(
                invokedAtMillis = invokedAtMillis,
                rawTransportFlags = rawTransportFlags,
                cseFlagPresent = cseFlagPresent,
                d2dFlagPresent = d2dFlagPresent,
                policyAllowed = transportDecision.allowed,
                policyReason = transportDecision.reasonDetail ?: "ALLOWED",
                cloudPublicationAuthorized = localState.cloudPublicationAuthorized,
                canPublishToCloud = localState.canPublishToCloud,
                entitiesEmitted = entitiesEmitted,
                deletionHeadersEmitted = 0,
                pendingRetryBefore = pendingRetryBefore,
                pendingRetryAfter = stateStore.read().pendingBackupRequestRetry,
                outcome = outcome
            )
            runCatching { Log.i(LOG_TAG, report.toLogLine()) }
            return report
        }

        // Fail-closed: non-publishable states never overwrite or delete an existing cloud recovery point
        // and never mutate transport/retry diagnostic persistence.
        if (!localState.canPublishToCloud || localState.containsSyntheticDemoData || !file.exists()) {
            writeAgentState(newState, priorState)
            val skipOutcome = when {
                localState.containsSyntheticDemoData -> "SKIPPED_SYNTHETIC_DATA"
                !localState.canPublishToCloud -> "SKIPPED_PUBLICATION_DISABLED"
                else -> "SKIPPED_SNAPSHOT_MISSING"
            }
            return finishWithReport(entitiesEmitted = 0, outcome = skipOutcome)
        }

        if (!transportDecision.allowed) {
            stateStore.recordTransportPolicyOutcome(
                allowed = false,
                transportFlags = transportDecision.flags,
                reasonDetail = transportDecision.reasonDetail
            )
        }

        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            writeAgentState(newState, priorState)
            return finishWithReport(entitiesEmitted = 0, outcome = "ABORTED_SNAPSHOT_READ_ERROR")
        }

        if (bytes.isEmpty() || bytes.size.toLong() > effectiveCeiling) {
            stateStore.recordKvQuotaExceeded(
                attemptedBytes = bytes.size.toLong(),
                quotaBytes = effectiveCeiling,
                reportedTransportQuotaBytes = reportedQuota
            )
            writeAgentState(newState, priorState)
            return finishWithReport(
                entitiesEmitted = 0,
                outcome = if (transportDecision.allowed) "BLOCKED_QUOTA_EXCEEDED" else "BLOCKED_TRANSPORT_AND_QUOTA"
            )
        }

        if (!transportDecision.allowed) {
            writeAgentState(newState, priorState)
            return finishWithReport(entitiesEmitted = 0, outcome = "BLOCKED_TRANSPORT_POLICY")
        }

        val inspection = runCatching { CloudBackupSnapshotCodec.decodeAndValidate(bytes) }.getOrNull()
        if (inspection == null) {
            writeAgentState(newState, priorState)
            return finishWithReport(entitiesEmitted = 0, outcome = "ABORTED_CORRUPT_SNAPSHOT")
        }

        stateStore.recordTransportPolicyOutcome(
            allowed = true,
            transportFlags = transportDecision.flags,
            reasonDetail = null
        )

        val currentRecord = KvAgentStateRecord(
            sha256Hex = inspection.sha256Hex,
            generation = inspection.generation,
            generationEpoch = inspection.payload.generationEpoch
        )

        // Incremental no-op: unchanged snapshot emits zero backup entities, and clears any matching
        // pending dataChanged() retry since Android's agent state already covers this exact snapshot.
        if (priorState == currentRecord) {
            stateStore.clearPendingBackupRequestIfMatches(inspection.sha256Hex)
            writeAgentState(newState, priorState)
            return finishWithReport(entitiesEmitted = 0, outcome = "NOOP_UNCHANGED_SNAPSHOT")
        }

        data.writeEntityHeader(ENTITY_KEY, bytes.size)
        data.writeEntityData(bytes, bytes.size)
        writeAgentState(newState, currentRecord)
        stateStore.recordKvAgentBackupInvoked(
            invokedAtMillis = invokedAtMillis,
            reportedQuotaBytes = reportedQuota,
            exportedSnapshotSha256 = inspection.sha256Hex
        )
        return finishWithReport(entitiesEmitted = 1, outcome = "EMITTED_ENTITY")
    }

    internal fun performRestore(
        data: KvRestoreInput,
        appVersionCode: Long,
        newState: ParcelFileDescriptor?
    ) {
        var restoredBytes: ByteArray? = null
        while (data.readNextHeader()) {
            val entityKey = data.key
            val size = data.dataSize
            if (entityKey != ENTITY_KEY || size <= 0 || size.toLong() > MAX_RESTORE_ENTITY_BYTES) {
                data.skipEntityData()
                continue
            }
            val buf = ByteArray(size)
            var totalRead = 0
            while (totalRead < size) {
                val read = data.readEntityData(buf, totalRead, size - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            if (totalRead != size) {
                return
            }
            restoredBytes = buf
        }

        val candidate = restoredBytes ?: return
        val inspection = runCatching { CloudBackupSnapshotCodec.decodeAndValidate(candidate) }.getOrNull()
            ?: return

        val target = snapshotFile
        target.parentFile?.mkdirs()
        val tempFile = File(stagingDir, ".kv_restore_${UUID.randomUUID()}.kwab")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(candidate)
                fos.flush()
                fos.fd.sync()
            }
            CloudBackupSnapshotManager.atomicReplaceFile(tempFile, target)
            if (newState != null) {
                writeAgentState(
                    newState,
                    KvAgentStateRecord(
                        sha256Hex = inspection.sha256Hex,
                        generation = inspection.generation,
                        generationEpoch = inspection.payload.generationEpoch
                    )
                )
            }
        } catch (t: Throwable) {
            tempFile.delete()
            if (t is IOException) throw t
            throw IOException("Failed staging Key-Value restore snapshot (versionCode=$appVersionCode).", t)
        }
    }

    private fun readAgentState(pfd: ParcelFileDescriptor?): KvAgentStateRecord? {
        if (pfd == null) return null
        return runCatching {
            val fis = FileInputStream(pfd.fileDescriptor)
            val dis = DataInputStream(fis)
            val magic = dis.readInt()
            if (magic != KV_STATE_MAGIC) return@runCatching null
            val gen = dis.readLong()
            val epoch = dis.readLong()
            val sha = dis.readUTF()
            if (gen !in CloudBackupSnapshotCodec.MIN_GENERATION..CloudBackupSnapshotCodec.MAX_GENERATION ||
                sha.length != 64
            ) {
                return@runCatching null
            }
            KvAgentStateRecord(sha256Hex = sha, generation = gen, generationEpoch = epoch)
        }.getOrNull()
    }

    private fun writeAgentState(pfd: ParcelFileDescriptor, record: KvAgentStateRecord?) {
        val bytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { dos ->
                if (record != null) {
                    dos.writeInt(KV_STATE_MAGIC)
                    dos.writeLong(record.generation)
                    dos.writeLong(record.generationEpoch)
                    dos.writeUTF(record.sha256Hex)
                }
            }
        }.toByteArray()
        val fos = FileOutputStream(pfd.fileDescriptor)
        fos.channel.truncate(0L)
        fos.channel.position(0L)
        if (bytes.isNotEmpty()) {
            fos.write(bytes)
        }
        fos.flush()
    }

    internal data class TransportPolicyDecision(
        val allowed: Boolean,
        val flags: Int?,
        val reasonDetail: String?
    )

    companion object {
        const val LOG_TAG = "KeepwiseKvBackupAgent"
        const val ENTITY_KEY = "keepwise_kv_inventory_v1"
        const val CONSERVATIVE_OPERATIONAL_CEILING_BYTES: Long = 3_500_000L
        const val MAX_RESTORE_ENTITY_BYTES: Long = 5L * 1024L * 1024L
        private const val MAX_TRANSPORT_RESERVE_BYTES: Long = 64L * 1024L
        private const val MIN_TRANSPORT_RESERVE_BYTES: Long = 128L
        private const val KV_STATE_MAGIC = 0x4B565331

        /**
         * Strict fail-closed cloud transport policy:
         * requires client-side encryption enabled (`FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED`)
         * and rejects direct device-to-device transfers (`FLAG_DEVICE_TO_DEVICE_TRANSFER`)
         * as well as unknown/null transport flags.
         */
        internal fun evaluateTransportPolicy(flags: Int?): TransportPolicyDecision {
            if (flags == null) {
                return TransportPolicyDecision(
                    allowed = false,
                    flags = null,
                    reasonDetail = "Cloud backup paused for this attempt because backup transport security could not be verified."
                )
            }
            if ((flags and FLAG_DEVICE_TO_DEVICE_TRANSFER) != 0) {
                return TransportPolicyDecision(
                    allowed = false,
                    flags = flags,
                    reasonDetail = "Direct device-to-device backup transfer is blocked by Keepwise security policy."
                )
            }
            if ((flags and FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED) == 0) {
                return TransportPolicyDecision(
                    allowed = false,
                    flags = flags,
                    reasonDetail = "Backup transport does not report client-side encryption enabled."
                )
            }
            return TransportPolicyDecision(
                allowed = true,
                flags = flags,
                reasonDetail = null
            )
        }

        /**
         * Derives a safe entity-size ceiling strictly below the active transport quota while
         * honoring [CONSERVATIVE_OPERATIONAL_CEILING_BYTES]. Handles small test quotas without underflow.
         */
        fun computeEffectiveEntityCeilingBytes(transportQuotaBytes: Long?): Long {
            val quota = transportQuotaBytes?.takeIf { it > 0L }
                ?: return CONSERVATIVE_OPERATIONAL_CEILING_BYTES
            val reserve = minOf(MAX_TRANSPORT_RESERVE_BYTES, maxOf(MIN_TRANSPORT_RESERVE_BYTES, quota / 10L))
            val availableAfterReserve = (quota - reserve).coerceAtLeast(0L)
            return minOf(CONSERVATIVE_OPERATIONAL_CEILING_BYTES, availableAfterReserve)
        }
    }
}
