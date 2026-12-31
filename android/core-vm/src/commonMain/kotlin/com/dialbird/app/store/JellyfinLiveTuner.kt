package com.dialbird.app.store

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackRecoveryAction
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import okio.IOException

/**
 * Thrown when Jellyfin Live TV cannot allocate a tuner because all server tuners are currently
 * busy or a previous tuner release did not complete within the grace window (T03).
 * Recovery delegates must treat this as a tuner allocation failure rather than a decoder error.
 */
class JellyfinTunerBusyException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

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
    private val onWaitingForPreviousTuner: ((Boolean) -> Unit)? = null,
    private val onRecoveryAction: ((PlaybackRecoveryAction, String) -> Unit)? = null,
) {
    private class Tuner(val slotId: Int, val channelId: String, val config: JellyfinConfig) {
        var opening: Deferred<JellyfinPlaybackPlan>? = null
        var plan: JellyfinPlaybackPlan? = null
        val liveStreamIds = linkedSetOf<String>()
        val claimedForCloseIds = mutableSetOf<String>()
        var wasActive = false
        var expiry: Job? = null
        var closing: Job? = null
        var releaseWaitJob: Job? = null
        val partialCloses = mutableListOf<Job>()
        var isWaiting = false
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + serial + exceptionHandler)
    private val tuners = ArrayList<Tuner>()
    private var slotObserver: Job? = null
    private var retryJob: Job? = null
    private val releasing = mutableSetOf<String>()
    private var waitingTuners = 0

    /** The channel in each slot whose original stream failed to play. Its next attempt asks for a conversion. */
    private val failedDirect = HashMap<Int, String>()

    /** The channel in each slot that the server gave no stream for. Players read it on their own threads. */
    private val unopened = MutableStateFlow<Map<Int, String>>(emptyMap())

    /** The channel in each slot that failed specifically because server tuners were busy/exhausted (T03). */
    private val tunerBusy = MutableStateFlow<Map<Int, String>>(emptyMap())

    private val _waitingForPreviousTuner = MutableStateFlow(false)
    val waitingForPreviousTuner: StateFlow<Boolean> = _waitingForPreviousTuner.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    /** True when [slotId] shows a channel that failed because the server did not open a tuner for it. */
    fun couldNotOpen(slotId: Int): Boolean = unopened.value[slotId].let { it != null && it == slots.value[slotId]?.channelId }

    /** True when [slotId] shows a channel whose last failure was tuner capacity exhaustion. */
    fun isTunerBusy(slotId: Int): Boolean = tunerBusy.value[slotId].let { it != null && it == slots.value[slotId]?.channelId }

    /** Attaches the tuner to a request that is about to open in [slotId]. Other requests are returned unchanged. */
    fun prepare(slotId: Int, channelId: String, request: ResolvedPlaybackRequest): ResolvedPlaybackRequest {
        unopened.update { it - slotId }
        tunerBusy.update { it - slotId }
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
                val releasedPairs = tuners
                    .filter { it.slotId == slotId || it.closing != null || (it.wasActive && it.expiry != null) }
                    .map { it to close(it) }
                tuners += opened
                val leftoverJob = closeLeftovers()
                withTimeoutOrNull(RELEASE_WAIT_MS) { (releasedPairs.map { it.second } + leftoverJob).joinAll() }
                ensureWanted(opened)
                val itemId = request.url.removePrefix(StreamUrlResolver.JELLYFIN_LIVE_SCHEME)

                suspend fun attemptOpen(): JellyfinPlaybackPlan {
                    val opening = scope.async {
                        server.open(
                            config = opened.config,
                            itemId = itemId,
                            forceTranscode = slotId in failedDirect,
                            onOpened = { id -> remember(opened, id) },
                        ).also { opened.plan = it }
                    }
                    opened.opening = opening
                    return opening.await()
                }

                val hadActiveReleaseBeforeAttempt1 =
                    collectActiveSameAccountReleases(opened, releasedPairs, leftoverJob).isNotEmpty()

                val plan = try {
                    attemptOpen()
                } catch (firstFailure: Throwable) {
                    if (firstFailure is CancellationException) throw firstFailure
                    closePartialIds(opened)
                    ensureWanted(opened)
                    val stillClosing = collectActiveSameAccountReleases(opened, releasedPairs, leftoverJob)
                    val capacityError = isPositiveTunerCapacityError(firstFailure)
                    if (capacityError && (stillClosing.isNotEmpty() || hadActiveReleaseBeforeAttempt1)) {
                        if (stillClosing.isNotEmpty()) {
                            setWaiting(opened, true)
                            onRecoveryAction?.invoke(
                                PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                                "waiting_for_previous_tuner",
                            )
                            val waitJob = scope.launch {
                                withTimeoutOrNull(CLOSE_GRACE_WAIT_MS) {
                                    stillClosing.joinAll()
                                }
                            }
                            opened.releaseWaitJob = waitJob
                            try {
                                waitJob.join()
                            } finally {
                                opened.releaseWaitJob = null
                                waitJob.cancel()
                                setWaiting(opened, false)
                            }
                        } else {
                            onRecoveryAction?.invoke(
                                PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                                "previous_tuner_released_during_open",
                            )
                        }
                        ensureWanted(opened)
                        try {
                            attemptOpen()
                        } catch (retryFailure: Throwable) {
                            if (retryFailure is CancellationException) throw retryFailure
                            closePartialIds(opened)
                            ensureWanted(opened)
                            if (retryFailure is JellyfinTunerBusyException) throw retryFailure
                            if (isPositiveTunerCapacityError(retryFailure)) {
                                throw JellyfinTunerBusyException(STATUS_ALL_TUNERS_BUSY, retryFailure)
                            }
                            throw retryFailure
                        }
                    } else if (capacityError) {
                        throw JellyfinTunerBusyException(STATUS_ALL_TUNERS_BUSY, firstFailure)
                    } else {
                        throw firstFailure
                    }
                }
                ensureWanted(opened)
                review()
                requestFor(plan).copy(preferredEngine = request.preferredEngine)
            }
        } catch (failure: Throwable) {
            // Nobody received the stream: the caller has gone, or the reply cannot be played.
            tuner?.let {
                scope.launch {
                    setWaiting(it, false)
                    close(it)
                }
            }
            if (failure !is CancellationException) {
                unopened.update { it + (slotId to channelId) }
                if (failure is JellyfinTunerBusyException) {
                    tunerBusy.update { it + (slotId to channelId) }
                }
            }
            throw failure
        }
    }

    private fun collectActiveSameAccountReleases(
        opened: Tuner,
        releasedPairs: List<Pair<Tuner, Job>>,
        leftoverJob: Job,
    ): List<Job> = buildList {
        for ((t, job) in releasedPairs) {
            if (job.isActive && sameAccount(t.config, opened.config) && job !in this) {
                add(job)
            }
        }
        for (other in tuners) {
            val job = other.closing
            if (other !== opened && job != null && job.isActive && sameAccount(other.config, opened.config) && job !in this) {
                add(job)
            }
        }
        if (leftoverJob.isActive && sameAccount(opened.config, config()) && leftoverJob !in this) {
            add(leftoverJob)
        }
    }

    private fun setWaiting(tuner: Tuner, waiting: Boolean) {
        if (tuner.isWaiting == waiting) return
        tuner.isWaiting = waiting
        if (waiting) {
            waitingTuners++
            if (waitingTuners == 1) {
                _waitingForPreviousTuner.value = true
                _statusMessage.value = STATUS_WAITING_FOR_PREVIOUS_TUNER
                onWaitingForPreviousTuner?.invoke(true)
            }
        } else {
            waitingTuners = (waitingTuners - 1).coerceAtLeast(0)
            if (waitingTuners == 0) {
                _waitingForPreviousTuner.value = false
                _statusMessage.value = null
                onWaitingForPreviousTuner?.invoke(false)
            }
        }
    }

    private fun launchCloseIds(
        tuner: Tuner,
        ids: List<String>,
        transcodeSessionId: String?,
        removeFromLiveIdsWhenDone: Boolean,
    ): Job = scope.launch {
        for (id in ids) {
            val closed = runSuspendCatching { server.close(tuner.config, id) }.getOrDefault(false)
            if (closed) {
                runSuspendCatching { forget { it.endsWith(" ${tuner.config.serverUrl} $id") } }
            } else {
                scheduleRetry()
            }
            if (removeFromLiveIdsWhenDone) {
                tuner.liveStreamIds.remove(id)
            }
        }
        transcodeSessionId?.let { runSuspendCatching { server.stopTranscode(tuner.config, it) } }
    }

    private suspend fun closePartialIds(tuner: Tuner) {
        tuner.opening?.join()
        tuner.opening = null
        val ids = tuner.liveStreamIds.filter { tuner.claimedForCloseIds.add(it) }
        val transcodeSessionId = tuner.plan?.takeIf { it.playMethod != JellyfinPlayMethod.DIRECT_PLAY }?.playSessionId
        tuner.plan = null
        if (ids.isEmpty() && transcodeSessionId == null) return
        val job = launchCloseIds(
            tuner = tuner,
            ids = ids,
            transcodeSessionId = transcodeSessionId,
            removeFromLiveIdsWhenDone = true,
        )
        tuner.partialCloses += job
        job.join()
    }

    private fun ensureWanted(tuner: Tuner) {
        if (tuner.closing != null) throw CancellationException("Another channel took this player")
        if (!sameLiveSession(tuner.config, config())) throw CancellationException("Jellyfin account changed")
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
    private fun close(tuner: Tuner): Job {
        tuner.releaseWaitJob?.cancel()
        return tuner.closing ?: scope.launch {
            try {
                tuner.expiry?.cancel()
                tuner.releaseWaitJob?.cancel()
                tuner.opening?.join()
                tuner.partialCloses.joinAll()
                val ids = tuner.liveStreamIds.filter { tuner.claimedForCloseIds.add(it) }
                for (id in ids) {
                    val closed = runSuspendCatching { server.close(tuner.config, id) }.getOrDefault(false)
                    if (closed) {
                        runSuspendCatching { forget { it.endsWith(" ${tuner.config.serverUrl} $id") } }
                    } else {
                        scheduleRetry()
                    }
                    tuner.liveStreamIds.remove(id)
                }
                val transcodeSessionId = tuner.plan?.takeIf { it.playMethod != JellyfinPlayMethod.DIRECT_PLAY }?.playSessionId
                tuner.plan = null
                transcodeSessionId?.let { runSuspendCatching { server.stopTranscode(tuner.config, it) } }
            } finally {
                setWaiting(tuner, false)
                tuners -= tuner
            }
        }.also { tuner.closing = it }
    }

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

        /** How long opening waits for another tuner to be given back before attempt 1. */
        const val RELEASE_WAIT_MS = 2_000L

        /** Bounded grace wait for an active same-account tuner release after attempt 1 capacity failure (T03). */
        const val CLOSE_GRACE_WAIT_MS = 45_000L

        /** Viewer-facing status emitted while awaiting a slow tuner release on retry. */
        const val STATUS_WAITING_FOR_PREVIOUS_TUNER = "Waiting for previous tuner"

        /** Clear error message when all server tuners are exhausted. */
        const val STATUS_ALL_TUNERS_BUSY = "All Jellyfin Live TV tuners are currently busy"

        /** A slot is briefly idle while its player is rebuilt. */
        const val IDLE_GRACE_MS = 2_000L

        /** How long a slot may take to start the stream it asked for. */
        const val START_LIMIT_MS = 15_000L
        const val LEFTOVER_LIFETIME_MS = 86_400_000L
        private val PLAYING = setOf(SlotPlaybackStatus.BUFFERING, SlotPlaybackStatus.READY)
        private val NON_CAPACITY_ERROR_TOKENS = listOf(
            "http 400",
            "(400)",
            "http 401",
            "(401)",
            "http 403",
            "(403)",
            "http 404",
            "(404)",
            "unauthorized",
            "forbidden",
            "malformed",
            "serialization",
            "unexpected json",
            "invalid json",
            "json",
            "parse error",
            "failed to parse",
            "blank url",
            "empty url",
            "missing url",
            "blank stream",
            "empty stream url",
            "no stream url",
            "protocol error",
            "unexpected eof",
        )
        private val POSITIVE_CAPACITY_TOKENS = listOf(
            "quota",
            "all tuners",
            "all jellyfin live tv tuners",
            "all live tv tuners",
            "tuners are busy",
            "tuners busy",
            "tuner busy",
            "tuner limit",
            "tuner quota",
            "tuner exhausted",
            "tuner capacity",
            "tuner unavailable",
            "tuner in use",
            "no available tuner",
            "no free tuner",
            "no tuner available",
            "live stream limit",
            "max streams",
            "maximum streams",
            "maximum number of streams",
            "stream limit",
            "simultaneous stream",
            "too many streams",
            "too many active streams",
            "too many concurrent streams",
            "capacity exceeded",
            "capacity exhausted",
            "capacity reached",
            "no available stream",
            "limit reached",
        )
        private val CAPACITY_HTTP_STATUS_TOKENS = listOf(
            "http 409",
            "(409)",
            "http 429",
            "(429)",
            "http 503",
            "(503)",
        )
        private val CAPACITY_HTTP_QUALIFIERS = listOf(
            "tuner",
            "stream",
            "quota",
            "limit",
            "capacity",
            "busy",
            "exhaust",
            "in use",
            "too many",
        )

        internal fun sameAccount(a: JellyfinConfig, b: JellyfinConfig): Boolean =
            a.serverUrl.trim().trimEnd('/').equals(b.serverUrl.trim().trimEnd('/'), ignoreCase = true) &&
                a.userId == b.userId

        internal fun sameLiveSession(opened: JellyfinConfig, current: JellyfinConfig): Boolean =
            (current.enabled || !opened.enabled) &&
                sameAccount(opened, current) &&
                opened.accessToken == current.accessToken

        internal fun isAuthOrClientNotFoundError(failure: Throwable): Boolean {
            var cur: Throwable? = failure
            var depth = 0
            while (cur != null && depth < 6) {
                val msg = cur.message.orEmpty()
                if (msg.contains("(401)") || msg.contains("HTTP 401", ignoreCase = true) ||
                    msg.contains("(403)") || msg.contains("HTTP 403", ignoreCase = true) ||
                    msg.contains("(404)") || msg.contains("HTTP 404", ignoreCase = true)
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        /**
         * T03: Returns `true` ONLY for positive tuner-quota / capacity exhaustion signals.
         * Never classifies parse/serialization, malformed responses, blank URLs, HTTP 400/401/403/404,
         * or generic HTTP 500/503 errors as busy tuners.
         */
        internal fun isPositiveTunerCapacityError(failure: Throwable): Boolean {
            if (failure is JellyfinTunerBusyException) return true
            var cur: Throwable? = failure
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur is SerializationException || cur is IllegalArgumentException) return false
                val msg = cur.message.orEmpty().lowercase()
                if (NON_CAPACITY_ERROR_TOKENS.any { token -> token in msg }) {
                    return false
                }
                cur = cur.cause
                depth++
            }
            cur = failure
            depth = 0
            while (cur != null && depth < 6) {
                if (cur is JellyfinTunerBusyException) return true
                val msg = cur.message.orEmpty().lowercase()
                if (POSITIVE_CAPACITY_TOKENS.any { token -> token in msg }) {
                    return true
                }
                if (CAPACITY_HTTP_STATUS_TOKENS.any { status -> status in msg } &&
                    CAPACITY_HTTP_QUALIFIERS.any { qualifier -> qualifier in msg }
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isTunerCapacityError(failure: Throwable): Boolean =
            isPositiveTunerCapacityError(failure)
    }
}
