package com.dialbird.app.tvhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Inexact background receiver triggered when published Android TV Home live sports cards expire,
 * removing stale event cards from the Leanback channel row without keeping the app open.
 */
class TvHomeLiveExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action != ACTION_PRUNE_EXPIRED_LIVE) return
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                TvHomeChannelPublisher.pruneExpiredLivePrograms(appCtx)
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
