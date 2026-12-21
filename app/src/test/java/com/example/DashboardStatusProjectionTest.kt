package com.example

import com.example.data.db.AssetEntity
import com.example.data.db.AssetWithDocuments
import com.example.domain.model.AssetStatusProjector
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.WarrantyStatus
import com.example.ui.dashboard.AttentionDisplayKind
import com.example.ui.dashboard.DashboardStatusProjector
import com.example.ui.dashboard.WarrantyFilter
import com.example.ui.dashboard.attentionDisplayKind
import com.example.ui.dashboard.calculateDashboardMetrics
import com.example.ui.dashboard.matches
import com.example.ui.dashboard.needsDashboardAttention
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardStatusProjectionTest {
    private val zone = ZoneId.of("Asia/Dhaka")
    private val today = LocalDate.of(2026, 12, 14)
    private val nowMillis = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun item(
        id: String,
        expiry: LocalDate? = null,
        warranty: Long? = null
    ) = AssetWithDocuments(
        asset = AssetEntity(
            id = id,
            name = id,
            expiryDateEpochDay = expiry?.toEpochDay(),
            warrantyExpiryMillis = warranty
        ),
        documents = emptyList()
    )

    @Test
    fun `expiry projection preserves yesterday today tomorrow and soon boundaries`() {
        val cases = listOf(
            today.minusDays(1) to ExpiryStatus.EXPIRED,
            today to ExpiryStatus.EXPIRING_TODAY,
            today.plusDays(1) to ExpiryStatus.EXPIRING_TOMORROW,
            today.plusDays(2) to ExpiryStatus.EXPIRING_SOON,
            today.plusDays(7) to ExpiryStatus.EXPIRING_SOON,
            today.plusDays(8) to ExpiryStatus.SAFE
        )

        cases.forEach { (date, expected) ->
            val projection = AssetStatusProjector.project(
                expiryDateEpochDay = date.toEpochDay(),
                warrantyExpiryMillis = null,
                today = today,
                nowMillis = nowMillis
            )
            assertEquals("$date", expected, projection.expiryStatus)
            assertEquals(date.toEpochDay() - today.toEpochDay(), projection.expiryDaysRemaining)
        }
    }

    @Test
    fun `warranty expiry instant and threshold boundaries remain unchanged`() {
        val exactlyAtExpiry = AssetStatusProjector.project(null, nowMillis, today, nowMillis)
        val oneMillisecondPast = AssetStatusProjector.project(null, nowMillis, today, nowMillis + 1L)
        val thresholdDays = 30L
        val exactlyThreshold = AssetStatusProjector.project(
            null, nowMillis + TimeUnit.DAYS.toMillis(thresholdDays), today, nowMillis
        )
        val active = AssetStatusProjector.project(
            null, nowMillis + TimeUnit.DAYS.toMillis(thresholdDays + 1), today, nowMillis
        )
        val enteringSoon = AssetStatusProjector.project(
            null, nowMillis + TimeUnit.DAYS.toMillis(thresholdDays) + 1L, today, nowMillis
        )

        assertEquals(WarrantyStatus.EXPIRING_SOON, exactlyAtExpiry.warrantyStatus)
        assertEquals(0L, exactlyAtExpiry.warrantyDaysRemaining)
        assertEquals(WarrantyStatus.EXPIRED, oneMillisecondPast.warrantyStatus)
        assertEquals(-1L, oneMillisecondPast.warrantyDaysRemaining)
        assertEquals(WarrantyStatus.EXPIRING_SOON, exactlyThreshold.warrantyStatus)
        assertEquals(WarrantyStatus.ACTIVE, active.warrantyStatus)
        assertEquals(WarrantyStatus.EXPIRING_SOON, enteringSoon.warrantyStatus)
    }

    @Test
    fun `metrics filters and attention reuse the same projected statuses and preserve mixed overlap`() {
        val items = listOf(
            item("safe-expiry", expiry = today.plusDays(8)),
            item("expiring-warranty", warranty = nowMillis + TimeUnit.DAYS.toMillis(5)),
            item("mixed", expiry = today.plusDays(8), warranty = nowMillis - 1L),
            item("expired-expiry", expiry = today.minusDays(1))
        )
        val snapshot = DashboardStatusProjector.project(items, nowMillis, zone, 30)
        val metrics = calculateDashboardMetrics(items, snapshot)
        val active = items.filter { snapshot.byAssetId.getValue(it.asset.id).matches(WarrantyFilter.ACTIVE) }
        val expiring = items.filter { snapshot.byAssetId.getValue(it.asset.id).matches(WarrantyFilter.EXPIRING) }
        val expired = items.filter { snapshot.byAssetId.getValue(it.asset.id).matches(WarrantyFilter.EXPIRED) }
        val warranties = items.filter { snapshot.byAssetId.getValue(it.asset.id).matches(WarrantyFilter.WARRANTY) }
        val attention = items.filter { snapshot.byAssetId.getValue(it.asset.id).needsDashboardAttention() }

        assertEquals(metrics.activeWarranties, active.size)
        assertEquals(metrics.expiringSoonCount, expiring.size)
        assertEquals(metrics.expiredCount, expired.size)
        assertEquals(metrics.warrantyCount, warranties.size)
        assertEquals(2, active.size)
        assertEquals(0, expiring.size)
        assertEquals(1, expired.size)
        assertEquals(2, warranties.size)
        assertTrue(active.any { it.asset.id == "mixed" })
        assertTrue(warranties.any { it.asset.id == "mixed" })
        assertTrue(warranties.any { it.asset.id == "expiring-warranty" })
        assertFalse(expiring.any { it.asset.id == "expiring-warranty" })
        assertFalse(expired.any { it.asset.id == "mixed" })
        assertFalse(attention.any { it.asset.id == "safe-expiry" })
        assertEquals(setOf("expiring-warranty", "mixed", "expired-expiry"), attention.map { it.asset.id }.toSet())
    }

    @Test
    fun `all item values use the captured timestamp and timezone date`() {
        val items = listOf(
            item("expiry", expiry = today, warranty = nowMillis),
            item("tomorrow", expiry = today.plusDays(1), warranty = nowMillis + 1L)
        )

        val snapshot = DashboardStatusProjector.project(items, nowMillis, zone, 30)

        assertEquals(nowMillis, snapshot.nowMillis)
        assertEquals(today, snapshot.today)
        assertEquals(ExpiryStatus.EXPIRING_TODAY, snapshot.byAssetId.getValue("expiry").expiryStatus)
        assertEquals(0L, snapshot.byAssetId.getValue("expiry").warrantyDaysRemaining)
        assertEquals(1L, snapshot.byAssetId.getValue("tomorrow").expiryDaysRemaining)
        assertEquals(0L, snapshot.byAssetId.getValue("tomorrow").warrantyDaysRemaining)
    }

    @Test
    fun `next change snapshot selects the nearest expiry or warranty countdown boundary`() {
        val expiryOnly = DashboardStatusProjector.project(
            items = listOf(item("expiry", expiry = today)),
            nowMillis = nowMillis,
            zoneId = zone,
            warrantyExpiringThresholdDays = 30
        )
        val warrantyOnly = DashboardStatusProjector.project(
            items = listOf(item("warranty", warranty = nowMillis + TimeUnit.DAYS.toMillis(5))),
            nowMillis = nowMillis,
            zoneId = zone,
            warrantyExpiringThresholdDays = 30
        )

        assertEquals(AssetStatusProjector.nextExpiryChangeMillis(today, zone), expiryOnly.nextChangeAtMillis)
        assertEquals(nowMillis + 1L, warrantyOnly.nextChangeAtMillis)
    }

    @Test
    fun `same timestamp evaluates local expiry dates consistently under timezone changes`() {
        val instantAtUtcEvening = today.atTime(20, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val items = listOf(item("tz-item", expiry = today, warranty = instantAtUtcEvening + 1_000L))

        val utcSnapshot = DashboardStatusProjector.project(items, instantAtUtcEvening, ZoneId.of("UTC"), 30)
        val dhakaSnapshot = DashboardStatusProjector.project(items, instantAtUtcEvening, ZoneId.of("Asia/Dhaka"), 30)

        assertEquals(today, utcSnapshot.today)
        assertEquals(today.plusDays(1), dhakaSnapshot.today)
        assertEquals(ExpiryStatus.EXPIRING_TODAY, utcSnapshot.byAssetId.getValue("tz-item").expiryStatus)
        assertEquals(0L, utcSnapshot.byAssetId.getValue("tz-item").expiryDaysRemaining)
        assertEquals(ExpiryStatus.EXPIRED, dhakaSnapshot.byAssetId.getValue("tz-item").expiryStatus)
        assertEquals(-1L, dhakaSnapshot.byAssetId.getValue("tz-item").expiryDaysRemaining)
        assertEquals(utcSnapshot.byAssetId.getValue("tz-item").warrantyDaysRemaining, dhakaSnapshot.byAssetId.getValue("tz-item").warrantyDaysRemaining)
    }

    @Test
    fun `post-expiry warranty boundary advances daily and combined item picks earliest boundary`() {
        val expiredJustNow = nowMillis
        val postExpirySnapshot = DashboardStatusProjector.project(
            items = listOf(item("post-expiry", warranty = expiredJustNow)),
            nowMillis = nowMillis + 1L,
            zoneId = zone,
            warrantyExpiringThresholdDays = 30
        )
        val expectedPostExpiryBoundary = expiredJustNow + TimeUnit.DAYS.toMillis(1) + 1L
        assertEquals(expectedPostExpiryBoundary, postExpirySnapshot.nextChangeAtMillis)

        val soonWarrantyExpiry = nowMillis + 500L
        val combinedSnapshot = DashboardStatusProjector.project(
            items = listOf(item("combined", expiry = today, warranty = soonWarrantyExpiry)),
            nowMillis = nowMillis,
            zoneId = zone,
            warrantyExpiringThresholdDays = 30
        )
        assertEquals(soonWarrantyExpiry + 1L, combinedSnapshot.nextChangeAtMillis)
    }

    @Test
    fun `overview attention display prioritizes whichever status needs attention on mixed items`() {
        val safeExpiryExpiredWarranty = AssetStatusProjector.project(
            expiryDateEpochDay = today.plusDays(60).toEpochDay(),
            warrantyExpiryMillis = nowMillis - 1L,
            today = today,
            nowMillis = nowMillis
        )
        val expiringExpiryExpiredWarranty = AssetStatusProjector.project(
            expiryDateEpochDay = today.plusDays(2).toEpochDay(),
            warrantyExpiryMillis = nowMillis - 1L,
            today = today,
            nowMillis = nowMillis
        )
        val safeExpiryOnly = AssetStatusProjector.project(
            expiryDateEpochDay = today.plusDays(60).toEpochDay(),
            warrantyExpiryMillis = null,
            today = today,
            nowMillis = nowMillis
        )

        assertEquals(
            AttentionDisplayKind.WARRANTY,
            safeExpiryExpiredWarranty.attentionDisplayKind(hasExpiryDate = true, hasWarrantyDate = true)
        )
        assertEquals(
            AttentionDisplayKind.EXPIRY,
            expiringExpiryExpiredWarranty.attentionDisplayKind(hasExpiryDate = true, hasWarrantyDate = true)
        )
        assertEquals(
            AttentionDisplayKind.EXPIRY,
            safeExpiryOnly.attentionDisplayKind(hasExpiryDate = true, hasWarrantyDate = false)
        )
    }
}
