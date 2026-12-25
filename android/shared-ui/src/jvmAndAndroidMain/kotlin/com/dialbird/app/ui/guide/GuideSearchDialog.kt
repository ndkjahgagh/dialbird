package com.dialbird.app.ui.guide

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
                current.plex.activeHomeUserUuid.equals(snapshot.plex.activeHomeUserUuid, ignoreCase = true) &&
                (bound.isEmpty() || current.plex.activeHomeUserUuid.equals(bound, ignoreCase = true))
        }
        hit.key.startsWith("jf:") -> {
            current.enabledModules.jellyfin &&
                current.jellyfin.enabled &&
                current.jellyfin.isConfigured &&
                current.jellyfin.sessionRevision == snapshot.jellyfin.sessionRevision &&
                current.jellyfin.userId == snapshot.jellyfin.userId
        }
        hit.key.startsWith("iptv:") -> {
            val sourceId = hit.key.removePrefix("iptv:").substringBefore(':')
            current.enabledModules.iptvVod &&
                current.iptvVodEnabled &&
                sourceId.isNotBlank() &&
                current.vodCapableSources.any { it.id == sourceId }
        }
        else -> true
    }
}

private class SearchBackKeyGuard {
    var consumeNextBackUp: Boolean = false
}

@Composable
private fun <T> rememberGuideHits(
    query: String,
    scope: Any,
    retrySeq: Int = 0,
    search: suspend (String) -> List<T>,
): GuideSearchOutcome<T> {
    // M243: Key hit state on (query, scope) only so live EPG/games refreshes update in place
    // without collapsing the Live Now band or dropping TV focus.
    var outcome by remember(query, scope) { mutableStateOf<GuideSearchOutcome<T>>(GuideSearchOutcome.Loading) }
    var lastRetrySeq by remember(query, scope) { mutableIntStateOf(retrySeq) }
    val currentSearch by rememberUpdatedState(search)
    LaunchedEffect(query, scope, retrySeq) {
        if (query.isBlank()) return@LaunchedEffect
        val isManualRetry = retrySeq != lastRetrySeq
        if (isManualRetry) {
            lastRetrySeq = retrySeq
            outcome = GuideSearchOutcome.Loading
        } else {
            delay(200L)
        }
        outcome = guideSearchOutcome { currentSearch(query) }
    }
    return outcome
}

