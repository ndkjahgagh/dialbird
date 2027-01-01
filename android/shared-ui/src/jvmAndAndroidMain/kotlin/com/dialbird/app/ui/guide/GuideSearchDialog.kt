package com.dialbird.app.ui.guide

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshotFlow
import com.dialbird.app.GuideResultPages
import com.dialbird.app.player.LatencyMetric
import com.dialbird.app.player.SessionPerformance
import com.dialbird.app.player.TuneTimingTracker
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusGroup
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformSystemInfo
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.GuideCombinedSearchResult
import com.dialbird.app.MainUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackOrEscapeKey
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

/**
 * Verifies only security- and access-relevant state between search-snapshot time and click time
 * so unrelated state changes (loading spinners, endpoint latency probes, sync timestamps) never
 * silently drop a valid Guide Library hit click while profile switches, parental changes, module
 * disables, and session locks still fail closed.
 */
internal fun canOpenGuideLibraryHit(
    snapshot: MainUiState,
    current: MainUiState,
    hit: GuideLibraryHit,
): Boolean {
    if (current.activeProfile != snapshot.activeProfile) return false
    if (current.effectiveParentRules != snapshot.effectiveParentRules) return false
    if (!current.showOnDemandTab || current.isProfilePickerVisible || current.isProfileSelectionRequired) return false
    if (current.effectiveParentRules.restricted && current.effectiveParentRules.lockReplays) return false
    if (current.enabledModules != snapshot.enabledModules) return false
    return when {
        hit.key.startsWith("plex:") -> {
            val bound = current.activeProfile.plexHomeUserUuid?.trim().orEmpty()
            current.enabledModules.plex &&
                current.plex.isConfigured &&
                !current.plex.homeSessionLocked &&
                current.plex.sessionRevision == snapshot.plex.sessionRevision &&
                current.plex.accountScope == snapshot.plex.accountScope &&
                current.plex.serverMachineId == snapshot.plex.serverMachineId &&
                current.plex.activeHomeUserUuid.equals(snapshot.plex.activeHomeUserUuid, ignoreCase = true) &&
                (bound.isEmpty() || current.plex.activeHomeUserUuid.equals(bound, ignoreCase = true))
        }
        hit.key.startsWith("jf:") -> {
            current.enabledModules.jellyfin &&
                current.jellyfin.enabled &&
                current.jellyfin.isConfigured &&
                current.jellyfin.sessionRevision == snapshot.jellyfin.sessionRevision &&
                current.jellyfin.serverId == snapshot.jellyfin.serverId &&
                current.jellyfin.serverUrl == snapshot.jellyfin.serverUrl &&
                current.jellyfin.userId == snapshot.jellyfin.userId
        }
        hit.key.startsWith("iptv:") -> {
            val sourceId = hit.key.removePrefix("iptv:").substringBefore(':')
            current.enabledModules.iptvVod &&
                current.iptvVodEnabled &&
                sourceId.isNotBlank() &&
                current.iptvVod.selectedSourceId == sourceId &&
                current.catalogRevision == snapshot.catalogRevision &&
                current.vodCapableSources.any { it.id == sourceId }
        }
        else -> false
    }
}

// Structural equality of immutable provider lists can scan the entire catalog on the UI thread.
internal class SnapshotKey(private val value: Any?) {
    override fun equals(other: Any?) = other is SnapshotKey && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}

private class FocusPress {
    private var pending: Pair<Long, Long>? = null
    fun record() { pending = TuneTimingTracker.defaultMonotonicMs() to SessionPerformance.local.revision }
    fun take() = pending.also { pending = null }
}

private class SearchBackKeyGuard {
    var consumeNextBackUp: Boolean = false
}

@Composable
private fun <T> rememberGuideHits(
    query: String,
    scope: Any,
    resetScope: Any = scope,
    retrySeq: Int = 0,
    search: suspend (String) -> List<T>,
): GuideSearchOutcome<T> {
    // M243: Key retained hit state on (query, resetScope) so in-place catalog refreshes keep the
    // visible list and scroll/focus position while access-scope changes still clear immediately.
    var outcome by remember(query, resetScope) { mutableStateOf<GuideSearchOutcome<T>>(GuideSearchOutcome.Loading) }
    var lastRetrySeq by remember(query, resetScope) { mutableIntStateOf(retrySeq) }
    val currentSearch by rememberUpdatedState(search)
    LaunchedEffect(query, scope, resetScope, retrySeq) {
        if (query.isBlank()) return@LaunchedEffect
        val started = TuneTimingTracker.defaultMonotonicMs()
        val metrics = SessionPerformance.local
        val generation = metrics.revision
        val isManualRetry = retrySeq != lastRetrySeq
        if (isManualRetry) {
            lastRetrySeq = retrySeq
            outcome = GuideSearchOutcome.Loading
        } else {
            delay(200L)
        }
        val queryStart = TuneTimingTracker.defaultMonotonicMs()
        val reply = guideSearchOutcome { currentSearch(query) }
        if (reply is GuideSearchOutcome.Success) {
            metrics.record(LatencyMetric.SEARCH, TuneTimingTracker.defaultMonotonicMs() - queryStart, generation)
            reply.inputTime = started
            reply.generation = generation
        }
        outcome = reply
    }
    return outcome
}

