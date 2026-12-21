package com.example.ui.dashboard

import com.example.data.db.AssetWithDocuments
import com.example.domain.model.AssetStatusProjection
import com.example.domain.model.AssetStatusProjector
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.WarrantyStatus
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Collections

data class DashboardStatusSnapshot(
    val byAssetId: Map<String, AssetStatusProjection>,
    val nowMillis: Long,
    val today: LocalDate,
    val nextChangeAtMillis: Long?
) {
    companion object {
        val EMPTY = DashboardStatusSnapshot(emptyMap(), 0L, LocalDate.ofEpochDay(0), null)
    }
}

object DashboardStatusProjector {
    fun project(
        items: List<AssetWithDocuments>,
        nowMillis: Long,
        zoneId: ZoneId,
        warrantyExpiringThresholdDays: Int
    ): DashboardStatusSnapshot {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
        val statuses = LinkedHashMap<String, AssetStatusProjection>(items.size)
        var nextChangeAtMillis: Long? = null
        var nextExpiryBoundaryAtMillis: Long? = null

        for (item in items) {
            val asset = item.asset
            val status = AssetStatusProjector.project(
                expiryDateEpochDay = asset.expiryDateEpochDay,
                warrantyExpiryMillis = asset.warrantyExpiryMillis,
                today = today,
                nowMillis = nowMillis,
                warrantyExpiringThresholdDays = warrantyExpiringThresholdDays
            )
            statuses[asset.id] = status

            val expiryBoundary = if (asset.expiryDateEpochDay != null) {
                nextExpiryBoundaryAtMillis ?: AssetStatusProjector.nextExpiryChangeMillis(today, zoneId)
            } else null
            if (expiryBoundary != null) {
                nextExpiryBoundaryAtMillis = expiryBoundary
            }
            val warrantyBoundary = if (asset.warrantyExpiryMillis != null) {
                AssetStatusProjector.nextWarrantyChangeMillis(
                    asset.warrantyExpiryMillis,
                    status.warrantyDaysRemaining!!,
                    nowMillis
                )
            } else null
            if (expiryBoundary != null && (nextChangeAtMillis == null || expiryBoundary < nextChangeAtMillis)) {
                nextChangeAtMillis = expiryBoundary
            }
            if (warrantyBoundary != null && (nextChangeAtMillis == null || warrantyBoundary < nextChangeAtMillis)) {
                nextChangeAtMillis = warrantyBoundary
            }
        }

        return DashboardStatusSnapshot(
            Collections.unmodifiableMap(statuses),
            nowMillis,
            today,
            nextChangeAtMillis
        )
    }
}

fun ExpiryStatus.isExpiringSoon(): Boolean =
    this == ExpiryStatus.EXPIRING_TODAY ||
        this == ExpiryStatus.EXPIRING_TOMORROW ||
        this == ExpiryStatus.EXPIRING_SOON

fun AssetStatusProjection.matches(filter: WarrantyFilter): Boolean = when (filter) {
    WarrantyFilter.ALL -> true
    WarrantyFilter.ACTIVE -> expiryStatus == ExpiryStatus.SAFE
    WarrantyFilter.EXPIRING -> expiryStatus.isExpiringSoon()
    WarrantyFilter.EXPIRED -> expiryStatus == ExpiryStatus.EXPIRED
    WarrantyFilter.WARRANTY -> warrantyStatus != WarrantyStatus.NONE
}

fun AssetStatusProjection.matchesExpiryFilter(filter: WarrantyFilter): Boolean = when (filter) {
    WarrantyFilter.ALL -> expiryStatus != ExpiryStatus.NONE
    WarrantyFilter.ACTIVE -> expiryStatus == ExpiryStatus.SAFE
    WarrantyFilter.EXPIRING -> expiryStatus.isExpiringSoon()
    WarrantyFilter.EXPIRED -> expiryStatus == ExpiryStatus.EXPIRED
    WarrantyFilter.WARRANTY -> false
}

fun AssetStatusProjection.matchesWarrantyFilter(filter: WarrantyFilter): Boolean = when (filter) {
    WarrantyFilter.ALL -> warrantyStatus != WarrantyStatus.NONE
    WarrantyFilter.ACTIVE -> warrantyStatus == WarrantyStatus.ACTIVE
    WarrantyFilter.EXPIRING -> warrantyStatus == WarrantyStatus.EXPIRING_SOON
    WarrantyFilter.EXPIRED -> warrantyStatus == WarrantyStatus.EXPIRED
    WarrantyFilter.WARRANTY -> warrantyStatus != WarrantyStatus.NONE
}

enum class AttentionDisplayKind {
    EXPIRY,
    WARRANTY,
    CATEGORY
}

