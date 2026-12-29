package com.dialbird.app.store

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TileSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The server calls that [JellyfinLiveTuner] needs. */
internal interface JellyfinLiveServer {
    /** Opens a tuner. [onOpened] receives the id that closes it, also when the call then fails. */
    suspend fun open(
        config: JellyfinConfig,
        itemId: String,
        forceTranscode: Boolean,
        onOpened: (String) -> Unit,
    ): JellyfinPlaybackPlan

    /** False when the server may still hold the tuner. */
    suspend fun close(config: JellyfinConfig, liveStreamId: String): Boolean
    suspend fun stopTranscode(config: JellyfinConfig, playSessionId: String)
}

/**
 * Opens a Jellyfin tuner when a player slot starts one of its channels, and closes it once that slot plays something
 * else or nothing. The server holds a tuner until it is told to close it, and may have only one.
 *
 * Everything runs in a scope of its own, because a tuner must also be closed when the player or the screen that
 * asked for it is gone. The opening call is never cancelled: its reply has the id that closes the tuner.
 */
internal class JellyfinLiveTuner(
    private val slots: StateFlow<Map<Int, PlayerSlotState>>,
    private val server: JellyfinLiveServer,
    private val prefs: PreferencesStore,
    private val config: () -> JellyfinConfig,
    private val requestFor: (JellyfinPlaybackPlan) -> ResolvedPlaybackRequest,
    private val nowMs: () -> Long,
    /** Runs one thing at a time. The state below is only used on it. */
    private val serial: CoroutineDispatcher,
) {
    private class Tuner(val slotId: Int, val channelId: String, val config: JellyfinConfig) {
        var opening: Deferred<JellyfinPlaybackPlan>? = null
        var plan: JellyfinPlaybackPlan? = null
        val liveStreamIds = linkedSetOf<String>()
        var wasActive = false
        var expiry: Job? = null
        var closing: Job? = null
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + serial + exceptionHandler)
    private val tuners = ArrayList<Tuner>()
    private var slotObserver: Job? = null
    private var retryJob: Job? = null
    private val releasing = mutableSetOf<String>()

    /** The channel in each slot whose original stream failed to play. Its next attempt asks for a conversion. */
    private val failedDirect = HashMap<Int, String>()

    /** The channel in each slot that the server gave no stream for. Players read it on their own threads. */
    private val unopened = MutableStateFlow<Map<Int, String>>(emptyMap())

    /** True when [slotId] shows a channel that failed because the server did not open a tuner for it. */
    fun couldNotOpen(slotId: Int): Boolean = unopened.value[slotId].let { it != null && it == slots.value[slotId]?.channelId }

    /** Attaches the tuner to a request that is about to open in [slotId]. Other requests are returned unchanged. */
    fun prepare(slotId: Int, channelId: String, request: ResolvedPlaybackRequest): ResolvedPlaybackRequest {
        unopened.update { it - slotId }
        return if (request.url.startsWith(StreamUrlResolver.JELLYFIN_LIVE_SCHEME)) {
            request.copy(resolvePortalLinkSuspend = { open(slotId, channelId, request) })
        } else {
            request
        }
    }

    fun tiles(tiles: TilePlayback): TilePlayback = object : TilePlayback by tiles {
        override fun playStream(
            slot: TileSlot,
            channelId: String,
            request: ResolvedPlaybackRequest,
            isLive: Boolean,
            forcedFormat: StreamFormat,
        ) = tiles.playStream(slot, channelId, prepare(slot.slotIndex, channelId, request), isLive, forcedFormat)
    }

    private suspend fun open(slotId: Int, channelId: String, request: ResolvedPlaybackRequest): ResolvedPlaybackRequest {
        var tuner: Tuner? = null
        try {
            return withContext(serial) {
                if (slotObserver == null) slotObserver = scope.launch { slots.collect { review() } }
                review()
                if (failedDirect[slotId] != channelId) failedDirect.remove(slotId)
                val opened = Tuner(slotId, channelId, config())
                tuner = opened
                // Give back what is no longer needed first, because it may be the server's only tuner.
                val released = tuners
                    .filter { it.slotId == slotId || it.closing != null || (it.wasActive && it.expiry != null) }
                    .map(::close)
                tuners += opened
                withTimeoutOrNull(RELEASE_WAIT_MS) { (released + closeLeftovers()).joinAll() }
                ensureWanted(opened)
                val opening = scope.async {
                    server.open(
                        config = opened.config,
                        itemId = request.url.removePrefix(StreamUrlResolver.JELLYFIN_LIVE_SCHEME),
                        forceTranscode = slotId in failedDirect,
                        onOpened = { id -> remember(opened, id) },
                    ).also { opened.plan = it }
                }
                opened.opening = opening
                val plan = opening.await()
                ensureWanted(opened)
                review()
                requestFor(plan).copy(preferredEngine = request.preferredEngine)
            }
        } catch (failure: Throwable) {
            // Nobody received the stream: the caller has gone, or the reply cannot be played.
            tuner?.let { scope.launch { close(it) } }
            if (failure !is CancellationException) unopened.update { it + (slotId to channelId) }
            throw failure
        }
    }

    private fun ensureWanted(tuner: Tuner) {
        if (tuner.closing != null) throw CancellationException("Another channel took this player")
    }

    /** Compares the open tuners with what the slots play now. */
    private fun review() {
        val playing = slots.value
        for (tuner in tuners) {
            if (tuner.closing != null) continue
            val plan = tuner.plan
            val slot = playing[tuner.slotId]?.takeIf { it.channelId == tuner.channelId }
            // Before the reply arrives, a slot can still show an earlier attempt at the same channel.
            val active = slot != null && (slot.isConnecting || (plan != null && slot.status in PLAYING))
            if (active) {
                tuner.wasActive = true
                tuner.expiry?.cancel()
                tuner.expiry = null
            } else if (plan != null) {
                if (tuner.wasActive && slot?.status == SlotPlaybackStatus.ERROR && plan.playMethod != JellyfinPlayMethod.TRANSCODE) {
                    failedDirect[tuner.slotId] = tuner.channelId
                }
                if (tuner.expiry == null) {
                    tuner.expiry = scope.launch {
                        delay(if (tuner.wasActive) IDLE_GRACE_MS else START_LIMIT_MS)
                        close(tuner)
                    }
                }
            }
        }
    }

    /** Closes [tuner] once, with the account that opened it, and waits for its id if it is still opening. */
    private fun close(tuner: Tuner): Job = tuner.closing ?: scope.launch {
        try {
            tuner.expiry?.cancel()
            tuner.opening?.join()
            for (id in tuner.liveStreamIds) {
                val closed = runSuspendCatching { server.close(tuner.config, id) }.getOrDefault(false)
                if (closed) {
                    runSuspendCatching { forget { it.endsWith(" ${tuner.config.serverUrl} $id") } }
                } else {
                    scheduleRetry()
                }
            }
            tuner.plan?.takeIf { it.playMethod != JellyfinPlayMethod.DIRECT_PLAY }
                ?.let { runSuspendCatching { server.stopTranscode(tuner.config, it.playSessionId) } }
        } finally {
            tuners -= tuner
        }
    }.also { tuner.closing = it }

    fun closeAll(): Job = scope.launch { tuners.map(::close).joinAll() }

    /** Closes everything and then stops for good. */
    fun shutdown() {
        closeAll().invokeOnCompletion { scope.cancel() }
    }

    /** Closes tuners that an earlier run left open, for example because the app was killed. */
    fun closeLeftovers(): Job = scope.launch {
        if (retrySavedReleases()) scheduleRetry()
    }

    private fun scheduleRetry() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            for (pause in listOf(5_000L, 20_000L, 60_000L)) {
                delay(pause)
                if (!retrySavedReleases()) break
            }
        }
    }

    private suspend fun retrySavedReleases(): Boolean {
        val saved = prefs.getStringSet(PREF_OPEN_TUNERS)
        if (saved.isEmpty()) return false
        val current = config()
        var retry = false
        for (entry in saved) {
            val fields = entry.split(' ', limit = 3)
            val openedAt = fields.firstOrNull()?.toLongOrNull()
            if (fields.size != 3 || openedAt == null || nowMs() - openedAt > LEFTOVER_LIFETIME_MS) {
                forget { it == entry }
                continue
            }
            val serverUrl = fields[1]
            val id = fields[2]
            if (serverUrl != current.serverUrl || tuners.any { it.config.serverUrl == serverUrl && id in it.liveStreamIds }) continue
            if (!releasing.add(entry)) continue
            try {
                if (runSuspendCatching { server.close(current, id) }.getOrDefault(false)) {
                    runSuspendCatching { forget { it == entry } }
                } else {
                    retry = true
                }
            } finally {
                releasing.remove(entry)
            }
        }
        return retry
    }

    /** Saved at once, so that a tuner can still be closed after the app was killed. The token is not saved. */
    private fun remember(tuner: Tuner, liveStreamId: String) {
        if (!tuner.liveStreamIds.add(liveStreamId)) return
        val entry = "${nowMs()} ${tuner.config.serverUrl} $liveStreamId"
        prefs.edit(commit = true) { putStringSet(PREF_OPEN_TUNERS, prefs.getStringSet(PREF_OPEN_TUNERS) + entry) }
    }

    private fun forget(closed: (String) -> Boolean) {
        val left = prefs.getStringSet(PREF_OPEN_TUNERS).filterNotTo(HashSet(), closed)
        prefs.edit(commit = true) { putStringSet(PREF_OPEN_TUNERS, left) }
    }

    internal companion object {
        const val PREF_OPEN_TUNERS = "jellyfin_open_tuners"

        /** How long opening waits for another tuner to be given back. */
        const val RELEASE_WAIT_MS = 2_000L

        /** A slot is briefly idle while its player is rebuilt. */
        const val IDLE_GRACE_MS = 2_000L

        /** How long a slot may take to start the stream it asked for. */
        const val START_LIMIT_MS = 15_000L
        const val LEFTOVER_LIFETIME_MS = 86_400_000L
        private val PLAYING = setOf(SlotPlaybackStatus.BUFFERING, SlotPlaybackStatus.READY)
    }
}