@Composable
private fun GuideSearchViewport(
    modifier: Modifier,
    content: @Composable ColumnScope.(State<Dp>) -> Unit,
) {
    // The controls and results share a scrolling pane. With the keyboard open, a taller
    // inner list can report the last hit visible while its parent still clips that row.
    // Phase-defer the clamped height to LazyColumn's layout block so IME animation frames
    // do not recompose the full search body, controls, or visible result rows.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val listHeightState = rememberUpdatedState(maxHeight.coerceIn(1.dp, 360.dp))
        Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            content(listHeightState)
        }
    }
}

private fun channelQualityBadgeLabel(channel: ChannelEntity): String? = when {
    channel.heightPx >= 2160 -> "4K"
    channel.heightPx >= 720 -> "HD"
    channel.heightPx in 1..719 -> "SD"
    else -> null
}

// A separate focus target keeps the Guide shortcut out of the playback card's semantics tree.
@Composable
private fun GuideChannelSearchRow(
    modifier: Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onJump: (() -> Unit)?,
    content: @Composable RowScope.() -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        DialbirdDoubleRingCard(modifier = modifier.weight(1f), onFocused = onFocused, onClick = onClick) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
        if (onJump != null) {
            DialbirdActionPill(label = stringResource(Res.string.nav_guide_short), maxLines = 1, onClick = onJump)
        }
    }
}

