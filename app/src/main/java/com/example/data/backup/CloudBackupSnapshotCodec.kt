package com.example.data.backup

import com.example.data.db.AssetEntity
import com.example.data.prefs.KeepwiseSettingsState
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class UnsupportedSnapshotVersionException(message: String) : IllegalArgumentException(message)

class CorruptedSnapshotException(message: String, cause: Throwable? = null) :
    SecurityException(message, cause)

/**
 * Subset of [KeepwiseSettingsState] that is safe and meaningful to migrate across devices.
 * Strictly excludes device-local timestamps, notification intro flags, WorkManager history,
 * and local backup file history.
 */
@Serializable
data class PortableSettingsSnapshot(
    val expiryAlertsEnabled: Boolean = true,
    val expiryStage30Days: Boolean = true,
    val expiryStage14Days: Boolean = true,
    val expiryStage7Days: Boolean = true,
    val expiryStage3Days: Boolean = true,
    val expiryStage0Day: Boolean = true,
    val warrantyAlertsEnabled: Boolean = false,
    val warrantyStage30Days: Boolean = true,
    val warrantyStage14Days: Boolean = true,
    val warrantyStage7Days: Boolean = true,
    val theme: String = "SYSTEM",
    val useDynamicColor: Boolean = true,
    val dateFormat: String = "dd/MM/yyyy",
    val defaultCurrency: String = "BDT",
    val language: String = "English (US)",
    val alertLeadDays: Int = 30
) {
    companion object {
        fun fromSettingsState(state: KeepwiseSettingsState): PortableSettingsSnapshot =
            PortableSettingsSnapshot(
                expiryAlertsEnabled = state.expiryAlertsEnabled,
                expiryStage30Days = state.expiryStage30Days,
                expiryStage14Days = state.expiryStage14Days,
                expiryStage7Days = state.expiryStage7Days,
                expiryStage3Days = state.expiryStage3Days,
                expiryStage0Day = state.expiryStage0Day,
                warrantyAlertsEnabled = state.warrantyAlertsEnabled,
                warrantyStage30Days = state.warrantyStage30Days,
                warrantyStage14Days = state.warrantyStage14Days,
                warrantyStage7Days = state.warrantyStage7Days,
                theme = state.theme,
                useDynamicColor = state.useDynamicColor,
                dateFormat = state.dateFormat,
                defaultCurrency = state.defaultCurrency,
                language = state.language,
                alertLeadDays = state.alertLeadDays
            )
    }
}

@Serializable
data class CloudBackupPayloadV1(
    val schemaVersion: Int = CloudBackupSnapshotCodec.SCHEMA_VERSION,
    val scope: String = CloudBackupSnapshotCodec.BACKUP_SCOPE,
    val generation: Long,
    val exportedAtMillis: Long,
    val intentionallyEmpty: Boolean,
    val itemCount: Int,
    val assets: List<AssetEntity>,
    val portableSettings: PortableSettingsSnapshot,
    val generationEpoch: Long = 0L,
    val datasetOrigin: String = CloudBackupSnapshotCodec.DATASET_ORIGIN_USER,
    val lineageId: String = "",
    val emptyDeleteConfirmed: Boolean = false
)

data class CloudBackupGenerationCursor(
    val epoch: Long,
    val generation: Long
)

/**
 * Structural provenance of a decoded snapshot, derived exclusively from payload
 * metadata fields (`schemaVersion`, presence and value of `datasetOrigin`, presence
 * and non-blankness of `lineageId`, `generationEpoch`). Asset fields are never used.
 *
 * The frame SHA-256 checksum is an integrity (corruption-detection) mechanism only;
 * it provides NO cryptographic authenticity and contributes nothing to provenance.
 */
enum class SnapshotProvenance {
    VERIFIED_USER,
    UNVERIFIED_LEGACY
}

data class CloudBackupInspection(
    val formatVersion: Int,
    val exportedAtMillis: Long,
    val generation: Long,
    val uncompressedLengthBytes: Int,
    val compressedLengthBytes: Int,
    val sha256Hex: String,
    val payload: CloudBackupPayloadV1,
    val provenance: SnapshotProvenance = SnapshotProvenance.UNVERIFIED_LEGACY
)

