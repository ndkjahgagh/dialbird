package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.vm.PhoneRemoteCommands
import com.dialbird.app.vm.phoneRemoteAllowed
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * One instance per pairing. The browser holds short-lived handles into one page of approved results.
 * Provider URLs, account identifiers, media paths and internal track IDs never cross the wire.
 * The HTTPS host serializes requests. Only explicit commands may change TV state.
 */
internal class LanPhoneRemote(private val store: DialbirdStore) : PhoneRemoteCommands {
    private val owner = store.uiState.value.activeProfile.id
    private var page = emptyMap<String, Result>()
    private var pageSnapshot: PageSnapshot? = null
    private var pageRevision = 0L
    private var nextHandle = 0L
    private var generation = 0L
    private var previous: Stamp? = null

    private data class Result(
        val title: String,
        val detail: String,
        val channel: ChannelEntity? = null,
        val resume: PlaybackProgressEntity? = null,
    )

    // Track only the inputs used by search. The TV publishes immutable collections, so polls
    // can invalidate the current page without walking a large guide on the main thread.
    private class PageSnapshot(st: MainUiState, private val createdMs: Long) {
        private val catalog = st.catalogRevision
        private val guide = st.epgRevision
        private val visible = st.visibleChannels
        private val profile = st.activeProfile
        private val rules = st.parent
        private val prefs = st.channelPrefs
        private val favorites = st.favoriteChannelIds
        private val sources = st.sources
        private val modules = st.enabledModules
        private val resumes = st.continueWatching

        fun current(st: MainUiState, nowMs: Long): Boolean =
            nowMs - createdMs in 0L until 60_000L && catalog == st.catalogRevision && guide == st.epgRevision &&
                visible === st.visibleChannels && profile == st.activeProfile && rules == st.parent &&
                prefs === st.channelPrefs && favorites === st.favoriteChannelIds && sources === st.sources &&
                modules == st.enabledModules && resumes === st.continueWatching
    }

    private data class Stamp(
        val catalog: Long,
        val player: Long,
        val prep: Long?,
        val channel: String,
        val open: Boolean,
        val tiles: List<String>,
        val audio: List<String>,
        val subs: List<String>,
    )

    private fun stamp(st: MainUiState): Stamp {
        val slot = store.slotState0Internal()
        return Stamp(
            st.catalogRevision, store.singlePlayback.singlePlayerTargetSeq, slot?.prepGen,
            st.singlePlayer.activeChannelId, st.singlePlayer.isSinglePlayerOpen,
            if (st.activeSection == NavSection.MULTI_VIEW) st.multiView.tileChannels.map { it.channelId } else emptyList(),
            slot?.audioTracks.orEmpty().map { it.trackId }, slot?.subtitleTracks.orEmpty().map { it.trackId },
        )
    }

    private fun version(st: MainUiState): String {
        val next = stamp(st)
        if (pageSnapshot?.current(st, store.storePlatform.currentTimeMs()) == false) {
            page = emptyMap()
            pageSnapshot = null
            pageRevision++
        }
        if (previous != next) {
            previous = next
            generation++
        }
        return generation.toString()
    }

    private fun display(raw: String): String =
        PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(raw.take(384)).trim().take(120)

    private fun lockedRules(st: MainUiState): ParentRules =
        if (st.parent.unlocked) st.parent.copy(unlocked = false) else st.parent

    private fun nowSec(): Long = store.storePlatform.currentTimeMs() / 1_000L

