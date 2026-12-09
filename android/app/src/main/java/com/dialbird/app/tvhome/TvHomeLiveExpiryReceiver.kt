package com.dialbird.app.tvhome

import com.dialbird.app.data.config.runSuspendCatching
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Inexact background receiver triggered when published Android TV Home live sports cards expire,
 * removing stale event cards from the Leanback channel row without keeping the app open.
 *
 * Also listens for `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`: AlarmManager alarms do not survive a
 * reboot, so the persisted expiry map is re-read, past-due cards are removed immediately and the
 * next pending expiry is re-armed. On those triggers the poster file-naming migration is also run
 * so legacy (unsalted) poster files are purged without waiting for the next UI sync.
 */
class TvHomeLiveExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action
        val isRearm = TvHomeLiveExpiryPolicy.isRearmAction(action)
        if (action != ACTION_PRUNE_EXPIRED_LIVE && !isRearm) return
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                // Removes every past-due card from the persisted map and re-arms the alarm for the
                // earliest remaining expiry (or cancels it when nothing is left).
                TvHomeChannelPublisher.pruneExpiredLivePrograms(appCtx)
                if (isRearm) {
                    val rekeyed = runCatching { TvHomeChannelPublisher.ensurePosterNamingMigrated(appCtx) }
                        .getOrDefault(false)
                    if (rekeyed) {
                        // Legacy poster files were purged: re-point published channel cards at
                        // freshly keyed posters instead of waiting for the next UI sync.
                        runSuspendCatching {
                            val publishedIds = TvHomeChannelPublisher.queryPublishedChannelIds(appCtx)
                            if (publishedIds.isNotEmpty()) {
                                val channels = DialbirdDatabase.getInstance(appCtx)
                                    .channelDao()
                                    .getByIds(publishedIds.toList())
                                TvHomeChannelPublisher.refreshPublishedPosterArt(appCtx, channels)
                            }
                        }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Non-fatal: next foreground/worker sync reconciles the channel rows.
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_PRUNE_EXPIRED_LIVE = "com.dialbird.app.action.PRUNE_TV_HOME_LIVE"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