/**
 * Versioned, GZIP-compressed portable inventory & settings snapshot codec for Android
 * Key-Value Backup.
 *
 * Frame layout:
 * [8B magic "KWAUTOBK"]
 * [1B formatVersion = 1]
 * [8B exportedAtMillis]
 * [8B generation]
 * [4B uncompressedLengthBytes]
 * [4B compressedLengthBytes]
 * [32B uncompressedJsonSha256]
 * [compressedLengthBytes GZIP(UTF-8 JSON)]
 */
object CloudBackupSnapshotCodec {
    private val MAGIC_BYTES = "KWAUTOBK".toByteArray(Charsets.US_ASCII)
    const val MAGIC_TEXT = "KWAUTOBK"
    const val FORMAT_VERSION: Byte = 1
    const val SCHEMA_VERSION: Int = 1
    const val BACKUP_SCOPE = "INVENTORY_AND_PORTABLE_PREFS"
    const val DATASET_ORIGIN_USER = "USER_INVENTORY"
    const val DATASET_ORIGIN_INTENTIONALLY_EMPTY = "INTENTIONALLY_EMPTY"
    const val DATASET_ORIGIN_SYNTHETIC_DEMO = "SYNTHETIC_DEMO"

    const val HEADER_SIZE_BYTES = 8 + 1 + 8 + 8 + 4 + 4 + 32
    const val MAX_UNCOMPRESSED_BYTES = 32 * 1024 * 1024
    const val MAX_COMPRESSED_BYTES = 24 * 1024 * 1024

    const val MIN_GENERATION: Long = 1L
    const val MAX_GENERATION: Long = 1_000_000_000_000L
    const val MAX_ADOPTED_FOREIGN_GENERATION: Long = 500_000_000_000L
    const val MIN_EPOCH: Long = 0L
    const val MAX_EPOCH: Long = 1_000_000_000_000L
    private const val STREAM_BUFFER_SIZE = 8 * 1024

    fun nextLocalGeneration(
        currentEpoch: Long,
        currentFloorGeneration: Long
    ): CloudBackupGenerationCursor {
        val safeEpoch = currentEpoch.coerceIn(MIN_EPOCH, MAX_EPOCH)
        val safeFloor = currentFloorGeneration.coerceIn(0L, MAX_GENERATION)
        return if (safeFloor < MAX_GENERATION) {
            CloudBackupGenerationCursor(epoch = safeEpoch, generation = safeFloor + 1L)
        } else {
            val nextEpoch = if (safeEpoch >= MAX_EPOCH) MIN_EPOCH else safeEpoch + 1L
            CloudBackupGenerationCursor(epoch = nextEpoch, generation = MIN_GENERATION)
        }
    }