@Composable
internal fun GuideProgramSearchDialog(
    catalog: MainUiState,
    guideStore: DialbirdStore,
    onLibraryHit: (GuideLibraryHit) -> Unit,
    initialQuery: String = "",
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
    onSearchChannels: suspend (String) -> List<ChannelEntity> = { emptyList() },
    onSelectChannel: (ChannelEntity) -> Unit = {},
    onJumpToGuideChannel: ((ChannelEntity) -> Unit)? = null,
    onSelectHit: (EpgSearchResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    val owner = catalog.activeProfile.id
    val allowSaved = guideStore.savedGuideSearches.allowed(owner)
    var saved by remember(owner, allowSaved) { mutableStateOf<SavedGuideSearch?>(null) }
    var showSaved by remember(owner, allowSaved) { mutableStateOf(false) }
    val term = query.trim()
    val tv = catalog.isTvDevice
    val libraryEnabled = tv && catalog.showOnDemandTab && !catalog.isProfilePickerVisible
    val scope = remember(
        catalog.activeProfile, catalog.effectiveParentRules, SnapshotKey(catalog.visibleChannels), catalog.catalogRevision,
        SnapshotKey(catalog.channelPrefs), saved, activeTimeZone.id,
        catalog.recordings.takeIf { saved?.excludeRecorded == true },
        catalog.dispatcharrRecordings.takeIf { saved?.excludeRecorded == true },
    ) { Any() }
    // Refresh the result snapshots on catalog changes while keeping scroll and focus within
    // this query and access scope. No stale search results survive an access or source change.
    val enabledSourceIds = remember(catalog.sources) { catalog.sources.filter { it.enabled }.map { it.id }.toSet() }
    val navigationScope = remember(catalog.activeProfile, catalog.effectiveParentRules, saved, activeTimeZone.id, enabledSourceIds) { Any() }
    var retrySeq by remember { mutableIntStateOf(0) }
    val channelOutcome = rememberGuideHits(term, scope, resetScope = navigationScope, retrySeq = retrySeq) {
        val hits = onSearchChannels(it)
        if (hits is GuideResultPages<*>) hits else hits.distinctBy { ch -> ch.channelId }
    }
    val channelHits = channelOutcome.itemsOrNull
    val combinedSearchOutcome = rememberGuideHits(term, scope to catalog.epgRevision, resetScope = navigationScope, retrySeq = retrySeq) { q ->
        val preset = saved
        if (preset != null) {
            listOf(
                GuideCombinedSearchResult(
                    programHits = guideStore.runSavedGuideSearch(owner, preset)
                        .distinctBy { hit -> hit.channel.channelId to hit.program.startEpochSec },
                    liveNowHits = emptyList(),
                ),
            )
        } else {
            val combined = guideStore.searchGuideProgramsAndLiveNow(
                query = q,
                includeCatchupDays = 7,
                programLimit = 150,
                liveLimit = 60,
            )
            listOf(
                combined.copy(
                    programHits = combined.programHits.distinctBy { hit -> hit.channel.channelId to hit.program.startEpochSec },
                ),
            )
        }
    }
    val combinedSearchHits = combinedSearchOutcome.itemsOrNull?.firstOrNull()
    var liveHits by remember(term, scope, combinedSearchHits) { mutableStateOf(combinedSearchHits?.liveNowHits.orEmpty()) }
    LaunchedEffect(term, scope, combinedSearchHits) {
        if (saved != null || combinedSearchHits == null) return@LaunchedEffect
        while (true) {
            delay(60_000L)
            val refreshed = guideSearchOutcome { guideStore.searchLiveNowMatches(term, limit = 60) }
            refreshed.itemsOrNull?.let { liveHits = it }
        }
    }
    val allowCatchup = !(catalog.effectiveParentRules.restricted && catalog.effectiveParentRules.lockReplays)
    val filteredPrograms = remember(
        saved != null, combinedSearchHits, liveHits, nowSec, allowCatchup, catalog.catchupCapableSourceIds,
    ) {
        if (combinedSearchHits == null) {
            null
        } else {
            buildFilteredGuideProgramSearch(
                isSavedPreset = saved != null,
                programHits = combinedSearchHits.programHits.filter { (channel, program) ->
                    program.endEpochSec > nowSec || resolveGuideProgramReplayEligibility(
                        channel, program, nowSec, allowCatchup,
                        isProgramSyntheticCatchupEligible(channel, program, nowSec, catalog.catchupCapableSourceIds),
                    ) in listOf(GuideProgramReplayEligibility.DIRECT, GuideProgramReplayEligibility.SYNTHETIC)
                },
                liveNowHits = liveHits.filter { hit -> hit.program?.let { nowSec in it.startEpochSec until it.endEpochSec } != false },
            )
        }
    }
    val libraryScope = remember(
        scope, SnapshotKey(catalog.iptvVod), SnapshotKey(catalog.plex), SnapshotKey(catalog.jellyfin), catalog.enabledModules,
        SnapshotKey(catalog.sources), catalog.iptvVodEnabled, libraryEnabled,
    ) { Any() }
    val libraryOutcome = if (libraryEnabled) {
        rememberGuideHits(term, libraryScope, retrySeq = retrySeq) { searchGuideLibrary(catalog, it) }
    } else {
        GuideSearchOutcome.Success(emptyList())
    }
    val libraryHits = libraryOutcome.itemsOrNull
    var manualTab by remember(libraryEnabled, navigationScope) { mutableStateOf<GuideSearchTab?>(null) }
    // Automatic selection follows each result set. Only an explicit tab choice is sticky.
    val selectedTab = guideResultTab(
        manual = manualTab,
        savedSearch = saved != null,
        channelsEmpty = tv && term.isNotEmpty() && channelHits?.isEmpty() == true,
        hasPrograms = filteredPrograms?.isEmpty == false,
    )
    val liveNowResults = if (!tv || selectedTab == GuideSearchTab.PROGRAMS) {
        filteredPrograms?.liveNowResults.orEmpty()
    } else {
        emptyList()
    }
    val channelResults = if ((!tv && saved == null) || (tv && selectedTab == GuideSearchTab.CHANNELS)) {
        channelHits.orEmpty()
    } else {
        emptyList()
    }
    val results = if (!tv || selectedTab == GuideSearchTab.PROGRAMS) {
        filteredPrograms?.upcomingResults.orEmpty()
    } else {
        emptyList()
    }
    val library = if (selectedTab == GuideSearchTab.LIBRARY) libraryHits.orEmpty() else emptyList()
    val hasSearchError = if (!tv) {
        channelOutcome is GuideSearchOutcome.Error || combinedSearchOutcome is GuideSearchOutcome.Error
    } else {
        when (selectedTab) {
            GuideSearchTab.CHANNELS -> channelOutcome is GuideSearchOutcome.Error
            GuideSearchTab.PROGRAMS -> combinedSearchOutcome is GuideSearchOutcome.Error
            GuideSearchTab.LIBRARY -> libraryOutcome is GuideSearchOutcome.Error
        }
    }
    val searching = if (!tv) {
        channelOutcome is GuideSearchOutcome.Loading || combinedSearchOutcome is GuideSearchOutcome.Loading
    } else {
        when (selectedTab) {
            GuideSearchTab.CHANNELS -> channelOutcome is GuideSearchOutcome.Loading
            GuideSearchTab.PROGRAMS -> combinedSearchOutcome is GuideSearchOutcome.Loading
            GuideSearchTab.LIBRARY -> libraryOutcome is GuideSearchOutcome.Loading
        }
    }
    val searchFocus = remember { FocusRequester() }
    val positions = remember(term, navigationScope) { GuideSearchPositions() }
    val lists = remember(term, navigationScope) { GuideSearchTab.entries.associateWith { LazyListState() } }
    val listState = lists.getValue(selectedTab)
    val pages = when {
        selectedTab == GuideSearchTab.CHANNELS && (tv || liveNowResults.isEmpty() && results.isEmpty()) -> channelResults as? GuideResultPages<*>
        tv && selectedTab == GuideSearchTab.LIBRARY -> library as? GuideResultPages<*>
        else -> null
    }
    val keys = pages?.keys ?: remember(liveNowResults, channelResults, results, library) {
        // Phone focus uses native scrolling. Avoid rebuilding a flat list of focus IDs.
        if (!tv && channelResults is GuideResultPages<*> && channelResults.isNotEmpty()) {
            return@remember channelResults.keys
        }
        liveNowResults.map { "gs_live_${it.channel.channelId}" } +
            channelResults.map { "gs_ch_${it.channelId}" } +
            results.map { "gs_${it.channel.channelId}_${it.program.startEpochSec}" } +
            library.map { it.key }
    }
    LaunchedEffect(pages?.revision, listState) {
        if (pages == null) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }.collect { index ->
            if (index != null) pages.prefetch(index)
        }
    }
    val visibleReply = when (selectedTab) {
        GuideSearchTab.CHANNELS -> channelOutcome
        GuideSearchTab.PROGRAMS -> combinedSearchOutcome
        GuideSearchTab.LIBRARY -> libraryOutcome
    } as? GuideSearchOutcome.Success<*>
    // A result loaded on a hidden tab must not include the time spent browsing another tab.
    androidx.compose.runtime.SideEffect {
        if (tv) {
            if (selectedTab != GuideSearchTab.CHANNELS) (channelOutcome as? GuideSearchOutcome.Success)?.inputTime = 0L
            if (selectedTab != GuideSearchTab.PROGRAMS) (combinedSearchOutcome as? GuideSearchOutcome.Success)?.inputTime = 0L
            if (selectedTab != GuideSearchTab.LIBRARY) (libraryOutcome as? GuideSearchOutcome.Success)?.inputTime = 0L
        }
    }
    LaunchedEffect(term, selectedTab, visibleReply, keys.isEmpty()) {
        if (visibleReply == null || keys.isEmpty() || visibleReply.inputTime == 0L) return@LaunchedEffect
        // Measure only the active tab, once the result list has actually reached layout.
        val started = visibleReply.inputTime
        visibleReply.inputTime = 0L
        repeat(5) {
            withFrameNanos { }
            if (listState.layoutInfo.visibleItemsInfo.any { cell -> cell.key in keys }) {
                SessionPerformance.local.record(
                    LatencyMetric.RESULTS, TuneTimingTracker.defaultMonotonicMs() - started, visibleReply.generation,
                )
                return@LaunchedEffect
            }
        }
    }
    var pending by remember(term, navigationScope) { mutableStateOf<Pair<GuideSearchTab, Int>?>(null) }
    val rowTargets = remember(term, navigationScope) { mutableMapOf<String, FocusRequester>() }
    var cursorId by remember(term, navigationScope, selectedTab) { mutableStateOf<String?>(null) }
    val focusPress = remember(term, navigationScope, selectedTab, pages?.revision) { FocusPress() }
    LaunchedEffect(cursorId, focusPress) {
        val pressed = focusPress.take() ?: return@LaunchedEffect
        withFrameNanos { }
        val elapsed = TuneTimingTracker.defaultMonotonicMs() - pressed.first
        if (elapsed in 0L..2_000L) SessionPerformance.local.record(LatencyMetric.HIGHLIGHT, elapsed, pressed.second)
    }
    var resultsFocused by remember(term, navigationScope) { mutableStateOf(false) }
    LaunchedEffect(scope, libraryScope, pages?.revision) {
        if (tv && resultsFocused && pending == null) pending = selectedTab to 0
    }
    val tabTargets = remember { GuideSearchTab.entries.associateWith { FocusRequester() } }
    val backGuard = remember { SearchBackKeyGuard() }
    val requested = pending
    val requestedIndex = requested?.takeIf { it.first == selectedTab }?.let {
        positions.target(selectedTab, keys, it.second)
    }
    val targetKey = requestedIndex?.let { index ->
        pages?.window(index)?.focusId ?: keys[index]
    }
    @Composable
    fun rowModifier(id: String): Modifier {
        if (!tv) return Modifier
        val requester = remember(id) { FocusRequester() }
        DisposableEffect(rowTargets, id, requester) {
            rowTargets[id] = requester
            onDispose { if (rowTargets[id] === requester) rowTargets.remove(id) }
        }
        return Modifier.onFocusChanged { if (it.hasFocus) cursorId = id }.focusRequester(requester)
    }
    LaunchedEffect(requested, selectedTab, keys, searching) {
        if (requested == null || requested.first != selectedTab || searching) return@LaunchedEffect
        if (requestedIndex != null && targetKey != null) {
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) {
                listState.scrollToItem(guideSearchRenderedIndex(requestedIndex, liveNowResults.size))
            }
            // Lazy items can attach after the first layout pass on slower TVs.
            var focused = false
            for (attempt in 1..5) {
                withFrameNanos { }
                if (listState.layoutInfo.visibleItemsInfo.any { it.key == targetKey } &&
                    runCatching { rowTargets[targetKey]?.requestFocus() }.getOrNull() == true
                ) {
                    focused = true
                    break
                }
            }
            if (!focused) runCatching { tabTargets.getValue(selectedTab).requestFocus() }
        }
        pending = null
    }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    if (showSaved && allowSaved) {
        SavedGuideSearchDialog(
            guideStore.savedGuideSearches, owner, term, saved,
            onRun = {
                saved = it
                query = it.query
                manualTab = null
                showSaved = false
            },
            onRemoved = {
                saved = null
                showSaved = false
            },
            onDismiss = { showSaved = false },
        )
        return
    }
    AdaptiveDialogScaffold(
        title = stringResource(if (libraryEnabled) Res.string.common_search else Res.string.guide_search_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = searchFocus,
    ) {
        GuideSearchViewport(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .onPreviewKeyEvent { event ->
                    if (!tv) return@onPreviewKeyEvent false
                    if (event.isBackOrEscapeKey()) {
                        when (event.type) {
                            KeyEventType.KeyUp -> {
                                if (backGuard.consumeNextBackUp) {
                                    backGuard.consumeNextBackUp = false
                                    return@onPreviewKeyEvent true
                                }
                            }
                            KeyEventType.KeyDown -> {
                                if (backGuard.consumeNextBackUp && event.dialbirdRepeatCount > 0) {
                                    return@onPreviewKeyEvent true
                                }
                                backGuard.consumeNextBackUp = false
                            }
                            else -> {}
                        }
                    } else if (event.type == KeyEventType.KeyDown) {
                        backGuard.consumeNextBackUp = false
                    }
                    false
                },
        ) { listHeightState ->
            val voiceSearchGuideDesc = stringResource(Res.string.a11y_voice_search_guide)
            val voiceSearchGuidePrompt = stringResource(Res.string.guide_search_voice_prompt)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClubhouseTextField(
                    value = query,
                    onValueChange = {
                        saved = null
                        query = it
                    },
                    label = { Text(stringResource(Res.string.guide_search_input_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(searchFocus),
                )
                if (isVoiceAvailable && launchVoice != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_voice),
                        accentTint = DialbirdGold,
                        contentDescription = voiceSearchGuideDesc,
                        onClick = {
                            launchVoice(voiceSearchGuidePrompt) { spoken ->
                                saved = null
                                query = spoken
                            }
                        },
                    )
                }
                if (query.isNotBlank()) {
                    DialbirdActionPill(stringResource(Res.string.common_clear)) {
                        saved = null
                        query = ""
                        runCatching { searchFocus.requestFocus() }
                    }
                }
            }
            if (allowSaved) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(stringResource(Res.string.guide_saved_searches), selected = saved != null) { showSaved = true }
                    saved?.let { active ->
                        DialbirdActionPill(active.name + " · " + stringResource(Res.string.common_reset)) { saved = null }
                    }
                }
            }
            if (tv && term.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (tab in GuideSearchTab.entries) {
                        if (tab == GuideSearchTab.LIBRARY && !libraryEnabled) continue
                        val (label, countText) = when (tab) {
                            GuideSearchTab.CHANNELS -> Res.string.nav_channels_short to when (channelOutcome) {
                                is GuideSearchOutcome.Loading -> "…"
                                is GuideSearchOutcome.Error -> "!"
                                is GuideSearchOutcome.Success -> channelOutcome.items.size.toString()
                            }
                            GuideSearchTab.PROGRAMS -> Res.string.browse_matching_shows to when (combinedSearchOutcome) {
                                is GuideSearchOutcome.Loading -> "…"
                                is GuideSearchOutcome.Error -> "!"
                                is GuideSearchOutcome.Success -> (filteredPrograms?.totalCount ?: 0).toString()
                            }
                            GuideSearchTab.LIBRARY -> Res.string.nav_on_demand_short to when (libraryOutcome) {
                                is GuideSearchOutcome.Loading -> "…"
                                is GuideSearchOutcome.Error -> "!"
                                is GuideSearchOutcome.Success -> libraryOutcome.items.size.toString()
                            }
                        }
                        val activate = {
                            manualTab = tab
                            pending = tab to 0
                        }
                        DialbirdActionPill(
                            label = "${stringResource(label)} ($countText)",
                            selected = tab == selectedTab,
                            selectable = true,
                            focusRequester = tabTargets.getValue(tab),
                            modifier = Modifier.onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || !event.isDpadDownKey()) {
                                    false
                                } else if (tab == selectedTab && hasSearchError && keys.isEmpty()) {
                                    // P15-02: Let normal D-pad Down reach the Retry button on search failure.
                                    false
                                } else {
                                    activate()
                                    true
                                }
                            },
                            onClick = activate,
                        )
                    }
                }
                if (selectedTab == GuideSearchTab.LIBRARY) {
                    Text(stringResource(Res.string.guide_library_scope), color = DialbirdTextMuted, fontSize = 12.sp)
                }
            }
            if (term.isNotEmpty() && hasSearchError) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(Res.string.guide_search_failed),
                        color = DialbirdRose,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_retry),
                        selected = keys.isEmpty(),
                        onClick = { retrySeq++ },
                    )
                }
            }
            when {
                query.isBlank() -> {
                    Text(
                        stringResource(Res.string.guide_search_hint),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                }
                hasSearchError && keys.isEmpty() -> Unit
                searching && keys.isEmpty() -> {
                    Text(stringResource(if (tv) Res.string.common_loading else Res.string.guide_searching_schedule), color = DialbirdTextMuted, fontSize = 13.sp)
                }
                keys.isEmpty() -> {
                    Text(stringResource(if (tv) Res.string.guide_tab_empty else Res.string.guide_search_no_results), color = DialbirdTextMuted, fontSize = 13.sp)
                }
                else -> {
                    val liveBadgeLabel = stringResource(Res.string.common_live)
                    val verifiedGameBadgeLabel = stringResource(Res.string.search_verified_game_badge)
                    val catchupBadgeLabel = stringResource(Res.string.common_catchup)
                    val upcomingBadgeLabel = stringResource(Res.string.common_upcoming)
                    val guideShortLabel = stringResource(Res.string.nav_guide_short)
                    val liveNowSectionLabel = stringResource(Res.string.search_live_now_section)
                    val channelsShortLabel = stringResource(Res.string.nav_channels_short)
                    val upcomingSectionLabel = stringResource(Res.string.search_upcoming_section)
                    PlatformBackHandler(enabled = tv && resultsFocused) {
                        pending = null
                        runCatching { tabTargets.getValue(selectedTab).requestFocus() }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().layout { measurable, constraints ->
                            val maxPx = listHeightState.value.roundToPx().coerceAtLeast(1)
                            val minPx = minOf(120.dp.roundToPx(), maxPx)
                            val placeable = measurable.measure(constraints.copy(minHeight = minPx, maxHeight = maxPx))
                            layout(placeable.width, placeable.height) {
                                placeable.placeRelative(0, 0)
                            }
                        }
                            .onFocusChanged {
                                resultsFocused = it.hasFocus
                                if (!it.hasFocus) focusPress.take()
                            }.focusGroup()
                            .onPreviewKeyEvent { event ->
                            if (!tv || (event.key == Key.Back && PlatformSystemInfo.sdkInt > 0)) return@onPreviewKeyEvent false
                            if (event.isBackOrEscapeKey()) {
                                return@onPreviewKeyEvent when (event.type) {
                                    KeyEventType.KeyDown -> {
                                        if (event.dialbirdRepeatCount > 0) {
                                            backGuard.consumeNextBackUp
                                        } else {
                                            pending = null
                                            val moved = runCatching { tabTargets.getValue(selectedTab).requestFocus() }.getOrDefault(false)
                                            if (moved) backGuard.consumeNextBackUp = true
                                            moved
                                        }
                                    }
                                    KeyEventType.KeyUp -> {
                                        if (backGuard.consumeNextBackUp) {
                                            backGuard.consumeNextBackUp = false
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    else -> false
                                }
                            }
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            if (event.key == Key.DirectionDown || event.key == Key.DirectionUp ||
                                event.isPageDownKey() || event.isPageUpKey()
                            ) focusPress.record()
                            val page = (listState.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
                            val delta = when {
                                event.isPageUpKey() || event.isChannelUpKey() -> -page
                                event.isPageDownKey() || event.isChannelDownKey() -> page
                                else -> return@onPreviewKeyEvent false
                            }
                            pending = selectedTab to delta
                            true
                        },
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (liveNowResults.isNotEmpty()) {
                            item(key = "gs_hdr_live_now", contentType = "gs_header") {
                                Text(
                                    text = "$liveNowSectionLabel (${liveNowResults.size})",
                                    color = DialbirdLiveGreen,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            items(liveNowResults, key = { "gs_live_${it.channel.channelId}" }, contentType = { "gs_live_now" }) { hit ->
                                val ch = hit.channel
                                val pref = channelPrefs[ch.channelId]
                                val dispTitle = pref?.customTitle?.takeIf { it.isNotBlank() }
                                    ?: guideStore.resolveDisplayChannelTitle(ch, catalog)
                                val numPrefix = ch.channelNumber?.let { "$it · " }.orEmpty()
                                val qualityTag = channelQualityBadgeLabel(ch)
                                val prog = hit.program
                                val headline = hit.verifiedGameLabel.ifBlank { prog?.title.orEmpty() }.ifBlank { dispTitle }
                                val timeSuffix = remember(prog, activeTimeZone, use24Hour, activeLocale, isRtl) {
                                    prog?.let { p ->
                                        val range = LocaleFormatters.bidiWrap(
                                            "${formatEpochClock(p.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(p.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                                            isRtl,
                                        )
                                        " · $range"
                                    }.orEmpty()
                                }
                                val id = "gs_live_${ch.channelId}"
                                GuideChannelSearchRow(
                                    modifier = rowModifier(id),
                                    onFocused = { positions.focused(selectedTab, keys, id) },
                                    onClick = { onSelectChannel(ch) },
                                    onJump = onJumpToGuideChannel?.let { jump -> { jump(ch) } },
                                ) {
                                    ChannelBadgeOrLogo(ch, size = 34.dp, prioritize = cursorId == id)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = "$numPrefix$dispTitle",
                                                color = DialbirdWhite,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (qualityTag != null) {
                                                DialbirdMetadataTag(qualityTag, DialbirdAccentText)
                                            }
                                            DialbirdMetadataTag(liveBadgeLabel, DialbirdLiveGreen)
                                            if (hit.isVerifiedLiveGame) {
                                                DialbirdMetadataTag(verifiedGameBadgeLabel, DialbirdGold)
                                            }
                                        }
                                        Text(
                                            text = "$headline$timeSuffix",
                                            color = DialbirdTextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                        if (channelResults.isNotEmpty()) {
                            if (!tv) item(key = "gs_hdr_channels", contentType = "gs_header") {
                                Text(
                                    text = "$channelsShortLabel (${channelResults.size})",
                                    color = DialbirdAccentText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            items(channelResults, key = { "gs_ch_${it.channelId}" }, contentType = { "gs_channel" }) { ch ->
                                val pref = channelPrefs[ch.channelId]
                                val channelPages = channelResults as? GuideResultPages<*>
                                val suggested = channelPages != null && channelPages.exactCount < channelPages.size &&
                                    channelPages.keys.indexOf("gs_ch_${ch.channelId}") >= channelPages.exactCount
                                val dispTitle = pref?.customTitle?.takeIf { it.isNotBlank() }
                                    ?: guideStore.resolveDisplayChannelTitle(ch, catalog)
                                val numPrefix = (if (suggested) stringResource(Res.string.guide_suggestion) + " · " else "") +
                                    ch.channelNumber?.let { "$it · " }.orEmpty()
                                val schedule = epgByChannelId[ch.channelId].orEmpty()
                                // Selection can change only at an airing boundary. Support clock
                                // corrections and arbitrary schedule order without rounding to minutes.
                                val edges = remember(schedule) {
                                    LongArray(schedule.size * 2) { i ->
                                        val p = schedule[i / 2]
                                        if (i % 2 == 0) p.startEpochSec else p.endEpochSec
                                    }.apply { sort() }
                                }
                                val nowProg = remember(schedule, edges.binarySearch(nowSec)) {
                                    EpgSelectionPolicy.selectCurrentAndNext(schedule, nowSec).first
                                }
                                val rawGroupLabel = pref?.customGroup?.takeIf { it.isNotBlank() } ?: ch.bucket.ifBlank { ch.rawGroup }
                                val groupLabel = DialbirdStringMappers.localizedBucketLabel(rawGroupLabel)
                                val subText = if (nowProg != null && nowProg.title.isNotBlank()) {
                                    "$groupLabel · ${nowProg.title}"
                                } else {
                                    groupLabel
                                }
                                val id = "gs_ch_${ch.channelId}"
                                GuideChannelSearchRow(
                                    modifier = rowModifier(id),
                                    onFocused = { positions.focused(selectedTab, keys, id) },
                                    onClick = { onSelectChannel(ch) },
                                    onJump = onJumpToGuideChannel?.let { jump -> { jump(ch) } },
                                ) {
                                    ChannelBadgeOrLogo(ch, size = 34.dp, prioritize = cursorId == id)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = "$numPrefix$dispTitle",
                                                color = DialbirdWhite,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            DialbirdMetadataTag(liveBadgeLabel, DialbirdLiveGreen)
                                        }
                                        if (subText.isNotBlank()) {
                                            Text(
                                                text = subText,
                                                color = DialbirdTextMuted,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        items(library, key = { it.key }, contentType = { "gs_library" }) { hit ->
                            DialbirdDoubleRingCard(
                                modifier = rowModifier(hit.key),
                                onFocused = { positions.focused(selectedTab, keys, hit.key) },
                                onClick = { onLibraryHit(hit) },
                            ) {
                                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(hit.title, Modifier.weight(1f), color = DialbirdWhite, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    DialbirdMetadataTag(hit.provider, DialbirdAccentText)
                                }
                            }
                        }
                        if (results.isNotEmpty() && (!tv || liveNowResults.isNotEmpty())) {
                            item(key = "gs_hdr_programs", contentType = "gs_header") {
                                Text(
                                    text = "${if (liveNowResults.isNotEmpty()) upcomingSectionLabel else guideShortLabel} (${results.size})",
                                    color = DialbirdAccentText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(top = if (channelResults.isNotEmpty() || liveNowResults.isNotEmpty()) 6.dp else 0.dp),
                                )
                            }
                        }
                        items(results, key = { "gs_${it.channel.channelId}_${it.program.startEpochSec}" }, contentType = { "gs_program" }) { hit ->
                            val prog = hit.program
                            val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
                            val syntheticEligible = isProgramSyntheticCatchupEligible(
                                channel = hit.channel,
                                program = prog,
                                nowSec = nowSec,
                                catchupCapableSourceIds = catalog.catchupCapableSourceIds,
                            )
                            val replayEligibility = resolveGuideProgramReplayEligibility(
                                channel = hit.channel,
                                program = prog,
                                nowSec = nowSec,
                                allowCatchup = allowCatchup,
                                isSyntheticCatchupEligible = syntheticEligible,
                            )
                            val isPastCatchup = replayEligibility == GuideProgramReplayEligibility.DIRECT ||
                                replayEligibility == GuideProgramReplayEligibility.SYNTHETIC
                            val dayStr = remember(prog.startEpochSec, activeTimeZone, activeLocale) {
                                LocaleFormatters.formatDayDate(
                                    epochMillis = prog.startEpochSec * 1000L,
                                    zoneId = activeTimeZone.toZoneId(),
                                    locale = activeLocale,
                                )
                            }
                            val timeRange = remember(prog, activeTimeZone, use24Hour, activeLocale, isRtl) {
                                LocaleFormatters.bidiWrap(
                                    "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                                    isRtl,
                                )
                            }
                            val id = "gs_${hit.channel.channelId}_${hit.program.startEpochSec}"
                            val channelTitle = guideStore.resolveDisplayChannelTitle(hit.channel, catalog)
                            DialbirdDoubleRingCard(
                                modifier = rowModifier(id),
                                onFocused = { positions.focused(selectedTab, keys, id) },
                                onClick = { onSelectHit(hit) },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ChannelBadgeOrLogo(hit.channel, size = 34.dp, prioritize = cursorId == id)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = prog.title.ifBlank { channelTitle },
                                                color = DialbirdWhite,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            when {
                                                isLive -> DialbirdMetadataTag(liveBadgeLabel, DialbirdLiveGreen)
                                                isPastCatchup -> DialbirdMetadataTag(catchupBadgeLabel, DialbirdAccentText)
                                                else -> DialbirdMetadataTag(upcomingBadgeLabel, DialbirdTextMuted)
                                            }
                                        }
                                        Text(
                                            text = "$channelTitle · $dayStr · $timeRange",
                                            color = DialbirdTextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (prog.description.isNotBlank()) {
                                            Text(
                                                text = prog.description,
                                                color = DialbirdTextSubtle,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