private fun ExpiryStatus.needsAttention(): Boolean =
    this == ExpiryStatus.EXPIRING_TODAY ||
        this == ExpiryStatus.EXPIRING_TOMORROW ||
        this == ExpiryStatus.EXPIRING_SOON ||
        this == ExpiryStatus.EXPIRED

private fun WarrantyStatus.needsAttention(): Boolean =
    this == WarrantyStatus.EXPIRING_SOON ||
        this == WarrantyStatus.EXPIRED

fun AssetStatusProjection.needsDashboardAttention(): Boolean =
    expiryStatus.needsAttention() || warrantyStatus.needsAttention()

fun AssetStatusProjection.attentionDisplayKind(
    hasExpiryDate: Boolean,
    hasWarrantyDate: Boolean
): AttentionDisplayKind = when {
    hasExpiryDate && expiryStatus.needsAttention() -> AttentionDisplayKind.EXPIRY
    hasWarrantyDate && warrantyStatus.needsAttention() -> AttentionDisplayKind.WARRANTY
    hasExpiryDate -> AttentionDisplayKind.EXPIRY
    hasWarrantyDate -> AttentionDisplayKind.WARRANTY
    else -> AttentionDisplayKind.CATEGORY
}

internal fun calculateDashboardMetrics(
    items: List<AssetWithDocuments>,
    statusSnapshot: DashboardStatusSnapshot
): InventoryMetrics {
    var active = 0
    var expiring = 0
    var expired = 0
    var warranties = 0
    var documentCount = 0
    val currencyCounts = mutableMapOf<String, Int>()

    for (item in items) {
        documentCount += item.documents.size
        val status = statusSnapshot.byAssetId.getValue(item.asset.id)
        if (status.matches(WarrantyFilter.ACTIVE)) active++
        if (status.matches(WarrantyFilter.EXPIRING)) expiring++
        if (status.matches(WarrantyFilter.EXPIRED)) expired++
        if (status.matches(WarrantyFilter.WARRANTY)) warranties++
        if (item.asset.purchasePrice != null) {
            val currency = item.asset.currencyCode.uppercase()
            currencyCounts[currency] = (currencyCounts[currency] ?: 0) + 1
        }
    }

    val primaryCurrency = currencyCounts.maxByOrNull { it.value }?.key ?: "BDT"
    val totalPrimaryValue = items
        .filter { it.asset.currencyCode.equals(primaryCurrency, ignoreCase = true) }
        .sumOf { it.asset.purchasePrice ?: 0.0 }

    return InventoryMetrics(
        totalAssets = items.size,
        totalDocuments = documentCount,
        activeWarranties = active,
        expiringSoonCount = expiring,
        expiredCount = expired,
        warrantyCount = warranties,
        totalValuePrimary = totalPrimaryValue,
        primaryCurrency = primaryCurrency
    )
}

enum class DateEventKind {
    EXPIRY,
    WARRANTY
}

enum class DatesEventFilter {
    ALL,
    EXPIRY,
    WARRANTY,
    UPCOMING,
    EXPIRED
}

enum class AgendaBucket {
    TODAY,
    TOMORROW,
    THIS_WEEK,
    LATER_THIS_MONTH,
    NEXT_MONTH,
    LATER,
    EXPIRED
}

data class DatesEventItem(
    val assetWithDocs: AssetWithDocuments,
    val kind: DateEventKind,
    val eventDate: LocalDate,
    val statusProjection: AssetStatusProjection,
    val isExpired: Boolean,
    val isExpiringSoon: Boolean
)

data class DatesDaySummary(
    val date: LocalDate,
    val hasExpiry: Boolean,
    val hasExpiredExpiry: Boolean,
    val hasWarranty: Boolean,
    val hasExpiredWarranty: Boolean,
    val totalCount: Int
)

data class DatesSummaryCounts(
    val upcomingExpiries: Int = 0,
    val expiredItems: Int = 0,
    val warrantyEvents: Int = 0
)

data class DatesAgendaSection(
    val bucket: AgendaBucket,
    val events: List<DatesEventItem>
)

object DatesAgendaProjector {
    fun buildEvents(
        items: List<AssetWithDocuments>,
        statusSnapshot: DashboardStatusSnapshot,
        zoneId: ZoneId
    ): List<DatesEventItem> {
        val out = ArrayList<DatesEventItem>(items.size)
        for (item in items) {
            val asset = item.asset
            val projection = statusSnapshot.byAssetId[asset.id] ?: continue
            asset.expiryDateEpochDay?.let { epochDay ->
                out += DatesEventItem(
                    assetWithDocs = item,
                    kind = DateEventKind.EXPIRY,
                    eventDate = LocalDate.ofEpochDay(epochDay),
                    statusProjection = projection,
                    isExpired = projection.expiryStatus == ExpiryStatus.EXPIRED,
                    isExpiringSoon = projection.expiryStatus.isExpiringSoon()
                )
            }
            asset.warrantyExpiryMillis?.let { millis ->
                val date = Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDate()
                out += DatesEventItem(
                    assetWithDocs = item,
                    kind = DateEventKind.WARRANTY,
                    eventDate = date,
                    statusProjection = projection,
                    isExpired = projection.warrantyStatus == WarrantyStatus.EXPIRED,
                    isExpiringSoon = projection.warrantyStatus == WarrantyStatus.EXPIRING_SOON
                )
            }
        }
        return out
    }

