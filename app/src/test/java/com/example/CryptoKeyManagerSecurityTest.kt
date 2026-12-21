package com.example

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.data.crypto.CryptoKeyManager
import com.example.data.crypto.KeepwiseKeystoreException
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.KeepwiseDatabaseProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CryptoKeyManagerSecurityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearCryptoPrefs()
        context.deleteDatabase(KeepwiseDatabase.DATABASE_NAME)
    }

    @After
    fun tearDown() {
        clearCryptoPrefs()
        context.deleteDatabase(KeepwiseDatabase.DATABASE_NAME)
    }

    private fun clearCryptoPrefs() {
        context.getSharedPreferences(CryptoKeyManager.CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(CryptoKeyManager.TINK_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Suppress("DEPRECATION")
    private fun createInMemoryTinkAead(): Aead {
        AeadConfig.register()
        return KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(Aead::class.java)
    }

    @Test
    fun `keystore initialization failure fails closed without persisting unsealed keyset or plaintext`() = runTest {
        // Default constructor attempts mandatory AndroidKeysetManager with android-keystore:// URI,
        // which fails on Robolectric JVM without hardware/OS Android Keystore.
        val manager = CryptoKeyManager(context)

        var caught: Throwable? = null
        try {
            manager.getOrCreateDatabasePassphrase()
        } catch (t: Throwable) {
            caught = t
        }

        assertNotNull("Expected KeepwiseKeystoreException on Keystore failure", caught)
        assertTrue("Expected KeepwiseKeystoreException, got ${caught?.javaClass?.name}", caught is KeepwiseKeystoreException)

        val message = caught!!.message.orEmpty()
        assertEquals(KeepwiseKeystoreException.USER_FRIENDLY_ERROR, message)
        assertFalse(message.contains("android-keystore", ignoreCase = true))
        assertFalse(message.contains("AES", ignoreCase = true))
        assertFalse(message.contains("Tink", ignoreCase = true))
        assertFalse(message.contains("SQLCipher", ignoreCase = true))

        // Verify NO unsealed Tink keyset and NO wrapped/plaintext key were persisted
        val tinkPrefs = context.getSharedPreferences(CryptoKeyManager.TINK_PREFS_NAME, Context.MODE_PRIVATE)
        val cryptoPrefs = context.getSharedPreferences(CryptoKeyManager.CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue("Unsealed Tink keyset must never be persisted on failure", tinkPrefs.all.isEmpty())
        assertTrue("No database key material may be persisted on failure", cryptoPrefs.all.isEmpty())
        assertFalse(manager.isHardwareKeystoreSealed())
    }

    @Test
    fun `database provider fails closed and does not open or create unencrypted database on keystore error`() = runTest {
        val failingKeyManager = CryptoKeyManager(
            context = context,
            aeadProvider = { throw GeneralSecurityException("Simulated Android Keystore failure") }
        )
        val dbProvider = KeepwiseDatabaseProvider(context, failingKeyManager)

        var caught: Throwable? = null
        try {
            dbProvider.getDatabase()
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("Expected KeepwiseKeystoreException, got $caught", caught is KeepwiseKeystoreException)
        val dbFile = context.getDatabasePath(KeepwiseDatabase.DATABASE_NAME)
        assertFalse("Unencrypted database file must not be created on Keystore failure", dbFile.exists())
    }

    @Test
    fun `encrypted database key wraps and retrieves accurately when keystore AEAD succeeds`() = runTest {
        val simulatedKeystoreAead = createInMemoryTinkAead()

        val firstInstance = CryptoKeyManager(
            context = context,
            aeadProvider = { simulatedKeystoreAead }
        )
        val generatedKey = firstInstance.getOrCreateDatabasePassphrase()
        assertEquals(32, generatedKey.size)
        assertTrue(firstInstance.isHardwareKeystoreSealed())

        // Verify stored preference is AEAD ciphertext, not plaintext Base64 of raw key
        val cryptoPrefs = context.getSharedPreferences(CryptoKeyManager.CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
        val storedValue = cryptoPrefs.getString(CryptoKeyManager.KEY_WRAPPED_DB_PASSPHRASE, null)
        assertNotNull(storedValue)
        val plaintextBase64 = Base64.encodeToString(generatedKey, Base64.NO_WRAP)
        assertNotEquals("SQLCipher key must never be stored in plaintext", plaintextBase64, storedValue)

        // Simulate app restart with a fresh CryptoKeyManager reading existing encrypted preference
        val restartedInstance = CryptoKeyManager(
            context = context,
            aeadProvider = { simulatedKeystoreAead }
        )
        val retrievedKey = restartedInstance.getOrCreateDatabasePassphrase()
        assertArrayEquals(generatedKey, retrievedKey)
        assertTrue(restartedInstance.isHardwareKeystoreSealed())
    }

    @Test
    fun `existing wrapped key is preserved and fails closed if AEAD decryption fails`() = runTest {
        val originalAead = createInMemoryTinkAead()
        val firstInstance = CryptoKeyManager(context = context, aeadProvider = { originalAead })
        firstInstance.getOrCreateDatabasePassphrase()

        val cryptoPrefs = context.getSharedPreferences(CryptoKeyManager.CRYPTO_PREFS_NAME, Context.MODE_PRIVATE)
        val originalCiphertext = cryptoPrefs.getString(CryptoKeyManager.KEY_WRAPPED_DB_PASSPHRASE, null)
        assertNotNull(originalCiphertext)

        // Attempt to unwrap with a mismatched keyset — must fail closed and NOT overwrite existing data
        val mismatchedAead = createInMemoryTinkAead()
        val secondInstance = CryptoKeyManager(context = context, aeadProvider = { mismatchedAead })
        var caught: Throwable? = null
        try {
            secondInstance.getOrCreateDatabasePassphrase()
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue(caught is KeepwiseKeystoreException)
        assertFalse(secondInstance.isHardwareKeystoreSealed())
        assertEquals(
            "Existing wrapped database key must not be overwritten on decrypt failure",
            originalCiphertext,
            cryptoPrefs.getString(CryptoKeyManager.KEY_WRAPPED_DB_PASSPHRASE, null)
        )
    }
}