    private val strictJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        prettyPrint = false
        isLenient = false
    }

    fun encode(
        assets: List<AssetEntity>,
        portableSettings: PortableSettingsSnapshot,
        generation: Long,
        intentionallyEmpty: Boolean,
        exportedAtMillis: Long = System.currentTimeMillis(),
        generationEpoch: Long = 0L,
        datasetOrigin: String = if (assets.isEmpty() && intentionallyEmpty) {
            DATASET_ORIGIN_INTENTIONALLY_EMPTY
        } else {
            DATASET_ORIGIN_USER
        },
        lineageId: String = "",
        emptyDeleteConfirmed: Boolean = intentionallyEmpty
    ): ByteArray {
        require(generation in MIN_GENERATION..MAX_GENERATION) {
            "Snapshot generation $generation must be within $MIN_GENERATION..$MAX_GENERATION."
        }
        require(generationEpoch in MIN_EPOCH..MAX_EPOCH) {
            "Snapshot generation epoch $generationEpoch must be within $MIN_EPOCH..$MAX_EPOCH."
        }
        require(exportedAtMillis > 0L) { "Snapshot timestamp must be positive." }
        require(datasetOrigin != DATASET_ORIGIN_SYNTHETIC_DEMO) {
            "Refusing to encode synthetic demo data into a cloud backup snapshot."
        }
        require(
            datasetOrigin == DATASET_ORIGIN_USER ||
                datasetOrigin == DATASET_ORIGIN_INTENTIONALLY_EMPTY
        ) {
            "Unsupported snapshot datasetOrigin: $datasetOrigin."
        }
        if (assets.isEmpty()) {
            require(intentionallyEmpty && emptyDeleteConfirmed && datasetOrigin == DATASET_ORIGIN_INTENTIONALLY_EMPTY) {
                "Refusing to encode an empty snapshot without explicit empty-delete confirmation."
            }
        }
        validateAssets(assets)
        validatePortableSettings(portableSettings)

        val payload = CloudBackupPayloadV1(
            schemaVersion = SCHEMA_VERSION,
            scope = BACKUP_SCOPE,
            generation = generation,
            exportedAtMillis = exportedAtMillis,
            intentionallyEmpty = assets.isEmpty() && intentionallyEmpty,
            itemCount = assets.size,
            assets = assets,
            portableSettings = portableSettings,
            generationEpoch = generationEpoch,
            datasetOrigin = datasetOrigin,
            lineageId = lineageId,
            emptyDeleteConfirmed = if (assets.isEmpty()) emptyDeleteConfirmed else false
        )
        val rawJsonBytes = strictJson.encodeToString(payload).toByteArray(Charsets.UTF_8)
        if (rawJsonBytes.isEmpty() || rawJsonBytes.size > MAX_UNCOMPRESSED_BYTES) {
            throw CorruptedSnapshotException(
                "Uncompressed snapshot size ${rawJsonBytes.size} exceeds bounds."
            )
        }

        val compressedBytes = gzipCompress(rawJsonBytes)
        if (compressedBytes.isEmpty() || compressedBytes.size > MAX_COMPRESSED_BYTES) {
            throw CorruptedSnapshotException(
                "Compressed snapshot size ${compressedBytes.size} exceeds safe snapshot limit."
            )
        }

        val checksum = sha256Bytes(rawJsonBytes)
        val out = ByteArrayOutputStream(HEADER_SIZE_BYTES + compressedBytes.size)
        DataOutputStream(out).use { dos ->
            dos.write(MAGIC_BYTES)
            dos.writeByte(FORMAT_VERSION.toInt())
            dos.writeLong(exportedAtMillis)
            dos.writeLong(generation)
            dos.writeInt(rawJsonBytes.size)
            dos.writeInt(compressedBytes.size)
            dos.write(checksum)
            dos.write(compressedBytes)
        }
        return out.toByteArray()
    }

    fun decodeAndValidate(bytes: ByteArray): CloudBackupInspection =
        decodeAndValidate(ByteArrayInputStream(bytes))

    fun decodeAndValidate(inputStream: InputStream): CloudBackupInspection {
        val magic = readExactMagicOrThrow(inputStream)
        if (!magic.contentEquals(MAGIC_BYTES)) {
            throw CorruptedSnapshotException("Unrecognized cloud backup snapshot magic header.")
        }

        val dis = DataInputStream(inputStream)
        val version: Byte
        val exportedAtMillis: Long
        val generation: Long
        val uncompressedLen: Int
        val compressedLen: Int
        val expectedChecksum = ByteArray(32)

        try {
            version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw UnsupportedSnapshotVersionException(
                    "Unsupported cloud backup snapshot version: $version."
                )
            }
            exportedAtMillis = dis.readLong()
            if (exportedAtMillis <= 0L) {
                throw CorruptedSnapshotException("Invalid snapshot export timestamp.")
            }
            generation = dis.readLong()
            if (generation !in MIN_GENERATION..MAX_GENERATION) {
                throw CorruptedSnapshotException("Invalid snapshot generation: $generation.")
            }
            uncompressedLen = dis.readInt()
            if (uncompressedLen <= 0 || uncompressedLen > MAX_UNCOMPRESSED_BYTES) {
                throw CorruptedSnapshotException(
                    "Invalid snapshot uncompressed length: $uncompressedLen bytes."
                )
            }
            compressedLen = dis.readInt()
            if (compressedLen <= 0 || compressedLen > MAX_COMPRESSED_BYTES) {
                throw CorruptedSnapshotException(
                    "Invalid snapshot compressed length: $compressedLen bytes."
                )
            }
            dis.readFully(expectedChecksum)
        } catch (e: UnsupportedSnapshotVersionException) {
            throw e
        } catch (e: CorruptedSnapshotException) {
            throw e
        } catch (e: EOFException) {
            throw CorruptedSnapshotException("Snapshot header is truncated.", e)
        }

        val compressedBytes = readExactBoundedBytes(inputStream, compressedLen)
        if (inputStream.read() != -1) {
            throw CorruptedSnapshotException("Snapshot contains unexpected trailing bytes.")
        }

        val rawJsonBytes = gzipDecompressBounded(compressedBytes, uncompressedLen)
        if (rawJsonBytes.size != uncompressedLen) {
            throw CorruptedSnapshotException(
                "Decompressed snapshot size mismatch: expected $uncompressedLen, got ${rawJsonBytes.size}."
            )
        }

        val actualChecksum = sha256Bytes(rawJsonBytes)
        if (!MessageDigest.isEqual(actualChecksum, expectedChecksum)) {
            throw CorruptedSnapshotException("Snapshot SHA-256 integrity validation failed.")
        }

        val jsonText = rawJsonBytes.toString(Charsets.UTF_8)
        val payloadJsonObject = try {
            strictJson.parseToJsonElement(jsonText).jsonObject
        } catch (e: Exception) {
            throw CorruptedSnapshotException("Invalid or corrupted snapshot JSON payload.", e)
        }
        val hasDatasetOriginKey = payloadJsonObject.containsKey("datasetOrigin")
        val hasLineageIdKey = payloadJsonObject.containsKey("lineageId")

        val payload = try {
            strictJson.decodeFromString<CloudBackupPayloadV1>(jsonText)
        } catch (e: Exception) {
            throw CorruptedSnapshotException("Invalid or corrupted snapshot JSON payload.", e)
        }

        if (payload.schemaVersion != SCHEMA_VERSION) {
            throw UnsupportedSnapshotVersionException(
                "Unsupported cloud backup payload schema version: ${payload.schemaVersion}."
            )
        }
        if (payload.generationEpoch !in MIN_EPOCH..MAX_EPOCH) {
            throw CorruptedSnapshotException(
                "Invalid snapshot generation epoch: ${payload.generationEpoch}."
            )
        }
        validatePayload(
            headerTimestamp = exportedAtMillis,
            headerGeneration = generation,
            payload = payload
        )

        if (hasDatasetOriginKey) {
            if (payload.datasetOrigin == DATASET_ORIGIN_INTENTIONALLY_EMPTY && payload.assets.isNotEmpty()) {
                throw CorruptedSnapshotException(
                    "Contradictory snapshot provenance: INTENTIONALLY_EMPTY dataset origin with non-empty inventory."
                )
            }
            if (payload.intentionallyEmpty && payload.datasetOrigin != DATASET_ORIGIN_INTENTIONALLY_EMPTY) {
                throw CorruptedSnapshotException(
                    "Contradictory snapshot provenance: intentionallyEmpty payload with non-INTENTIONALLY_EMPTY dataset origin."
                )
            }
        }

        val provenance = if (
            hasDatasetOriginKey && hasLineageIdKey &&
            payload.lineageId.isNotBlank() &&
            (payload.datasetOrigin == DATASET_ORIGIN_USER ||
                payload.datasetOrigin == DATASET_ORIGIN_INTENTIONALLY_EMPTY)
        ) {
            SnapshotProvenance.VERIFIED_USER
        } else {
            SnapshotProvenance.UNVERIFIED_LEGACY
        }

        return CloudBackupInspection(
            formatVersion = version.toInt(),
            exportedAtMillis = exportedAtMillis,
            generation = generation,
            uncompressedLengthBytes = uncompressedLen,
            compressedLengthBytes = compressedLen,
            sha256Hex = actualChecksum.joinToString("") { "%02x".format(it) },
            payload = payload,
            provenance = provenance
        )
    }

    fun gzipCompress(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gzip ->
            gzip.write(raw)
        }
        return baos.toByteArray()
    }

    private fun gzipDecompressBounded(compressed: ByteArray, expectedMaxBytes: Int): ByteArray {
        return try {
            val out = ByteArrayOutputStream(minOf(expectedMaxBytes, 64 * 1024))
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var totalRead = 0
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
                while (true) {
                    val read = gzip.read(buffer)
                    if (read == -1) break
                    totalRead += read
                    if (totalRead > expectedMaxBytes) {
                        throw CorruptedSnapshotException(
                            "GZIP stream exceeded declared uncompressed length ($expectedMaxBytes bytes)."
                        )
                    }
                    out.write(buffer, 0, read)
                }
            }
            out.toByteArray()
        } catch (e: CorruptedSnapshotException) {
            throw e
        } catch (e: Exception) {
            throw CorruptedSnapshotException("Failed to decompress GZIP snapshot stream.", e)
        }
    }

    private fun readExactMagicOrThrow(inputStream: InputStream): ByteArray {
        val buf = ByteArray(MAGIC_BYTES.size)
        var offset = 0
        while (offset < buf.size) {
            val read = inputStream.read(buf, offset, buf.size - offset)
            if (read == -1) break
            offset += read
        }
        if (offset < buf.size) {
            throw CorruptedSnapshotException("Snapshot file is empty or truncated.")
        }
        return buf
    }

    private fun readExactBoundedBytes(inputStream: InputStream, expectedLen: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(expectedLen, 64 * 1024))
        val buf = ByteArray(STREAM_BUFFER_SIZE)
        var remaining = expectedLen
        while (remaining > 0) {
            val read = inputStream.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) {
                throw CorruptedSnapshotException("Compressed snapshot payload is truncated.")
            }
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun validatePayload(
        headerTimestamp: Long,
        headerGeneration: Long,
        payload: CloudBackupPayloadV1
    ) {
        if (payload.scope != BACKUP_SCOPE) {
            throw CorruptedSnapshotException("Unexpected snapshot scope: ${payload.scope}.")
        }
        if (payload.exportedAtMillis != headerTimestamp || payload.generation != headerGeneration) {
            throw CorruptedSnapshotException("Snapshot header/payload metadata mismatch.")
        }
        if (payload.itemCount != payload.assets.size) {
            throw CorruptedSnapshotException(
                "Snapshot item count mismatch: declared ${payload.itemCount}, actual ${payload.assets.size}."
            )
        }
        if (payload.assets.isEmpty() && !payload.intentionallyEmpty) {
            throw CorruptedSnapshotException(
                "Snapshot has 0 items but intentionallyEmpty=false."
            )
        }
        if (payload.datasetOrigin == DATASET_ORIGIN_SYNTHETIC_DEMO) {
            throw CorruptedSnapshotException(
                "Synthetic demo snapshot cannot be accepted as a cloud recovery point."
            )
        }
        if (payload.datasetOrigin != DATASET_ORIGIN_USER &&
            payload.datasetOrigin != DATASET_ORIGIN_INTENTIONALLY_EMPTY
        ) {
            throw CorruptedSnapshotException(
                "Unsupported snapshot datasetOrigin: ${payload.datasetOrigin}."
            )
        }
        validateAssets(payload.assets)
        validatePortableSettings(payload.portableSettings)
    }

    private fun validateAssets(assets: List<AssetEntity>) {
        val seenIds = HashSet<String>(assets.size)
        for (asset in assets) {
            if (asset.id.isBlank() || !seenIds.add(asset.id)) {
                throw CorruptedSnapshotException("Invalid or duplicate asset ID: ${asset.id}")
            }
            if (asset.name.isBlank() || asset.category.isBlank() ||
                asset.unit.isBlank() || asset.currencyCode.isBlank()
            ) {
                throw CorruptedSnapshotException("Missing required asset fields for ${asset.id}")
            }
            if (!asset.quantity.isFinite() || asset.quantity <= 0.0) {
                throw CorruptedSnapshotException("Invalid asset quantity for ${asset.id}")
            }
            val price = asset.purchasePrice
            if (price != null && (!price.isFinite() || price < 0.0)) {
                throw CorruptedSnapshotException("Invalid purchase price for ${asset.id}")
            }
            if (asset.createdAtMillis <= 0L || asset.updatedAtMillis <= 0L) {
                throw CorruptedSnapshotException("Invalid timestamps for ${asset.id}")
            }
        }
    }

    private fun validatePortableSettings(settings: PortableSettingsSnapshot) {
        if (settings.theme.isBlank() || settings.dateFormat.isBlank() ||
            settings.defaultCurrency.isBlank() || settings.language.isBlank() ||
            settings.alertLeadDays !in 1..365
        ) {
            throw CorruptedSnapshotException("Invalid portable settings values in snapshot.")
        }
    }

    private fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
