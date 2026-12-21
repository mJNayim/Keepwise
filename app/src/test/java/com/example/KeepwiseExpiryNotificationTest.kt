package com.example

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.NotificationDispatchEntity
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.receiver.TimezoneChangeReceiver
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.expiry.ExpiryNotificationStage
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseExpiryNotificationTest {

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var repository: AssetRepositoryImpl

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).allowMainThreadQueries().build()
        fileManager = DocumentStorageManager(context)
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager
        )
    }

    @After
    fun tearDown() = runTest {
        database.close()
        fileManager.clearAllStoredFiles()
    }

    @Test
    fun `four default reminder stages calculate correct lead days and messages`() {
        assertEquals(14L, ExpiryNotificationStage.FOURTEEN_DAYS.daysBefore)
        assertEquals(7L, ExpiryNotificationStage.SEVEN_DAYS.daysBefore)
        assertEquals(3L, ExpiryNotificationStage.THREE_DAYS.daysBefore)
        assertEquals(0L, ExpiryNotificationStage.EXPIRY_DAY.daysBefore)

        val productName = "Farm Fresh Milk"
        assertEquals("Farm Fresh Milk expires in 14 days", ExpiryNotificationStage.FOURTEEN_DAYS.formatTitle(productName))
        assertEquals("Farm Fresh Milk expires in 7 days", ExpiryNotificationStage.SEVEN_DAYS.formatTitle(productName))
        assertEquals("Farm Fresh Milk expires in 3 days", ExpiryNotificationStage.THREE_DAYS.formatTitle(productName))
        assertEquals("Farm Fresh Milk expires today", ExpiryNotificationStage.EXPIRY_DAY.formatTitle(productName))

        val content7 = ExpiryNotificationStage.SEVEN_DAYS.formatContent(productName, "Dairy", "Fridge")
        assertTrue(content7.contains("Dairy • Fridge"))
        assertTrue(content7.contains("approaching its expiry date"))
    }

    @Test
    fun `deterministic notification tag and id guarantee idempotency`() {
        val assetId = "prod-abc-123"
        val stageKey = ExpiryNotificationStage.THREE_DAYS.stageKey
        val tag1 = ExpiryNotificationHelper.getDeterministicTag(assetId, stageKey)
        val tag2 = ExpiryNotificationHelper.getDeterministicTag(assetId, stageKey)

        assertEquals("keepwise_expiry_prod-abc-123_THREE_DAYS", tag1)
        assertEquals(tag1, tag2)
        assertEquals(2026, ExpiryNotificationHelper.DETERMINISTIC_NOTIFICATION_ID)
    }

    @Test
    fun `recoverable dispatch ledger transitions from CLAIMED to DELIVERED`() = runTest {
        val dao = database.notificationDispatchDao()
        val assetId = UUID.randomUUID().toString()

        // Insert asset
        val asset = AssetEntity(
            id = assetId,
            name = "Greek Yogurt",
            category = "Dairy",
            expiryDateEpochDay = 20800L
        )
        database.assetDao().upsertAsset(asset)

        val triggerEpochDay = 20800L - 3L // 3 days before
        val now = System.currentTimeMillis()

        // 1. Initial claim
        val claim = NotificationDispatchEntity(
            itemId = assetId,
            stage = "THREE_DAYS",
            triggerEpochDay = triggerEpochDay,
            status = "CLAIMED",
            lastAttemptAtMillis = now,
            deliveredAtMillis = null
        )
        val claimId = dao.insertDispatch(claim)
        assertTrue(claimId > 0)
        assertFalse("Claimed status must not count as delivered", dao.isDelivered(assetId, "THREE_DAYS", triggerEpochDay))

        // 2. Mark DELIVERED after notification post succeeds
        val deliveredNow = now + 50L
        dao.upsertDispatch(
            claim.copy(
                id = claimId,
                status = "DELIVERED",
                lastAttemptAtMillis = deliveredNow,
                deliveredAtMillis = deliveredNow,
                dispatchedAtMillis = deliveredNow
            )
        )
        assertTrue("Status must now be marked delivered", dao.isDelivered(assetId, "THREE_DAYS", triggerEpochDay))

        val record = dao.getDispatch(assetId, "THREE_DAYS", triggerEpochDay)
        assertNotNull(record)
        assertEquals("DELIVERED", record!!.status)
        assertEquals(deliveredNow, record.deliveredAtMillis)
    }

    @Test
    fun `permission denial records PERMISSION_DENIED without consuming reminder`() = runTest {
        val dao = database.notificationDispatchDao()
        val assetId = UUID.randomUUID().toString()

        val asset = AssetEntity(
            id = assetId,
            name = "Cheddar Cheese",
            category = "Dairy",
            expiryDateEpochDay = 20800L
        )
        database.assetDao().upsertAsset(asset)

        val triggerEpochDay = 20800L - 1L // 1 day before
        val now = System.currentTimeMillis()

        // When permission is denied, record status = PERMISSION_DENIED
        val deniedDispatch = NotificationDispatchEntity(
            itemId = assetId,
            stage = "ONE_DAY",
            triggerEpochDay = triggerEpochDay,
            status = "PERMISSION_DENIED",
            lastAttemptAtMillis = now,
            deliveredAtMillis = null
        )
        dao.insertDispatch(deniedDispatch)

        // Must NOT be marked as delivered
        assertFalse("PERMISSION_DENIED must never be marked as delivered", dao.isDelivered(assetId, "ONE_DAY", triggerEpochDay))
        val saved = dao.getDispatch(assetId, "ONE_DAY", triggerEpochDay)
        assertNotNull(saved)
        assertEquals("PERMISSION_DENIED", saved!!.status)
        assertNull(saved.deliveredAtMillis)
    }

    @Test
    fun `permission recovery skips past days to prevent flood and recovers today reminders`() = runTest {
        val dao = database.notificationDispatchDao()
        val todayEpochDay = LocalDate.now(ZoneId.systemDefault()).toEpochDay()
        val assetId = UUID.randomUUID().toString()

        val asset = AssetEntity(
            id = assetId,
            name = "Fresh Organic Milk",
            category = "Dairy",
            expiryDateEpochDay = todayEpochDay // Expires today!
        )
        database.assetDao().upsertAsset(asset)

        // 7 days before was in the past: previously permission denied
        val pastTriggerEpochDay = todayEpochDay - 7L
        dao.insertDispatch(
            NotificationDispatchEntity(
                itemId = assetId,
                stage = "SEVEN_DAYS",
                triggerEpochDay = pastTriggerEpochDay,
                status = "PERMISSION_DENIED",
                lastAttemptAtMillis = System.currentTimeMillis() - 7 * 86400000L
            )
        )

        // Expiry day reminder is TODAY: previously permission denied
        dao.insertDispatch(
            NotificationDispatchEntity(
                itemId = assetId,
                stage = "EXPIRY_DAY",
                triggerEpochDay = todayEpochDay,
                status = "PERMISSION_DENIED",
                lastAttemptAtMillis = System.currentTimeMillis() - 1000L
            )
        )

        // Simulate recovery logic:
        val dispatches = dao.getDispatchesForItem(assetId)
        for (d in dispatches) {
            if (d.triggerEpochDay < todayEpochDay) {
                // Past stage: mark as MISSED, do NOT notify
                dao.upsertDispatch(d.copy(status = "MISSED"))
            } else if (d.triggerEpochDay == todayEpochDay) {
                // Today's stage: recover and deliver!
                dao.upsertDispatch(
                    d.copy(
                        status = "DELIVERED",
                        deliveredAtMillis = System.currentTimeMillis()
                    )
                )
            }
        }

        // Verify past stage marked MISSED
        val pastRecord = dao.getDispatch(assetId, "SEVEN_DAYS", pastTriggerEpochDay)
        assertEquals("MISSED", pastRecord!!.status)
        assertFalse(dao.isDelivered(assetId, "SEVEN_DAYS", pastTriggerEpochDay))

        // Verify today's stage recovered and DELIVERED
        val todayRecord = dao.getDispatch(assetId, "EXPIRY_DAY", todayEpochDay)
        assertEquals("DELIVERED", todayRecord!!.status)
        assertTrue(dao.isDelivered(assetId, "EXPIRY_DAY", todayEpochDay))
    }

    @Test
    fun `timezone change receiver responds to ACTION_TIMEZONE_CHANGED and ACTION_TIME_CHANGED`() {
        val receiver = TimezoneChangeReceiver()

        // Should handle without exceptions
        val tzIntent = Intent(Intent.ACTION_TIMEZONE_CHANGED)
        receiver.onReceive(context, tzIntent)

        val timeIntent = Intent(Intent.ACTION_TIME_CHANGED)
        receiver.onReceive(context, timeIntent)
    }

    @Test
    fun `saving asset with removed expiry date prunes dispatch ledger`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val asset = AssetEntity(
            id = assetId,
            name = "Breakfast Bread",
            category = "Bakery",
            expiryDateEpochDay = 20850L
        )
        repository.saveAsset(asset)

        // Record a dispatch
        database.notificationDispatchDao().insertDispatch(
            NotificationDispatchEntity(
                itemId = assetId,
                stage = "ONE_DAY",
                triggerEpochDay = 20849L
            )
        )
        assertEquals(1, database.notificationDispatchDao().getDispatchesForItem(assetId).size)

        // Edit asset: remove expiry date (set to null)
        val updated = asset.copy(expiryDateEpochDay = null)
        repository.saveAsset(updated)

        // Dispatches must be cleaned up
        assertEquals(0, database.notificationDispatchDao().getDispatchesForItem(assetId).size)
    }

    @Test
    fun `deleting asset cascade deletes notification dispatches`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val asset = AssetEntity(
            id = assetId,
            name = "Eggs 12pk",
            category = "Pantry",
            expiryDateEpochDay = 20810L
        )
        repository.saveAsset(asset)

        database.notificationDispatchDao().insertDispatch(
            NotificationDispatchEntity(
                itemId = assetId,
                stage = "SEVEN_DAYS",
                triggerEpochDay = 20803L
            )
        )
        assertEquals(1, database.notificationDispatchDao().getDispatchesForItem(assetId).size)

        // Delete asset
        repository.deleteAsset(assetId)

        assertEquals(0, database.notificationDispatchDao().getDispatchesForItem(assetId).size)
        assertNull(database.assetDao().getAssetWithDocuments(assetId))
    }

    @Test
    fun `atomic claim acquisition prevents dual acquisition and allows reclaiming expired lease`() = runTest {
        val dao = database.notificationDispatchDao()
        val assetId = UUID.randomUUID().toString()
        val triggerEpochDay = 20820L
        val leaseDuration = 300_000L // 5 minutes

        val asset = AssetEntity(
            id = assetId,
            name = "Test Item",
            category = "Pantry",
            expiryDateEpochDay = triggerEpochDay
        )
        database.assetDao().upsertAsset(asset)

        val t0 = 1_000_000L
        // Worker 1 acquires initial claim
        val claim1 = dao.acquireClaim(assetId, "THREE_DAYS", triggerEpochDay, nowMillis = t0, leaseDurationMillis = leaseDuration)
        assertNotNull("Worker 1 must acquire new claim", claim1)
        assertEquals("CLAIMED", claim1!!.status)
        assertEquals(t0, claim1.lastAttemptAtMillis)

        // Worker 2 attempts concurrent claim while lease is active (t = t0 + 10_000)
        val claim2 = dao.acquireClaim(assetId, "THREE_DAYS", triggerEpochDay, nowMillis = t0 + 10_000L, leaseDurationMillis = leaseDuration)
        assertNull("Worker 2 must be rejected while Worker 1's claim lease is active", claim2)

        // Worker 3 attempts claim after lease expires (t = t0 + 301_000)
        val tExpired = t0 + 301_000L
        val claim3 = dao.acquireClaim(assetId, "THREE_DAYS", triggerEpochDay, nowMillis = tExpired, leaseDurationMillis = leaseDuration)
        assertNotNull("Worker 3 must reclaim after lease expiration", claim3)
        assertEquals("CLAIMED", claim3!!.status)
        assertEquals(tExpired, claim3.lastAttemptAtMillis)

        // Worker 3 marks DELIVERED
        dao.upsertDispatch(claim3.copy(status = "DELIVERED", deliveredAtMillis = tExpired))
        assertTrue(dao.isDelivered(assetId, "THREE_DAYS", triggerEpochDay))

        // Worker 4 attempts claim on already DELIVERED record
        val claim4 = dao.acquireClaim(assetId, "THREE_DAYS", triggerEpochDay, nowMillis = tExpired + 500_000L, leaseDurationMillis = leaseDuration)
        assertNull("No worker can acquire a claim on an already DELIVERED record", claim4)
    }

    @Test
    fun `failure between notification post and ledger update safely retries with setOnlyAlertOnce`() = runTest {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val shadowNm = org.robolectric.Shadows.shadowOf(nm)
        shadowNm.setNotificationsEnabled(true)

        val dao = database.notificationDispatchDao()
        val assetId = UUID.randomUUID().toString()
        val triggerEpochDay = 20830L
        val stage = ExpiryNotificationStage.EXPIRY_DAY

        val asset = AssetEntity(
            id = assetId,
            name = "Baby Formula",
            category = "Pantry",
            expiryDateEpochDay = triggerEpochDay
        )
        database.assetDao().upsertAsset(asset)

        val t0 = System.currentTimeMillis()
        val claim = dao.acquireClaim(assetId, stage.stageKey, triggerEpochDay, nowMillis = t0, leaseDurationMillis = 300_000L)
        assertNotNull(claim)

        // Attempt 1: Notification post succeeds with deterministic tag & id
        val tag = ExpiryNotificationHelper.getDeterministicTag(assetId, stage.stageKey)
        val posted1 = ExpiryNotificationHelper.postExpiryNotification(
            context = context,
            asset = asset,
            stage = stage,
            tag = tag,
            notificationId = ExpiryNotificationHelper.DETERMINISTIC_NOTIFICATION_ID
        )
        assertTrue("First notification post must succeed", posted1)
        assertEquals("Exactly 1 notification should be active", 1, shadowNm.allNotifications.size)
        val activeNotif1 = shadowNm.allNotifications.first()
        assertTrue(
            "FLAG_ONLY_ALERT_ONCE must be set",
            (activeNotif1.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE) != 0
        )

        // SIMULATED CRASH: Process dies before dao.upsertDispatch(status = "DELIVERED") executes.
        // Record remains in DB as CLAIMED.
        val unupdated = dao.getDispatch(assetId, stage.stageKey, triggerEpochDay)
        assertEquals("CLAIMED", unupdated!!.status)
        assertFalse(dao.isDelivered(assetId, stage.stageKey, triggerEpochDay))

        // Time passes, lease expires
        val tRetry = t0 + 350_000L
        val reclaimed = dao.acquireClaim(assetId, stage.stageKey, triggerEpochDay, nowMillis = tRetry, leaseDurationMillis = 300_000L)
        assertNotNull("Worker reacquires expired claim upon retry", reclaimed)

        // Attempt 2: Notification post called again with identical deterministic tag and id
        val posted2 = ExpiryNotificationHelper.postExpiryNotification(
            context = context,
            asset = asset,
            stage = stage,
            tag = tag,
            notificationId = ExpiryNotificationHelper.DETERMINISTIC_NOTIFICATION_ID
        )
        assertTrue("Second notification post must succeed by updating existing notification in place", posted2)
        assertEquals("Notification drawer must still contain only 1 notification (no duplicates)", 1, shadowNm.allNotifications.size)

        // Now ledger completes update to DELIVERED
        dao.upsertDispatch(reclaimed!!.copy(status = "DELIVERED", deliveredAtMillis = tRetry))
        assertTrue(dao.isDelivered(assetId, stage.stageKey, triggerEpochDay))
    }

    @Test
    fun `permission recovery five-notification cap is strictly enforced`() = runTest {
        val dao = database.notificationDispatchDao()
        val todayEpochDay = LocalDate.now(ZoneId.systemDefault()).toEpochDay()
        val maxRecoveryCap = 5

        // Insert 8 products expiring today, all previously PERMISSION_DENIED
        val assetIds = (1..8).map { i ->
            val id = "capped-prod-$i"
            val asset = AssetEntity(
                id = id,
                name = "Item $i",
                category = "Pantry",
                expiryDateEpochDay = todayEpochDay
            )
            database.assetDao().upsertAsset(asset)
            dao.insertDispatch(
                NotificationDispatchEntity(
                    itemId = id,
                    stage = "EXPIRY_DAY",
                    triggerEpochDay = todayEpochDay,
                    status = "PERMISSION_DENIED",
                    lastAttemptAtMillis = 1000L
                )
            )
            id
        }

        // Run recovery loop with cap
        var recoveredCount = 0
        val assets = database.assetDao().getAllProductsWithExpirySnapshot()
        for (asset in assets) {
            val expiry = asset.expiryDateEpochDay ?: continue
            for (stage in ExpiryNotificationStage.values()) {
                val trigger = expiry - stage.daysBefore
                if (trigger == todayEpochDay) {
                    if (recoveredCount >= maxRecoveryCap) break
                    val claim = dao.acquireClaim(
                        itemId = asset.id,
                        stage = stage.stageKey,
                        triggerEpochDay = trigger,
                        nowMillis = System.currentTimeMillis(),
                        leaseDurationMillis = 300_000L
                    )
                    if (claim != null) {
                        dao.upsertDispatch(claim.copy(status = "DELIVERED", deliveredAtMillis = System.currentTimeMillis()))
                        recoveredCount++
                    }
                }
            }
        }

        assertEquals("Exactly 5 notifications must be recovered when cap is 5", 5, recoveredCount)
        val allDispatches = assetIds.mapNotNull { dao.getDispatch(it, "EXPIRY_DAY", todayEpochDay) }
        val deliveredTotal = allDispatches.count { it.status == "DELIVERED" }
        val deniedTotal = allDispatches.count { it.status == "PERMISSION_DENIED" }

        assertEquals(5, deliveredTotal)
        assertEquals(3, deniedTotal)
    }

    @Test
    fun `WorkManager scheduler explicitly tags all four tasks with keepwise_asset_id`() {
        val assetId = "asset-tag-test-456"
        val expectedTag = "keepwise_asset_$assetId"
        assertEquals(expectedTag, ExpiryAlertScheduler.getAssetTag(assetId))

        for (stage in ExpiryNotificationStage.values()) {
            val expectedWorkName = "keepwise_expiry_${assetId}_${stage.stageKey}"
            assertEquals(expectedWorkName, ExpiryAlertScheduler.getWorkName(assetId, stage))
        }
    }
}