private fun channelQualityBadgeLabel(channel: ChannelEntity): String? = when {
    channel.heightPx >= 2160 -> "4K"
    channel.heightPx >= 720 -> "HD"
    channel.heightPx in 1..719 -> "SD"
    else -> null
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
        catalog.activeProfile, catalog.effectiveParentRules, catalog.visibleChannels, saved, activeTimeZone.id,
        catalog.recordings.takeIf { saved?.excludeRecorded == true },
        catalog.dispatcharrRecordings.takeIf { saved?.excludeRecorded == true },
    ) { Any() }
    var retrySeq by remember { mutableIntStateOf(0) }
    val channelOutcome = rememberGuideHits(term, scope, retrySeq = retrySeq) {
        onSearchChannels(it).distinctBy { ch -> ch.channelId }
    }
    val channelHits = channelOutcome.itemsOrNull
    val combinedSearchOutcome = rememberGuideHits(term, scope, retrySeq = retrySeq) { q ->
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
    val filteredPrograms = remember(saved != null, combinedSearchHits, liveHits) {
        if (combinedSearchHits == null) {
            null
        } else {
            buildFilteredGuideProgramSearch(
                isSavedPreset = saved != null,
                programHits = combinedSearchHits.programHits,
                liveNowHits = liveHits,
            )
        }
    }
    val libraryScope = remember(
        scope, catalog.iptvVod, catalog.plex, catalog.jellyfin, catalog.enabledModules,
        catalog.sources, catalog.iptvVodEnabled, libraryEnabled,
    ) { Any() }
    val libraryOutcome = if (libraryEnabled) {
        rememberGuideHits(term, libraryScope, retrySeq = retrySeq) { searchGuideLibrary(catalog, it).distinctBy { hit -> hit.key } }
    } else {
        GuideSearchOutcome.Success(emptyList())
    }
    val libraryHits = libraryOutcome.itemsOrNull
    var selectedTab by remember(libraryEnabled) { mutableStateOf(GuideSearchTab.CHANNELS) }
    var userSelectedTabManually by remember(term, scope) { mutableStateOf(false) }
    LaunchedEffect(tv, term, userSelectedTabManually, selectedTab, channelHits, filteredPrograms) {
        if (tv &&
            term.isNotEmpty() &&
            !userSelectedTabManually &&
            selectedTab == GuideSearchTab.CHANNELS &&
            channelHits != null &&
            channelHits.isEmpty() &&
            filteredPrograms != null &&
            !filteredPrograms.isEmpty
        ) {
            selectedTab = GuideSearchTab.PROGRAMS
        }
    }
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
    val allowCatchup = !(catalog.effectiveParentRules.restricted && catalog.effectiveParentRules.lockReplays)
    val searchFocus = remember { FocusRequester() }
    val positions = remember(term, scope) { GuideSearchPositions() }
    val lists = remember(term, scope) { GuideSearchTab.entries.associateWith { LazyListState() } }
    val listState = lists.getValue(selectedTab)
    val keys = remember(liveNowResults, channelResults, results, library) {
        liveNowResults.map { "gs_live_${it.channel.channelId}" } +
            channelResults.map { "gs_ch_${it.channelId}" } +
            results.map { "gs_${it.channel.channelId}_${it.program.startEpochSec}" } +
            library.map { it.key }
    }
    var pending by remember(term, scope) { mutableStateOf<Pair<GuideSearchTab, Int>?>(null) }
    val rowTargets = remember(term, scope) { mutableMapOf<String, FocusRequester>() }
    val tabTargets = remember { GuideSearchTab.entries.associateWith { FocusRequester() } }
    val backGuard = remember { SearchBackKeyGuard() }
    val requested = pending
    val requestedIndex = requested?.takeIf { it.first == selectedTab }?.let {
        positions.target(selectedTab, keys, it.second)
    }
    val targetKey = requestedIndex?.let { keys[it] }
    fun rowModifier(id: String): Modifier = if (tv) Modifier.focusRequester(rowTargets.getOrPut(id) { FocusRequester() }) else Modifier
    LaunchedEffect(requested, selectedTab, keys, searching) {
        if (requested == null || requested.first != selectedTab || searching) return@LaunchedEffect
        if (requestedIndex != null && targetKey != null) {
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) listState.scrollToItem(requestedIndex)
            withFrameNanos { }
            val focused = runCatching { rowTargets[targetKey]?.requestFocus() }.getOrNull()
            if (focused != true) runCatching { tabTargets.getValue(selectedTab).requestFocus() }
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
                selectedTab = GuideSearchTab.PROGRAMS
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
                            userSelectedTabManually = true
                            selectedTab = tab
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
                    var resultsFocused by remember { mutableStateOf(false) }
                    val liveBadgeLabel = stringResource(Res.string.common_live)
                    val verifiedGameBadgeLabel = stringResource(Res.string.search_verified_game_badge)
                    val guideShortLabel = stringResource(Res.string.nav_guide_short)
                    val catchupBadgeLabel = stringResource(Res.string.common_catchup)
                    val upcomingBadgeLabel = stringResource(Res.string.common_upcoming)
                    val liveNowSectionLabel = stringResource(Res.string.search_live_now_section)
                    val channelsShortLabel = stringResource(Res.string.nav_channels_short)
                    val upcomingSectionLabel = stringResource(Res.string.search_upcoming_section)
                    PlatformBackHandler(enabled = tv && resultsFocused) {
                        pending = null
                        runCatching { tabTargets.getValue(selectedTab).requestFocus() }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                            .onFocusChanged { resultsFocused = it.hasFocus }.focusGroup()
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
                                val timeSuffix = prog?.let { p ->
                                    val range = LocaleFormatters.bidiWrap(
                                        "${formatEpochClock(p.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(p.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                                        isRtl,
                                    )
                                    " · $range"
                                }.orEmpty()
                                val id = "gs_live_${ch.channelId}"
                                DialbirdDoubleRingCard(
                                    modifier = rowModifier(id),
                                    onFocused = { positions.focused(selectedTab, keys, id) },
                                    onClick = { onSelectChannel(ch) },
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ChannelBadgeOrLogo(ch, size = 34.dp)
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
                                        if (onJumpToGuideChannel != null) {
                                            DialbirdActionPill(
                                                label = guideShortLabel,
                                                maxLines = 1,
                                                onClick = { onJumpToGuideChannel(ch) },
                                            )
                                        }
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
                                val dispTitle = pref?.customTitle?.takeIf { it.isNotBlank() }
                                    ?: guideStore.resolveDisplayChannelTitle(ch, catalog)
                                val numPrefix = ch.channelNumber?.let { "$it · " }.orEmpty()
                                val nowProg = EpgSelectionPolicy.selectCurrentAndNext(epgByChannelId[ch.channelId].orEmpty(), nowSec).first
                                val rawGroupLabel = pref?.customGroup?.takeIf { it.isNotBlank() } ?: ch.bucket.ifBlank { ch.rawGroup }
                                val groupLabel = DialbirdStringMappers.localizedBucketLabel(rawGroupLabel)
                                val subText = if (nowProg != null && nowProg.title.isNotBlank()) {
                                    "$groupLabel · ${nowProg.title}"
                                } else {
                                    groupLabel
                                }
                                val id = "gs_ch_${ch.channelId}"
                                DialbirdDoubleRingCard(
                                    modifier = rowModifier(id),
                                    onFocused = { positions.focused(selectedTab, keys, id) },
                                    onClick = { onSelectChannel(ch) },
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ChannelBadgeOrLogo(ch, size = 34.dp)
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
                                        if (onJumpToGuideChannel != null) {
                                            DialbirdActionPill(
                                                label = guideShortLabel,
                                                maxLines = 1,
                                                onClick = { onJumpToGuideChannel(ch) },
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
                            val dayStr = LocaleFormatters.formatDayDate(
                                epochMillis = prog.startEpochSec * 1000L,
                                zoneId = activeTimeZone.toZoneId(),
                                locale = activeLocale,
                            )
                            val timeRange = LocaleFormatters.bidiWrap(
                                "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                                isRtl,
                            )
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
                                    ChannelBadgeOrLogo(hit.channel, size = 34.dp)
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
