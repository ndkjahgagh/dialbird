package com.dialbird.app.ui.browse

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.focus.focusRequester
import android.view.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.dialbird.app.LocalIsVoiceSearchAvailable
import com.dialbird.app.LocalLaunchVoiceSearch
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.RestoreChannelFocusEffect
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import androidx.compose.ui.focus.onFocusChanged
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.ChannelContextMenuDialog
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInfoCard
import com.dialbird.app.ui.theme.PlexInk
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSec
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun FavoritesScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val ctx = LocalContext.current
    val allChannels = state.visibleChannels
    val byId = remember(allChannels) { allChannels.associateBy { it.channelId } }
    val allEnabledNonHiddenById = remember(state.allEnabledChannels, state.channelPrefs) {
        state.allEnabledChannels
            .filter { state.channelPrefs[it.channelId]?.hidden != true }
            .associateBy { it.channelId }
    }
    val recentChannels = remember(state.recentChannelIds, allEnabledNonHiddenById) {
        state.recentChannelIds.mapNotNull { allEnabledNonHiddenById[it] }.take(12)
    }
    val allFavorites = remember(allChannels, state.favoriteOrderIds, state.favoriteChannelIds) {
        val ordered = state.favoriteOrderIds.mapNotNull { byId[it] }
        val seen = ordered.map { it.channelId }.toSet()
        val extra = ChannelDirectoryPolicy.resolveFavoriteChannels(allChannels, state.favoriteChannelIds)
            .filterNot { it.channelId in seen }
        ordered + extra
    }
    val favoriteChannels = remember(allFavorites, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) allFavorites
        else allFavorites.filterNot { it.channelId in state.unhealthyChannelIds }
    }

    var reorderMode by remember { mutableStateOf(false) }
    var contextChannel by remember { mutableStateOf<ChannelEntity?>(null) }
    val listState = rememberLazyListState()
    val nowSec = rememberEpgNowBucketSec(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, favoriteChannels) {
        state.lastReturnedChannelId?.takeIf { id -> favoriteChannels.any { it.channelId == id } }
            ?: favoriteChannels.firstOrNull()?.channelId
    }
    val targetFocusRequester = remember { FocusRequester() }
    val searchBtnFocusRequester = remember { FocusRequester() }

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = if (targetChannelId != null) favoriteChannels.indexOfFirst { it.channelId == targetChannelId } else -1,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = searchBtnFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
    )

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (recentChannels.isNotEmpty()) {
            Text(stringResource(R.string.browse_recently_watched), color = PlexWhite, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            LazyRow(
                modifier = Modifier.focusRestorer(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(recentChannels, key = { "rec_${it.channelId}" }) { ch ->
                    PlexDoubleRingCard(
                        onLongClick = { contextChannel = ch },
                        onClick = { viewModel.openChannelInSinglePlayer(ch) },
                    ) {
                        Row(
                            modifier = Modifier.widthIn(min = 160.dp, max = 230.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ChannelBadgeOrLogo(channel = ch, size = 32.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(ch.title, color = PlexWhite, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(DialbirdStringMappers.localizedBucketLabel(ch.bucket), color = PlexTextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.browse_saved_channels_count, favoriteChannels.size),
                color = com.dialbird.app.ui.theme.PlexAccentText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (favoriteChannels.size > 1) {
                    PlexActionPill(
                        label = stringResource(if (reorderMode) R.string.common_done else R.string.browse_reorder),
                        selected = reorderMode,
                        accentTint = PlexGold,
                        onClick = { reorderMode = !reorderMode },
                    )
                }
                PlexActionPill(
                    label = stringResource(R.string.browse_channels_btn),
                    accentTint = PlexGold,
                    focusRequester = searchBtnFocusRequester,
                    onClick = { viewModel.selectSection(NavSection.ALL_CHANNELS) },
                )
            }
        }

        if (favoriteChannels.isEmpty()) {
            PlexInfoCard(
                title = stringResource(R.string.guide_no_favorites_title),
                body = stringResource(R.string.browse_no_favorites_body),
                actionLabel = stringResource(R.string.common_browse_tv_guide),
                onAction = { viewModel.selectSection(NavSection.TV_GUIDE) },
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.focusRestorer(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(favoriteChannels, key = { "fav_${it.channelId}" }) { ch ->
                    val progs = state.epgByChannelId[ch.channelId].orEmpty()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChannelGuideRow(
                            channel = ch,
                            showOptions = !reorderMode,
                            modifier = Modifier.weight(1f),
                            programs = progs,
                            nowSec = nowSec,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            isPhoneCompact = isPhoneCompact,
                            isFavorite = true,
                            isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                            cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                            onToggleFavorite = if (reorderMode) null else ({ viewModel.toggleFavorite(ch.channelId, ch.title) }),
                            onLongClick = if (reorderMode) null else ({ contextChannel = ch }),
                            onClick = { viewModel.openChannelInSinglePlayer(ch) },
                        )
                        if (reorderMode) {
                            val moveUpDesc = stringResource(R.string.a11y_move_up, ch.title)
                            val moveDownDesc = stringResource(R.string.a11y_move_down, ch.title)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                PlexActionPill("↑", enabled = ch.channelId != favoriteChannels.firstOrNull()?.channelId,
                                    modifier = Modifier.semantics { contentDescription = moveUpDesc }) {
                                    viewModel.moveFavoriteOrder(ch.channelId, -1)
                                }
                                PlexActionPill("↓", enabled = ch.channelId != favoriteChannels.lastOrNull()?.channelId,
                                    modifier = Modifier.semantics { contentDescription = moveDownDesc }) {
                                    viewModel.moveFavoriteOrder(ch.channelId, 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    contextChannel?.let { ch ->
        val chPref = state.channelPrefs[ch.channelId]
        ChannelContextMenuDialog(
            channel = ch,
            isFavorite = ch.channelId in state.favoriteChannelIds,
            pref = chPref,
            hasAcknowledgedExternalWarning = viewModel.hasAcknowledgedExternalPlayerWarning(),
            onAcknowledgeExternalWarning = { viewModel.acknowledgeExternalPlayerWarning() },
            onToggleFavorite = { viewModel.toggleFavorite(ch.channelId, ch.title) },
            onToggleHidden = {
                val curHidden = chPref?.hidden == true
                viewModel.setChannelHidden(ch.channelId, !curHidden, ch.title)
            },
            onSetDecoderOverride = { mode -> viewModel.setChannelDecoderOverride(ch.channelId, mode) },
            onSetEpgOffset = { offset -> viewModel.setChannelEpgOffset(ch.channelId, offset) },
            onSetAudioModeOverride = { mode -> viewModel.setChannelAudioModeOverride(ch.channelId, mode) },
            onSetAudioOffsetMs = { offsetMs -> viewModel.setChannelAudioOffsetMs(ch.channelId, offsetMs) },
            onSetCustomEpgTvgId = { tvgId -> viewModel.setChannelCustomEpgTvgId(ch.channelId, tvgId) },
            currentCustomTitle = chPref?.customTitle,
            onRenameChannel = { customTitle -> viewModel.renameChannel(ch.channelId, customTitle) },
            currentCustomGroup = chPref?.customGroup,
            availableCustomGroups = state.availableCustomGroups,
            onAssignCustomGroup = { customGroup -> viewModel.assignChannelCustomGroup(ch.channelId, customGroup) },
            onSearchEpgChannels = { query -> viewModel.searchEpgChannels(query) },
            backupCandidates = state.allEnabledChannels,
            onSetBackupChannelId = { backupId -> viewModel.setChannelBackupChannelId(ch.channelId, backupId) },
            onOpenExternal = { viewModel.openChannelInExternalPlayer(ctx, ch) },
            onDismiss = { contextChannel = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun AllChannelsScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val ctx = LocalContext.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var showGroupsDialog by remember { mutableStateOf(false) }
    var reorderGroupName by remember { mutableStateOf<String?>(null) }
    var contextChannel by remember { mutableStateOf<ChannelEntity?>(null) }

    val baseChannels = remember(state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
        else state.visibleChannels.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val filtered = remember(
        baseChannels,
        state.directorySearchQuery,
        state.ftsSearchChannelIds,
        state.favoriteChannelIds,
        state.directoryFavoritesOnly,
    ) {
        val ftsSet = state.ftsSearchChannelIds
        val q = state.directorySearchQuery.trim()
        if (q.isNotEmpty() && ftsSet != null) {
            baseChannels.filter { ch ->
                (!state.directoryFavoritesOnly || ch.channelId in state.favoriteChannelIds) &&
                    ch.channelId in ftsSet
            }
        } else {
            ChannelDirectoryPolicy.filterChannels(
                channels = baseChannels,
                query = state.directorySearchQuery,
                favoriteIds = state.favoriteChannelIds,
                favoritesOnly = state.directoryFavoritesOnly,
            )
        }
    }

    val listState = rememberLazyGridState()
    val nowSec = rememberEpgNowBucketSec(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, filtered) {
        state.lastReturnedChannelId?.takeIf { id -> filtered.any { it.channelId == id } }
            ?: filtered.firstOrNull()?.channelId
    }
    val targetFocusRequester = remember { FocusRequester() }
    val filterPillFocusRequester = remember { FocusRequester() }

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = if (targetChannelId != null) filtered.indexOfFirst { it.channelId == targetChannelId } else -1,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = filterPillFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
    )

    val searchFocus = remember { FocusRequester() }
    Column(modifier = Modifier.fillMaxSize().onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_F) {
            searchFocus.requestFocus()
            true
        } else false
    }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val voiceSearchChannelsDesc = stringResource(R.string.a11y_voice_search_channels)
        val voiceSearchChannelsPrompt = stringResource(R.string.browse_search_channels_and_shows)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ClubhouseTextField(
                value = state.directorySearchQuery,
                onValueChange = viewModel::setDirectorySearchQuery,
                label = { Text(stringResource(R.string.browse_search_channels_and_shows), color = PlexTextMuted, fontSize = 13.sp) },
                singleLine = true,
                modifier = (if (isPhoneCompact) Modifier.fillMaxWidth() else Modifier.widthIn(min = 220.dp, max = 400.dp))
                    .focusRequester(searchFocus),
            )
            if (isVoiceAvailable && launchVoice != null) {
                PlexActionPill(
                    label = stringResource(R.string.common_voice),
                    accentTint = PlexGold,
                    modifier = Modifier.semantics { contentDescription = voiceSearchChannelsDesc },
                    onClick = {
                        launchVoice(voiceSearchChannelsPrompt) { spoken ->
                            viewModel.setDirectorySearchQuery(spoken)
                        }
                    },
                )
            }
            PlexActionPill(
                label = stringResource(R.string.browse_favorites_only),
                selected = state.directoryFavoritesOnly,
                accentTint = PlexGold,
                focusRequester = filterPillFocusRequester,
                onClick = { viewModel.setDirectoryFavoritesOnly(!state.directoryFavoritesOnly) },
            )
            PlexActionPill(
                label = if (state.hiddenGroups.isEmpty()) stringResource(R.string.browse_groups) else stringResource(R.string.browse_groups_hidden_count, state.hiddenGroups.size),
                selected = showGroupsDialog,
                onClick = {
                    reorderGroupName = null
                    showGroupsDialog = true
                },
            )
        }

        if (state.directorySearchQuery.isNotBlank() && state.epgSearchResults.isNotEmpty()) {
            Text(
                text = stringResource(R.string.browse_matching_shows),
                color = com.dialbird.app.ui.theme.PlexAccentText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            LazyRow(
                modifier = Modifier.focusRestorer(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.epgSearchResults, key = { "${it.channel.channelId}_${it.program.startEpochSec}" }) { hit ->
                    val isPastCatchup = hit.program.endEpochSec <= nowSec &&
                        StreamUrlResolver.isCatchupAvailable(hit.channel, hit.program, nowSec)
                    PlexDoubleRingCard(
                        onClick = {
                            if (isPastCatchup) {
                                viewModel.openCatchupProgram(hit.channel, hit.program)
                            } else {
                                viewModel.openChannelInSinglePlayer(hit.channel)
                            }
                        },
                    ) {
                        Column(
                            modifier = Modifier.widthIn(min = 190.dp, max = 260.dp).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(hit.program.title, color = PlexWhite, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "${hit.channel.title} · ${formatEpochClock(hit.program.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}",
                                color = PlexTextMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        if (filtered.isEmpty() && state.epgSearchResults.isEmpty()) {
            val hasFilter = state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly
            PlexInfoCard(
                title = stringResource(
                    when {
                        hasFilter -> R.string.browse_no_matching_channels
                        state.sources.isEmpty() -> R.string.browse_add_first_source
                        state.isSyncing -> R.string.guide_loading_channels_title
                        state.hiddenGroups.isNotEmpty() -> R.string.browse_no_visible_groups
                        else -> R.string.guide_no_channels_title
                    }
                ),
                body = stringResource(
                    when {
                        hasFilter -> R.string.browse_try_different_search
                        state.sources.isEmpty() -> R.string.browse_connect_source_body
                        state.isSyncing -> R.string.browse_channel_list_syncing
                        state.hiddenGroups.isNotEmpty() -> R.string.browse_choose_groups_body
                        else -> R.string.browse_check_source_sync
                    }
                ),
                actionLabel = when {
                    hasFilter -> stringResource(R.string.browse_clear_filters)
                    state.isSyncing -> null
                    state.hiddenGroups.isNotEmpty() -> stringResource(R.string.browse_choose_groups)
                    else -> stringResource(R.string.common_open_settings)
                },
                onAction = {
                    when {
                        hasFilter -> {
                            viewModel.setDirectorySearchQuery("")
                            viewModel.setDirectoryFavoritesOnly(false)
                        }
                        state.hiddenGroups.isNotEmpty() -> showGroupsDialog = true
                        else -> viewModel.selectSection(NavSection.SETTINGS)
                    }
                },
            )
        } else {
            LazyVerticalGrid(
                columns = if (state.isTvDevice || isPhoneCompact) GridCells.Fixed(1) else GridCells.Adaptive(340.dp),
                state = listState,
                modifier = Modifier.focusRestorer(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(filtered, key = { "all_${it.channelId}" }) { ch ->
                    val progs = state.epgByChannelId[ch.channelId].orEmpty()
                    ChannelGuideRow(
                        channel = ch,
                        showOptions = true,
                        programs = progs,
                        nowSec = nowSec,
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        isPhoneCompact = !state.isTvDevice,
                        isFavorite = ch.channelId in state.favoriteChannelIds,
                        isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                        cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                        onToggleFavorite = { viewModel.toggleFavorite(ch.channelId, ch.title) },
                        onLongClick = { contextChannel = ch },
                        onClick = { viewModel.openChannelInSinglePlayer(ch) },
                    )
                }
            }
        }
    }

    contextChannel?.let { ch ->
        val chPref = state.channelPrefs[ch.channelId]
        ChannelContextMenuDialog(
            channel = ch,
            isFavorite = ch.channelId in state.favoriteChannelIds,
            pref = chPref,
            hasAcknowledgedExternalWarning = viewModel.hasAcknowledgedExternalPlayerWarning(),
            onAcknowledgeExternalWarning = { viewModel.acknowledgeExternalPlayerWarning() },
            onToggleFavorite = { viewModel.toggleFavorite(ch.channelId, ch.title) },
            onToggleHidden = {
                val curHidden = chPref?.hidden == true
                viewModel.setChannelHidden(ch.channelId, !curHidden, ch.title)
            },
            onSetDecoderOverride = { mode -> viewModel.setChannelDecoderOverride(ch.channelId, mode) },
            onSetEpgOffset = { offset -> viewModel.setChannelEpgOffset(ch.channelId, offset) },
            onSetAudioModeOverride = { mode -> viewModel.setChannelAudioModeOverride(ch.channelId, mode) },
            onSetAudioOffsetMs = { offsetMs -> viewModel.setChannelAudioOffsetMs(ch.channelId, offsetMs) },
            onSetCustomEpgTvgId = { tvgId -> viewModel.setChannelCustomEpgTvgId(ch.channelId, tvgId) },
            currentCustomTitle = chPref?.customTitle,
            onRenameChannel = { customTitle -> viewModel.renameChannel(ch.channelId, customTitle) },
            currentCustomGroup = chPref?.customGroup,
            availableCustomGroups = state.availableCustomGroups,
            onAssignCustomGroup = { customGroup -> viewModel.assignChannelCustomGroup(ch.channelId, customGroup) },
            onSearchEpgChannels = { query -> viewModel.searchEpgChannels(query) },
            backupCandidates = state.allEnabledChannels,
            onSetBackupChannelId = { backupId -> viewModel.setChannelBackupChannelId(ch.channelId, backupId) },
            onOpenExternal = { viewModel.openChannelInExternalPlayer(ctx, ch) },
            onDismiss = { contextChannel = null },
        )
    }

    if (showGroupsDialog) {
        val allGroupNames = remember(state.allEnabledChannels, state.buckets, state.groupPrefs, state.channelPrefs) {
            val allRawBuckets = state.allEnabledChannels
                .filter { it.visibility == "visible" }
                .map { ch ->
                    state.channelPrefs[ch.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: ch.bucket
                }
                .filter { it.isNotBlank() }
                .distinct()
            val visibleInOrder = state.buckets.filter { it in allRawBuckets }
            val hiddenInOrder = allRawBuckets
                .filterNot { it in visibleInOrder }
                .sortedWith(compareBy({ state.groupPrefs[it]?.sortOrder ?: Int.MAX_VALUE / 2 }, { it }))
            visibleInOrder + hiddenInOrder
        }
        AdaptiveDialog(
            onDismissRequest = {
                if (reorderGroupName != null) {
                    reorderGroupName = null
                } else {
                    showGroupsDialog = false
                }
            },
            maxWidth = 580.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PlexCardSurface)
                    .border(1.dp, PlexCardDivider, RoundedCornerShape(12.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val activeReorderGroup = reorderGroupName
                if (activeReorderGroup != null) {
                    val groupChannels = remember(state.visibleChannels, activeReorderGroup) {
                        state.visibleChannels.filter { it.bucket == activeReorderGroup }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlexActionPill(label = stringResource(R.string.common_back)) { reorderGroupName = null }
                        Text(
                            text = stringResource(R.string.browse_reorder_group_title, DialbirdStringMappers.localizedBucketLabel(activeReorderGroup)),
                            modifier = Modifier.weight(1f),
                            color = PlexWhite,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        PlexActionPill(label = stringResource(R.string.common_done), onClick = {
                            reorderGroupName = null
                            showGroupsDialog = false
                        })
                    }
                    if (groupChannels.isEmpty()) {
                        Text(stringResource(R.string.browse_no_visible_in_group), color = PlexTextMuted, fontSize = 13.sp)
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            itemsIndexed(groupChannels, key = { _, ch -> "ord_${ch.channelId}" }) { idx, ch ->
                                val moveUpDesc = stringResource(R.string.a11y_move_up, ch.title)
                                val moveDownDesc = stringResource(R.string.a11y_move_down, ch.title)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(PlexObsidian)
                                        .border(1.dp, PlexCardDivider, RoundedCornerShape(8.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ChannelBadgeOrLogo(channel = ch, size = 28.dp)
                                    Text(
                                        text = buildString {
                                            ch.channelNumber?.let { append("#$it ") }
                                            append(ch.title)
                                        },
                                        color = PlexWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    PlexActionPill(
                                        label = "↑",
                                        enabled = idx > 0,
                                        modifier = Modifier.semantics { contentDescription = moveUpDesc },
                                    ) {
                                        viewModel.moveChannelOrder(ch.channelId, -1)
                                    }
                                    PlexActionPill(
                                        label = "↓",
                                        enabled = idx < groupChannels.lastIndex,
                                        modifier = Modifier.semantics { contentDescription = moveDownDesc },
                                    ) {
                                        viewModel.moveChannelOrder(ch.channelId, 1)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.browse_channel_groups), modifier = Modifier.weight(1f), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        PlexActionPill(label = stringResource(R.string.common_done), onClick = { showGroupsDialog = false })
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(allGroupNames, key = { it }) { grp ->
                            val isHidden = grp in state.hiddenGroups
                            val groupCount = remember(state.visibleChannels, grp) {
                                state.visibleChannels.count { it.bucket == grp }
                            }
                            val grpLabel = DialbirdStringMappers.localizedBucketLabel(grp)
                            val reorderDesc = stringResource(R.string.a11y_reorder_channels_in, grpLabel)
                            val moveUpDesc = stringResource(R.string.a11y_move_up, grpLabel)
                            val moveDownDesc = stringResource(R.string.a11y_move_down, grpLabel)
                            val showGroupDesc = stringResource(R.string.a11y_show_group, grpLabel)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(PlexObsidian)
                                    .border(1.dp, PlexCardDivider, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = grpLabel,
                                    color = PlexWhite,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!isHidden) {
                                    if (groupCount > 1) {
                                        PlexActionPill(
                                            label = stringResource(R.string.browse_order),
                                            modifier = Modifier.semantics { contentDescription = reorderDesc },
                                        ) {
                                            reorderGroupName = grp
                                        }
                                    }
                                    val bucketIdx = state.buckets.indexOf(grp)
                                    PlexActionPill("↑", enabled = bucketIdx > 0, modifier = Modifier.semantics { contentDescription = moveUpDesc }) { viewModel.moveGroupOrder(grp, -1) }
                                    PlexActionPill("↓", enabled = bucketIdx in 0 until state.buckets.lastIndex, modifier = Modifier.semantics { contentDescription = moveDownDesc }) { viewModel.moveGroupOrder(grp, 1) }
                                }
                                var swFocused by remember(grp) { mutableStateOf(false) }
                                Switch(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .border(2.dp, if (swFocused) ClubhouseFocus else Color.Transparent, RoundedCornerShape(16.dp))
                                        .onFocusChanged { swFocused = it.isFocused }
                                        .semantics { contentDescription = showGroupDesc },
                                    checked = !isHidden,
                                    onCheckedChange = { viewModel.toggleGroupHidden(grp) },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = PlexInk,
                                        checkedTrackColor = PlexGold,
                                        uncheckedThumbColor = PlexWhite,
                                        uncheckedTrackColor = PlexBorderSubtle,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