    private fun eligible(
        channel: ChannelEntity,
        st: MainUiState,
        now: Long,
        rules: ParentRules = lockedRules(st),
        enabledSourceIds: Set<String>? = null,
        hasCurrentProgram: Boolean = false,
        currentProgram: EpgProgramEntity? = null,
    ): Boolean {
        val sourceEnabled = if (enabledSourceIds != null) {
            channel.sourceId in enabledSourceIds
        } else {
            st.sources.any { it.id == channel.sourceId && it.enabled }
        }
        if (!st.enabledModules.iptvLive || st.channelPrefs[channel.channelId]?.hidden == true || !sourceEnabled) {
            return false
        }
        // An unlocked parent on the TV must not transfer that temporary privilege to a phone.
        if (!store.allowsChannelWithPrefs(channel, rules, st.channelPrefs, st.activeProfile) ||
            !store.allowsChannelWithPrefs(store.resolveAuthoritativeChannel(channel), rules, st.channelPrefs, st.activeProfile)) {
            return false
        }
        val program = if (hasCurrentProgram) {
            currentProgram
        } else {
            EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[channel.channelId].orEmpty(), now).first
        }
        return ParentalGate.allowsEpgProgramRating(program?.contentRating.orEmpty(), rules)
    }

    private fun canResume(item: PlaybackProgressEntity, st: MainUiState, rules: ParentRules = lockedRules(st)): Boolean =
        item.profileId == owner && !rules.restricted &&
            item in st.continueWatching && store.singlePlayback.canPromoteHomeResume(item)

    private suspend fun find(st: MainUiState, query: String, favorites: Boolean): List<Result> {
        val now = nowSec()
        val rules = lockedRules(st)
        val hits = mutableListOf<Result>()
        if (!favorites) {
            st.continueWatching.asSequence().filter { it.title.contains(query, ignoreCase = true) && canResume(it, st, rules) }
                .take(6).forEach { hits += Result(display(it.title), "", resume = it) }
        }
        if (!st.enabledModules.iptvLive) return hits
        val enabledSourceIds = st.sources.asSequence().filter { it.enabled }.mapTo(HashSet()) { it.id }
        val context = currentCoroutineContext()
        for ((index, ch) in st.visibleChannels.withIndex()) {
            if (index % 128 == 0) context.ensureActive()
            if (favorites && ch.channelId !in st.favoriteChannelIds) continue
            val name = st.channelPrefs[ch.channelId]?.customTitle?.takeIf { it.isNotBlank() } ?: ch.title
            val program = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[ch.channelId].orEmpty(), now).first
            val detail = program?.title.orEmpty()
            if (query.isNotEmpty() && !name.contains(query, true) && !detail.contains(query, true) &&
                !ch.bucket.contains(query, true) && ch.channelNumber?.toString() != query) continue
            if (!eligible(ch, st, now, rules, enabledSourceIds, hasCurrentProgram = true, currentProgram = program)) continue
            hits += Result(display(name), display(detail), channel = ch)
            if (hits.size >= 30) break
        }
        return hits
    }

    private fun canControl(st: MainUiState): Boolean {
        val sp = st.singlePlayer
        val slot = store.slotState0Internal() ?: return false
        if (!sp.isSinglePlayerOpen || slot.isMultiView || slot.channelId != sp.activeChannelId ||
            !store.playbackEngine.hasSlot(0) || st.cast.isConnectingOrConnected ||
            store.hostLifecycle.savedRecordingPlaybackActive || store.singlePlayback.activePlaybackOwnerProfileId != owner) {
            return false
        }
        val target = store.activeTarget
        val rules = lockedRules(st)
        if (target is ActivePlaybackTarget.LiveChannel) {
            val ch = store.visibleChannel(sp.activeChannelId, st) ?: return false
            return target.channel.channelId == ch.channelId && eligible(ch, st, nowSec(), rules)
        }
        if (rules.restricted) return false
        return if (target != null) store.isTargetAllowedByRules(target, st.parent, st.channelPrefs, st.activeProfile)
        else store.singlePlayback.activeOfflineDownload?.let { store.canAccessOfflineDownload(it, st) } == true
    }

    private fun canSeek(st: MainUiState) = st.singlePlayer.isSeekable &&
        (!st.singlePlayer.isLiveStream || st.liveTimeshiftSec > 0) && store.slotState0Internal()?.isSeekable == true

    private fun tracks(options: List<MediaTrackOption>) = buildJsonArray {
        for ((index, track) in options.take(64).withIndex()) {
            add(buildJsonObject {
                put("index", index)
                put("label", display(track.label.ifBlank { track.language }.ifBlank { "#${index + 1}" }))
                put("selected", track.isSelected)
            })
        }
    }

    private fun canAdd(st: MainUiState, control: Boolean): Boolean =
        st.multiViewBudget.isMultiViewSupported && !st.cast.isConnectingOrConnected &&
            !store.hostLifecycle.savedRecordingPlaybackActive &&
            ((control && st.singlePlayer.isLiveStream) ||
                (st.activeSection == NavSection.MULTI_VIEW && !st.singlePlayer.isSinglePlayerOpen &&
                    st.multiView.tileChannels.size < st.multiView.effectiveMaxTiles(st.multiViewBudget)))

    private fun snapshot(st: MainUiState, includePage: Boolean): String = buildJsonObject {
        put("ok", true)
        put("version", version(st))
        put("catalog", pageRevision.toString())
        val control = canControl(st)
        val sp = st.singlePlayer
        put("control", control)
        put("multi", st.activeSection == NavSection.MULTI_VIEW && !sp.isSinglePlayerOpen)
        put("canAdd", canAdd(st, control))
        if (control) {
            val slot = store.slotState0Internal()
            put("now", display(sp.title))
            put("paused", sp.isPaused)
            put("seek", canSeek(st))
            put("audio", tracks(slot?.audioTracks.orEmpty()))
            put("subs", tracks(slot?.subtitleTracks.orEmpty()))
        }
        if (includePage) put("rows", buildJsonArray {
            for ((handle, item) in page) add(buildJsonObject {
                put("handle", handle)
                put("name", item.title)
                put("detail", item.detail)
                put("resume", item.resume != null)
                put("favorite", item.channel?.channelId in st.favoriteChannelIds)
            })
        })
    }.toString()

    private fun apply(op: String, request: JsonObject, st: MainUiState): Boolean {
        if (st.cast.isConnectingOrConnected || store.hostLifecycle.savedRecordingPlaybackActive) return false
        if (op in setOf("tune", "add", "favorite", "resume")) {
            val row = page[request["handle"]?.jsonPrimitive?.contentOrNull] ?: return false
            if (op == "resume") {
                val item = row.resume?.takeIf { canResume(it, st) } ?: return false
                if (st.activeSection == NavSection.MULTI_VIEW) return false
                store.openContinueWatchingItem(item)
                return true
            }
            val item = row.channel ?: return false
            val ch = store.visibleChannel(item.channelId, st)?.takeIf { it == item } ?: return false
            if (!eligible(ch, st, nowSec())) return false
            when (op) {
                "add" -> return canAdd(st, canControl(st)) && store.playback.addLiveChannelToMultiView(ch.channelId)
                "favorite" -> store.toggleFavorite(ch.channelId, ch.title)
                else -> {
                    if (st.activeSection == NavSection.MULTI_VIEW && !st.singlePlayer.isSinglePlayerOpen) return false
                    store.openChannelInSinglePlayer(ch)
                }
            }
            return true
        }
        if (!canControl(st)) return false
        val slot = store.slotState0Internal() ?: return false
        val index = request["index"]?.jsonPrimitive?.intOrNull
        when (op) {
            "play" -> store.resumeSinglePlayerIfPaused()
            "pause" -> store.pauseSinglePlayerIfPlaying()
            "back", "ahead" -> {
                if (!canSeek(st)) return false
                store.seekRelativeSinglePlayer(if (op == "back") -10_000L else 30_000L)
            }
            "audio" -> store.selectAudioTrack(slot.audioTracks.getOrNull(index ?: return false) ?: return false)
            "subs" -> store.selectSubtitleTrack(if (index == -1) null
                else slot.subtitleTracks.getOrNull(index ?: return false) ?: return false)
            else -> return false
        }
        return true
    }

    override suspend fun execute(body: String, current: () -> Boolean): String? {
        val request = Json.parseToJsonElement(body).jsonObject
        val op = request["op"]?.jsonPrimitive?.contentOrNull
        val before = store.uiState.value
        if (!current() || !before.phoneRemoteAllowed(owner)) return null
        // Search immutable snapshots away from the UI thread. Never call TV search/navigation here.
        val search = if (op == "search") PageSnapshot(before, store.storePlatform.currentTimeMs()) else null
        val hits = if (search != null) withContext(store.defaultDispatcher) {
            find(before, request["q"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(96),
                request["filter"]?.jsonPrimitive?.contentOrNull == "favorites")
        } else null
        return withContext(store.mainImmediate) {
            val st = store.uiState.value
            if (!current() || !st.phoneRemoteAllowed(owner)) return@withContext null
            val revision = version(st)
            if (hits != null && search != null) {
                if (!search.current(st, store.storePlatform.currentTimeMs())) return@withContext STALE
                pageSnapshot = search
                page = hits.associateBy { "r${++nextHandle}" }
            } else if (op != "state") {
                if (request["version"]?.jsonPrimitive?.contentOrNull != revision) return@withContext STALE
                if (op == null || !apply(op, request, st)) return@withContext UNAVAILABLE
            }
            snapshot(store.uiState.value, hits != null)
        }
    }

    private companion object {
        const val STALE = """{"ok":false,"error":"stale"}"""
        const val UNAVAILABLE = """{"ok":false,"error":"unavailable"}"""
    }
}
