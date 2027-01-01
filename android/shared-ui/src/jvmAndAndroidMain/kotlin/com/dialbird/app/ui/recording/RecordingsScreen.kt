package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.dialbird.app.ui.adaptiveDialogProperties
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformLifecycleObserver
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.ReminderAlarmNotice
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.dialbirdPlatformBackDispatch
import com.dialbird.app.ui.rememberPlatformExactAlarmSettingsLauncher
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.*
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

/** D01: UI policy for pending Dispatcharr bookings — quarantined rows never allow Retry/Recheck onto a new server. */
internal data class PendingDispatcharrBookingUiPolicy(
    val isQuarantined: Boolean,
    val statusLabelRes: StringResource,
    val allowRetry: Boolean,
    val allowRecheck: Boolean,
)

internal fun resolvePendingDispatcharrBookingUiPolicy(
    booking: DispatcharrPendingBookingEntity,
): PendingDispatcharrBookingUiPolicy = when (booking.status) {
    DispatcharrPendingBookingEntity.STATUS_QUARANTINED -> PendingDispatcharrBookingUiPolicy(
        isQuarantined = true,
        statusLabelRes = Res.string.recordings_dispatcharr_status_quarantined,
        allowRetry = false,
        allowRecheck = false,
    )
    DispatcharrPendingBookingEntity.STATUS_AMBIGUOUS -> PendingDispatcharrBookingUiPolicy(
        isQuarantined = false,
        statusLabelRes = Res.string.recordings_dispatcharr_status_ambiguous,
        allowRetry = true,
        allowRecheck = true,
    )
    DispatcharrPendingBookingEntity.STATUS_REFUSED -> PendingDispatcharrBookingUiPolicy(
        isQuarantined = false,
        statusLabelRes = Res.string.recordings_dispatcharr_status_refused,
        allowRetry = true,
        allowRecheck = true,
    )
    else -> PendingDispatcharrBookingUiPolicy(
        isQuarantined = false,
        statusLabelRes = Res.string.recordings_dispatcharr_status_checking,
        allowRetry = true,
        allowRecheck = true,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingDispatcharrBookingCard(
    booking: DispatcharrPendingBookingEntity,
    zone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    mutationRestricted: Boolean,
    onRecheck: (sourceId: String) -> Unit,
    onRetry: (requestId: String) -> Unit,
    onDismiss: (requestId: String) -> Unit,
) {
    val policy = resolvePendingDispatcharrBookingUiPolicy(booking)
    val statusTint = when {
        policy.isQuarantined -> DialbirdRose
        booking.status == DispatcharrPendingBookingEntity.STATUS_AMBIGUOUS -> DialbirdGold
        booking.status == DispatcharrPendingBookingEntity.STATUS_REFUSED -> DialbirdRose
        else -> DialbirdAccentText
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RecordingCardShape)
            .background(DialbirdCardSurface)
            .border(1.dp, statusTint.copy(alpha = 0.6f), RecordingCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = booking.programTitle,
                color = DialbirdWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DialbirdMetadataTag(text = stringResource(policy.statusLabelRes), tint = statusTint)
        }
        if (booking.rawStartEpochSec > 0L) {
            Text(
                text = readableDateTimeLabel(booking.rawStartEpochSec * 1000L, zone, use24HourTime, activeLocale),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
        }
        if (policy.isQuarantined) {
            Text(
                text = stringResource(Res.string.recordings_dispatcharr_quarantined_body),
                color = DialbirdGold,
                fontSize = 12.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (booking.lastError.isNotBlank()) {
            Text(
                text = booking.lastError,
                color = DialbirdRose,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!mutationRestricted) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (policy.allowRecheck) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_dispatcharr_recheck_btn),
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = { onRecheck(booking.sourceId) },
                    )
                }
                if (policy.allowRetry) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_retry),
                        accentTint = DialbirdAccentText,
                        onClick = { onRetry(booking.requestId) },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    selected = policy.isQuarantined,
                    accentTint = DialbirdRose,
                    onClick = { onDismiss(booking.requestId) },
                )
            }
        }
    }
}

