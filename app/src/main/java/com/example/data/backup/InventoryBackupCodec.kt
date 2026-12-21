package com.example.data.backup

import android.net.Uri
import com.example.data.db.AssetEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BackupArchiveKind {
    FULL_ENCRYPTED,
    FULL_UNPROTECTED,
    INVENTORY_ONLY
}

@Serializable
data class KeepwiseInventoryBackupManifest(
    val formatVersion: Int = InventoryBackupCodec.FORMAT_VERSION.toInt(),
    val backupScope: String = InventoryBackupCodec.BACKUP_SCOPE,
    val exportedAtMillis: Long,
    val itemCount: Int,
    val assets: List<AssetEntity>
)

data class PreparedInventoryBackup(
    val payloadBytes: ByteArray,
    val suggestedFileName: String,
    val exportedAtMillis: Long,
    val itemCount: Int
)

data class InventoryExportResult(
    val fileName: String,
    val itemCount: Int,
    val sizeBytes: Long,
    val exportedAtMillis: Long
)

data class InventoryBackupInspection(
    val formatVersion: Int,
    val exportedAtMillis: Long,
    val payloadLengthBytes: Int,
    val sha256Hex: String,
    val manifest: KeepwiseInventoryBackupManifest
)

sealed interface BackupInspectionResult {
    data class FullEncrypted(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long
    ) : BackupInspectionResult

    data class FullUnprotected(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long
    ) : BackupInspectionResult

    data class InventoryOnly(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long,
        val inspection: InventoryBackupInspection
    ) : BackupInspectionResult
}

/**
 * Unencrypted, portable `.kwinv` inventory-only serialization codec.
 *
 * Binary frame layout:
 * [8B magic "KWINV001"][1B version=1][8B exportedAtMillis][4B payloadLength][32B SHA-256][UTF-8 JSON payload]
 *
 * Integrity protection detects accidental corruption only; `.kwinv` files are intentionally not
 * encrypted by Keepwise.
 */
object InventoryBackupCodec {
    private val MAGIC_BYTES = "KWINV001".toByteArray(Charsets.US_ASCII)
    private val FULL_MAGIC_BYTES = "HVBAK001".toByteArray(Charsets.US_ASCII)
    private val PORTABLE_MAGIC_BYTES = "HVZIP001".toByteArray(Charsets.US_ASCII)
    const val MAGIC_TEXT = "KWINV001"
    const val FORMAT_VERSION: Byte = 1
    const val BACKUP_SCOPE = "INVENTORY_ONLY"
    const val HEADER_SIZE_BYTES = 8 + 1 + 8 + 4 + 32
    const val MAX_PAYLOAD_BYTES = 20 * 1024 * 1024
    private const val STREAM_BUFFER_SIZE = 8 * 1024

