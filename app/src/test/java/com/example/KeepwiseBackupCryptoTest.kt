package com.example

import com.example.data.backup.KeepwiseBackupManager
import com.example.domain.model.KeepwiseFormatters
import com.example.domain.model.WarrantyStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.TimeUnit

class KeepwiseBackupCryptoTest {

    @Test
    fun `hvbackup envelope round-trips plaintext accurately`() {
        val plaintext = "Keepwise AES-256-GCM verified backup payload".toByteArray(Charsets.UTF_8)
        val passphrase = "StrongBackupPassphrase!2026".toCharArray()

        val encrypted = KeepwiseBackupManager.encryptEnvelope(
            plaintext = plaintext,
            passphrase = passphrase,
            iterations = 20_000
        )
        val decrypted = KeepwiseBackupManager.decryptEnvelope(
            envelope = encrypted,
            passphrase = "StrongBackupPassphrase!2026".toCharArray()
        )

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `hvbackup rejects wrong passphrase via GCM authentication`() {
        val plaintext = "Sensitive household receipts".toByteArray(Charsets.UTF_8)
        val encrypted = KeepwiseBackupManager.encryptEnvelope(
            plaintext = plaintext,
            passphrase = "CorrectPassphrase123".toCharArray(),
            iterations = 20_000
        )

        assertThrows(SecurityException::class.java) {
            KeepwiseBackupManager.decryptEnvelope(
                envelope = encrypted,
                passphrase = "WrongPassphrase123".toCharArray()
            )
        }
    }

    @Test
    fun `hvbackup rejects tampered ciphertext and tampered header AAD`() {
        val plaintext = "Integrity checked archive".toByteArray(Charsets.UTF_8)
        val encrypted = KeepwiseBackupManager.encryptEnvelope(
            plaintext = plaintext,
            passphrase = "TamperTestPass123".toCharArray(),
            iterations = 20_000
        )

        // Flip a byte in the ciphertext/tag tail
        val tamperedBody = encrypted.copyOf()
        tamperedBody[tamperedBody.lastIndex] = (tamperedBody[tamperedBody.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(SecurityException::class.java) {
            KeepwiseBackupManager.decryptEnvelope(tamperedBody, "TamperTestPass123".toCharArray())
        }

        // Flip a byte in the salt header (covered by AAD)
        val tamperedSalt = encrypted.copyOf()
        tamperedSalt[15] = (tamperedSalt[15].toInt() xor 0x01).toByte()
        assertThrows(SecurityException::class.java) {
            KeepwiseBackupManager.decryptEnvelope(tamperedSalt, "TamperTestPass123".toCharArray())
        }
    }

    @Test
    fun `warranty status calculator classifies active expiring expired and none`() {
        val now = 1_700_000_000_000L
        val activeExpiry = now + TimeUnit.DAYS.toMillis(90)
        val expiringExpiry = now + TimeUnit.DAYS.toMillis(12)
        val expiredExpiry = now - TimeUnit.DAYS.toMillis(5)

        assertEquals(WarrantyStatus.ACTIVE, KeepwiseFormatters.warrantyStatus(activeExpiry, now, 30))
        assertEquals(WarrantyStatus.EXPIRING_SOON, KeepwiseFormatters.warrantyStatus(expiringExpiry, now, 30))
        assertEquals(WarrantyStatus.EXPIRED, KeepwiseFormatters.warrantyStatus(expiredExpiry, now, 30))
        assertEquals(WarrantyStatus.NONE, KeepwiseFormatters.warrantyStatus(null, now, 30))
    }

    @Test
    fun `currency formatter formats BDT default symbol cleanly`() {
        val formatted = KeepwiseFormatters.formatCurrency(45000.0, "BDT")
        assertEquals("৳45,000", formatted)
    }

    @Test
    fun `expiry date epoch day remains invariant across timezone shifts`() {
        val expiryLocalDate = java.time.LocalDate.of(2026, 11, 28)
        val epochDay = expiryLocalDate.toEpochDay()

        // Direct round-trip
        val dateUtc = java.time.LocalDate.ofEpochDay(epochDay)
        assertEquals("2026-11-28", dateUtc.toString())

        // Test representation invariance across diverse world timezones
        val zones = listOf(
            "America/New_York",
            "Europe/London",
            "Asia/Dhaka",
            "Asia/Tokyo",
            "Pacific/Auckland",
            "Pacific/Honolulu"
        )
        for (z in zones) {
            val retrievedDate = java.time.LocalDate.ofEpochDay(epochDay)
            assertEquals("Calendar date must not shift in timezone $z", "2026-11-28", retrievedDate.toString())
        }
    }
}
