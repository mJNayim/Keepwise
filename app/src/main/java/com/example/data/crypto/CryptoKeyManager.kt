package com.example.data.crypto

import android.content.Context
import android.util.Base64
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient
import com.google.crypto.tink.subtle.Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.security.SecureRandom

/**
 * Thrown when hardware/OS-backed Android Keystore protection cannot be initialized or used.
 * The message is intentionally sanitized and safe to display to end users without leaking
 * key material, passphrases, or cryptographic internals.
 */
class KeepwiseKeystoreException(
    message: String = USER_FRIENDLY_ERROR
) : IllegalStateException(message) {
    companion object {
        const val USER_FRIENDLY_ERROR =
            "Unable to access secure device key storage. Your data remains locked and protected. Please verify your device security settings or restart your device and try again."
    }
}

interface PassphraseProvider {
    suspend fun getOrCreateDatabasePassphrase(): ByteArray
    fun isHardwareKeystoreSealed(): Boolean
}

/**
 * Generates and seals a 32-byte random SQLCipher database passphrase using Google Tink AEAD
 * (AES-256-GCM) wrapped by a mandatory Android Keystore master key.
 *
 * Security invariants:
 * - Fail-closed: AndroidKeyStore availability and master key operation are verified before
 *   invoking Tink AndroidKeysetManager (preventing Tink's internal cleartext fallback), and the
 *   stored Tink keyset is verified to be encrypted under the Android Keystore master key.
 * - If Android Keystore or Tink initialization fails, no unsealed keyset or plaintext key is
 *   ever created or persisted, and KeepwiseKeystoreException is thrown.
 * - Existing wrapped key material is never overwritten on decryption failure.
 * - Key material is never logged and all I/O executes on Dispatchers.IO.
 */
