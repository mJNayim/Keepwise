package com.example.worker

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.db.NotificationDispatchDao
import com.example.data.db.NotificationDispatchEntity
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * Unified notification delivery policy shared across product expiry and warranty schedulers,
 * reconciliation workers, and execution workers.
 *
 * Policy invariants:
 * - Normal reminder delivery targets 09:00 AM in the device's current local timezone.
 * - No notification is ever posted before 09:00 AM or at/after 21:00 PM local time.
 * - Reconciliation never posts notifications directly (never at night, never unexpectedly at 15:00/20:00).
 * - If a reminder for today misses or becomes due after 09:00 AM, recovery targets the next
 *   permitted 09:00 AM window (tomorrow 09:00 AM, bounded to +1 day so historical reminders never replay).
 */
object NotificationDeliveryPolicy {
    const val TARGET_HOUR = 9
    const val TARGET_MINUTE = 0
    const val EVENING_CUTOFF_HOUR = 21

    fun getDeliveryDayTag(deliveryEpochDay: Long): String = "keepwise_delivery_day_$deliveryEpochDay"

    fun hasActiveWorkForDay(
        context: Context,
        uniqueWorkName: String,
        deliveryEpochDay: Long
    ): Boolean {
        return try {
            val infos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(uniqueWorkName)
                .get()
            val expectedTag = getDeliveryDayTag(deliveryEpochDay)
            infos.any { info ->
                (info.state == WorkInfo.State.ENQUEUED ||
                    info.state == WorkInfo.State.RUNNING ||
                    info.state == WorkInfo.State.BLOCKED) &&
                    info.tags.contains(expectedTag)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun hasPendingFutureWorkForDay(
        context: Context,
        uniqueWorkName: String,
        deliveryEpochDay: Long
    ): Boolean {
        return try {
            val infos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(uniqueWorkName)
                .get()
            val expectedTag = getDeliveryDayTag(deliveryEpochDay)
            infos.any { info ->
                (info.state == WorkInfo.State.ENQUEUED ||
                    info.state == WorkInfo.State.BLOCKED) &&
                    info.tags.contains(expectedTag)
            }
        } catch (_: Exception) {
            false
        }
    }

    data class SchedulePlan(
        val triggerEpochDay: Long,
        val scheduledDeliveryEpochDay: Long,
        val targetDateTime: ZonedDateTime,
        val delayMillis: Long
    )

    sealed interface WorkerWindowDecision {
        data object DeliverNow : WorkerWindowDecision
        data class DeferUntil(
            val scheduledDeliveryEpochDay: Long,
            val delayMillis: Long
        ) : WorkerWindowDecision
        data object MarkMissedAndSkip : WorkerWindowDecision
    }

    sealed interface ReconciliationDecision {
        data class Schedule(val plan: SchedulePlan) : ReconciliationDecision
        data object KeepExisting : ReconciliationDecision
        data object MarkMissedAndCancel : ReconciliationDecision
        data object CancelOnly : ReconciliationDecision
    }

    /**
     * Computes a WorkManager schedule targeting 09:00 AM local time.
     *
     * - Historical days (`triggerEpochDay < today`): returns null (never replayed).
     * - Future days (`triggerEpochDay > today`): schedules 09:00 AM on `triggerEpochDay`.
     * - Today before 09:00 AM: schedules 09:00 AM today.
     * - Today at/after 09:00 AM (e.g., added/edited at 15:00, 21:30, or 23:00): schedules
     *   the next permitted 09:00 AM window (tomorrow 09:00 AM) with `scheduledDeliveryEpochDay = today + 1`.
     */
    fun computeSchedulePlan(
        now: ZonedDateTime,
        triggerEpochDay: Long
    ): SchedulePlan? {
        val todayEpochDay = now.toLocalDate().toEpochDay()
        if (triggerEpochDay < todayEpochDay) {
            return null
        }

        val todayAt0900 = now.toLocalDate().atTime(TARGET_HOUR, TARGET_MINUTE).atZone(now.zone)
        val deliveryEpochDay = if (triggerEpochDay == todayEpochDay && !now.isBefore(todayAt0900)) {
            todayEpochDay + 1L
        } else {
            triggerEpochDay
        }

        val targetDateTime = LocalDate.ofEpochDay(deliveryEpochDay)
            .atTime(TARGET_HOUR, TARGET_MINUTE)
            .atZone(now.zone)
        val delayMillis = maxOf(0L, Duration.between(now, targetDateTime).toMillis())

        return SchedulePlan(
            triggerEpochDay = triggerEpochDay,
            scheduledDeliveryEpochDay = deliveryEpochDay,
            targetDateTime = targetDateTime,
            delayMillis = delayMillis
        )
    }

    /**
     * Evaluates whether a running worker (including WorkManager retries) is inside the
     * permitted [09:00, 21:00) local delivery window for [scheduledDeliveryEpochDay].
     */
    fun evaluateWorkerExecutionWindow(
        now: ZonedDateTime,
        triggerEpochDay: Long,
        scheduledDeliveryEpochDay: Long = triggerEpochDay
    ): WorkerWindowDecision {
        // Bounded recovery: never allow delivery more than 1 day after logical trigger day
        if (scheduledDeliveryEpochDay < triggerEpochDay || scheduledDeliveryEpochDay > triggerEpochDay + 1L) {
            return WorkerWindowDecision.MarkMissedAndSkip
        }

        val todayEpochDay = now.toLocalDate().toEpochDay()
        if (todayEpochDay > scheduledDeliveryEpochDay) {
            return WorkerWindowDecision.MarkMissedAndSkip
        }

        val targetDateTime = LocalDate.ofEpochDay(scheduledDeliveryEpochDay)
            .atTime(TARGET_HOUR, TARGET_MINUTE)
            .atZone(now.zone)

        if (todayEpochDay < scheduledDeliveryEpochDay || now.isBefore(targetDateTime)) {
            val delayMillis = maxOf(1_000L, Duration.between(now, targetDateTime).toMillis())
            return WorkerWindowDecision.DeferUntil(
                scheduledDeliveryEpochDay = scheduledDeliveryEpochDay,
                delayMillis = delayMillis
            )
        }

        if (now.hour >= EVENING_CUTOFF_HOUR) {
            // Original day missed past 21:00 -> defer once to tomorrow 09:00; if already on +1 recovery day -> MISSED
            return if (scheduledDeliveryEpochDay == triggerEpochDay) {
                val nextDay = triggerEpochDay + 1L
                val nextTarget = LocalDate.ofEpochDay(nextDay)
                    .atTime(TARGET_HOUR, TARGET_MINUTE)
                    .atZone(now.zone)
                val delayMillis = maxOf(1_000L, Duration.between(now, nextTarget).toMillis())
                WorkerWindowDecision.DeferUntil(
                    scheduledDeliveryEpochDay = nextDay,
                    delayMillis = delayMillis
                )
            } else {
                WorkerWindowDecision.MarkMissedAndSkip
            }
        }

        return WorkerWindowDecision.DeliverNow
    }

    /**
     * Evaluates reconciliation action without ever permitting direct notification posting.
     */
    fun evaluateReconciliationAction(
        now: ZonedDateTime,
        triggerEpochDay: Long,
        existingStatus: String?,
        hasActiveWorkForToday: Boolean
    ): ReconciliationDecision {
        if (existingStatus == "DELIVERED" || existingStatus == "MISSED" || existingStatus == "CAP_EXCEEDED") {
            return ReconciliationDecision.CancelOnly
        }

        val todayEpochDay = now.toLocalDate().toEpochDay()
        if (triggerEpochDay < todayEpochDay - 1L) {
            return ReconciliationDecision.MarkMissedAndCancel
        }

        val todayAt0900 = now.toLocalDate().atTime(TARGET_HOUR, TARGET_MINUTE).atZone(now.zone)

        // Yesterday's reminder: preserve/re-align ONLY if an explicit +1 recovery job is already active for today
        if (triggerEpochDay == todayEpochDay - 1L) {
            if (!hasActiveWorkForToday) {
                return ReconciliationDecision.MarkMissedAndCancel
            }
            return when {
                now.isBefore(todayAt0900) -> {
                    val delayMillis = maxOf(0L, Duration.between(now, todayAt0900).toMillis())
                    ReconciliationDecision.Schedule(
                        SchedulePlan(
                            triggerEpochDay = triggerEpochDay,
                            scheduledDeliveryEpochDay = todayEpochDay,
                            targetDateTime = todayAt0900,
                            delayMillis = delayMillis
                        )
                    )
                }
                now.hour == TARGET_HOUR -> ReconciliationDecision.KeepExisting
                else -> ReconciliationDecision.MarkMissedAndCancel
            }
        }

        // Today's reminder: keep active 09:00 work during the 09:00 hour; otherwise schedule next 09:00 window
        if (triggerEpochDay == todayEpochDay && !now.isBefore(todayAt0900)) {
            if (now.hour == TARGET_HOUR && hasActiveWorkForToday) {
                return ReconciliationDecision.KeepExisting
            }
        }

        val plan = computeSchedulePlan(now, triggerEpochDay)
            ?: return ReconciliationDecision.MarkMissedAndCancel
        return ReconciliationDecision.Schedule(plan)
    }

    /**
     * Marks an unposted dispatch record as MISSED when its delivery window has expired, without
     * overwriting finalized DELIVERED, MISSED, or CAP_EXCEEDED statuses.
     */
    suspend fun markMissedIfUnfinalized(
        dispatchDao: NotificationDispatchDao,
        itemId: String,
        stageKey: String,
        triggerEpochDay: Long,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val existing = dispatchDao.getDispatch(itemId, stageKey, triggerEpochDay)
        if (existing == null) {
            dispatchDao.upsertDispatch(
                NotificationDispatchEntity(
                    itemId = itemId,
                    stage = stageKey,
                    triggerEpochDay = triggerEpochDay,
                    status = "MISSED",
                    lastAttemptAtMillis = nowMillis,
                    deliveredAtMillis = null,
                    dispatchedAtMillis = nowMillis
                )
            )
        } else if (existing.status != "DELIVERED" &&
            existing.status != "MISSED" &&
            existing.status != "CAP_EXCEEDED"
        ) {
            dispatchDao.upsertDispatch(
                existing.copy(
                    status = "MISSED",
                    lastAttemptAtMillis = nowMillis
                )
            )
        }
    }
}