@Composable
internal fun RecordingTrashDialog(
    trashed: List<Recording>,
    zone: TimeZone,
    use24HourTime: Boolean,
    isTv: Boolean,
    onRestore: (Recording) -> Unit,
    onDismiss: () -> Unit,
) {
    val locale = rememberActiveDialbirdLocale()
    val close = remember { FocusRequester() }
    val actions = rememberTvFocusRestoreScope()
    val list = rememberLazyListState()
    var restoring by remember { mutableStateOf<Pair<String, Int>?>(null) }
    // The dialog stays open when its last item returns to the library. The outer screen's
    // dismissal effect cannot restore a button that disappeared inside this dialog.
    LaunchedEffect(restoring, trashed, isTv) {
        val (id, index) = restoring ?: return@LaunchedEffect
        if (!isTv || trashed.any { it.id == id }) return@LaunchedEffect
        actions.evict(id)
        if (trashed.isEmpty()) {
            withFrameNanos { }
            close.requestFocusSafely()
        } else {
            val next = index.coerceAtMost(trashed.lastIndex)
            val target = actions.rememberRequester(trashed[next].id)
            if (!target.requestFocusSafely()) {
                list.scrollToItem(next + 1) // The explanation occupies index zero.
                withFrameNanos { }
                if (!target.requestFocusSafely()) close.requestFocusSafely()
            }
        }
        restoring = null
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.recordings_trash),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        closeFocusRequester = close,
        autoFocusCloseOnTv = true,
    ) {
        LazyColumn(
            state = list,
            modifier = Modifier.heightIn(max = 390.dp).weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "trash_intro", contentType = "trash_text") {
                Text(stringResource(Res.string.recordings_trash_explanation), color = DialbirdTextMuted, fontSize = 14.sp)
            }
            if (trashed.isEmpty()) {
                item(key = "trash_empty", contentType = "trash_text") {
                    Text(stringResource(Res.string.recordings_trash_empty), color = DialbirdWhite)
                }
            }
            itemsIndexed(trashed, key = { _, item -> "trash_row_${item.id}" }, contentType = { _, _ -> "trashed_recording" }) { index, item ->
                DialbirdInfoCard(
                    title = item.title,
                    body = readableDateTimeLabel(item.startMs, zone, use24HourTime, locale),
                    actionLabel = stringResource(Res.string.recordings_restore),
                    actionFocusRequester = actions.rememberRequester(item.id),
                    onAction = {
                        if (isTv) restoring = item.id to index
                        onRestore(item)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun RecordingsScreen(state: MainUiState, viewModel: DialbirdStore, zone: TimeZone) {
    val platformUi = LocalDialbirdPlatformUi.current
    var picker by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelEntity?>(null) }
    var playing by remember(state.activeProfile.id) { mutableStateOf<Recording?>(null) }
    var lastPlayedId by remember { mutableStateOf<String?>(null) }
    var playFromStart by remember { mutableStateOf(false) }
    var remove by remember(state.activeProfile.id) { mutableStateOf<Recording?>(null) }
    var moreItem by remember { mutableStateOf<Recording?>(null) }
    val owner = state.activeProfile.id
    var removeServer by remember(owner) { mutableStateOf<DispatcharrServerRecording?>(null) }
    var playingServer by remember(owner) { mutableStateOf<DispatcharrPlayback?>(null) }
    var opening by remember(owner) { mutableStateOf<Pair<DispatcharrServerRecording, Boolean>?>(null) }
    var removeRule by remember { mutableStateOf<AutoDvrRuleEntity?>(null) }
    val replaysLocked = state.effectiveParentRules.run { restricted && lockReplays }

    // Always invoke collectAsStateMultiplatform unconditionally; switch the upstream Flow to
    // emptyFlow() when bookmarks should not be observed.
    val observeBookmarks = !replaysLocked && state.dispatcharrRecordings.isNotEmpty()
    val rawBookmarks by remember(viewModel, owner, observeBookmarks) {
        if (observeBookmarks) {
            viewModel.dvr.observeDispatcharrProgress(owner).map { rows -> rows.associateBy { it.itemId } }
        } else {
            emptyFlow()
        }
    }.collectAsStateMultiplatform(initial = emptyMap())
    val bookmarks = if (observeBookmarks) rawBookmarks else emptyMap()

    LaunchedEffect(opening, owner, replaysLocked, playing) {
        val request = opening ?: return@LaunchedEffect
        if (!replaysLocked && playing == null) {
            val session = viewModel.dvr.openDispatcharrPlayback(request.first, owner, request.second)
            if (opening === request && session != null && viewModel.dvr.isDispatcharrPlaybackCurrent(session)) {
                playingServer = session
            }
        }
        if (opening === request) opening = null
    }

    val mutationRestricted = state.isMutationRestricted
    val securityScope = Triple(owner, state.activeProfile, state.parent)

    // Offload Dispatcharr recording access filtering off the main thread.
    val serverRecordingsState by produceState<Pair<Any, List<DispatcharrServerRecording>>?>(
        initialValue = null,
        key1 = securityScope,
        key2 = state.dispatcharrRecordings,
        key3 = Triple(state.channelPrefs, state.sources, state.allEnabledChannels),
    ) {
        if (value?.first != securityScope) value = null
        val filtered = if (state.dispatcharrRecordings.isEmpty()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                state.dispatcharrRecordings.filter(viewModel::canAccessDispatcharrRecording)
            }
        }
        value = securityScope to filtered
    }
    val serverRecordingsReady = serverRecordingsState?.first == securityScope
    val serverRecordings = if (serverRecordingsReady) serverRecordingsState?.second.orEmpty() else emptyList()

    var showAddRuleDialog by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<AutoDvrRuleEntity?>(null) }
    LaunchedEffect(
        state.parent,
        state.activeProfile,
        state.recordings,
        state.dispatcharrRecordings,
        state.allEnabledChannels,
        state.channelPrefs,
        playing,
        playingServer,
        mutationRestricted,
        state.sources,
        state.dispatcharrDvrPrivilegesBySource,
    ) {
        if (mutationRestricted) {
            picker = false
            showAddRuleDialog = false
            editingRule = null
            remove = null
            removeServer = null
            removeRule = null
            target = null
        }
        remove?.let { pending ->
            if (state.recordings.none { it.id == pending.id && it.status == pending.status }) remove = null
        }
        val activeRec = playing
        if (activeRec != null && !viewModel.canAccessRecording(activeRec)) {
            playing = null
            playFromStart = false
        }
        val activeServer = playingServer
        if (activeServer != null && !viewModel.dvr.isDispatcharrPlaybackCurrent(activeServer)) {
            playingServer = null
        }
        if (replaysLocked) {
            playing = null
            playingServer = null
            playFromStart = false
        }
    }

    val hasDispatcharrSources = remember(state.sources) {
        state.sources.any { it.enabled && it.sourceType == SourceType.DISPATCHARR.name }
    }
    val serverListVisible = hasDispatcharrSources && !replaysLocked && playingServer == null && playing == null
    LaunchedEffect(serverListVisible, state.sources, owner) {
        // Reconcile a growing recording when returning from its player.
        if (serverListVisible) {
            viewModel.refreshDispatcharrDvr(silent = true)
        }
    }
    val latestServerRecordings by rememberUpdatedState(serverRecordings)
    PlatformRepeatWhileStarted(
        key1 = serverListVisible,
        key2 = serverRecordings,
    ) {
        if (!serverListVisible) return@PlatformRepeatWhileStarted
        runDispatcharrRefreshLoop(
            recordingsProvider = { latestServerRecordings },
            onRefresh = { viewModel.refreshDispatcharrDvr(silent = true) },
        )
    }

    // The list's scheduled refresh sleeps until the next program boundary. A
    // playing snapshot can reach EOF or be stopped well before its planned end.
    val activeServerRow = playingServer?.latestRecording(state.dispatcharrRecordings)
    val growingSession = playingServer?.takeIf {
        hasDispatcharrSources && !replaysLocked && activeServerRow?.status == DispatcharrRecordingStatus.RECORDING
    }
    PlatformRepeatWhileStarted(key1 = growingSession, key2 = owner) {
        val session = growingSession ?: return@PlatformRepeatWhileStarted
        while (true) {
            delay(15_000L)
            if (!viewModel.dvr.isDispatcharrPlaybackCurrent(session)) break
            viewModel.refreshDispatcharrDvr(silent = true)
        }
    }

    val listState = rememberLazyListState()
    val playedCardFocus = remember { FocusRequester() }
    // AND-PERF-3: Resolve Auto-DVR rule channels in O(|rules|) via store index instead of scanning 20k allEnabledChannels.
    val channelsById = remember(viewModel, state.autoDvrRules, state.allEnabledChannels) {
        val ids = state.autoDvrRules.mapNotNullTo(LinkedHashSet()) { it.channelId }
        if (ids.isEmpty()) {
            emptyMap()
        } else if (state.allEnabledChannels === viewModel.uiState.value.allEnabledChannels) {
            buildMap<String, ChannelEntity>(ids.size) {
                for (id in ids) {
                    viewModel.lookupEnabledChannelById(id)?.let { put(id, it) }
                }
            }
        } else {
            state.allEnabledChannels.filter { it.channelId in ids }.associateBy { it.channelId }
        }
    }
    val hasFavoriteTeams = remember(state.myTeamEntities) {
        state.myTeamEntities.any { it.enabled }
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var canSchedule by remember { mutableStateOf(platformUi.hasExactAlarmPermission()) }
    PlatformLifecycleObserver(
        onResume = { canSchedule = platformUi.hasExactAlarmPermission() },
    )
    val mayManageTrash = !mutationRestricted && !replaysLocked && !state.isProfileSelectionRequired &&
        state.enabledModules.effectiveDvr
    var showTrash by remember(owner, mayManageTrash) { mutableStateOf(false) }
    val hiddenIds = key(owner) {
        remember(viewModel, owner) { viewModel.dvr.observeLocalTrash(viewModel.prefs, owner) }
            .collectAsStateMultiplatform<Set<String>?>(initial = null).value
    }
    val trashScope = rememberCoroutineScope()
    val trashError = stringResource(Res.string.recordings_trash_error)
    fun changeTrash(item: Recording, hidden: Boolean) {
        trashScope.launch {
            if (!viewModel.dvr.setLocalTrashed(viewModel.prefs, owner, item, hidden)) {
                viewModel.showToast(trashError)
            }
        }
    }

    // Offload local recording access filtering strictly to Dispatchers.Default (single pass, no main-thread scan).
    val accessibleState by produceState<Pair<Any, List<Recording>>?>(
        initialValue = null,
        key1 = securityScope,
        key2 = state.recordings,
        key3 = Triple(state.allEnabledChannels, state.channelPrefs, state.sources),
    ) {
        if (value?.first != securityScope) value = null
        val filtered = if (state.recordings.isEmpty()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                state.recordings.filter(viewModel::canAccessRecording)
            }
        }
        value = securityScope to filtered
    }
    val accessibleReady = accessibleState?.first == securityScope
    val accessible = if (accessibleReady) accessibleState?.second.orEmpty() else emptyList()

    val (trashed, allowed) = remember(accessible, hiddenIds) {
        if (hiddenIds == null) emptyList<Recording>() to emptyList<Recording>()
        else accessible.partition { it.id in hiddenIds && viewModel.dvr.isTrashEligible(it) }
    }
    LaunchedEffect(state.pendingOpenRecordingId, allowed, hiddenIds) {
        val pendingId = state.pendingOpenRecordingId ?: return@LaunchedEffect
        if (pendingId in hiddenIds.orEmpty()) {
            viewModel.playback.consumePendingOpenRecordingId()
            return@LaunchedEffect
        }
        val match = allowed.firstOrNull { it.id == pendingId }
        if (match != null && !replaysLocked && viewModel.canAccessRecording(match)) {
            viewModel.playback.consumePendingOpenRecordingId()
            playFromStart = false
            playing = match
        }
    }
    val activeRecordings = remember(allowed) { allowed.filter { it.status == Recording.ACTIVE } }
    val current = playing?.takeUnless { replaysLocked }?.let { p -> allowed.firstOrNull { it.id == p.id } }
    var chasePlayReadyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(activeRecordings) {
        if (activeRecordings.isEmpty()) chasePlayReadyIds = emptySet()
    }
    PlatformRepeatWhileStarted(
        key1 = activeRecordings,
        key2 = current != null,
    ) {
        if (activeRecordings.isEmpty() || current != null) return@PlatformRepeatWhileStarted
        val activeIds = activeRecordings.mapTo(HashSet(activeRecordings.size)) { it.id }
        val knownReady = HashSet(chasePlayReadyIds.filter { it in activeIds })
        chasePlayReadyIds = knownReady.toSet()
        var pollDelayMs = 2_000L
        while (true) {
            val pending = activeRecordings.filter { it.id !in knownReady }
            if (pending.isEmpty()) break
            val newlyReady = withContext(Dispatchers.IO) {
                pending.filter { viewModel.canChasePlayRecording(it) }.map { it.id }
            }
            if (newlyReady.isNotEmpty()) {
                knownReady.addAll(newlyReady)
                chasePlayReadyIds = knownReady.toSet()
                pollDelayMs = 2_000L
            }
            if (pending.size == newlyReady.size) break
            val allNasOnly = pending.all { it.id in newlyReady || it.sourceId == Recording.NAS_SHARED_SOURCE_ID }
            delay(if (allNasOnly) 15_000L else pollDelayMs)
            pollDelayMs = (pollDelayMs * 2L).coerceAtMost(15_000L)
        }
    }
    val focusRestore = rememberTvFocusRestoreScope()
    // Target the list, so a disappearing row can fall back to an attached action
    // even if New Recording and Trash are both unavailable or offscreen.
    val listEntry = remember { FocusRequester() }
    val anyModalOpen = picker || target != null || showAddRuleDialog || editingRule != null || remove != null || moreItem != null || showTrash ||
        removeServer != null || removeRule != null || state.pendingForceRemoveRecording != null
    RestoreFocusOnOverlayDismiss(
        overlayOpen = current != null || playingServer != null,
        restoreTargetProvider = {
            if (lastPlayedId != null) playedCardFocus else focusRestore.restoreTarget()
        },
        fallbackTarget = listEntry,
        enabled = state.isTvDevice,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() },
        fallbackTarget = listEntry,
        enabled = state.isTvDevice,
    )
    val bookingActionErrorFallback = stringResource(
        Res.string.common_error_prefix,
        stringResource(Res.string.recordings_status_failed),
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.focusRequester(listEntry).focusRestorer(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
    ) {
        item(key = "rec_header", contentType = "rec_header") {
            val smbConfigured = state.smbDvr.enabled && state.smbDvr.host.isNotBlank() && state.smbDvr.share.isNotBlank()
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.recordings_new_recording),
                    selected = true,
                    enabled = !mutationRestricted && state.visibleChannels.isNotEmpty(),
                    focusRequester = focusRestore.rememberRequester("new_rec"),
                ) {
                    focusRestore.mark("new_rec")
                    picker = true
                }
                if (mayManageTrash) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_trash),
                        enabled = trashed.isNotEmpty(),
                        focusRequester = focusRestore.rememberRequester("local_trash"),
                    ) {
                        focusRestore.mark("local_trash")
                        showTrash = true
                    }
                }
                if (smbConfigured) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingNasLibrary) Res.string.common_syncing else Res.string.recordings_nas_sync_btn),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingNasLibrary,
                    ) { viewModel.syncSharedNasDvrLibrary() }
                }
                if (hasDispatcharrSources && (state.dispatcharrDvrPrivilegesBySource.isNotEmpty() || serverRecordings.isNotEmpty())) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingDispatcharrDvr) Res.string.common_syncing else Res.string.recordings_refresh_server),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingDispatcharrDvr,
                    ) { viewModel.refreshDispatcharrDvr(silent = false) }
                }
            }
        }
        if (PlatformSystemInfo.sdkInt >= 34 && state.enabledModules.effectiveDvr) {
            item(key = "dvr_android14_tip", contentType = "dvr_android14_tip") {
                DialbirdInfoCard(
                    title = stringResource(Res.string.dvr_android14_tip_title),
                    body = stringResource(Res.string.dvr_android14_tip_body),
                )
            }
        }
        val pendingDispatcharr = if (replaysLocked) emptyList() else state.pendingDispatcharrBookings
        if (accessibleReady && serverRecordingsReady && hiddenIds != null &&
            allowed.isEmpty() && serverRecordings.isEmpty() && pendingDispatcharr.isEmpty() && trashed.isEmpty()
        ) {
            item(key = "rec_empty", contentType = "rec_empty") {
                val canGuide = state.enabledModules.iptvLive && state.visibleChannels.isNotEmpty()
                Box(Modifier.widthIn(max = 600.dp)) {
                    DialbirdInfoCard(
                        stringResource(Res.string.recordings_empty_title),
                        stringResource(Res.string.recordings_empty_body),
                        actionLabel = if (canGuide) stringResource(Res.string.nav_tv_guide) else null,
                        onAction = if (canGuide) ({ viewModel.selectSection(com.dialbird.app.NavSection.TV_GUIDE) }) else null,
                    )
                }
            }
        }
        if (!state.isMutationRestricted) {
            item(key = "auto_dvr_rules_card", contentType = "auto_dvr_rules") {
                val latestRules by rememberUpdatedState(state.autoDvrRules)
                val onDeleteRuleStable = remember {
                    { id: String ->
                        focusRestore.mark("add_rule")
                        removeRule = latestRules.firstOrNull { it.id == id }
                    }
                }
                AutoDvrRulesCard(
                    rules = state.autoDvrRules,
                    channelsById = channelsById,
                    hasFavoriteTeams = hasFavoriteTeams,
                    use24HourTime = state.use24HourTime,
                    locale = activeLocale,
                    addRuleFocusRequester = focusRestore.rememberRequester("add_rule"),
                    onAutoRecordMyTeams = { viewModel.addMyTeamsAutoDvrRules() },
                    onAddRule = {
                        focusRestore.mark("add_rule")
                        showAddRuleDialog = true
                    },
                    onEditRule = { rule ->
                        focusRestore.mark("add_rule")
                        editingRule = rule
                    },
                    onToggleRule = { id, enabled -> viewModel.toggleAutoDvrRule(id, enabled) },
                    onDeleteRule = onDeleteRuleStable,
                    ruleExplanations = state.autoDvrRuleExplanations,
                )
            }
            val activeFollowedProgrammes = state.followedProgrammes.filterNot { it.deleted }
            if (activeFollowedProgrammes.isNotEmpty()) {
                // Upcoming recordings show their own card with the same button.
                if (!canSchedule && PlatformSystemInfo.sdkInt >= 31 && activeFollowedProgrammes.any { it.notifyEnabled } &&
                    allowed.none { it.status == Recording.SCHEDULED }
                ) {
                    item(key = "reminder_alarm", contentType = "rec_alarm") { ReminderAlarmNotice() }
                }
                item(key = "followed_programmes_card", contentType = "followed_programmes") {
                    FollowedProgrammesCard(
                        rules = activeFollowedProgrammes,
                        upcomingMatches = state.upcomingFollowedMatches,
                        zone = zone,
                        use24HourTime = state.use24HourTime,
                        locale = activeLocale,
                        onRemoveRule = { id -> viewModel.removeFollowedProgramme(id) },
                    )
                }
            }
        }
        if (!canSchedule && PlatformSystemInfo.sdkInt >= 31 && allowed.any { it.status == Recording.SCHEDULED }) {
            item(key = "rec_alarm", contentType = "rec_alarm") {
                val alarmFallbackMsg = stringResource(Res.string.recordings_alarm_settings_fallback)
                val openAlarmSettings = rememberPlatformExactAlarmSettingsLauncher(
                    onReturned = { canSchedule = platformUi.hasExactAlarmPermission() },
                    onUnavailable = { viewModel.showToast(alarmFallbackMsg) },
                )
                DialbirdInfoCard(
                    title = stringResource(Res.string.recordings_alarm_card_title),
                    body = stringResource(Res.string.recordings_alarm_card_body),
                    actionLabel = stringResource(Res.string.recordings_open_android_settings),
                    onAction = { openAlarmSettings() },
                )
            }
        }
        if (pendingDispatcharr.isNotEmpty()) {
            item(key = "dsp_pending_hdr", contentType = "dsp_pending_hdr") {
                Text(
                    text = stringResource(Res.string.recordings_dispatcharr_checking_section_title),
                    color = DialbirdGold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(pendingDispatcharr, key = { "dsp_pend_${it.requestId}" }, contentType = { "dsp_pending_card" }) { booking ->
                PendingDispatcharrBookingCard(
                    booking = booking,
                    zone = zone,
                    use24HourTime = state.use24HourTime,
                    activeLocale = activeLocale,
                    mutationRestricted = mutationRestricted,
                    onRecheck = { sourceId ->
                        trashScope.launch {
                            try {
                                viewModel.reconcilePendingDispatcharrBookings(sourceId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                viewModel.showToast(bookingActionErrorFallback)
                            }
                        }
                    },
                    onRetry = { requestId ->
                        trashScope.launch {
                            try {
                                val err = viewModel.retryPendingDispatcharrBooking(requestId)
                                if (!err.isNullOrBlank()) {
                                    viewModel.showToast(err)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                viewModel.showToast(bookingActionErrorFallback)
                            }
                        }
                    },
                    onDismiss = { requestId ->
                        trashScope.launch {
                            try {
                                viewModel.dismissPendingDispatcharrBooking(requestId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                viewModel.showToast(bookingActionErrorFallback)
                            }
                        }
                    },
                )
            }
        }
        if (serverRecordings.isNotEmpty()) {
            item(key = "dsp_rec_hdr", contentType = "dsp_rec_hdr") {
                Text(
                    text = stringResource(Res.string.recordings_dispatcharr_section_title),
                    color = DialbirdAccentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(serverRecordings, key = { "dsp_${it.sourceId}_${it.id}" }, contentType = { "dsp_rec_card" }) { rec ->
                val priv = state.dispatcharrDvrPrivilegesBySource[rec.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
                val saved = if (!replaysLocked) {
                    viewModel.dvr.visibleDispatcharrProgressId(rec, owner)?.let { bookmarks[it] }
                        ?.takeIf { it.profileId == owner && it.positionMs >= 5_000L }
                } else {
                    null
                }
                DispatcharrRecordingCard(
                    rec = rec,
                    privilege = priv,
                    isMutationRestricted = state.isMutationRestricted,
                    replaysLocked = replaysLocked,
                    savedProgress = saved,
                    zone = zone,
                    use24HourTime = state.use24HourTime,
                    activeLocale = activeLocale,
                    isRtl = isRtl,
                    focusRestore = focusRestore,
                    onPlay = { playFocusKey, restart ->
                        focusRestore.mark(playFocusKey)
                        lastPlayedId = null
                        opening = rec to restart
                    },
                    onStop = { viewModel.stopDispatcharrRecording(rec) },
                    onDelete = { delFocusKey ->
                        focusRestore.mark(delFocusKey)
                        removeServer = rec
                    },
                )
            }
        }
        items(allowed, key = { it.id }, contentType = { "rec_card" }) { item ->
            val isChasePlayReady = item.status == Recording.ACTIVE && item.id in chasePlayReadyIds
            val progressKey = PlaybackProgressEntity.buildKey("recording", item.id)
            // Show the recorded position, but use the actual resume policy (including the
            // user's watched threshold and later multipart segments) to choose Play vs Resume.
            val progress = state.progressByKey[progressKey]?.takeIf {
                !replaysLocked && it.profileId == owner && viewModel.getSavedWatchProgress("recording", item.id) != null
            }
            val restoreReq = if (item.id == lastPlayedId) playedCardFocus else null
            val canMoveToTrash = mayManageTrash && viewModel.dvr.isTrashEligible(item)
            LocalRecordingCard(
                item = item,
                isChasePlayReady = isChasePlayReady,
                progress = progress,
                replaysLocked = replaysLocked,
                mutationRestricted = mutationRestricted,
                canMoveToTrash = canMoveToTrash,
                zone = zone,
                use24HourTime = state.use24HourTime,
                activeLocale = activeLocale,
                isRtl = isRtl,
                restoreRequester = restoreReq,
                focusRestore = focusRestore,
                onPlay = { restart ->
                    lastPlayedId = item.id
                    playFromStart = restart
                    playing = item
                },
                onStop = { viewModel.stopRecording(item) },
                onMoveToTrash = { changeTrash(item, true) },
                onDelete = { rmKey ->
                    focusRestore.mark(rmKey)
                    remove = item
                },
                onOpenMore = { moreKey ->
                    focusRestore.mark(moreKey)
                    moreItem = item
                },
            )
        }
    }
    if (showTrash && mayManageTrash) {
        RecordingTrashDialog(
            trashed = trashed,
            zone = zone,
            use24HourTime = state.use24HourTime,
            isTv = state.isTvDevice,
            onRestore = { changeTrash(it, false) },
            onDismiss = { showTrash = false },
        )
    }
    if (picker) {
        RecordingChannelPickerDialog(
            channels = state.visibleChannels,
            onSelect = { ch ->
                picker = false
                target = ch
            },
            onDismiss = { picker = false },
        )
    }
    if (showAddRuleDialog && !state.isMutationRestricted) {
        AddAutoDvrRuleDialog(
            channels = state.visibleChannels,
            defaultPrePad = state.dvrPrePaddingMin,
            defaultPostPad = state.dvrPostPaddingMin,
            existingRules = state.autoDvrRules,
            use24HourTime = state.use24HourTime,
            locale = activeLocale,
            onSaveRecurring = { label, channelId, recurrenceRules, start, duration, prePad, postPad ->
                viewModel.saveRecurringRule(null, label, channelId, recurrenceRules, start, duration, prePad, postPad)
            },
            onSave = { label, ruleType, query, channelId, prePad, postPad ->
                viewModel.addAutoDvrRule(
                    label = label,
                    ruleType = ruleType,
                    matchQuery = query,
                    channelId = channelId,
                    prePad = prePad,
                    postPad = postPad,
                )
            },
            onDismiss = { showAddRuleDialog = false },
        )
    }
    editingRule?.takeIf { !state.isMutationRestricted }?.let { rule ->
        AddAutoDvrRuleDialog(
            channels = state.visibleChannels,
            defaultPrePad = state.dvrPrePaddingMin,
            defaultPostPad = state.dvrPostPaddingMin,
            initialRule = rule,
            existingRules = state.autoDvrRules,
            use24HourTime = state.use24HourTime,
            locale = activeLocale,
            onSaveRecurring = { label, channelId, recurrenceRules, start, duration, prePad, postPad ->
                viewModel.saveRecurringRule(rule.id, label, channelId, recurrenceRules, start, duration, prePad, postPad)
            },
            onSave = { label, ruleType, query, channelId, prePad, postPad ->
                viewModel.updateAutoDvrRule(
                    id = rule.id,
                    label = label,
                    ruleType = ruleType,
                    matchQuery = query,
                    channelId = channelId,
                    prePad = prePad,
                    postPad = postPad,
                )
                editingRule = null
            },
            onDismiss = { editingRule = null },
        )
    }
    target?.takeIf { !state.isMutationRestricted }
        ?.let { ch -> RecordDialog(ch, ch.title, null, null, zone, viewModel) { target = null } }
    moreItem?.let { candidate ->
        allowed.firstOrNull { it.id == candidate.id }
    }?.let { item ->
        val isActiveNonStale = item.status == Recording.ACTIVE && !isStaleSharedNasRecording(item, LocalMinuteClockEpoch.current)
        val canDeletePermanently = !mutationRestricted && !isActiveNonStale && item.status != Recording.SCHEDULED
        RecordingDetailsAndActionsDialog(
            item = item,
            canDeletePermanently = canDeletePermanently,
            zone = zone,
            use24HourTime = state.use24HourTime,
            activeLocale = activeLocale,
            onDeletePermanently = {
                moreItem = null
                remove = item
            },
            onDismiss = { moreItem = null },
        )
    }
    // UI-P2-05 / D02: DialbirdConfirmDialog with explicit irreversible copy and safe initial TV focus on Keep.
    remove?.takeIf { pending ->
        !mutationRestricted && state.recordings.any { it.id == pending.id && it.status == pending.status }
    }?.let { item ->
        val isScheduled = item.status == Recording.SCHEDULED
        DialbirdConfirmDialog(
            title = stringResource(
                if (isScheduled) Res.string.recordings_cancel_dialog_title
                else Res.string.recordings_delete_permanent_title,
            ),
            body = if (isScheduled) {
                item.title
            } else {
                stringResource(Res.string.recordings_delete_permanent_body, item.title)
            },
            confirmLabel = stringResource(
                if (isScheduled) Res.string.recordings_cancel_schedule
                else Res.string.recordings_permanent_delete,
            ),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                viewModel.removeRecording(item)
                remove = null
            },
            onDismiss = { remove = null },
        )
    }
    state.pendingForceRemoveRecording?.let { pending ->
        val bodyText = if (pending.nasTargetMismatch) {
            stringResource(Res.string.recordings_delete_nas_mismatch_body)
        } else {
            val storageName = when (pending.storageLabel) {
                "SMB", "NAS" -> stringResource(Res.string.recordings_badge_nas_smb)
                "SAF" -> stringResource(Res.string.recordings_badge_external_saf)
                else -> stringResource(Res.string.recordings_badge_internal)
            }
            stringResource(Res.string.recordings_delete_storage_failed_body, storageName)
        }
        DialbirdConfirmDialog(
            title = stringResource(Res.string.recordings_delete_storage_failed_title),
            body = bodyText,
            confirmLabel = stringResource(Res.string.recordings_remove_list_only),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = { viewModel.confirmForceRemoveRecordingFromList() },
            onDismiss = { viewModel.dismissForceRemoveRecording() },
        )
    }
    removeRule?.takeIf { !state.isMutationRestricted }?.let { rule ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.recordings_delete_rule_title),
            body = stringResource(Res.string.recordings_delete_rule_body, rule.label),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = rule.id
                removeRule = null
                viewModel.deleteAutoDvrRule(id)
            },
            onDismiss = { removeRule = null },
        )
    }
    removeServer?.let { serverRec ->
        val isScheduled = serverRec.status == DispatcharrRecordingStatus.SCHEDULED
        DialbirdConfirmDialog(
            title = stringResource(if (isScheduled) Res.string.recordings_cancel_dialog_title else Res.string.recordings_delete_dialog_title),
            body = serverRec.title.ifBlank { serverRec.channelName },
            confirmLabel = stringResource(if (isScheduled) Res.string.recordings_cancel_schedule else Res.string.common_delete),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                viewModel.deleteDispatcharrRecording(serverRec)
                removeServer = null
            },
            onDismiss = { removeServer = null },
        )
    }
    playingServer?.takeUnless { replaysLocked }?.let { session ->
        val serverRec = activeServerRow ?: session.recording
        val (uri, headers, originBase) = session.media
        val syntheticItem = remember(serverRec) {
            Recording(
                id = session.progressId,
                channelId = "",
                sourceId = serverRec.sourceId,
                channelTitle = serverRec.channelName,
                groupKey = "",
                feedKey = "",
                title = serverRec.title.ifBlank { serverRec.channelName },
                startMs = serverRec.startEpochSec * 1000L,
                endMs = serverRec.endEpochSec * 1000L,
                status = when (serverRec.status) {
                    DispatcharrRecordingStatus.RECORDING -> Recording.ACTIVE
                    DispatcharrRecordingStatus.STOPPED -> Recording.PARTIAL
                    else -> Recording.COMPLETE
                },
            )
        }
        Dialog(
            onDismissRequest = { playingServer = null },
            properties = adaptiveDialogProperties(secure = state.parent.enabled && state.parent.unlocked),
        ) {
            ProvidePlatformBackHost {
                Box(
                    Modifier
                        .fillMaxSize()
                        .dialbirdPlatformBackDispatch()
                        .desktopTvDpadFocusFallback(state.isTvDevice),
                ) {
                    key(syntheticItem.id, state.activeProfile.id) {
                        SavedPlayer(
                            item = syntheticItem,
                            viewModel = viewModel,
                            profileId = state.activeProfile.id,
                            restart = session.restart,
                            overrideUris = listOf(uri),
                            serverSession = session,
                            httpHeaders = headers,
                            allowedHttpOriginBaseUrl = originBase,
                            onClose = { playingServer = null },
                        )
                    }
                }
            }
        }
    }
    if (current != null) {
        Dialog(
            onDismissRequest = { playing = null; playFromStart = false },
            properties = adaptiveDialogProperties(secure = state.parent.enabled && state.parent.unlocked),
        ) {
            ProvidePlatformBackHost {
                Box(
                    Modifier
                        .fillMaxSize()
                        .dialbirdPlatformBackDispatch()
                        .desktopTvDpadFocusFallback(state.isTvDevice),
                ) {
                    key(current.id, state.activeProfile.id) {
                        SavedPlayer(
                            item = current,
                            viewModel = viewModel,
                            profileId = state.activeProfile.id,
                            restart = playFromStart,
                            onClose = { playing = null; playFromStart = false },
                        )
                    }
                }
            }
        }
    }
}