class CryptoKeyManager(
    private val context: Context,
    private val aeadProvider: () -> Aead = { buildMandatoryKeystoreAead(context) }
) : PassphraseProvider {

    private val mutex = Mutex()

    @Volatile
    private var hardwareSealed: Boolean = false

    @Volatile
    private var cachedPassphrase: ByteArray? = null

    override fun isHardwareKeystoreSealed(): Boolean = hardwareSealed

    suspend fun sealSecret(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val aead = acquireMandatoryAead()
                try {
                    aead.encrypt(plaintext, associatedData)
                } catch (_: Exception) {
                    throw KeepwiseKeystoreException()
                }
            }
        }

    suspend fun unsealSecret(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val aead = acquireMandatoryAead()
                try {
                    aead.decrypt(ciphertext, associatedData)
                } catch (_: Exception) {
                    throw KeepwiseKeystoreException()
                }
            }
        }

    suspend fun storeSealedPassphrase(passphrase: CharArray) {
        val bytes = passphrase.concatToString().toByteArray(Charsets.UTF_8)
        try {
            val wrapped = sealSecret(bytes, BACKUP_PASSPHRASE_AAD)
            val encoded = Base64.encodeToString(wrapped, Base64.NO_WRAP)
            withContext(Dispatchers.IO) {
                val persisted = context.getSharedPreferences(CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SEALED_BACKUP_PASSPHRASE, encoded)
                    .commit()
                if (!persisted) throw KeepwiseKeystoreException()
            }
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun readSealedPassphrase(): CharArray? {
        val encoded = withContext(Dispatchers.IO) {
            context.getSharedPreferences(CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_SEALED_BACKUP_PASSPHRASE, null)
        } ?: return null
        val wrapped = Base64.decode(encoded, Base64.NO_WRAP)
        val raw = unsealSecret(wrapped, BACKUP_PASSPHRASE_AAD)
        return try {
            raw.toString(Charsets.UTF_8).toCharArray()
        } finally {
            raw.fill(0)
        }
    }

    suspend fun clearSealedPassphrase() {
        withContext(Dispatchers.IO) {
            context.getSharedPreferences(CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_SEALED_BACKUP_PASSPHRASE)
                .commit()
        }
    }

    private fun acquireMandatoryAead(): Aead {
        return try {
            aeadProvider()
        } catch (e: KeepwiseKeystoreException) {
            hardwareSealed = false
            throw e
        } catch (_: Exception) {
            hardwareSealed = false
            throw KeepwiseKeystoreException()
        }
    }

    override suspend fun getOrCreateDatabasePassphrase(): ByteArray = withContext(Dispatchers.IO) {
        cachedPassphrase?.let { return@withContext it.copyOf() }

        mutex.withLock {
            cachedPassphrase?.let { return@withLock it.copyOf() }

            val aead = acquireMandatoryAead()

            val prefs = context.getSharedPreferences(CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
            val existingCiphertext = prefs.getString(KEY_WRAPPED_DB_PASSPHRASE, null)

            val rawKey = try {
                if (existingCiphertext != null) {
                    val decoded = Base64.decode(existingCiphertext, Base64.NO_WRAP)
                    aead.decrypt(decoded, KEY_ASSOCIATED_DATA)
                } else {
                    val freshKey = ByteArray(PASSPHRASE_BYTE_LENGTH)
                    SecureRandom().nextBytes(freshKey)
                    val encrypted = aead.encrypt(freshKey, KEY_ASSOCIATED_DATA)
                    val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
                    val persisted = prefs.edit()
                        .putString(KEY_WRAPPED_DB_PASSPHRASE, encoded)
                        .commit()
                    if (!persisted) {
                        freshKey.fill(0)
                        throw KeepwiseKeystoreException()
                    }
                    freshKey
                }
            } catch (e: KeepwiseKeystoreException) {
                hardwareSealed = false
                throw e
            } catch (_: Exception) {
                hardwareSealed = false
                throw KeepwiseKeystoreException()
            }

            hardwareSealed = true
            cachedPassphrase = rawKey
            rawKey.copyOf()
        }
    }

    companion object {
        internal const val CRYPTO_PREFS_NAME = "home_vault_crypto_prefs"
        internal const val KEY_WRAPPED_DB_PASSPHRASE = "wrapped_sqlcipher_key_v1"
        internal const val KEY_SEALED_BACKUP_PASSPHRASE = "sealed_drive_backup_passphrase_v1"
        internal const val TINK_KEYSET_NAME = "home_vault_tink_keyset"
        internal const val TINK_PREFS_NAME = "home_vault_tink_prefs"
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "home_vault_master_key"
        private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"
        private const val PASSPHRASE_BYTE_LENGTH = 32
        private val KEY_ASSOCIATED_DATA = "home_vault_db_key_v1".toByteArray(Charsets.UTF_8)
        private val KEYSTORE_PROBE_AAD = "home_vault_keystore_probe_v1".toByteArray(Charsets.UTF_8)
        private val BACKUP_PASSPHRASE_AAD = "home_vault_drive_backup_pass_v1".toByteArray(Charsets.UTF_8)

        @Suppress("DEPRECATION")
        private fun buildMandatoryKeystoreAead(context: Context): Aead {
            return try {
                AeadConfig.register()

                // 1. Pre-flight check: require working AndroidKeyStore BEFORE invoking
                //    AndroidKeysetManager, because Tink internally swallows Keystore errors
                //    and silently falls back to a cleartext keyset in SharedPreferences.
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
                val kmsClient = AndroidKeystoreKmsClient()
                if (!keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                    AndroidKeystoreKmsClient.generateNewAeadKey(MASTER_KEY_URI)
                }
                val masterKeyAead = kmsClient.getAead(MASTER_KEY_URI)

                // Verify live Keystore AES-GCM round-trip before allowing keyset creation/load
                val probe = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val probeCiphertext = masterKeyAead.encrypt(probe, KEYSTORE_PROBE_AAD)
                val probePlaintext = masterKeyAead.decrypt(probeCiphertext, KEYSTORE_PROBE_AAD)
                if (!probe.contentEquals(probePlaintext)) {
                    throw KeepwiseKeystoreException()
                }

                // 2. Build/load Tink AES-256-GCM keyset sealed under the mandatory Keystore URI
                AndroidKeysetManager.Builder()
                    .withSharedPref(context, TINK_KEYSET_NAME, TINK_PREFS_NAME)
                    .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                    .withMasterKeyUri(MASTER_KEY_URI)
                    .build()

                // 3. Post-flight verification: prove the persisted Tink keyset is actually an
                //    EncryptedKeyset sealed by the Android Keystore master key (never cleartext).
                val storedHex = context
                    .getSharedPreferences(TINK_PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(TINK_KEYSET_NAME, null)
                    ?: throw KeepwiseKeystoreException()
                val verifiedHandle = TinkProtoKeysetFormat.parseEncryptedKeyset(
                    Hex.decode(storedHex),
                    masterKeyAead,
                    ByteArray(0)
                )
                verifiedHandle.getPrimitive(Aead::class.java)
            } catch (e: KeepwiseKeystoreException) {
                throw e
            } catch (_: Exception) {
                throw KeepwiseKeystoreException()
            }
        }
    }
}