    private val strictJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
        isLenient = false
    }

    fun buildSuggestedFileName(exportedAtMillis: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(exportedAtMillis))
        return "keepwise_inventory_$stamp.kwinv"
    }

    fun encode(
        assets: List<AssetEntity>,
        exportedAtMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        require(exportedAtMillis > 0L) { "Export timestamp must be positive." }
        validateAssetRecords(assets)

        val manifest = KeepwiseInventoryBackupManifest(
            formatVersion = FORMAT_VERSION.toInt(),
            backupScope = BACKUP_SCOPE,
            exportedAtMillis = exportedAtMillis,
            itemCount = assets.size,
            assets = assets
        )
        val jsonBytes = strictJson.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > MAX_PAYLOAD_BYTES) {
            throw SecurityException("Inventory backup payload exceeds safe size limit.")
        }

        val checksum = sha256Bytes(jsonBytes)
        val out = ByteArrayOutputStream(HEADER_SIZE_BYTES + jsonBytes.size)
        DataOutputStream(out).use { dos ->
            dos.write(MAGIC_BYTES)
            dos.writeByte(FORMAT_VERSION.toInt())
            dos.writeLong(exportedAtMillis)
            dos.writeInt(jsonBytes.size)
            dos.write(checksum)
            dos.write(jsonBytes)
        }
        return out.toByteArray()
    }

    fun prepare(
        assets: List<AssetEntity>,
        nowMillis: Long = System.currentTimeMillis()
    ): PreparedInventoryBackup {
        val bytes = encode(assets = assets, exportedAtMillis = nowMillis)
        return PreparedInventoryBackup(
            payloadBytes = bytes,
            suggestedFileName = buildSuggestedFileName(nowMillis),
            exportedAtMillis = nowMillis,
            itemCount = assets.size
        )
    }

    fun writeToStream(outputStream: OutputStream, encodedBytes: ByteArray) {
        outputStream.write(encodedBytes)
        outputStream.flush()
    }

    fun peekBackupKind(inputStream: InputStream): BackupArchiveKind {
        val magic = readExactMagicOrThrow(inputStream)
        return when {
            magic.contentEquals(FULL_MAGIC_BYTES) -> BackupArchiveKind.FULL_ENCRYPTED
            magic.contentEquals(PORTABLE_MAGIC_BYTES) -> BackupArchiveKind.FULL_UNPROTECTED
            magic.contentEquals(MAGIC_BYTES) -> BackupArchiveKind.INVENTORY_ONLY
            else -> throw IllegalArgumentException(
                "Unrecognized backup file format. Please select a valid Keepwise (.kwinv or .hvbackup) file."
            )
        }
    }

    fun decodeAndValidate(inputStream: InputStream): InventoryBackupInspection {
        val magic = readExactMagicOrThrow(inputStream)
        if (magic.contentEquals(FULL_MAGIC_BYTES)) {
            throw IllegalArgumentException(
                "Selected file is an encrypted full backup (.hvbackup), not a .kwinv inventory backup."
            )
        }
        if (!magic.contentEquals(MAGIC_BYTES)) {
            throw IllegalArgumentException(
                "Unrecognized file format. Please select a valid Keepwise inventory (.kwinv) backup file."
            )
        }

        val dis = DataInputStream(inputStream)
        val version: Byte
        val exportedAtMillis: Long
        val payloadLength: Int
        val expectedChecksum = ByteArray(32)
        try {
            version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported inventory backup version: $version.")
            }

            exportedAtMillis = dis.readLong()
            if (exportedAtMillis <= 0L) {
                throw IllegalArgumentException("Invalid export timestamp in inventory backup header.")
            }

            payloadLength = dis.readInt()
            if (payloadLength <= 0 || payloadLength > MAX_PAYLOAD_BYTES) {
                throw SecurityException(
                    "Invalid or oversized inventory backup payload length: $payloadLength bytes."
                )
            }

            dis.readFully(expectedChecksum)
        } catch (e: EOFException) {
            throw IllegalArgumentException("The selected inventory backup file is truncated or incomplete.", e)
        }

        val payloadBytes = readBoundedExactBytes(inputStream, payloadLength)
        // Reject trailing unexpected bytes so corrupted concatenated files fail loudly
        if (inputStream.read() != -1) {
            throw IllegalArgumentException("Malformed inventory backup file: unexpected trailing bytes.")
        }

        val actualChecksum = sha256Bytes(payloadBytes)
        if (!MessageDigest.isEqual(actualChecksum, expectedChecksum)) {
            throw SecurityException("Inventory backup integrity check failed. The file may be corrupted or altered.")
        }

        val jsonText = payloadBytes.toString(Charsets.UTF_8)
        val manifest = try {
            strictJson.decodeFromString<KeepwiseInventoryBackupManifest>(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid or missing required inventory fields in backup file.", e)
        }

        validateManifest(
            headerVersion = version.toInt(),
            headerTimestamp = exportedAtMillis,
            manifest = manifest
        )

        return InventoryBackupInspection(
            formatVersion = version.toInt(),
            exportedAtMillis = exportedAtMillis,
            payloadLengthBytes = payloadLength,
            sha256Hex = actualChecksum.joinToString("") { "%02x".format(it) },
            manifest = manifest
        )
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
            throw IllegalArgumentException("The selected backup file is truncated or incomplete.")
        }
        return buf
    }

    private fun readBoundedExactBytes(inputStream: InputStream, expectedLength: Int): ByteArray {
        val baos = ByteArrayOutputStream(minOf(expectedLength, 64 * 1024))
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var remaining = expectedLength
        while (remaining > 0) {
            val read = inputStream.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) {
                throw IllegalArgumentException("The selected inventory backup file is truncated.")
            }
            baos.write(buffer, 0, read)
            remaining -= read
        }
        return baos.toByteArray()
    }

    private fun validateManifest(
        headerVersion: Int,
        headerTimestamp: Long,
        manifest: KeepwiseInventoryBackupManifest
    ) {
        require(manifest.formatVersion == headerVersion) {
            "Inventory backup manifest version mismatch."
        }
        require(manifest.backupScope == BACKUP_SCOPE) {
            "Unsupported inventory backup scope: ${manifest.backupScope}."
        }
        require(manifest.exportedAtMillis == headerTimestamp && manifest.exportedAtMillis > 0L) {
            "Inventory backup timestamp mismatch."
        }
        require(manifest.itemCount == manifest.assets.size) {
            "Inventory backup item count mismatch (expected ${manifest.itemCount}, found ${manifest.assets.size})."
        }
        validateAssetRecords(manifest.assets)
    }

    private fun validateAssetRecords(assets: List<AssetEntity>) {
        val seenIds = HashSet<String>(assets.size)
        for (asset in assets) {
            require(asset.id.isNotBlank()) { "Inventory backup item is missing an ID." }
            require(seenIds.add(asset.id)) { "Inventory backup contains duplicate item ID: ${asset.id}." }
            require(asset.name.isNotBlank()) { "Inventory backup item ${asset.id} is missing a name." }
            require(asset.category.isNotBlank()) { "Inventory backup item ${asset.id} is missing a category." }
            require(asset.unit.isNotBlank()) { "Inventory backup item ${asset.id} is missing a unit." }
            require(asset.currencyCode.isNotBlank()) { "Inventory backup item ${asset.id} is missing a currency code." }
            require(asset.quantity.isFinite() && asset.quantity > 0.0) {
                "Inventory backup item ${asset.id} has invalid quantity."
            }
            val price = asset.purchasePrice
            require(price == null || (price.isFinite() && price >= 0.0)) {
                "Inventory backup item ${asset.id} has invalid purchase price."
            }
            require(asset.createdAtMillis > 0L && asset.updatedAtMillis > 0L) {
                "Inventory backup item ${asset.id} has invalid timestamps."
            }
        }
    }

    private fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
