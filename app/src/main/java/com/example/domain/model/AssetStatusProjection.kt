package com.example.domain.model

import java.time.LocalDate
import java.time.ZoneId

/** Date and warranty labels calculated from one shared dashboard clock snapshot. */
data class AssetStatusProjection(
    val expiryStatus: ExpiryStatus,
    val expiryDaysRemaining: Long?,
    val warrantyStatus: WarrantyStatus,
    val warrantyDaysRemaining: Long?
)

object AssetStatusProjector {
    private const val DAY_MILLIS = 24L * 60L * 60L * 1000L

    fun project(
        expiryDateEpochDay: Long?,
        warrantyExpiryMillis: Long?,
        today: LocalDate,
        nowMillis: Long,
        expiringSoonDays: Int = 7,
        warrantyExpiringThresholdDays: Int = 30
    ): AssetStatusProjection {
        val expiryDays = KeepwiseFormatters.daysUntilExpiry(expiryDateEpochDay, today)
        val warrantyDays = warrantyExpiryMillis?.let { KeepwiseFormatters.daysUntil(it, nowMillis) }
        return AssetStatusProjection(
            expiryStatus = KeepwiseFormatters.expiryStatusFromDays(
                days = expiryDays,
                expiringSoonDays = expiringSoonDays
            ),
            expiryDaysRemaining = expiryDays,
            warrantyStatus = KeepwiseFormatters.warrantyStatusFromDays(
                daysLeft = warrantyDays,
                expiringThresholdDays = warrantyExpiringThresholdDays
            ),
            warrantyDaysRemaining = warrantyDays
        )
    }

    /** Next instant when a warranty countdown/status can change, using existing 24-hour semantics. */
    fun nextWarrantyChangeMillis(
        warrantyExpiryMillis: Long,
        daysRemaining: Long,
        nowMillis: Long
    ): Long {
        val boundary = warrantyExpiryMillis - daysRemaining * DAY_MILLIS + 1L
        return boundary.coerceAtLeast(nowMillis + 1L)
    }

    fun nextExpiryChangeMillis(today: LocalDate, zoneId: ZoneId): Long =
        today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
}
