package com.dialbird.app.tvhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Inexact background receiver triggered when published Android TV Home live sports cards expire,
 * removing stale event cards from the Leanback channel row without keeping the app open.
 *
 * Also listens for `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` to re-arm expiry alarms and complete
 * poster naming migration. All DB/TvProvider/network work is offloaded to expedited unique
 * [TvHomeSyncWorker] jobs (`P0-12`) so the receiver returns immediately with zero ANR risk.
 */
class TvHomeLiveExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action
        val isRearm = TvHomeLiveExpiryPolicy.isRearmAction(action)
        if (action != ACTION_PRUNE_EXPIRED_LIVE && !isRearm) return
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        TvHomeSyncWorker.enqueueLiveExpiry(appCtx, isRearm = isRearm)
    }

    companion object {
        const val ACTION_PRUNE_EXPIRED_LIVE = "com.dialbird.app.action.PRUNE_TV_HOME_LIVE"
    }
}

/**
 * Pure decision logic for TV Home live-card expiry: which persisted cards are past due and when the
 * next (inexact) prune alarm should fire for the rest.
 */
internal object TvHomeLiveExpiryPolicy {
    /** Minimum delay before a re-armed alarm fires, so boot/update bursts don't spin the receiver. */
    const val MIN_RESCHEDULE_DELAY_MS = 60_000L

    private const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    private const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"

    data class Plan(
        /** Provider ids whose expiry time is at or before now: remove these cards now. */
        val expired: Set<String>,
        /** Entries still pending, to be persisted again. */
        val remaining: Map<String, Long>,
        /** When the next prune alarm should fire, or null to cancel any pending alarm. */
        val nextTriggerAtMs: Long?,
    )

    data class PruneResult(val remaining: Map<String, Long>, val deleted: Int)

    // A null snapshot means the provider did not answer. Only a successful query can
    // establish that an expired row is already absent. Failed duplicates also need a retry.
    fun prune(
        stored: Map<String, Long>,
        plan: Plan,
        snapshot: Map<String, List<Long>>?,
        delete: (Long) -> Boolean,
    ): PruneResult {
        if (snapshot == null) return PruneResult(stored, 0)
        val remaining = plan.remaining.toMutableMap()
        var deleted = 0
        for (id in plan.expired) {
            for (rowId in snapshot[id].orEmpty()) {
                if (delete(rowId)) deleted++ else remaining[id] = stored.getValue(id)
            }
        }
        return PruneResult(remaining, deleted)
    }

    fun isRearmAction(action: String?): Boolean =
        action == ACTION_BOOT_COMPLETED || action == ACTION_MY_PACKAGE_REPLACED

    fun expiredIds(expiryByProviderId: Map<String, Long>, nowMs: Long): Set<String> =
        expiryByProviderId.filterValues { it <= nowMs }.keys

    fun nextTriggerAt(expiries: Map<String, Long>, nowMs: Long): Long? =
        expiries.values.minOrNull()?.let { maxOf(it, nowMs + MIN_RESCHEDULE_DELAY_MS) }

    fun plan(stored: Map<String, Long>, nowMs: Long): Plan {
        val expired = expiredIds(stored, nowMs)
        val remaining = stored.filterKeys { it !in expired }
        return Plan(expired = expired, remaining = remaining, nextTriggerAtMs = nextTriggerAt(remaining, nowMs))
    }
}
