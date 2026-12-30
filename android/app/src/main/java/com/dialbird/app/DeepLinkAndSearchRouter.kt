package com.dialbird.app

import android.app.Activity
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.plex.PlexPartSpan
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import android.provider.MediaStore
import android.speech.RecognizerIntent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Owns incoming deep links, Assistant `MEDIA_PLAY_FROM_SEARCH` routing, voice search & SAF DVR
 * folder activity-result launchers (surviving process death), and lifecycle-safe external player
 * launch/result handling (APP-P1-2, APP-P1-9, APP-P1-13, APP-P2-3, APP-P2-7, APP-P3-1).
 */
internal class DeepLinkAndSearchRouter(
    private val activity: AppCompatActivity,
    private val viewModelProvider: () -> MainViewModel,
    private val isTvDeviceProvider: () -> Boolean,
) {
    /** Only retain identity and timing. Never retain a playback request, stream URL or auth headers. */
    @Serializable
    internal data class ExternalPlayerTargetSnapshot(
        val kind: Kind,
        val sourceId: String,
        val itemId: String,
        val profileId: String,
        val sessionId: String = "",
        val plexServerMachineId: String = "",
        val plexUserUuid: String = "",
        val jellyfinUserId: String = "",
        val jellyfinServerKey: String = "",
        val jellyfinMediaSourceId: String = "",
        val transcoding: Boolean = false,
        val partSpan: PlexPartSpan? = null,
        val title: String = "",
        val channelId: String? = null,
        val durationMs: Long = 0L,
        val launchPositionMs: Long = 0L,
        val launchedAtElapsedMs: Long = 0L,
    ) {
        enum class Kind { REPLAY, CATCHUP, VOD, JELLYFIN, PLEX }

        fun matches(target: ActivePlaybackTarget, state: MainUiState): Boolean =
            !state.isProfileSelectionRequired && copy(launchPositionMs = 0L, launchedAtElapsedMs = 0L) == capture(target, state)

        fun acceptsAccount(state: MainUiState): Boolean {
            if (state.isProfileSelectionRequired || state.activeProfile.id != profileId) return false
            return when (kind) {
                Kind.JELLYFIN -> state.jellyfin.isConfigured && state.jellyfin.userId == jellyfinUserId &&
                    serverKey(state.jellyfin.serverUrl) == jellyfinServerKey
                Kind.PLEX -> state.plex.isConfigured && !state.plex.homeSessionLocked &&
                    state.plex.serverMachineId == plexServerMachineId && state.plex.activeHomeUserUuid == plexUserUuid
                else -> true
            }
        }

        fun encode(): String = Json.encodeToString(serializer(), this)

        companion object {
            fun decode(raw: String): ExternalPlayerTargetSnapshot? = runCatching {
                Json.decodeFromString(serializer(), raw)
            }.getOrNull()

            private fun serverKey(server: String): String = java.security.MessageDigest.getInstance("SHA-256")
                .digest(server.toByteArray()).joinToString("") { "%02x".format(it) }

            fun capture(target: ActivePlaybackTarget, state: MainUiState): ExternalPlayerTargetSnapshot? {
                val profile = state.activeProfile.id
                return when (target) {
                    is ActivePlaybackTarget.LiveChannel -> null
                    is ActivePlaybackTarget.ReplayVod -> ExternalPlayerTargetSnapshot(
                        Kind.REPLAY, target.replay.sourceId, target.replay.replayId, profile,
                        title = target.replay.title,
                    )
                    is ActivePlaybackTarget.CatchupProgram -> ExternalPlayerTargetSnapshot(
                        Kind.CATCHUP, target.channel.sourceId,
                        "${target.channel.channelId}:${target.program.providerStartEpochSec()}", profile,
                        title = target.program.title,
                        channelId = target.channel.channelId,
                        durationMs = (target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L,
                    )
                    is ActivePlaybackTarget.IptvVodItem -> ExternalPlayerTargetSnapshot(
                        Kind.VOD, target.item.sourceId, target.episode?.id ?: target.item.id, profile,
                        title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                    )
                    is ActivePlaybackTarget.JellyfinItemTarget -> ExternalPlayerTargetSnapshot(
                        Kind.JELLYFIN, "jellyfin", target.item.id, profile,
                        sessionId = target.plan.playSessionId,
                        jellyfinUserId = state.jellyfin.userId,
                        jellyfinServerKey = serverKey(state.jellyfin.serverUrl),
                        jellyfinMediaSourceId = target.plan.mediaSourceId,
                        transcoding = target.usingTranscode,
                    )
                    is ActivePlaybackTarget.PlexItemTarget -> ExternalPlayerTargetSnapshot(
                        Kind.PLEX, "plex", target.item.ratingKey, profile,
                        sessionId = target.plan.sessionIdentifier,
                        plexServerMachineId = state.plex.serverMachineId,
                        plexUserUuid = state.plex.activeHomeUserUuid,
                        partSpan = target.plan.partSpan,
                    )
                }
            }
        }
    }

    private var restoredHandoff: ExternalPlayerTargetSnapshot? = null
    private var mediaSearchJob: Job? = null
    private var pendingExternalPlayerTarget: ExternalPlayerTargetSnapshot?
        get() = viewModelProvider().pendingExternalPlayerTarget
        set(value) { viewModelProvider().pendingExternalPlayerTarget = value }
    private var pendingVoiceSearchCallback: ((String) -> Unit)? = null
    private var pendingDvrFolderCallback: ((String?) -> Unit)? = null
    private var pendingLocalMediaFolderCallback: ((String?) -> Unit)? = null
    private var pendingLocalMediaFileCallback: ((String?) -> Unit)? = null
    private var voiceSearchPendingAcrossRestart: Boolean = false
    private var dvrPickerPendingAcrossRestart: Boolean = false
    private var localMediaFolderPickerPendingAcrossRestart: Boolean = false
    private var localMediaFilePickerPendingAcrossRestart: Boolean = false
    internal var lastReminderDeepLinkTriggerEpochSec: Long? = null
        private set

    private val externalPlayerActivityLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            handleExternalPlayerActivityResult(result.resultCode, result.data)
        }

    private val voiceSearchLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingVoiceSearchCallback
            pendingVoiceSearchCallback = null
            val wasPending = voiceSearchPendingAcrossRestart
            voiceSearchPendingAcrossRestart = false
            if (result.resultCode == Activity.RESULT_OK) {
                val spoken = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
                if (!spoken.isNullOrEmpty()) {
                    if (callback != null) {
                        callback.invoke(spoken)
                    } else if (wasPending) {
                        // Process was reclaimed while Speech Recognizer was foregrounded (APP-P2-7).
                        val vm = viewModelProvider()
                        if (isTvDeviceProvider()) {
                            vm.store.openChannelSearch(spoken)
                        } else {
                            vm.selectSection(NavSection.ALL_CHANNELS)
                            vm.setDirectorySearchQuery(spoken)
                        }
                    }
                }
            }
        }

    private val dvrFolderPickerLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingDvrFolderCallback
            pendingDvrFolderCallback = null
            dvrPickerPendingAcrossRestart = false
            val vm = viewModelProvider()
            val treeUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (treeUri != null) {
                // Always persist SAF grant and update DialbirdStore unconditionally even when
                // callback was lost across process death (APP-P2-7).
                val persisted = RecordingStorage.persistSafTreeUri(activity, treeUri)
                if (persisted) {
                    vm.setDvrSafTreeUri(treeUri.toString())
                    callback?.invoke(treeUri.toString())
                } else {
                    vm.showToast(activity.getString(R.string.err_dvr_persist_folder))
                    callback?.invoke(null)
                }
            } else {
                callback?.invoke(null)
            }
        }

    // G01: Strictly read-only SAF pickers for Local Media (completely separate from writable DVR SAF).
    private val localMediaFolderPickerLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingLocalMediaFolderCallback
            pendingLocalMediaFolderCallback = null
            localMediaFolderPickerPendingAcrossRestart = false
            val treeUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (treeUri != null) {
                val persisted = MpvStreamSecurity.takeReadOnlySafPermission(activity, treeUri)
                callback?.invoke(if (persisted) treeUri.toString() else null)
            } else {
                callback?.invoke(null)
            }
        }

    private val localMediaFilePickerLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingLocalMediaFileCallback
            pendingLocalMediaFileCallback = null
            localMediaFilePickerPendingAcrossRestart = false
            val fileUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (fileUri != null) {
                val persisted = MpvStreamSecurity.takeReadOnlySafPermission(activity, fileUri)
                callback?.invoke(if (persisted) fileUri.toString() else null)
            } else {
                callback?.invoke(null)
            }
        }

    fun restoreInstanceState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        if (pendingExternalPlayerTarget == null) {
            restoredHandoff = savedInstanceState.getString(KEY_EXTERNAL_HANDOFF)?.let { ExternalPlayerTargetSnapshot.decode(it) }
            pendingExternalPlayerTarget = restoredHandoff
        }
        voiceSearchPendingAcrossRestart = savedInstanceState.getBoolean(KEY_PENDING_VOICE_SEARCH, false)
        dvrPickerPendingAcrossRestart = savedInstanceState.getBoolean(KEY_PENDING_DVR_PICKER, false)
        localMediaFolderPickerPendingAcrossRestart =
            savedInstanceState.getBoolean(KEY_PENDING_LOCAL_MEDIA_FOLDER_PICKER, false)
        localMediaFilePickerPendingAcrossRestart =
            savedInstanceState.getBoolean(KEY_PENDING_LOCAL_MEDIA_FILE_PICKER, false)
    }

    fun saveInstanceState(outState: Bundle) {
        pendingExternalPlayerTarget?.takeIf { it.launchedAtElapsedMs > 0L }?.let {
            outState.putString(KEY_EXTERNAL_HANDOFF, it.encode())
        }
        outState.putBoolean(KEY_PENDING_VOICE_SEARCH, voiceSearchPendingAcrossRestart)
        outState.putBoolean(KEY_PENDING_DVR_PICKER, dvrPickerPendingAcrossRestart)
        outState.putBoolean(KEY_PENDING_LOCAL_MEDIA_FOLDER_PICKER, localMediaFolderPickerPendingAcrossRestart)
        outState.putBoolean(KEY_PENDING_LOCAL_MEDIA_FILE_PICKER, localMediaFilePickerPendingAcrossRestart)
    }

    fun observeExternalPlayerLaunchEvents() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val vm = viewModelProvider()
                vm.externalPlayerLaunchEvents.collect { event ->
                    when (event) {
                        MainViewModel.ExternalPlayerLaunchEvent.Aborted -> {
                            clearPendingExternalPlayerTarget()
                        }
                        is MainViewModel.ExternalPlayerLaunchEvent.Launch -> {
                            if (activity.isDestroyed || activity.isFinishing) {
                                clearPendingExternalPlayerTarget()
                                return@collect
                            }
                            val curPending = pendingExternalPlayerTarget
                            if (curPending != null) {
                                pendingExternalPlayerTarget = curPending.copy(
                                    launchPositionMs = event.startPositionMs.coerceAtLeast(0L),
                                    launchedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
                                )
                            }
                            val result = ExternalPlayerLauncher.launchExternalPlayer(
                                context = activity,
                                request = event.request,
                                title = event.title,
                                dnsPreValidated = true,
                                startPositionMs = event.startPositionMs,
                            )
                            if (result != ExternalPlayerLauncher.Result.LAUNCHED) {
                                clearPendingExternalPlayerTarget()
                            }
                            vm.onExternalPlayerLaunchOutcome(result, event.isCurrentStream)
                        }
                    }
                }
            }
        }
    }

    fun launchExternalPlayerForResult(intent: Intent): Boolean = runCatching {
        externalPlayerActivityLauncher.launch(intent)
        true
    }.getOrDefault(false)

    fun captureExternalPlayerLaunchTarget(store: DialbirdStore, channel: ChannelEntity? = null) {
        pendingExternalPlayerTarget = if (channel == null) {
            store.activeTarget?.let { ExternalPlayerTargetSnapshot.capture(it, store.uiState.value) }
        } else null
    }

    fun clearPendingExternalPlayerTarget() {
        pendingExternalPlayerTarget = null
    }

    fun cancelPendingSearch() {
        mediaSearchJob?.cancel()
        mediaSearchJob = null
    }

    fun launchVoiceSearch(prompt: String? = null, onResult: (String) -> Unit) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!prompt.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            }
            val langTag = DialbirdLocales.activeLocale(activity).toLanguageTag()
            if (langTag.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            }
        }
        pendingVoiceSearchCallback = onResult
        voiceSearchPendingAcrossRestart = true
        try {
            voiceSearchLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingVoiceSearchCallback = null
            voiceSearchPendingAcrossRestart = false
            viewModelProvider().showToast(activity.getString(R.string.err_voice_search_unavailable))
        }
    }

    fun launchDvrFolderPicker(onResult: (String?) -> Unit = {}) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
        pendingDvrFolderCallback = onResult
        dvrPickerPendingAcrossRestart = true
        try {
            dvrFolderPickerLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingDvrFolderCallback = null
            dvrPickerPendingAcrossRestart = false
            viewModelProvider().showToast(activity.getString(R.string.err_folder_picker_unavailable))
            onResult(null)
        }
    }

    /** G01: Opens a strictly read-only SAF tree picker for Local Media folders (no write grant). */
    fun launchLocalMediaFolderPicker(onResult: (String?) -> Unit = {}) {
        val intent = buildReadOnlyLocalMediaTreeIntent()
        pendingLocalMediaFolderCallback = onResult
        localMediaFolderPickerPendingAcrossRestart = true
        try {
            localMediaFolderPickerLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingLocalMediaFolderCallback = null
            localMediaFolderPickerPendingAcrossRestart = false
            viewModelProvider().showToast(activity.getString(R.string.err_folder_picker_unavailable))
            onResult(null)
        }
    }

    /** G01: Opens a strictly read-only SAF single-file picker for Local Media files (no sibling or write grant). */
    fun launchLocalMediaFilePicker(onResult: (String?) -> Unit = {}) {
        val intent = buildReadOnlyLocalMediaFileIntent()
        pendingLocalMediaFileCallback = onResult
        localMediaFilePickerPendingAcrossRestart = true
        try {
            localMediaFilePickerLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingLocalMediaFileCallback = null
            localMediaFilePickerPendingAcrossRestart = false
            viewModelProvider().showToast(activity.getString(R.string.err_folder_picker_unavailable))
            onResult(null)
        }
    }

    internal fun dispatchReminderDeepLink(vm: MainViewModel, parsed: ParsedReminderDeepLink) {
        lastReminderDeepLinkTriggerEpochSec = parsed.expectedTriggerEpochSec
        // Wave 2B adds optional expectedTriggerEpochSec to DialbirdStore.handleReminderDeepLink;
        // parsed.expectedTriggerEpochSec is captured here for 1-line wiring once Wave 2A lands.
        vm.handleReminderDeepLink(
            reminderId = parsed.reminderId,
            channelId = parsed.channelId,
            gameId = parsed.gameId,
        )
    }

    fun handleIncomingIntent(intent: Intent?, isNewIntent: Boolean) {
        if (intent == null) return
        val vm = viewModelProvider()
        val isTvDevice = isTvDeviceProvider()
        val shouldClear = intent.data != null || intent.action != Intent.ACTION_MAIN
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            if (shouldClear) {
                activity.setIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            }
            return
        }
        try {
            when (intent.action) {
                RecordingService.OPEN_LIBRARY -> {
                    val tok = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN)
                    if (!ReminderAlarmReceiver.verifyInternalIntentToken(activity, tok)) return
                    cancelPendingSearch()
                    if (isNewIntent) vm.closeSinglePlayer()
                    vm.selectSection(NavSection.RECORDINGS)
                    return
                }
                ReminderAlarmReceiver.ACTION_WATCH_REMINDER -> {
                    val tok = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN)
                    if (!ReminderAlarmReceiver.verifyInternalIntentToken(activity, tok)) return
                    val parsed = parseReminderDeepLinkIntent(intent) ?: return
                    cancelPendingSearch()
                    dispatchReminderDeepLink(vm, parsed)
                    return
                }
                MediaPlaybackService.ACTION_OPEN_PLAYER -> {
                    cancelPendingSearch()
                    return
                }
                MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                    handleMediaPlayFromSearchIntent(intent)
                    return
                }
            }
            when (val target = TvHomeChannelPublisher.parseDeepLink(intent.data)?.also { cancelPendingSearch() }) {
                is TvHomeChannelPublisher.DeepLinkTarget.Channel -> {
                    vm.handleDeepLinkChannel(target.channelId)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Replay -> {
                    vm.handleDeepLinkReplay(target.replayId)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Recording -> {
                    vm.handleDeepLinkRecording(target.recordingId)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> {
                    vm.handleDeepLinkCatchup(target.channelId, target.startEpochSec)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Plex -> {
                    vm.openPlexDeepLink(target.serverMachineId, target.ratingKey)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.OfflineVod -> {
                    vm.handleDeepLinkOfflineVod(target.downloadId)
                }
                TvHomeChannelPublisher.DeepLinkTarget.Home -> {
                    if (isNewIntent && !vm.uiState.value.singlePlayer.isSinglePlayerOpen) {
                        vm.selectSection(NavSection.TV_GUIDE)
                    }
                }
                null -> {
                    if (
                        !isTvDevice &&
                        isNewIntent &&
                        intent.data == null &&
                        !intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
                        vm.uiState.value.cast.isConnected
                    ) {
                        cancelPendingSearch()
                        vm.openCastRemotePlayer()
                    }
                }
            }
        } finally {
            // Clear consumed launch/new-intent data & action so recreation (e.g. locale switch) won't replay it.
            if (shouldClear) {
                activity.setIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            }
        }
    }

    private fun handleMediaPlayFromSearchIntent(intent: Intent) {
        val vm = viewModelProvider()
        val isTvDevice = isTvDeviceProvider()
        TvHomeChannelPublisher.parseDeepLink(intent.data)?.let { deepLink ->
            cancelPendingSearch()
            when (deepLink) {
                is TvHomeChannelPublisher.DeepLinkTarget.Channel -> vm.handleDeepLinkChannel(deepLink.channelId)
                is TvHomeChannelPublisher.DeepLinkTarget.Replay -> vm.handleDeepLinkReplay(deepLink.replayId)
                is TvHomeChannelPublisher.DeepLinkTarget.Recording -> vm.handleDeepLinkRecording(deepLink.recordingId)
                is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> vm.handleDeepLinkCatchup(deepLink.channelId, deepLink.startEpochSec)
                is TvHomeChannelPublisher.DeepLinkTarget.Plex -> vm.openPlexDeepLink(deepLink.serverMachineId, deepLink.ratingKey)
                is TvHomeChannelPublisher.DeepLinkTarget.OfflineVod -> vm.handleDeepLinkOfflineVod(deepLink.downloadId)
                TvHomeChannelPublisher.DeepLinkTarget.Home -> vm.selectSection(NavSection.TV_GUIDE)
            }
            return
        }
        val request = parseMediaPlayFromSearchExtras(
            action = intent.action,
            mediaFocus = intent.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS),
            queryExtra = intent.getStringExtra(SearchManager.QUERY),
            titleExtra = intent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE),
            textExtra = intent.getStringExtra(Intent.EXTRA_TEXT),
            dataUriString = intent.data?.toString(),
        ) ?: return

        mediaSearchJob?.cancel()
        mediaSearchJob = activity.lifecycleScope.launch {
            val readyState = withTimeoutOrNull(8_000L) {
                vm.uiState.first { isCatalogReadyForVoiceSearch(it, request.preferVod) }
            } ?: vm.uiState.value

            ensureActive()
            val q = request.query
            if (q.isBlank()) {
                vm.selectSection(
                    when {
                        request.preferVod && readyState.showOnDemandTab -> NavSection.VOD_LIBRARY
                        isTvDevice -> NavSection.TV_GUIDE
                        else -> NavSection.ALL_CHANNELS
                    },
                )
                return@launch
            }

            if (!request.preferVod) {
                val matchedChannel = withContext(Dispatchers.Default) {
                    findBestSearchChannelMatch(readyState.visibleChannels, q)
                }
                ensureActive()
                if (matchedChannel != null) {
                    vm.handleDeepLinkChannel(matchedChannel.channelId)
                    return@launch
                }
                val epgHits = runSuspendCatching { vm.searchGuidePrograms(q, includeCatchupDays = 0, limit = 10) }
                    .getOrDefault(emptyList())
                ensureActive()
                val nowSec = System.currentTimeMillis() / 1000L
                // M119: Only tune a guide hit that is actually on air right now; upcoming airings
                // must not preempt Plex, Jellyfin, replay, or IPTV VOD library matches.
                val liveHit = selectLiveGuideMatch(epgHits, nowSec)
                if (liveHit != null) {
                    vm.handleDeepLinkChannel(liveHit.channel.channelId)
                    return@launch
                }
            }

            val rules = ParentalGate.forExternalLauncher(readyState.parent)
            if (!(rules.restricted && rules.lockReplays)) {
                val replayMatch = readyState.sportsReplays.firstOrNull {
                    it.title.contains(q, ignoreCase = true)
                }
                if (replayMatch != null) {
                    vm.handleDeepLinkReplay(replayMatch.replayId)
                    return@launch
                }
            }

            if (vm.store.openOnDemandSearch(q)) return@launch

            if (isTvDevice) {
                vm.store.openChannelSearch(q)
            } else {
                vm.selectSection(NavSection.ALL_CHANNELS)
                vm.setDirectorySearchQuery(q)
            }
        }
    }

    private fun handleExternalPlayerActivityResult(resultCode: Int, data: Intent?) {
        val snapshot = pendingExternalPlayerTarget
        pendingExternalPlayerTarget = null
        if (snapshot == null) return
        val parsed = ExternalPlayerLauncher.parseActivityResult(resultCode, data) ?: return
        val vm = viewModelProvider()
        val restored = snapshot === restoredHandoff
        restoredHandoff = null
        vm.viewModelScope.launch {
            if (restored && withTimeoutOrNull(60_000L) {
                    vm.uiState.first { it.startupCredentialsHydrated && !it.isProfileSelectionRequired }
                } == null
            ) return@launch
            val target = vm.store.activeTarget
            val current = vm.uiState.value
            if (target == null && !restored) return@launch
            if (target != null && !snapshot.matches(target, current)) return@launch
            if (!snapshot.acceptsAccount(current)) return@launch
            applyExternalResult(vm, target, current, snapshot, parsed)
        }
    }

    private fun applyExternalResult(
        vm: MainViewModel,
        target: ActivePlaybackTarget?,
        current: MainUiState,
        snapshot: ExternalPlayerTargetSnapshot,
        parsed: ExternalPlayerLauncher.ExternalPlayerPlaybackResult,
    ) {
        val profileId = snapshot.profileId
        val localPos = parsed.positionMs.coerceAtLeast(0L)
        val span = snapshot.partSpan
        val effectivePosMs = span?.let { if (parsed.completed) it.endMs else it.titleTime(localPos) } ?: localPos
        val effectiveDurMs = span?.totalMs ?: parsed.durationMs.takeIf { it > 0L } ?: snapshot.durationMs
        val titleCompleted = (span == null || span.endMs == span.totalMs) &&
            (parsed.completed || com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
                .hasReachedWatchedThreshold(effectivePosMs, effectiveDurMs, current.watchedThresholdPercent))
        val sessionDurationMs = if (snapshot.launchedAtElapsedMs > 0L) {
            (android.os.SystemClock.elapsedRealtime() - snapshot.launchedAtElapsedMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        // M47: Do not let a short external-player session that ignored the resume extra and started
        // near 0:00 overwrite an existing deep resume point or seek slot 0 backwards.
        if (!shouldAcceptExternalPlayerReturnPosition(
                launchPositionMs = snapshot.launchPositionMs,
                returnedPositionMs = localPos,
                completed = parsed.completed,
                sessionDurationMs = sessionDurationMs,
            )
        ) {
            return
        }

        when (snapshot.kind) {
            ExternalPlayerTargetSnapshot.Kind.REPLAY,
            ExternalPlayerTargetSnapshot.Kind.CATCHUP,
            ExternalPlayerTargetSnapshot.Kind.VOD -> {
                val itemType = when (snapshot.kind) {
                    ExternalPlayerTargetSnapshot.Kind.REPLAY -> "replay"
                    ExternalPlayerTargetSnapshot.Kind.CATCHUP -> "catchup"
                    else -> "iptv_vod"
                }
                vm.recordExternalWatchProgress(
                    profileId = profileId,
                    itemType = itemType,
                    itemId = snapshot.itemId,
                    title = snapshot.title,
                    channelId = snapshot.channelId,
                    positionMs = effectivePosMs,
                    durationMs = effectiveDurMs.takeIf { it > 0 } ?: snapshot.durationMs,
                    completed = titleCompleted,
                    legacyKey = if (itemType == "iptv_vod") PlaybackProgressEntity.buildKey("vod", snapshot.itemId) else null,
                )
            }
            ExternalPlayerTargetSnapshot.Kind.JELLYFIN -> {
                val session = java.util.UUID.randomUUID().toString().replace("-", "")
                val plan = (target as? ActivePlaybackTarget.JellyfinItemTarget)?.plan?.copy(playSessionId = session)
                    ?: JellyfinPlaybackPlan(snapshot.itemId, snapshot.jellyfinMediaSourceId, session, directPlayUrl = "")
                vm.store.jellyfin.reportJellyfinProgressAsync(
                    plan = plan,
                    positionMs = if (parsed.completed) maxOf(effectivePosMs, effectiveDurMs) else effectivePosMs,
                    isPaused = true,
                    isTranscoding = snapshot.transcoding,
                    stopped = true,
                    handoffStartPositionMs = snapshot.launchPositionMs,
                )
            }
            ExternalPlayerTargetSnapshot.Kind.PLEX -> {
                vm.viewModelScope.launch(Dispatchers.IO) {
                    runSuspendCatching {
                        vm.store.plexController.queueOfflineProgress(
                            ratingKey = snapshot.itemId,
                            positionMs = effectivePosMs,
                            durationMs = effectiveDurMs,
                            markedWatched = titleCompleted,
                            expectedProfileId = profileId,
                            serverMachineIdOverride = snapshot.plexServerMachineId,
                            userUuidOverride = snapshot.plexUserUuid,
                        )
                        if (vm.uiState.value.enabledModules.plex &&
                            vm.store.plexController.flushOfflineProgressOutbox() > 0
                        ) {
                            withContext(Dispatchers.Main) {
                                vm.store.loadPlexHomeHubs(forceRefresh = true)
                            }
                        }
                    }
                }
            }
        }

        if (target != null && !titleCompleted && effectivePosMs > 0L && vm.uiState.value.activeProfile.id == profileId &&
            vm.store.activeTarget == target && vm.uiState.value.singlePlayer.isSinglePlayerOpen
        ) {
            vm.seekToSinglePlayer(effectivePosMs)
        }
    }

    internal data class ParsedReminderDeepLink(
        val reminderId: String,
        val channelId: String,
        val gameId: String,
        val expectedTriggerEpochSec: Long?,
    )

    companion object {
        private const val KEY_EXTERNAL_HANDOFF = "dialbird_external_handoff"
        private const val KEY_PENDING_VOICE_SEARCH = "dialbird_pending_voice_search"
        private const val KEY_PENDING_DVR_PICKER = "dialbird_pending_dvr_picker"
        private const val KEY_PENDING_LOCAL_MEDIA_FOLDER_PICKER = "dialbird_pending_local_media_folder_picker"
        private const val KEY_PENDING_LOCAL_MEDIA_FILE_PICKER = "dialbird_pending_local_media_file_picker"

        internal val LOCAL_MEDIA_MIME_TYPES: Array<String> = arrayOf(
            "video/*",
            "application/x-matroska",
            "application/mp4",
            "application/ogg",
        )

        internal const val LOCAL_MEDIA_TREE_INTENT_FLAGS: Int =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION

        internal const val LOCAL_MEDIA_FILE_INTENT_FLAGS: Int =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION

        internal fun parseReminderDeepLinkIntent(intent: Intent?): ParsedReminderDeepLink? {
            if (intent == null) return null
            val hasTrigger = intent.hasExtra(ReminderAlarmReceiver.EXTRA_REMINDER_TRIGGER_EPOCH_SEC)
            val rawTrigger = if (hasTrigger) {
                intent.getLongExtra(ReminderAlarmReceiver.EXTRA_REMINDER_TRIGGER_EPOCH_SEC, -1L)
            } else {
                -1L
            }
            return parseReminderDeepLinkExtras(
                action = intent.action,
                reminderIdExtra = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID),
                encodedSchemeSpecificPart = intent.data?.encodedSchemeSpecificPart,
                channelIdExtra = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_CHANNEL_ID),
                gameIdExtra = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_GAME_ID),
                hasTriggerExtra = hasTrigger,
                rawTriggerEpochSec = rawTrigger,
            )
        }

        internal fun parseReminderDeepLinkExtras(
            action: String?,
            reminderIdExtra: String?,
            encodedSchemeSpecificPart: String?,
            channelIdExtra: String?,
            gameIdExtra: String?,
            hasTriggerExtra: Boolean,
            rawTriggerEpochSec: Long,
        ): ParsedReminderDeepLink? {
            if (action != ReminderAlarmReceiver.ACTION_WATCH_REMINDER) return null
            return ParsedReminderDeepLink(
                reminderId = ReminderAlarmReceiver.extractReminderIdFromRawData(
                    extraId = reminderIdExtra,
                    encodedSchemeSpecificPart = encodedSchemeSpecificPart,
                ).orEmpty(),
                channelId = channelIdExtra.orEmpty(),
                gameId = gameIdExtra.orEmpty(),
                expectedTriggerEpochSec = ReminderAlarmReceiver.extractReminderTriggerEpochSecRaw(
                    hasExtra = hasTriggerExtra,
                    rawValue = rawTriggerEpochSec,
                ),
            )
        }

        internal fun buildReadOnlyLocalMediaTreeIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(LOCAL_MEDIA_TREE_INTENT_FLAGS)
            }

        internal fun buildReadOnlyLocalMediaFileIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, LOCAL_MEDIA_MIME_TYPES)
                addFlags(LOCAL_MEDIA_FILE_INTENT_FLAGS)
            }

        /**
         * Cold-start readiness predicate for Assistant `MEDIA_PLAY_FROM_SEARCH` (APP-P1-2).
         * Intentionally omits `|| !state.isSyncing` because `isSyncing` starts `false` before
         * Room loads the catalog, which previously short-circuited cold-start voice queries.
         */
        internal fun isCatalogReadyForVoiceSearch(state: MainUiState): Boolean =
            state.hasLoadedCatalog ||
                state.visibleChannels.isNotEmpty() ||
                state.showOnDemandTab

        /**
         * `M120`: Cold-start readiness predicate for Assistant `MEDIA_PLAY_FROM_SEARCH`.
         * Waits for full Room catalog projection (`catalogFromDatabase`, not just the 2,500-channel
         * startup cache) when Live TV is active, and waits for `startupCredentialsHydrated` when
         * Plex/Jellyfin or VOD search is enabled so `plex.isConfigured` / `jellyfin.isConfigured`
         * are populated before routing.
         */
        internal fun isCatalogReadyForVoiceSearch(state: MainUiState, preferVod: Boolean): Boolean {
            val needsFullCatalog = !preferVod && state.enabledModules.iptvLive
            val needsCredentials = state.enabledModules.plex || state.enabledModules.jellyfin || preferVod
            if (!needsFullCatalog && !needsCredentials) {
                return state.startupCredentialsHydrated || state.hasLoadedCatalog
            }
            return (!needsFullCatalog || state.catalogFromDatabase) &&
                (!needsCredentials || state.startupCredentialsHydrated)
        }

        /** `M119`: Returns only a guide search hit whose programme is currently on air (`[start, end)`). */
        internal fun selectLiveGuideMatch(
            epgHits: List<EpgSearchResult>,
            nowSec: Long,
        ): EpgSearchResult? =
            epgHits.firstOrNull { nowSec in it.program.startEpochSec until it.program.endEpochSec }

        /**
         * `M47`: Guards against an external player that ignored the `position` extra, restarted
         * near 0:00, and was exited quickly — preventing it from clobbering a deeper saved resume point.
         */
        internal fun shouldAcceptExternalPlayerReturnPosition(
            launchPositionMs: Long,
            returnedPositionMs: Long,
            completed: Boolean,
            sessionDurationMs: Long,
        ): Boolean {
            if (completed) return true
            if (launchPositionMs >= 60_000L &&
                returnedPositionMs < launchPositionMs &&
                sessionDurationMs < 5L * 60_000L
            ) {
                return false
            }
            return true
        }

        internal fun parseMediaPlayFromSearchExtras(
            action: String?,
            mediaFocus: String?,
            queryExtra: String?,
            titleExtra: String?,
            textExtra: String?,
            dataUriString: String?,
        ): MainActivity.MediaPlaySearchRequest? {
            if (action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return null
            val uriFallback = dataUriString?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching {
                    val uri = java.net.URI(raw)
                    val queryParams = uri.rawQuery?.split('&')
                        ?.mapNotNull { pair ->
                            val idx = pair.indexOf('=')
                            if (idx <= 0) {
                                null
                            } else {
                                val k = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                                val v = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                                k to v
                            }
                        }?.toMap().orEmpty()
                    queryParams["q"]
                        ?: queryParams["query"]
                        ?: uri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                }.getOrNull()
            }
            val query = listOf(queryExtra, titleExtra, textExtra, uriFallback)
                .firstOrNull { !it.isNullOrBlank() }
                ?.trim()
                .orEmpty()
            val focus = mediaFocus?.trim().orEmpty()
            val focusLower = focus.lowercase(Locale.ROOT)
            val preferVod = "movie" in focusLower ||
                "episode" in focusLower ||
                "series" in focusLower ||
                "tv-episode" in focusLower ||
                focusLower == "vnd.android.cursor.item/video"
            return MainActivity.MediaPlaySearchRequest(
                query = query,
                mediaFocus = focus,
                preferVod = preferVod,
            )
        }

        internal fun findBestSearchChannelMatch(
            channels: List<ChannelEntity>,
            query: String,
        ): ChannelEntity? {
            val clean = query.trim()
            if (clean.isEmpty() || channels.isEmpty()) return null
            val cleanLower = clean.lowercase(Locale.ROOT)
            val queryNumber = cleanLower.removePrefix("channel").trim().toIntOrNull()
            return channels.firstOrNull {
                it.title.equals(clean, ignoreCase = true) ||
                    it.callSign.equals(clean, ignoreCase = true) ||
                    it.tvgName.equals(clean, ignoreCase = true)
            } ?: queryNumber?.let { num ->
                channels.firstOrNull { it.channelNumber == num }
            } ?: channels.firstOrNull {
                it.title.startsWith(clean, ignoreCase = true) ||
                    it.callSign.startsWith(clean, ignoreCase = true)
            } ?: channels.filter {
                it.title.contains(clean, ignoreCase = true) ||
                    it.network.contains(clean, ignoreCase = true)
            }.singleOrNull()
        }
    }
}