    fun summarizeCounts(
        items: List<AssetWithDocuments>,
        events: List<DatesEventItem>,
        statusSnapshot: DashboardStatusSnapshot
    ): DatesSummaryCounts {
        val upcomingExpiries = events.count { it.kind == DateEventKind.EXPIRY && !it.isExpired }
        val expiredItems = items.count { item ->
            statusSnapshot.byAssetId[item.asset.id]?.matches(WarrantyFilter.EXPIRED) == true
        }
        val warrantyEvents = events.count { it.kind == DateEventKind.WARRANTY }
        return DatesSummaryCounts(
            upcomingExpiries = upcomingExpiries,
            expiredItems = expiredItems,
            warrantyEvents = warrantyEvents
        )
    }

    fun filterEvents(
        events: List<DatesEventItem>,
        filter: DatesEventFilter
    ): List<DatesEventItem> = when (filter) {
        DatesEventFilter.ALL -> events
        DatesEventFilter.EXPIRY -> events.filter { it.kind == DateEventKind.EXPIRY }
        DatesEventFilter.WARRANTY -> events.filter { it.kind == DateEventKind.WARRANTY }
        DatesEventFilter.UPCOMING -> events.filter { !it.isExpired }
        DatesEventFilter.EXPIRED -> events.filter { it.isExpired }
    }

    fun buildDaySummaries(events: List<DatesEventItem>): Map<LocalDate, DatesDaySummary> {
        if (events.isEmpty()) return emptyMap()
        val grouped = events.groupBy { it.eventDate }
        val map = LinkedHashMap<LocalDate, DatesDaySummary>(grouped.size)
        for ((date, dayEvents) in grouped) {
            map[date] = DatesDaySummary(
                date = date,
                hasExpiry = dayEvents.any { it.kind == DateEventKind.EXPIRY },
                hasExpiredExpiry = dayEvents.any { it.kind == DateEventKind.EXPIRY && it.isExpired },
                hasWarranty = dayEvents.any { it.kind == DateEventKind.WARRANTY },
                hasExpiredWarranty = dayEvents.any { it.kind == DateEventKind.WARRANTY && it.isExpired },
                totalCount = dayEvents.size
            )
        }
        return map
    }

    fun eventsForDate(
        events: List<DatesEventItem>,
        date: LocalDate
    ): List<DatesEventItem> = events
        .filter { it.eventDate == date }
        .sortedWith(compareBy({ it.kind.ordinal }, { it.assetWithDocs.asset.name.lowercase() }))

    fun buildAgendaSections(
        events: List<DatesEventItem>,
        today: LocalDate
    ): List<DatesAgendaSection> {
        if (events.isEmpty()) return emptyList()
        val tomorrow = today.plusDays(1)
        val weekEnd = today.plusDays(6)
        val thisMonth = YearMonth.from(today)
        val nextMonth = thisMonth.plusMonths(1)

        val bucketed = LinkedHashMap<AgendaBucket, MutableList<DatesEventItem>>()
        for (bucket in AgendaBucket.entries) {
            bucketed[bucket] = mutableListOf()
        }

        val upcoming = events
            .filter { !it.isExpired }
            .sortedWith(compareBy({ it.eventDate }, { it.kind.ordinal }, { it.assetWithDocs.asset.name.lowercase() }))
        for (event in upcoming) {
            val date = event.eventDate
            val bucket = when {
                !date.isAfter(today) -> AgendaBucket.TODAY
                date == tomorrow -> AgendaBucket.TOMORROW
                !date.isAfter(weekEnd) -> AgendaBucket.THIS_WEEK
                YearMonth.from(date) == thisMonth -> AgendaBucket.LATER_THIS_MONTH
                YearMonth.from(date) == nextMonth -> AgendaBucket.NEXT_MONTH
                else -> AgendaBucket.LATER
            }
            bucketed.getValue(bucket).add(event)
        }

        val expired = events
            .filter { it.isExpired }
            .sortedWith(compareByDescending<DatesEventItem> { it.eventDate }.thenBy { it.kind.ordinal }.thenBy { it.assetWithDocs.asset.name.lowercase() })
        if (expired.isNotEmpty()) {
            bucketed.getValue(AgendaBucket.EXPIRED).addAll(expired)
        }

        return bucketed.entries
            .filter { it.value.isNotEmpty() }
            .map { DatesAgendaSection(bucket = it.key, events = it.value) }
    }
}
