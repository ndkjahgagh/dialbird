package com.dialbird.app.ui.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.ProgramDetailDialog
import com.dialbird.app.ui.guide.RestoreChannelFocusEffect
import com.dialbird.app.ui.guide.restoreChannelOrFallbackFocus
import com.dialbird.app.ui.isDirectoryFindShortcut
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.rememberShimmerProgress
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

private fun DirectoryFilterKey.filteredChannels(): List<ChannelEntity> = filterDirectoryChannels(
    baseChannels = baseChannels,
    query = query,
    ftsSearchChannelIds = ftsSearchChannelIds,
    favoriteIds = favoriteIds,
    favoritesOnly = favoritesOnly,
    channelPrefs = channelPrefs,
    unhealthyChannelIds = unhealthyChannelIds,
    showUnhealthyFeeds = showUnhealthyFeeds,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AllChannelsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var showGroupsDialog by remember { mutableStateOf(false) }
    var reorderGroupName by remember { mutableStateOf<String?>(null) }
    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var selectedEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var recordingEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var searchEditTrigger by remember { mutableIntStateOf(0) }
    val groupsBtnFocus = remember { FocusRequester() }
    val overlayFocusRestore = rememberTvFocusRestoreScope()
    val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
    LaunchedEffect(state.isMutationRestricted, state.enabledModules.effectiveDvr, state.visibleChannels) {
        if (state.isMutationRestricted) {
            showGroupsDialog = false
            reorderGroupName = null
            recordingEpgHit = null
        }
        if (!state.enabledModules.effectiveDvr) {
            recordingEpgHit = null
        }
        val cId = contextChannel?.channelId
        val dId = selectedEpgHit?.first?.channelId
        val rId = recordingEpgHit?.first?.channelId
        if (cId != null && state.visibleChannels.none { it.channelId == cId }) contextChannel = null
        if (dId != null && state.visibleChannels.none { it.channelId == dId }) selectedEpgHit = null
        if (rId != null && state.visibleChannels.none { it.channelId == rId }) recordingEpgHit = null
    }

    val filterKey = remember(
        state.visibleChannels,
        state.directorySearchQuery,
        state.ftsSearchChannelIds,
        state.favoriteChannelIds,
        state.directoryFavoritesOnly,
        state.channelPrefs,
        state.unhealthyChannelIds,
        state.showUnhealthyFeeds,
    ) {
        DirectoryFilterKey(
            baseChannels = state.visibleChannels,
            query = state.directorySearchQuery,
            ftsSearchChannelIds = state.ftsSearchChannelIds,
            favoriteIds = state.favoriteChannelIds,
            favoritesOnly = state.directoryFavoritesOnly,
            channelPrefs = state.channelPrefs,
            unhealthyChannelIds = state.unhealthyChannelIds,
            showUnhealthyFeeds = state.showUnhealthyFeeds,
        )
    }
    val noFilterNeeded = filterKey.query.isBlank() && !filterKey.favoritesOnly &&
        (filterKey.showUnhealthyFeeds || filterKey.unhealthyChannelIds.isEmpty())
    // Seed small directories once. Replacing the state also releases the previous result and its key.
    var filterState by remember(state.activeProfile.id) {
        mutableStateOf<Pair<List<ChannelEntity>, DirectoryFilterKey?>>(
            when {
                noFilterNeeded -> filterKey.baseChannels to filterKey
                filterKey.baseChannels.size <= 5_000 -> filterKey.filteredChannels() to filterKey
                else -> emptyList<ChannelEntity>() to null
            },
        )
    }
    LaunchedEffect(state.activeProfile.id, filterKey) {
        if (filterState.second == filterKey) return@LaunchedEffect
        val result = if (noFilterNeeded) {
            filterKey.baseChannels
        } else {
            if (filterKey.query.isNotBlank()) delay(90L)
            withContext(Dispatchers.Default) { filterKey.filteredChannels() }
        }
        filterState = result to filterKey
    }
    val filtered = filterState.first
    val isFilteringInFlight = filterState.second != filterKey

    val listState = rememberLazyGridState()
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, filtered) {
        state.lastReturnedChannelId?.takeIf { id -> filtered.any { it.channelId == id } }
            ?: filtered.firstOrNull()?.channelId
    }
    val targetListIndex = remember(targetChannelId, filtered) {
        if (targetChannelId != null) filtered.indexOfFirst { it.channelId == targetChannelId } else -1
    }
    val targetFocusRequester = remember { FocusRequester() }
    val filterPillFocusRequester = remember { FocusRequester() }
    val allPreviewController = remember { ChannelListPreviewController() }
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val canShowAllPreview = GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        !state.guidePreviewChannelId.isNullOrBlank() -> state.guidePreviewChannelId
        else -> null
    }
    BindLazyGridScrollPreviewEffect(
        gridState = listState,
        channels = filtered,
        canShowPreview = canShowAllPreview,
        autoPreviewEnabled = state.autoPreviewInGuide,
        isTvDevice = state.isTvDevice,
        controller = allPreviewController,
    )

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = targetListIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = filterPillFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
        deferRestore = isFilteringInFlight,
    )

    val searchFocus = remember { FocusRequester() }
    val desktopSearch = LocalDesktopDirectorySearch.current
    val searchAvailable = !showGroupsDialog && contextChannel == null && selectedEpgHit == null &&
        recordingEpgHit == null && !state.isProfilePickerVisible && !state.isProfileSelectionRequired
    if (desktopSearch != null && searchAvailable) {
        DisposableEffect(desktopSearch, searchFocus) {
            desktopSearch.target = searchFocus
            onDispose {
                if (desktopSearch.target === searchFocus) desktopSearch.target = null
            }
        }
    }

    // UI-SH-P1-07: Restore TV focus to the specific scrolled row or EPG hit that opened the modal, with visible fallback.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGroupsDialog,
        restoreTarget = groupsBtnFocus,
        fallbackTarget = filterPillFocusRequester,
        enabled = state.isTvDevice,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || selectedEpgHit != null || recordingEpgHit != null,
        restoreTargetProvider = {
            overlayFocusRestore.restoreTarget()
                ?: if (targetChannelId != null) targetFocusRequester else filterPillFocusRequester
        },
        fallbackTarget = filterPillFocusRequester,
        enabled = state.isTvDevice,
    )

    val allContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier.fillMaxSize().onPreviewKeyEvent {
                // UI-P1-10: Ctrl+F focuses search AND enters TV Edit Mode directly.
                if (desktopSearch == null && searchAvailable && it.isDirectoryFindShortcut()) {
                    searchFocus.requestFocusSafely()
                    searchEditTrigger++
                    true
                } else false
            },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val voiceSearchChannelsDesc = stringResource(Res.string.a11y_voice_search_channels)
            val voiceSearchChannelsPrompt = stringResource(Res.string.browse_search_channels_and_shows)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ClubhouseTextField(
                    value = state.directorySearchQuery,
                    onValueChange = viewModel::setDirectorySearchQuery,
                    label = { Text(stringResource(Res.string.browse_search_channels_and_shows)) },
                    singleLine = true,
                    editTrigger = searchEditTrigger,
                    modifier = (if (isPhoneCompact) Modifier.fillMaxWidth() else Modifier.widthIn(min = 220.dp, max = 400.dp))
                        .align(Alignment.CenterVertically)
                        .focusRequester(searchFocus),
                )
                if (state.directorySearchQuery.isNotBlank()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        onClick = { viewModel.setDirectorySearchQuery("") },
                    )
                }
                if (isVoiceAvailable && launchVoice != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_voice),
                        accentTint = DialbirdGold,
                        contentDescription = voiceSearchChannelsDesc,
                        onClick = {
                            launchVoice(voiceSearchChannelsPrompt) { spoken ->
                                viewModel.setDirectorySearchQuery(spoken)
                            }
                        },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.browse_favorites_only),
                    selected = state.directoryFavoritesOnly,
                    selectable = true,
                    role = Role.Checkbox,
                    accentTint = DialbirdGold,
                    focusRequester = filterPillFocusRequester,
                    onClick = { viewModel.setDirectoryFavoritesOnly(!state.directoryFavoritesOnly) },
                )
                if (!state.isMutationRestricted) {
                    DialbirdActionPill(
                        label = if (state.hiddenGroups.isEmpty()) stringResource(Res.string.browse_groups) else stringResource(Res.string.browse_groups_hidden_count, state.hiddenGroups.size),
                        selected = showGroupsDialog,
                        focusRequester = groupsBtnFocus,
                        onClick = {
                            reorderGroupName = null
                            showGroupsDialog = true
                        },
                    )
                }
                if (state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly) {
                    Text(
                        text = stringResource(Res.string.guide_all_count, filtered.size),
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp),
                    )
                }
            }

            if (state.directorySearchQuery.isNotBlank() && state.liveNowSearchResults.isNotEmpty()) {
                Text(
                    text = "${stringResource(Res.string.search_live_now_section)} (${state.liveNowSearchResults.size})",
                    color = DialbirdLiveGreen,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                LazyRow(
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(
                        state.liveNowSearchResults,
                        key = { idx, it -> "live_now_${it.channel.channelId}_$idx" },
                        contentType = { _, _ -> "live_now_search_hit" },
                    ) { idx, hit ->
                        val ch = hit.channel
                        val qualityTag = when {
                            ch.heightPx >= 2160 -> "4K"
                            ch.heightPx >= 720 -> "HD"
                            ch.heightPx in 1..719 -> "SD"
                            else -> null
                        }
                        val channelTitle = viewModel.resolveDisplayChannelTitle(ch, state)
                        val headline = hit.verifiedGameLabel.ifBlank { hit.program?.title.orEmpty() }.ifBlank { channelTitle }
                        val hitFocusKey = "live_now_${ch.channelId}_$idx"
                        val hitFocus = overlayFocusRestore.rememberRequester(hitFocusKey)
                        DialbirdDoubleRingCard(
                            modifier = Modifier.focusRequester(hitFocus),
                            onClick = { viewModel.openChannelInSinglePlayer(ch) },
                        ) {
                            Row(
                                modifier = Modifier.widthIn(min = 220.dp, max = 300.dp).padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                ChannelBadgeOrLogo(channel = ch, size = 30.dp)
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = channelTitle,
                                            color = DialbirdWhite,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (qualityTag != null) {
                                            DialbirdMetadataTag(qualityTag, DialbirdAccentText)
                                        }
                                        DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                        if (hit.isVerifiedLiveGame) {
                                            DialbirdMetadataTag(stringResource(Res.string.search_verified_game_badge), DialbirdGold)
                                        }
                                    }
                                    val timePart = hit.program?.let {
                                        " · ${formatEpochClock(it.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}"
                                    }.orEmpty()
                                    Text(
                                        text = "$headline$timePart",
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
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

            if (state.directorySearchQuery.isNotBlank() && state.epgSearchResults.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.browse_matching_shows),
                    color = DialbirdAccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                LazyRow(
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(
                        state.epgSearchResults,
                        key = { idx, it -> "${it.channel.channelId}_${it.program.startEpochSec}_$idx" },
                        contentType = { _, _ -> "epg_search_hit" },
                    ) { idx, hit ->
                        val curNowSec = nowSecState.value
                        val isEnded = hit.program.endEpochSec <= curNowSec
                        val isPastCatchup = allowCatchup && isEnded &&
                            StreamUrlResolver.isCatchupAvailable(hit.channel, hit.program, curNowSec)
                        val isFuture = hit.program.startEpochSec > curNowSec
                        val hitFocusKey = "epg_${hit.channel.channelId}_${hit.program.startEpochSec}_$idx"
                        val hitFocus = overlayFocusRestore.rememberRequester(hitFocusKey)
                        DialbirdDoubleRingCard(
                            modifier = Modifier.focusRequester(hitFocus),
                            onClick = {
                                when {
                                    isFuture -> {
                                        overlayFocusRestore.mark(hitFocusKey)
                                        selectedEpgHit = hit.channel to hit.program
                                    }
                                    isPastCatchup -> viewModel.openCatchupProgram(hit.channel, hit.program)
                                    isEnded -> {
                                        overlayFocusRestore.mark(hitFocusKey)
                                        selectedEpgHit = hit.channel to hit.program
                                    }
                                    else -> viewModel.openChannelInSinglePlayer(hit.channel)
                                }
                            },
                        ) {
                            Row(
                                modifier = Modifier.widthIn(min = 215.dp, max = 285.dp).padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                ChannelBadgeOrLogo(channel = hit.channel, size = 30.dp)
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = hit.program.title,
                                            color = DialbirdWhite,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        when {
                                            isPastCatchup -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                                            isEnded -> DialbirdMetadataTag(stringResource(Res.string.common_ended), DialbirdTextMuted)
                                            isFuture -> DialbirdMetadataTag(stringResource(Res.string.common_upcoming), DialbirdTextMuted)
                                            else -> DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                        }
                                    }
                                    Text(
                                        text = "${viewModel.resolveDisplayChannelTitle(hit.channel, state)} · ${formatEpochClock(hit.program.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}",
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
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

            ChannelListPreviewSection(
                state = state,
                viewModel = viewModel,
                previewableChannels = filtered,
                targetChannelId = targetChannelId,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                controller = allPreviewController,
                onToggleFavorite = { ch ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.toggleFavorite(ch.channelId, ch.title)
                },
                onRestoreFocusAfterStop = {
                    restoreChannelOrFallbackFocus(targetFocusRequester, filterPillFocusRequester)
                },
            )

            if ((!state.hasLoadedCatalog || isFilteringInFlight) && filtered.isEmpty() && state.epgSearchResults.isEmpty() && state.liveNowSearchResults.isEmpty()) {
                val shimmer = rememberShimmerProgress()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(6) {
                        DialbirdShimmerBox(
                            modifier = Modifier.fillMaxWidth().height(64.dp),
                            cornerRadius = 10.dp,
                            progress = shimmer,
                        )
                    }
                }
            } else if (filtered.isEmpty() && state.epgSearchResults.isEmpty() && state.liveNowSearchResults.isEmpty()) {
                val hasFilter = state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly
                val failingSources = remember(state.sources) {
                    state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
                }
                val hasZeroChannelErrors = !hasFilter && !state.isSyncing && state.hiddenGroups.isEmpty() && failingSources.isNotEmpty()
                val baseBody = stringResource(
                    when {
                        hasFilter -> Res.string.browse_try_different_search
                        state.sources.isEmpty() -> Res.string.browse_connect_source_body
                        state.isSyncing -> Res.string.browse_channel_list_syncing
                        state.hiddenGroups.isNotEmpty() -> Res.string.browse_choose_groups_body
                        else -> Res.string.browse_check_source_sync
                    },
                )
                val infoBody = if (hasZeroChannelErrors) {
                    failingSources.joinToString("\n") { "${it.name}: ${it.lastSyncError}" }
                } else {
                    baseBody
                }
                DialbirdInfoCard(
                    title = stringResource(
                        when {
                            hasFilter -> Res.string.browse_no_matching_channels
                            state.sources.isEmpty() -> Res.string.browse_add_first_source
                            state.isSyncing -> Res.string.guide_loading_channels_title
                            state.hiddenGroups.isNotEmpty() -> Res.string.browse_no_visible_groups
                            else -> Res.string.guide_no_channels_title
                        },
                    ),
                    body = infoBody,
                    actionLabel = when {
                        hasFilter -> stringResource(Res.string.browse_clear_filters)
                        state.isSyncing -> null
                        state.hiddenGroups.isNotEmpty() && !state.isMutationRestricted -> stringResource(Res.string.browse_choose_groups)
                        else -> stringResource(Res.string.common_open_settings)
                    },
                    onAction = {
                        when {
                            hasFilter -> {
                                viewModel.setDirectorySearchQuery("")
                                viewModel.setDirectoryFavoritesOnly(false)
                            }
                            state.hiddenGroups.isNotEmpty() && !state.isMutationRestricted -> showGroupsDialog = true
                            else -> viewModel.selectSection(NavSection.SETTINGS)
                        }
                    },
                )
            } else {
                LazyVerticalGrid(
                    columns = if (state.isTvDevice || isPhoneCompact) GridCells.Fixed(1) else GridCells.Adaptive(480.dp),
                    state = listState,
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(filtered, key = { "all_${it.channelId}" }, contentType = { "channel_guide_row" }) { ch ->
                        val progs = state.epgByChannelId[ch.channelId].orEmpty()
                        val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge)
                        val rowFocus = if (ch.channelId == targetChannelId) {
                            targetFocusRequester
                        } else {
                            overlayFocusRestore.rememberRequester("all_${ch.channelId}")
                        }
                        ChannelGuideRow(
                            channel = ch,
                            showOptions = !state.isTvDevice,
                            programs = progs,
                            nowSecState = nowSecState,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            isPhoneCompact = isPhoneCompact,
                            isFavorite = ch.channelId in state.favoriteChannelIds,
                            isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                            isPreviewing = state.guidePreviewChannelId == ch.channelId,
                            isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                            verifiedBadge = verifiedBadge,
                            cardFocusRequester = rowFocus,
                            onFocused = { allPreviewController.onChannelFocused(ch.channelId) },
                            onPointerEnter = {
                                allPreviewController.onChannelPointerEnter(
                                    channelId = ch.channelId,
                                    autoPreviewEnabled = state.autoPreviewInGuide,
                                    isTvDevice = state.isTvDevice,
                                    isScrollInProgress = listState.isScrollInProgress,
                                )
                            },
                            onToggleFavorite = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                viewModel.toggleFavorite(ch.channelId, ch.title)
                            },
                            onLongClick = {
                                overlayFocusRestore.record(rowFocus)
                                contextChannel = ch
                            },
                            onClick = {
                                allPreviewController.activateChannel(
                                    channel = ch,
                                    canShowPreview = canShowAllPreview,
                                    autoPreviewEnabled = state.autoPreviewInGuide,
                                    currentPreviewChannelId = state.guidePreviewChannelId,
                                    viewModel = viewModel,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
    if (!state.isTvDevice && state.sources.any { it.enabled }) {
        PullToRefreshBox(
            isRefreshing = state.isSyncing,
            onRefresh = { viewModel.syncAllSources() },
            modifier = Modifier.fillMaxSize(),
        ) { allContent() }
    } else {
        allContent()
    }

    if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
        recordingEpgHit?.let { (ch, prog) ->
            com.dialbird.app.ui.recording.RecordDialog(
                channel = ch,
                programTitle = prog.title,
                startSec = prog.startEpochSec,
                endSec = prog.endEpochSec,
                zone = activeTimeZone,
                viewModel = viewModel,
                onDismiss = { recordingEpgHit = null },
            )
        }
    }

    selectedEpgHit?.let { (ch, prog) ->
        val canMutate = !state.isMutationRestricted
        val isFollowed = prog.title.isNotBlank() && state.followedProgrammes.any { rule ->
            !rule.deleted &&
                rule.titleQuery.equals(prog.title.trim(), ignoreCase = true) &&
                (rule.channelId.isNullOrBlank() || rule.channelId == ch.channelId)
        }
        ProgramDetailDialog(
            channel = ch,
            program = prog,
            nowSec = nowSecState.value,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            reminders = state.reminders,
            recordings = if (state.enabledModules.effectiveDvr) state.recordings else emptyList(),
            dispatcharrRecordings = if (state.enabledModules.effectiveDvr) state.dispatcharrRecordings else emptyList(),
            onManageLocal = { item ->
                if (item.status == com.dialbird.app.recording.Recording.ACTIVE) viewModel.stopRecording(item)
                else viewModel.removeRecording(item)
            },
            onManageServer = if (state.dispatcharrDvrPrivilegesBySource[ch.sourceId] == com.dialbird.app.data.ingest.DispatcharrDvrPrivilege.MANAGE) {
                { item ->
                    if (item.status == com.dialbird.app.data.ingest.DispatcharrRecordingStatus.RECORDING) viewModel.stopDispatcharrRecording(item)
                    else viewModel.deleteDispatcharrRecording(item)
                }
            } else null,
            onViewRecording = {
                selectedEpgHit = null
                if (state.enabledModules.effectiveDvr) viewModel.selectSection(NavSection.RECORDINGS)
            },
            allowCatchup = allowCatchup,
            isFollowedProgramme = isFollowed,
            canRecord = state.enabledModules.effectiveDvr && canMutate,
            canFollowProgramme = canMutate,
            canManageReminders = canMutate,
            onRecord = {
                if (!state.isMutationRestricted && state.enabledModules.effectiveDvr) {
                    selectedEpgHit = null
                    recordingEpgHit = ch to prog
                }
            },
            onWatchLive = {
                selectedEpgHit = null
                viewModel.openChannelInSinglePlayer(ch)
            },
            onPlayCatchup = {
                if (allowCatchup) {
                    selectedEpgHit = null
                    viewModel.openCatchupProgram(ch, prog)
                }
            },
            onToggleFollowProgramme = {
                if (!state.isMutationRestricted) {
                    viewModel.toggleFollowProgramme(
                        title = prog.title,
                        channelId = ch.channelId,
                        channelName = ch.title,
                    )
                }
            },
            onToggleReminder = { existing ->
                if (!state.isMutationRestricted) {
                    if (existing != null) {
                        viewModel.cancelReminder(existing.reminderId)
                    } else {
                        requestNotifyPermission()
                        viewModel.scheduleReminder(
                            title = prog.title,
                            subtitle = ch.title,
                            channelId = ch.channelId,
                            gameId = "",
                            triggerEpochSec = prog.startEpochSec,
                        )
                    }
                }
            },
            onOpenChannelOptions = {
                selectedEpgHit = null
                contextChannel = ch
            },
            onDismiss = { selectedEpgHit = null },
        )
    }

    contextChannel?.let { ch ->
        BrowseChannelContextMenuHost(
            channel = ch,
            state = state,
            viewModel = viewModel,
            onDismiss = { contextChannel = null },
        )
    }

    if (showGroupsDialog && !state.isMutationRestricted) {
        BrowseGroupsAndOrderDialog(
            state = state,
            viewModel = viewModel,
            reorderGroupName = reorderGroupName,
            onChangeReorderGroup = { reorderGroupName = it },
            onDismiss = { showGroupsDialog = false },
        )
    }
}
