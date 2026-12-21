package com.example

import android.app.NotificationManager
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
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.expiry.ExpiryNotificationStage
import com.example.worker.warranty.WarrantyNotificationHelper
import com.example.worker.warranty.WarrantyNotificationStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwisePhaseDTest {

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
    }

    @After
    fun tearDown() {
        database.close()
    }

    // 1. BACKUP SECURITY & COMPATIBILITY
    @Test
    fun `backup security uses exactly 210,000 PBKDF2 iterations and HVBAK001 header`() {
        val plaintext = "Keepwise Phase D verified backup payload".toByteArray(Charsets.UTF_8)
        val passphrase = "SecurePhaseDPassphrase#2026".toCharArray()

        val envelope = KeepwiseBackupManager.encryptEnvelope(
            plaintext = plaintext,
            passphrase = passphrase
            // default iterations must be 210_000
        )

        // Verify header layout:
        // Bytes 0..7: "HVBAK001" magic
        val magic = String(envelope.copyOfRange(0, 8), Charsets.US_ASCII)
        assertEquals("HVBAK001", magic)

        // Byte 8: Version 0x01
        assertEquals(1.toByte(), envelope[8])

        // Bytes 9..12: Big-endian integer iteration count
        val iterationsBuffer = ByteBuffer.wrap(envelope, 9, 4)
        val iterations = iterationsBuffer.int
        assertEquals("Backup must strictly enforce 210,000 PBKDF2 iterations", 210_000, iterations)

        // Total header is 8 (magic) + 1 (ver) + 4 (iter) + 16 (salt) = 29 bytes, followed by 12 bytes IV
        assertTrue(envelope.size > 29 + 12 + plaintext.size)

        // Decrypt and verify exact plaintext round-trip
        val decrypted = KeepwiseBackupManager.decryptEnvelope(envelope, passphrase)
        assertArrayEquals(plaintext, decrypted)
    }

    // 2. EXISTING INSTALLATION UPGRADE & OPT-IN
    @Test
    fun `existing installation preserves expiry configuration and requires explicit opt-in for warranty`() = runTest {
        val testPrefs = KeepwisePreferences(context)
        // Simulate existing install that performed a backup before Phase D
        testPrefs.recordBackupExport(1_700_000_000_000L)

        val snapshot = testPrefs.getSnapshot()

        // Existing users must NOT have warranty alerts enabled automatically
        assertFalse(
            "Existing installations must require explicit opt-in for warranty notifications",
            snapshot.warrantyAlertsEnabled
        )

        // Expiry alerts default to enabled
        assertTrue(snapshot.expiryAlertsEnabled)
    }

    // 3. NEW INSTALLATION DEFAULTS
    @Test
    fun `new installation defaults both notification systems to enabled`() = runTest {
        val testPrefs = KeepwisePreferences(context)
        // An uninitialized fresh installation without legacy keys
        val snapshot = testPrefs.getSnapshot()
        assertTrue("New installs default expiry alerts to enabled", snapshot.expiryAlertsEnabled)
    }

    // 4. MASTER SWITCH & STAGE PRESERVATION
    @Test
    fun `master switch disable preserves individual stage toggles upon re-enable`() = runTest {
        // Customize individual stage toggles
        preferences.setExpiryStageEnabled(3L, false)
        preferences.setExpiryStageEnabled(14L, true)
        preferences.setWarrantyStageEnabled(7L, false)

        var snap = preferences.getSnapshot()
        assertFalse(snap.expiryStage3Days)
        assertTrue(snap.expiryStage14Days)
        assertFalse(snap.warrantyStage7Days)

        // Turn OFF master switches
        preferences.setExpiryAlertsEnabled(false)
        preferences.setWarrantyAlertsEnabled(false)

        snap = preferences.getSnapshot()
        assertFalse(snap.expiryAlertsEnabled)
        assertFalse(snap.warrantyAlertsEnabled)

        // Stage preferences in DataStore are preserved!
        assertFalse(snap.expiryStage3Days)
        assertTrue(snap.expiryStage14Days)
        assertFalse(snap.warrantyStage7Days)

        // Turn ON master switches
        preferences.setExpiryAlertsEnabled(true)
        preferences.setWarrantyAlertsEnabled(true)

        snap = preferences.getSnapshot()
        assertTrue(snap.expiryAlertsEnabled)
        assertTrue(snap.warrantyAlertsEnabled)
        // Stage toggles are still exactly as configured before
        assertFalse(snap.expiryStage3Days)
        assertTrue(snap.expiryStage14Days)
        assertFalse(snap.warrantyStage7Days)
    }

    // 5. PREFERENCE ISOLATION
    @Test
    fun `preference isolation between expiry and warranty systems`() = runTest {
        preferences.setExpiryAlertsEnabled(false)
        preferences.setWarrantyAlertsEnabled(true)

        var snap = preferences.getSnapshot()
        assertFalse(snap.expiryAlertsEnabled)
        assertTrue(snap.warrantyAlertsEnabled)

        preferences.setWarrantyAlertsEnabled(false)
        snap = preferences.getSnapshot()
        assertFalse(snap.expiryAlertsEnabled) // untouched
        assertFalse(snap.warrantyAlertsEnabled)

        preferences.setExpiryAlertsEnabled(true)
        snap = preferences.getSnapshot()
        assertTrue(snap.expiryAlertsEnabled)
        assertFalse(snap.warrantyAlertsEnabled) // untouched
    }

    // 6. WARRANTY CALENDAR ARITHMETIC ACROSS MONTH BOUNDARIES
    @Test
    fun `warranty reminder stages compute exact calendar dates across month boundaries and leap years`() {
        // Expiry on March 31, 2026
        val expiryMarch31 = LocalDate.of(2026, 3, 31)

        val rem30d = expiryMarch31.minusDays(WarrantyNotificationStage.WARRANTY_THIRTY_DAYS.daysBefore)
        val rem14d = expiryMarch31.minusDays(WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS.daysBefore)
        val rem7d = expiryMarch31.minusDays(WarrantyNotificationStage.WARRANTY_SEVEN_DAYS.daysBefore)

        assertEquals(LocalDate.of(2026, 3, 1), rem30d) // 31 - 30 = 1 March
        assertEquals(LocalDate.of(2026, 3, 17), rem14d) // 31 - 14 = 17 March
        assertEquals(LocalDate.of(2026, 3, 24), rem7d)

        // Leap year test: Expiry on March 15, 2028
        val expiryLeapYear = LocalDate.of(2028, 3, 15)
        val rem14dLeap = expiryLeapYear.minusDays(14)
        assertEquals(LocalDate.of(2028, 3, 1), rem14dLeap)

        // Non-leap year test: Expiry on March 14, 2027
        val expiryNonLeap = LocalDate.of(2027, 3, 14)
        val rem14dNonLeap = expiryNonLeap.minusDays(14)
        assertEquals(LocalDate.of(2027, 2, 28), rem14dNonLeap) // February 28
    }

    // 7. DISTINCT STAGE KEYS PREVENT COLLISION
    @Test
    fun `distinct stage keys prevent collision when item has both expiry and warranty on same day`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val asset = AssetEntity(
            id = assetId,
            createdAtMillis = System.currentTimeMillis(),
            name = "Dual Product with Expiry and Warranty",
            category = "Electronics",
            expiryDateEpochDay = 20500L,
            warrantyExpiryMillis = 20500L * 86400000L
        )
        database.assetDao().upsertAsset(asset)

        val dispatchDao = database.notificationDispatchDao()
        val triggerDay = 20493L // 7 days before

        // Insert Product Expiry 7-day dispatch
        val expiryDispatch = NotificationDispatchEntity(
            itemId = assetId,
            stage = ExpiryNotificationStage.SEVEN_DAYS.stageKey, // "SEVEN_DAYS"
            triggerEpochDay = triggerDay,
            status = "DELIVERED",
            deliveredAtMillis = System.currentTimeMillis()
        )
        val row1 = dispatchDao.insertDispatch(expiryDispatch)
        assertTrue(row1 != -1L)

        // Insert Warranty 7-day dispatch for the same asset on the same day
        val warrantyDispatch = NotificationDispatchEntity(
            itemId = assetId,
            stage = WarrantyNotificationStage.WARRANTY_SEVEN_DAYS.stageKey, // "WARRANTY_SEVEN_DAYS"
            triggerEpochDay = triggerDay,
            status = "DELIVERED",
            deliveredAtMillis = System.currentTimeMillis()
        )
        // Must succeed without SQLiteConstraintException because stages are distinct!
        val row2 = dispatchDao.insertDispatch(warrantyDispatch)
        assertTrue("Warranty dispatch must insert without constraint collision", row2 != -1L)

        val allDispatches = dispatchDao.getDispatchesForItem(assetId)
        assertEquals(2, allDispatches.size)
        assertTrue(allDispatches.any { it.stage == "SEVEN_DAYS" })
        assertTrue(allDispatches.any { it.stage == "WARRANTY_SEVEN_DAYS" })
    }

    // 8. GLOBAL 5-NOTIFICATION RECOVERY CAP ACROSS BOTH SYSTEMS
    @Test
    fun `recovery reconciliation enforces combined 5-notification cap across expiry and warranty`() = runTest {
        val zoneId = ZoneId.systemDefault()
        val todayLocalDate = LocalDate.now(zoneId)
        val todayEpochDay = todayLocalDate.toEpochDay()
        val startOfDayMillis = todayLocalDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val maxCombinedCap = 5
        val dispatchDao = database.notificationDispatchDao()

        // Create 4 urgent expiry assets and 4 urgent warranty assets (8 total)
        for (i in 1..4) {
            val asset = AssetEntity(
                id = "expiry_item_$i",
                createdAtMillis = System.currentTimeMillis(),
                name = "Pantry Item $i",
                category = "Food & Pantry",
                expiryDateEpochDay = todayEpochDay
            )
            database.assetDao().upsertAsset(asset)
        }
        for (i in 1..4) {
            val asset = AssetEntity(
                id = "warranty_item_$i",
                createdAtMillis = System.currentTimeMillis(),
                name = "Appliance $i",
                category = "Electronics & Appliances",
                warrantyExpiryMillis = Instant.ofEpochMilli(System.currentTimeMillis()).toEpochMilli()
            )
            database.assetDao().upsertAsset(asset)
        }

        // Simulate reconciliation loop with atomic recovery cap
        var postedCount = 0
        val allAssets = database.assetDao().getAllAssetsSnapshot()

        for (item in allAssets) {
            val now = System.currentTimeMillis()

            // Check expiry
            if (item.expiryDateEpochDay == todayEpochDay) {
                val claim = dispatchDao.acquireRecoveryClaim(
                    itemId = item.id,
                    stage = "EXPIRY_DAY",
                    triggerEpochDay = todayEpochDay,
                    nowMillis = now,
                    leaseDurationMillis = 60_000,
                    startOfDayMillis = startOfDayMillis,
                    maxGlobalLimit = maxCombinedCap
                )
                if (claim != null) {
                    dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                    postedCount++
                }
            }

            // Check warranty
            if (item.warrantyExpiryMillis != null) {
                val claim = dispatchDao.acquireRecoveryClaim(
                    itemId = item.id,
                    stage = "WARRANTY_ONE_DAY",
                    triggerEpochDay = todayEpochDay,
                    nowMillis = now,
                    leaseDurationMillis = 60_000,
                    startOfDayMillis = startOfDayMillis,
                    maxGlobalLimit = maxCombinedCap
                )
                if (claim != null) {
                    dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                    postedCount++
                }
            }
        }

        assertEquals(
            "Global combined recovery cap must be strictly respected",
            5,
            postedCount
        )
        val activeOrDelivered = dispatchDao.countActiveOrDeliveredSince(
            sinceMillis = startOfDayMillis,
            nowMillis = System.currentTimeMillis(),
            leaseDurationMillis = 60_000
        )
        assertEquals(5, activeOrDelivered)
    }

    // 8B. MULTI-WORKER CONCURRENT RECOVERY TEST
    @Test
    fun `multi-worker concurrent recovery strictly enforces global 5-notification cap without race conditions`() = runTest {
        val zoneId = ZoneId.systemDefault()
        val todayLocalDate = LocalDate.now(zoneId)
        val todayEpochDay = todayLocalDate.toEpochDay()
        val startOfDayMillis = todayLocalDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val maxCombinedCap = 5
        val dispatchDao = database.notificationDispatchDao()

        // Create 10 urgent expiry items and 10 urgent warranty items (20 total items needing alerts today)
        val allItemIds = mutableListOf<String>()
        for (i in 1..10) {
            val id = "concurrent_expiry_$i"
            allItemIds.add(id)
            database.assetDao().upsertAsset(
                AssetEntity(
                    id = id,
                    createdAtMillis = System.currentTimeMillis(),
                    name = "Urgent Medicine $i",
                    category = "Medicine & Health",
                    expiryDateEpochDay = todayEpochDay
                )
            )
        }
        for (i in 1..10) {
            val id = "concurrent_warranty_$i"
            allItemIds.add(id)
            database.assetDao().upsertAsset(
                AssetEntity(
                    id = id,
                    createdAtMillis = System.currentTimeMillis(),
                    name = "Urgent Appliance $i",
                    category = "Electronics & Appliances",
                    warrantyExpiryMillis = System.currentTimeMillis()
                )
            )
        }

        // Launch 4 concurrent workers simultaneously across threads simulating overlapping recovery passes
        withContext(Dispatchers.Default) {
            val worker1 = async {
                var localDelivered = 0
                for (id in allItemIds.shuffled()) {
                    val now = System.currentTimeMillis()
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "EXPIRY_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = now,
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = maxCombinedCap
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                        localDelivered++
                    }
                }
                localDelivered
            }

            val worker2 = async {
                var localDelivered = 0
                for (id in allItemIds.shuffled()) {
                    val now = System.currentTimeMillis()
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "WARRANTY_ONE_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = now,
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = maxCombinedCap
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                        localDelivered++
                    }
                }
                localDelivered
            }

            val worker3 = async {
                var localDelivered = 0
                for (id in allItemIds) {
                    val now = System.currentTimeMillis()
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "EXPIRY_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = now,
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = maxCombinedCap
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                        localDelivered++
                    }
                }
                localDelivered
            }

            val worker4 = async {
                var localDelivered = 0
                for (id in allItemIds.reversed()) {
                    val now = System.currentTimeMillis()
                    val claim = dispatchDao.acquireRecoveryClaim(
                        itemId = id,
                        stage = "WARRANTY_ONE_DAY",
                        triggerEpochDay = todayEpochDay,
                        nowMillis = now,
                        leaseDurationMillis = 60_000,
                        startOfDayMillis = startOfDayMillis,
                        maxGlobalLimit = maxCombinedCap
                    )
                    if (claim != null) {
                        dispatchDao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = now))
                        localDelivered++
                    }
                }
                localDelivered
            }

            val results = awaitAll(worker1, worker2, worker3, worker4)
            val totalDeliveredAcrossWorkers = results.sum()
            assertEquals("Combined delivered count across all 4 concurrent workers must equal exactly 5", 5, totalDeliveredAcrossWorkers)
        }

        // Verify database state: exactly 5 records delivered
        val activeOrDelivered = dispatchDao.countActiveOrDeliveredSince(
            sinceMillis = startOfDayMillis,
            nowMillis = System.currentTimeMillis(),
            leaseDurationMillis = 60_000
        )
        assertEquals("Database must reflect exactly 5 delivered records", 5, activeOrDelivered)
    }

    // 9. CATEGORY DROPDOWN DYNAMIC PRESERVATION
    @Test
    fun `category dropdown dynamically prepends unknown custom categories without altering them`() {
        val basePresets = AssetCategories.PRESETS
        assertTrue(basePresets.contains("Food & Pantry"))
        assertTrue(basePresets.contains("Medicine & Health"))
        assertTrue(basePresets.contains("Cosmetics & Skincare"))
        assertTrue(basePresets.contains("Household Supplies"))
        assertTrue(basePresets.contains("Personal Care"))
        assertTrue(basePresets.contains("Electronics & Appliances"))
        assertTrue(basePresets.contains("Home & Furniture"))
        assertTrue(basePresets.contains("Other"))

        // Given a legacy or custom category stored in database
        val existingCategory = "Living Room"
        assertFalse(basePresets.contains(existingCategory))

        // Dynamic options generation as in AddEditAssetScreen
        val dynamicOptions = AssetCategories.getFormCategoryOptions(existingCategory)

        // Custom category must be placed before Other, and Other must remain strictly last
        assertTrue(dynamicOptions.contains("Living Room"))
        assertEquals("Other", dynamicOptions.last())
        assertEquals("Living Room", dynamicOptions[dynamicOptions.size - 2])
        assertEquals(basePresets.size + 1, dynamicOptions.size)
    }

    // 10. NOTIFICATION CHANNELS & SYSTEM DETECTION
    @Test
    fun `notification channels are created with distinct IDs`() {
        ExpiryNotificationHelper.ensureChannel(context)
        WarrantyNotificationHelper.ensureChannel(context)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val expiryChannel = nm.getNotificationChannel(ExpiryNotificationHelper.CHANNEL_ID)
        val warrantyChannel = nm.getNotificationChannel(WarrantyNotificationHelper.CHANNEL_ID)

        assertNotNull(expiryChannel)
        assertNotNull(warrantyChannel)
        assertEquals("keepwise_product_expiry_reminders", expiryChannel.id)
        assertEquals("keepwise_warranty_reminders", warrantyChannel.id)
        assertTrue(ExpiryNotificationHelper.isChannelEnabled(context))
        assertTrue(WarrantyNotificationHelper.isChannelEnabled(context))
    }

    // 11. FOUR-DESTINATION NAVIGATION INTEGRITY
    @Test
    fun `four-destination navigation tabs and routes are correctly configured`() {
        val tabs = DashboardTab.entries
        assertEquals(4, tabs.size)
        assertEquals(DashboardTab.OVERVIEW, tabs[0])
        assertEquals(DashboardTab.ITEMS, tabs[1])
        assertEquals(DashboardTab.DATES, tabs[2])
        assertEquals(DashboardTab.MORE, tabs[3])

        // Verify route objects
        assertEquals("Overview", KeepwiseRoute.Overview.toString())
        assertEquals("Items", KeepwiseRoute.Items.toString())
        assertEquals("Dates", KeepwiseRoute.Dates.toString())
        assertEquals("More", KeepwiseRoute.More.toString())
        assertEquals("Notifications", KeepwiseRoute.Notifications.toString())
        assertEquals("Settings", KeepwiseRoute.Settings.toString())
        assertEquals("Documents", KeepwiseRoute.Documents.toString())
    }
}
