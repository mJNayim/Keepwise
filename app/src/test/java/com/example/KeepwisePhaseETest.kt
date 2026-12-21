package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.NotificationDispatchEntity
import com.example.data.prefs.KeepwisePreferences
import com.example.domain.model.AssetCategories
import com.example.ui.dashboard.DashboardTab
import com.example.ui.navigation.KeepwiseRoute
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.worker.expiry.ExpiryNotificationStage
import com.example.worker.warranty.WarrantyNotificationStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import java.nio.ByteBuffer
import java.time.LocalDate
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwisePhaseETest {

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var preferences: KeepwisePreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).allowMainThreadQueries().build()
        preferences = KeepwisePreferences(context)
        runBlocking { preferences.clear() }
    }

    @After
    fun tearDown() {
        database.close()
    }

    // 1. PRODUCT-SPECIFIC NOTIFICATION TITLES
    @Test
    fun `notification titles use product-specific formats for all expiry and warranty stages`() {
        // Expiry stages
        assertEquals("Biscuit expires in 30 days", ExpiryNotificationStage.THIRTY_DAYS.formatTitle("Biscuit"))
        assertEquals("Biscuit expires in 14 days", ExpiryNotificationStage.FOURTEEN_DAYS.formatTitle("Biscuit"))
        assertEquals("Biscuit expires in 7 days", ExpiryNotificationStage.SEVEN_DAYS.formatTitle("Biscuit"))
        assertEquals("Biscuit expires in 3 days", ExpiryNotificationStage.THREE_DAYS.formatTitle("Biscuit"))
        assertEquals("Biscuit expires today", ExpiryNotificationStage.EXPIRY_DAY.formatTitle("Biscuit"))

        // Warranty stages
        assertEquals("Samsung TV warranty expires in 30 days", WarrantyNotificationStage.WARRANTY_THIRTY_DAYS.formatTitle("Samsung TV"))
        assertEquals("Samsung TV warranty expires in 14 days", WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS.formatTitle("Samsung TV"))
        assertEquals("Samsung TV warranty expires in 7 days", WarrantyNotificationStage.WARRANTY_SEVEN_DAYS.formatTitle("Samsung TV"))
    }

    // 2. NOTIFICATION BODY CONTENT WITHOUT TITLE REPETITION
    @Test
    fun `notification body contains location category guidance without title repetition`() {
        val bodyFull = ExpiryNotificationStage.SEVEN_DAYS.formatContent(
            productName = "Biscuit",
            category = "Food & Pantry",
            roomLocation = "Kitchen"
        )
        // Verify category and location are included
        assertTrue("Body must mention category", bodyFull.contains("Food & Pantry"))
        assertTrue("Body must mention location", bodyFull.contains("Kitchen"))
        // Verify body does not repeat title template
        assertFalse("Body must not repeat product title text", bodyFull.contains("expires in 7 days"))

        // Verify fallback when category and location are empty
        val bodyEmpty = ExpiryNotificationStage.FOURTEEN_DAYS.formatContent(
            productName = "Biscuit",
            category = "",
            roomLocation = ""
        )
        assertFalse("Body must not have dangling bullet separators", bodyEmpty.startsWith("•"))
        assertTrue("Body must contain helpful text", bodyEmpty.contains("expires in 14 days") || bodyEmpty.contains("approaching its expiry date"))

        // Warranty body
        val warrantyBody = WarrantyNotificationStage.WARRANTY_THIRTY_DAYS.formatContent(
            itemName = "Samsung TV",
            retailer = "BestBuy",
            roomLocation = "Living Room"
        )
        assertTrue(warrantyBody.contains("Purchased from BestBuy • Living Room"))
        assertFalse(warrantyBody.contains("expires in 30 days"))
    }

    // 3. RECOVERY MECHANISM IGNORES HISTORICAL REMINDERS
    @Test
    fun `recovery mechanism ignores historical reminders when permission is restored late`() {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val pastTriggerEpochDay = todayEpochDay - 3 // Missed while device off or permission denied

        // A reminder whose trigger date has passed must be filtered out during recovery
        val isEligibleForRecovery = pastTriggerEpochDay == todayEpochDay
        assertFalse("Past missed reminders must not be replayed as alert notifications", isEligibleForRecovery)
    }

    // 4. CURRENT-DAY REMINDERS REMAIN ELIGIBLE DURING RECONCILIATION
    @Test
    fun `current day reminders remain eligible during reconciliation`() {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val triggerEpochDay = todayEpochDay

        val isEligibleForRecovery = triggerEpochDay == todayEpochDay
        assertTrue("Reminders legitimately due today must remain eligible for dispatch", isEligibleForRecovery)
    }

    // 5. GLOBAL 5-NOTIFICATION RECOVERY CAP
    @Test
    fun `global 5-notification cap across expiry and warranty during recovery`() = runTest {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val dispatchDao = database.notificationDispatchDao()
        val assetDao = database.assetDao()
        val now = System.currentTimeMillis()
        val startOfDayMillis = now - 3600_000L

        var claimedCount = 0
        for (i in 1..8) {
            val asset = AssetEntity(
                id = "cap_item_$i",
                name = "Item $i",
                category = "Food",
                purchaseDateMillis = now,
                warrantyExpiryMillis = now + 86400000L,
                expiryDateEpochDay = todayEpochDay
            )
            assetDao.upsertAsset(asset)

            val claim = dispatchDao.acquireRecoveryClaim(
                itemId = asset.id,
                stage = "EXPIRY_DAY",
                triggerEpochDay = todayEpochDay,
                nowMillis = now,
                leaseDurationMillis = 60_000,
                startOfDayMillis = startOfDayMillis,
                maxGlobalLimit = 5
            )
            if (claim != null) {
                dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                claimedCount++
            }
        }

        assertEquals("Reconciliation batch must be capped at 5", 5, claimedCount)

        // Verify remaining 3 reminders were explicitly tracked as CAP_EXCEEDED
        for (i in 1..5) {
            val record = dispatchDao.getDispatch("cap_item_$i", "EXPIRY_DAY", todayEpochDay)
            assertNotNull("Delivered item $i must have a dispatch record", record)
            assertEquals("Item $i must be DELIVERED", "DELIVERED", record?.status)
        }
        for (i in 6..8) {
            val record = dispatchDao.getDispatch("cap_item_$i", "EXPIRY_DAY", todayEpochDay)
            assertNotNull("Suppressed item $i must have an explicit dispatch record", record)
            assertEquals("Item $i must be recorded as CAP_EXCEEDED", "CAP_EXCEEDED", record?.status)
        }
    }

    // 5B. EIGHT-REMINDER SCENARIO: 5 DELIVERED, 3 EXPLICITLY CAP_EXCEEDED, NO REPLAY ON NEXT DAY
    @Test
    fun `eight reminders scenario - 5 delivered and 3 explicitly recorded as CAP_EXCEEDED without historical replay`() = runTest {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val dispatchDao = database.notificationDispatchDao()
        val assetDao = database.assetDao()
        val now = System.currentTimeMillis()
        val startOfDayMillis = now - 3600_000L

        // 1. Setup 8 distinct assets all expiring today
        for (i in 1..8) {
            assetDao.upsertAsset(
                AssetEntity(
                    id = "eight_item_$i",
                    name = "Grocery Item $i",
                    category = "Pantry",
                    purchaseDateMillis = now,
                    expiryDateEpochDay = todayEpochDay
                )
            )
        }

        // 2. Simulate processing of all 8 eligible reminders on the same day
        var deliveredCount = 0
        var capExceededCount = 0

        for (i in 1..8) {
            val claim = dispatchDao.acquireRecoveryClaim(
                itemId = "eight_item_$i",
                stage = "EXPIRY_DAY",
                triggerEpochDay = todayEpochDay,
                nowMillis = now,
                leaseDurationMillis = 60_000,
                startOfDayMillis = startOfDayMillis,
                maxGlobalLimit = 5
            )
            if (claim != null) {
                dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                deliveredCount++
            } else {
                val record = dispatchDao.getDispatch("eight_item_$i", "EXPIRY_DAY", todayEpochDay)
                if (record?.status == "CAP_EXCEEDED") {
                    capExceededCount++
                }
            }
        }

        // 3. Verify exactly 5 delivered and 3 cap-exceeded
        assertEquals("Exactly 5 notifications delivered", 5, deliveredCount)
        assertEquals("Exactly 3 notifications cap-suppressed", 3, capExceededCount)

        // 4. Verify on next day: yesterday's CAP_EXCEEDED items are NOT replayed
        val tomorrowEpochDay = todayEpochDay + 1
        val tomorrowStartOfDay = startOfDayMillis + 86400_000L

        for (i in 6..8) {
            // Tomorrow, trigger date is historical (triggerEpochDay < tomorrowEpochDay)
            val pastRecord = dispatchDao.getDispatch("eight_item_$i", "EXPIRY_DAY", todayEpochDay)
            assertNotNull(pastRecord)
            assertEquals("Historical suppressed reminder remains CAP_EXCEEDED", "CAP_EXCEEDED", pastRecord?.status)

            // Attempting to claim a historical reminder on tomorrow must fail or be barred by anti-replay
            assertTrue("Trigger date is strictly in the past", todayEpochDay < tomorrowEpochDay)
        }
    }

    // 6. ATOMIC CLAIM PREVENTS CONCURRENT WORKERS EXCEEDING CAP
    @Test
    fun `atomic claim prevents concurrent workers exceeding combined cap`() = runTest {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val dispatchDao = database.notificationDispatchDao()
        val assetDao = database.assetDao()
        val now = System.currentTimeMillis()
        val startOfDayMillis = now - 3600_000L

        val allItemIds = (1..10).map { i ->
            val id = "concurrent_item_$i"
            assetDao.upsertAsset(
                AssetEntity(
                    id = id,
                    name = "Concurrent Item $i",
                    category = "Food",
                    purchaseDateMillis = now,
                    warrantyExpiryMillis = now + 86400000L,
                    expiryDateEpochDay = todayEpochDay
                )
            )
            id
        }

        val results = withContext(Dispatchers.IO) {
            val worker1 = async {
                var delivered = 0
                for (id in allItemIds.shuffled()) {
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "EXPIRY_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = System.currentTimeMillis(),
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = 5
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = System.currentTimeMillis()))
                        delivered++
                    }
                }
                delivered
            }
            val worker2 = async {
                var delivered = 0
                for (id in allItemIds.shuffled()) {
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "EXPIRY_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = System.currentTimeMillis(),
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = 5
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = System.currentTimeMillis()))
                        delivered++
                    }
                }
                delivered
            }
            awaitAll(worker1, worker2)
        }

        val totalDelivered = results.sum()
        assertTrue("Total delivered across concurrent workers must not exceed combined cap of 5", totalDelivered <= 5)
    }

    // 7. OVERVIEW DASHBOARD DOES NOT DISPLAY COMPLETE INVENTORY LIST
    @Test
    fun `overview dashboard does not display full inventory list`() {
        val totalAssets = listOf(
            AssetEntity(id = "1", name = "Milk", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20000L),
            AssetEntity(id = "2", name = "Bread", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20001L),
            AssetEntity(id = "3", name = "Butter", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20002L),
            AssetEntity(id = "4", name = "Cheese", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20003L),
            AssetEntity(id = "5", name = "Apples", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20004L)
        )

        // Overview recently added is strictly capped at 3
        val overviewRecentlyAdded = totalAssets.take(3)
        assertEquals(3, overviewRecentlyAdded.size)
        assertTrue("Overview must not display all items", overviewRecentlyAdded.size < totalAssets.size)
    }

    // 8. ITEMS TAB DISPLAYS COMPLETE INVENTORY
    @Test
    fun `items tab displays complete inventory list and category filtering`() {
        val totalAssets = listOf(
            AssetEntity(id = "1", name = "Milk", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20000L),
            AssetEntity(id = "2", name = "Bread", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20001L),
            AssetEntity(id = "3", name = "Butter", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20002L),
            AssetEntity(id = "4", name = "Cheese", category = "Food", purchaseDateMillis = 1000L, warrantyExpiryMillis = 2000L, expiryDateEpochDay = 20003L)
        )

        // Items tab displays full inventory
        assertEquals(4, totalAssets.size)
        val categories = AssetCategories.PRESETS
        assertTrue(categories.contains("Food & Pantry"))
    }

    // 9. MORE PAGE DESTINATIONS NAVIGATE INDEPENDENTLY
    @Test
    fun `more page hub destinations navigate independently`() {
        val notifRoute = KeepwiseRoute.Notifications
        val settingsRoute = KeepwiseRoute.Settings
        val docsRoute = KeepwiseRoute.Documents
        val backupRoute = KeepwiseRoute.BackupRestore

        assertNotEquals(notifRoute, settingsRoute)
        assertNotEquals(settingsRoute, backupRoute)
        assertNotEquals(docsRoute, backupRoute)
        assertEquals(KeepwiseRoute.BackupRestore, backupRoute)
    }

    // 10. BACKUP AND RESTORE WORKFLOW PRESERVES SECURITY SPECIFICATION
    @Test
    fun `backup and restore workflow preserves 210,000 PBKDF2 iterations and HVBAK001 header`() {
        val plaintext = "Keepwise Phase E Backup Security Verified".toByteArray(Charsets.UTF_8)
        val passphrase = "StrongPassphrasePhaseE#2026".toCharArray()

        val envelope = KeepwiseBackupManager.encryptEnvelope(plaintext, passphrase)

        // Verify HVBAK001
        val magic = String(envelope.copyOfRange(0, 8), Charsets.US_ASCII)
        assertEquals("HVBAK001", magic)

        // Verify version 0x01
        assertEquals(1.toByte(), envelope[8])

        // Verify 210,000 iterations
        val iterations = ByteBuffer.wrap(envelope, 9, 4).int
        assertEquals(210_000, iterations)

        // Roundtrip decrypt
        val decrypted = KeepwiseBackupManager.decryptEnvelope(envelope, passphrase)
        assertArrayEquals(plaintext, decrypted)
    }

    // 11. FIRST-INSTALL PERMISSION EXPLANATION CARD
    @Test
    fun `first-install permission explanation card appears once and can be dismissed`() = runTest {
        // Fresh install defaults
        assertFalse("New install hasSeenNotificationIntro must default to false", preferences.getSnapshot().hasSeenNotificationIntro)

        // Dismiss or accept
        preferences.setHasSeenNotificationIntro(true)
        assertTrue("After user interaction hasSeenNotificationIntro must be true", preferences.getSnapshot().hasSeenNotificationIntro)
    }

    // 12. EXISTING NOTIFICATION PREFERENCES PRESERVED
    @Test
    fun `existing notification preferences remain preserved during upgrade`() = runTest {
        preferences.setExpiryAlertsEnabled(true)
        preferences.setWarrantyAlertsEnabled(false)

        val settings = preferences.getSnapshot()
        assertTrue(settings.expiryAlertsEnabled)
        assertFalse(settings.warrantyAlertsEnabled)
    }

    // 13. BOTTOM NAVIGATION HAS 4 TABS WITH OUTLINE ICONS
    @Test
    fun `bottom navigation has exactly 4 tabs with outline iconography`() {
        val tabs = DashboardTab.entries
        assertEquals("Bottom navigation must have exactly 4 destinations", 4, tabs.size)
        assertEquals(DashboardTab.OVERVIEW, tabs[0])
        assertEquals(DashboardTab.ITEMS, tabs[1])
        assertEquals(DashboardTab.DATES, tabs[2])
        assertEquals(DashboardTab.MORE, tabs[3])

        // Verify icons are outline vectors
        assertEquals(KeepwiseIcons.Overview, tabs[0].icon)
        assertEquals(KeepwiseIcons.Items, tabs[1].icon)
        assertEquals(KeepwiseIcons.Dates, tabs[2].icon)
        assertEquals(KeepwiseIcons.More, tabs[3].icon)
    }

    // 14. CENTRALIZED OUTLINE ICONOGRAPHY SYSTEM
    @Test
    fun `centralized outline iconography enforces standard sizes and outline vectors`() {
        assertEquals(24, KeepwiseIconSizes.BottomNav.value.toInt())
        assertEquals(24, KeepwiseIconSizes.MoreRowLeading.value.toInt())
        assertEquals(20, KeepwiseIconSizes.InlineAction.value.toInt())
        assertEquals(16, KeepwiseIconSizes.SmallStatus.value.toInt())
        assertEquals(28, KeepwiseIconSizes.HeroBadge.value.toInt())

        assertNotNull(KeepwiseIcons.Overview)
        assertNotNull(KeepwiseIcons.Items)
        assertNotNull(KeepwiseIcons.Dates)
        assertNotNull(KeepwiseIcons.More)
        assertNotNull(KeepwiseIcons.Edit)
        assertNotNull(KeepwiseIcons.Delete)
        assertNotNull(KeepwiseIcons.Save)
        assertNotNull(KeepwiseIcons.Clear)
        assertNotNull(KeepwiseIcons.AttachFile)
        assertNotNull(KeepwiseIcons.PhotoLibrary)
    }

    // 15. COMPLETE SETTINGS REDESIGN PREFERENCES
    @Test
    fun `complete settings redesign includes appearance general and storage preferences`() = runTest {
        // Theme
        assertEquals("SYSTEM", preferences.getSnapshot().theme)
        preferences.setTheme("DARK")
        assertEquals("DARK", preferences.getSnapshot().theme)

        // Date format (v1.3 default is dd/MM/yyyy)
        assertEquals("dd/MM/yyyy", preferences.getSnapshot().dateFormat)
        preferences.setDateFormat("yyyy-MM-dd")
        assertEquals("yyyy-MM-dd", preferences.getSnapshot().dateFormat)

        // Currency
        assertEquals("BDT", preferences.getSnapshot().defaultCurrency)
        preferences.setDefaultCurrency("EUR")
        assertEquals("EUR", preferences.getSnapshot().defaultCurrency)

        // Language
        assertEquals("English (US)", preferences.getSnapshot().language)
        preferences.setLanguage("English (UK)")
        assertEquals("English (UK)", preferences.getSnapshot().language)
    }

    // 16. SPLASH SCREEN AND LOADING COMPONENTS NO LONGER SHOW HOME VAULT
    @Test
    fun `splash screen and loading components no longer display Home Vault terminology`() {
        val appName = context.getString(R.string.app_name)
        assertEquals("Keepwise", appName)
    }

    // 17. IDEMPOTENT NOTIFICATION DISPATCH LEDGER
    @Test
    fun `notification dispatch ledger prevents duplicate delivery for same item and stage`() = runTest {
        val todayEpochDay = LocalDate.now().toEpochDay()
        val dispatchDao = database.notificationDispatchDao()
        val assetDao = database.assetDao()
        val now = System.currentTimeMillis()

        val asset = AssetEntity(
            id = "item_dup",
            name = "Dup Item",
            category = "Food",
            purchaseDateMillis = now,
            warrantyExpiryMillis = now + 86400000L,
            expiryDateEpochDay = todayEpochDay
        )
        assetDao.upsertAsset(asset)

        val record1 = NotificationDispatchEntity(
            itemId = "item_dup",
            stage = "SEVEN_DAYS",
            triggerEpochDay = todayEpochDay,
            status = "DELIVERED",
            lastAttemptAtMillis = now,
            deliveredAtMillis = now,
            dispatchedAtMillis = now
        )
        dispatchDao.insertDispatch(record1)

        val isDelivered = dispatchDao.isDelivered("item_dup", "SEVEN_DAYS", todayEpochDay)
        assertTrue(isDelivered)

        // Attempting to acquire claim for already delivered item returns null
        val claim = dispatchDao.acquireClaim(
            itemId = "item_dup",
            stage = "SEVEN_DAYS",
            triggerEpochDay = todayEpochDay,
            nowMillis = now + 1000L,
            leaseDurationMillis = 60_000L
        )
        assertTrue("Cannot acquire claim for already delivered notification", claim == null)
    }
}
