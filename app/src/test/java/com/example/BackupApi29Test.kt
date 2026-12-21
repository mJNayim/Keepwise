package com.example

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BackupApi29Test {

    @Test
    fun `hvbackup PBKDF2WithHmacSHA256 key derivation and AES-GCM round-trip succeeds on API 29`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(29, Build.VERSION.SDK_INT)
        assertEquals(29, context.applicationInfo.minSdkVersion)

        val payload = "Keepwise API 29 PBKDF2WithHmacSHA256 verification payload".toByteArray(Charsets.UTF_8)
        val passphrase = "Api29BackupPassphrase!".toCharArray()

        val encrypted = KeepwiseBackupManager.encryptEnvelope(
            plaintext = payload,
            passphrase = passphrase
        )
        val decrypted = KeepwiseBackupManager.decryptEnvelope(
            envelope = encrypted,
            passphrase = "Api29BackupPassphrase!".toCharArray()
        )

        assertArrayEquals(payload, decrypted)

        assertThrows(SecurityException::class.java) {
            KeepwiseBackupManager.decryptEnvelope(
                envelope = encrypted,
                passphrase = "WrongPassphrase29!".toCharArray()
            )
        }
    }
}
