package com.dialbird.app.ui.guide

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.focusRestorer
import com.dialbird.app.data.config.StreamUrlResolver
import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.LocalIsVoiceSearchAvailable
import com.dialbird.app.LocalLaunchVoiceSearch
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.PlexFavoriteStarGlyph
import com.dialbird.app.ui.player.HardwareVideoSurface
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ChannelContextMenuDialog
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexCardSurfaceFocused
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexFavoritePill
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.PlexDrawerBlack
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexInfoCard
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTextSubtle
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.isConfirmKey
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.TimeZone

private val GUIDE_TALL_SCRIPT_LANGS = setOf("hi", "ar", "fa", "ur", "th")

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvGuideScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val previewVisible = !isPhoneCompact && state.previewInGuide && state.tvGuideGridMode
    LaunchedEffect(previewVisible) { if (!previewVisible) viewModel.stopGuidePreview() }
    if (state.sources.isEmpty() && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
                PlexInfoCard(
                    title = stringResource(R.string.guide_connect_title),
                    body = stringResource(R.string.guide_connect_body),
                    actionLabel = stringResource(if (state.isTvDevice) R.string.guide_setup_from_phone_qr else R.string.guide_add_source),
                    onAction = {
                        viewModel.selectSection(NavSection.SETTINGS)
                        if (state.isTvDevice) viewModel.startLanOnboarding()
                    },
                    secondaryActionLabel = if (state.isTvDevice) stringResource(R.string.guide_add_source_settings) else null,
                    onSecondaryAction = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
        }
        return
    }

    val ctx = LocalContext.current
    val showFavoritesOnly = state.tvGuideFavoritesOnly
    val allChannels = state.visibleChannels
    val offlineCount = remember(allChannels, state.unhealthyChannelIds) {
        allChannels.count { it.channelId in state.unhealthyChannelIds }
    }
    val bucketChannels = remember(allChannels, state.selectedBucket) {
        if (state.selectedBucket != null) allChannels.filter { it.bucket == state.selectedBucket } else allChannels
    }
    val healthyBucketChannels = remember(bucketChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) {
            bucketChannels
        } else {
            bucketChannels.filterNot { it.channelId in state.unhealthyChannelIds }
        }
    }
    val favoriteChannels = remember(allChannels, state.favoriteChannelIds, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        val favs = ChannelDirectoryPolicy.resolveFavoriteChannels(allChannels, state.favoriteChannelIds)
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) favs else favs.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val displayedChannels = remember(showFavoritesOnly, favoriteChannels, healthyBucketChannels) {
        if (showFavoritesOnly) favoriteChannels else healthyBucketChannels
    }

    val listState = rememberLazyListState()
    val nowSec = rememberEpgNowBucketSec(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, displayedChannels) {
        state.lastReturnedChannelId?.takeIf { id -> displayedChannels.any { it.channelId == id } }
            ?: displayedChannels.firstOrNull()?.channelId
    }
    val targetFocusRequester = remember { FocusRequester() }
    val favFilterFocusRequester = remember { FocusRequester() }

    var contextChannel by remember { mutableStateOf<ChannelEntity?>(null) }
    var detailTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var showGuideSearch by remember { mutableStateOf(false) }

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = if (targetChannelId != null) displayedChannels.indexOfFirst { it.channelId == targetChannelId } else -1,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = favFilterFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
    )

    Column(modifier = Modifier.fillMaxSize()) {
        LazyRow(
            modifier = Modifier
                .focusGroup()
                .clip(RoundedCornerShape(10.dp))
                .background(PlexObsidian)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(10.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item {
                PlexActionPill(
                    label = stringResource(if (state.tvGuideGridMode) R.string.guide_list_view else R.string.guide_timeline_view),
                    accentTint = PlexGold,
                    onClick = { viewModel.setTvGuideGridMode(!state.tvGuideGridMode) },
                )
            }
            item {
                PlexActionPill(
                    label = stringResource(R.string.common_search),
                    selected = showGuideSearch,
                    accentTint = PlexGold,
                    onClick = { showGuideSearch = true },
                )
            }
            item {
                PlexActionPill(
                    label = stringResource(R.string.guide_all_count, allChannels.size),
                    selected = !showFavoritesOnly && state.selectedBucket == null,
                    onClick = {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.selectBucket(null)
                    },
                )
            }
            item {
                PlexActionPill(
                    label = stringResource(R.string.guide_favorites_count, favoriteChannels.size),
                    selected = showFavoritesOnly,
                    accentTint = PlexGold,
                    focusRequester = favFilterFocusRequester,
                    onClick = { viewModel.setTvGuideFavoritesOnly(!showFavoritesOnly) },
                )
            }
            if (offlineCount > 0 || state.showUnhealthyFeeds) {
                item {
                    PlexActionPill(
                        label = stringResource(
                            if (state.showUnhealthyFeeds) R.string.guide_offline_shown else R.string.guide_offline_hidden,
                            offlineCount,
                        ),
                        selected = state.showUnhealthyFeeds,
                        accentTint = PlexRose,
                        onClick = { viewModel.setShowUnhealthyFeeds(!state.showUnhealthyFeeds) },
                    )
                }
            }
            items(state.buckets) { bucket ->
                PlexActionPill(
                    label = DialbirdStringMappers.localizedBucketLabel(bucket),
                    selected = !showFavoritesOnly && state.selectedBucket == bucket,
                    onClick = {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.selectBucket(bucket)
                    },
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (displayedChannels.isEmpty()) {
            val resetFilter = showFavoritesOnly || state.selectedBucket != null
            if (state.isSyncing && !resetFilter) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.guide_syncing_tv_guide), color = PlexTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    repeat(5) {
                        com.dialbird.app.ui.theme.DialbirdShimmerBox(Modifier.fillMaxWidth().height(64.dp), cornerRadius = 10.dp)
                    }
                }
                return@Column
            }
            PlexInfoCard(
                title = stringResource(
                    when {
                        state.isSyncing -> R.string.guide_loading_channels_title
                        showFavoritesOnly -> R.string.guide_no_favorites_title
                        resetFilter -> R.string.guide_no_group_channels_title
                        else -> R.string.guide_no_channels_title
                    }
                ),
                body = stringResource(
                    when {
                        state.isSyncing -> R.string.guide_loading_channels_body
                        showFavoritesOnly -> R.string.guide_no_favorites_body
                        resetFilter -> R.string.guide_no_group_channels_body
                        else -> R.string.guide_no_channels_body
                    }
                ),
                actionLabel = when {
                    resetFilter -> stringResource(R.string.guide_show_all_channels)
                    state.isSyncing -> null
                    else -> stringResource(R.string.common_sync_now_lower)
                },
                onAction = {
                    if (resetFilter) {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.selectBucket(null)
                    } else viewModel.syncAllSources()
                },
            )
            return@Column
        }

        if (state.tvGuideGridMode) {
            VirtualizedTimelineEpgView(
                state = state,
                viewModel = viewModel,
                channels = displayedChannels,
                nowSec = nowSec,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                listState = listState,
                targetChannelId = targetChannelId,
                targetFocusRequester = targetFocusRequester,
                onOpenLive = { ch ->
                    if (!isPhoneCompact && state.previewInGuide && state.guidePreviewChannelId != ch.channelId) {
                        viewModel.previewChannelInGuide(ch)
                    } else {
                        viewModel.openChannelInSinglePlayer(ch)
                    }
                },
                onOpenProgramDetail = { ch, prog -> detailTarget = ch to prog },
                onChannelLongClick = { ch -> contextChannel = ch },
                onToggleFavorite = { ch -> viewModel.toggleFavorite(ch.channelId, ch.title) },
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.focusRestorer(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(displayedChannels, key = { it.channelId }) { ch ->
                    val progs = state.epgByChannelId[ch.channelId].orEmpty()
                    ChannelGuideRow(
                        channel = ch,
                        showOptions = true,
                        programs = progs,
                        nowSec = nowSec,
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        isPhoneCompact = isPhoneCompact,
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

    var recordingTarget by remember { mutableStateOf<Pair<ChannelEntity,EpgProgramEntity>?>(null) }
    recordingTarget?.let { (ch, prog) ->
        com.dialbird.app.ui.recording.RecordDialog(ch, prog.title, prog.startEpochSec, prog.endEpochSec,
            activeTimeZone, viewModel) { recordingTarget = null }
    }
    detailTarget?.let { (ch, prog) ->
        ProgramDetailDialog(
            channel = ch,
            program = prog,
            nowSec = nowSec,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            reminders = state.reminders,
            onRecord = { detailTarget = null; recordingTarget = ch to prog },
            onWatchLive = {
                detailTarget = null
                viewModel.openChannelInSinglePlayer(ch)
            },
            onPlayCatchup = {
                detailTarget = null
                viewModel.openCatchupProgram(ch, prog)
            },
            onToggleReminder = { rem ->
                if (rem != null) {
                    viewModel.cancelReminder(rem.reminderId)
                } else {
                    viewModel.scheduleReminder(
                        title = prog.title,
                        subtitle = ch.title,
                        channelId = ch.channelId,
                        gameId = "",
                        triggerEpochSec = prog.startEpochSec,
                    )
                }
            },
            onOpenChannelOptions = {
                detailTarget = null
                contextChannel = ch
            },
            onDismiss = { detailTarget = null },
        )
    }

    if (showGuideSearch) {
        GuideProgramSearchDialog(
            nowSec = nowSec,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            onSearch = { q -> viewModel.searchGuidePrograms(q) },
            onSelectHit = { hit ->
                showGuideSearch = false
                val prog = hit.program
                val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
                val isPastCatchup = prog.endEpochSec <= nowSec && StreamUrlResolver.isCatchupAvailable(hit.channel, prog, nowSec)
                when {
                    isLive -> viewModel.openChannelInSinglePlayer(hit.channel)
                    isPastCatchup -> viewModel.openCatchupProgram(hit.channel, prog)
                    else -> detailTarget = hit.channel to prog
                }
            },
            onDismiss = { showGuideSearch = false },
        )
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

@Composable
private fun GuideProgramSearchDialog(
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    onSearch: suspend (String) -> List<EpgSearchResult>,
    onSelectHit: (EpgSearchResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<EpgSearchResult>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(24L)
        runCatching { searchFocus.requestFocus() }
    }

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(200L)
        results = try {
            onSearch(trimmed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        searching = false
    }

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 620.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.guide_search_dialog_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
            }
            val voiceSearchGuideDesc = stringResource(R.string.a11y_voice_search_guide)
            val voiceSearchGuidePrompt = stringResource(R.string.guide_search_voice_prompt)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClubhouseTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.guide_search_input_label), color = PlexTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(searchFocus),
                )
                if (isVoiceAvailable && launchVoice != null) {
                    PlexActionPill(
                        label = stringResource(R.string.common_voice),
                        accentTint = PlexGold,
                        modifier = Modifier.semantics { contentDescription = voiceSearchGuideDesc },
                        onClick = { launchVoice(voiceSearchGuidePrompt) { spoken -> query = spoken } },
                    )
                }
                if (query.isNotBlank()) {
                    PlexActionPill(stringResource(R.string.common_clear)) { query = "" }
                }
            }
            when {
                query.isBlank() -> {
                    Text(
                        stringResource(R.string.guide_search_hint),
                        color = PlexTextMuted,
                        fontSize = 12.sp,
                    )
                }
                searching && results.isEmpty() -> {
                    Text(stringResource(R.string.guide_searching_schedule), color = PlexTextMuted, fontSize = 13.sp)
                }
                results.isEmpty() -> {
                    Text(stringResource(R.string.guide_search_no_results), color = PlexTextMuted, fontSize = 13.sp)
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(results, key = { "gs_${it.channel.channelId}_${it.program.startEpochSec}" }) { hit ->
                            val prog = hit.program
                            val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
                            val isPastCatchup = prog.endEpochSec <= nowSec && StreamUrlResolver.isCatchupAvailable(hit.channel, prog, nowSec)
                            val dayStr = LocaleFormatters.formatDayDate(
                                epochMillis = prog.startEpochSec * 1000L,
                                zoneId = activeTimeZone.toZoneId(),
                                locale = activeLocale,
                            )
                            val timeStr = "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24Hour, activeLocale)}"
                            PlexDoubleRingCard(onClick = { onSelectHit(hit) }) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ChannelBadgeOrLogo(hit.channel, size = 34.dp)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = prog.title.ifBlank { hit.channel.title },
                                                color = PlexWhite,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            when {
                                                isLive -> PlexMetadataTag(stringResource(R.string.common_live), PlexLiveGreen)
                                                isPastCatchup -> PlexMetadataTag(stringResource(R.string.common_catchup), com.dialbird.app.ui.theme.PlexAccentText)
                                                else -> PlexMetadataTag(stringResource(R.string.common_upcoming), PlexTextMuted)
                                            }
                                        }
                                        Text(
                                            text = "${hit.channel.title} · $dayStr · $timeStr",
                                            color = PlexTextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (prog.description.isNotBlank()) {
                                            Text(
                                                text = prog.description,
                                                color = PlexTextSubtle,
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

@Composable
private fun VirtualizedTimelineEpgView(
    state: MainUiState,
    viewModel: MainViewModel,
    channels: List<ChannelEntity>,
    nowSec: Long,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    listState: LazyListState,
    targetChannelId: String?,
    targetFocusRequester: FocusRequester,
    onOpenLive: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity) -> Unit,
    onChannelLongClick: (ChannelEntity) -> Unit,
    onToggleFavorite: (ChannelEntity) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep time labels readable as the navigation rail and window width change.
    var windowStepOffset by rememberSaveable { mutableIntStateOf(0) }
    val slotFloorSec = (nowSec / 1800L) * 1800L
    val windowStartSec = slotFloorSec + (windowStepOffset * 1800L)
    val channelColWidth = if (isPhoneCompact) (maxWidth * 0.4f).coerceIn(144.dp, 160.dp)
        else (maxWidth * 0.26f).coerceIn(148.dp, 208.dp)
    val slotCount = if (isPhoneCompact) 6 else ((maxWidth - channelColWidth) / 96.dp).toInt().coerceIn(2, 6)
    val pan = rememberScrollState()
    val gridWidth = 104.dp * slotCount
    val windowEndSec = windowStartSec + (slotCount * 1800L)

    var focusedChannelId by rememberSaveable { mutableStateOf<String?>(null) }
    var focusedProgramStart by rememberSaveable { mutableStateOf<Long?>(null) }
    val focusedChannel = remember(channels, focusedChannelId) {
        channels.firstOrNull { it.channelId == focusedChannelId } ?: channels.firstOrNull()
    }
    val guideSources = remember(state.sources) {
        state.sources.filter { it.enabled }.map { Triple(it.id, it.priority, it.epgOffsetMinutes) }
    }
    var lazyWindowPrograms by remember(windowStartSec, windowEndSec, state.epgRevision, guideSources, channels, state.channelPrefs) {
        mutableStateOf<Map<String, List<EpgProgramEntity>>>(emptyMap())
    }

    // Fetch past (< -2h) or future (> +18h) programs from Room lazily for visible viewport rows
    LaunchedEffect(windowStartSec, windowEndSec, channels, focusedChannel?.channelId, state.epgRevision, guideSources, state.channelPrefs) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            val first = (visible.firstOrNull()?.index ?: listState.firstVisibleItemIndex) - 5
            val last = (visible.lastOrNull()?.index ?: (listState.firstVisibleItemIndex + 12)) + 5
            first.coerceAtLeast(0) to last.coerceAtMost(channels.lastIndex)
        }
            .distinctUntilChanged()
            .collectLatest { (firstIdx, lastIdx) ->
                val slice = if (channels.isNotEmpty() && firstIdx <= lastIdx) {
                    channels.subList(firstIdx, lastIdx + 1)
                } else {
                    emptyList()
                }
                val fChTarget = focusedChannel
                val targetChannels = if (fChTarget != null && slice.none { it.channelId == fChTarget.channelId }) {
                    slice + fChTarget
                } else {
                    slice
                }
                val missing = targetChannels.filter { it.channelId !in lazyWindowPrograms }
                val loaded = if (missing.isEmpty()) emptyMap() else viewModel.loadProgramsForWindow(missing, windowStartSec, windowEndSec)
                lazyWindowPrograms = targetChannels.associate { ch ->
                    ch.channelId to (loaded[ch.channelId] ?: lazyWindowPrograms[ch.channelId].orEmpty())
                }
            }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Spotlight Banner + Preview-in-Guide
        val activePreview = state.guidePreviewChannelId?.let { id -> channels.firstOrNull { it.channelId == id } }
        LaunchedEffect(state.guidePreviewChannelId, activePreview?.channelId) {
            if (state.guidePreviewChannelId != null && activePreview == null) viewModel.stopGuidePreview()
        }
        val fCh = activePreview ?: focusedChannel
        val fProg = fCh?.let { bannerChannel ->
            val id = bannerChannel.channelId
            val currentPrograms = state.epgByChannelId[id].orEmpty()
            val explicitStart = focusedProgramStart?.takeIf { id == focusedChannelId }
            val selected = explicitStart?.let { start ->
                (lazyWindowPrograms[id] ?: currentPrograms).firstOrNull { it.startEpochSec == start }
            }
            selected ?: EpgSelectionPolicy.selectCurrentAndNext(currentPrograms, nowSec).first
        }
        val previewPlayer = remember(state.playerPoolRevision, state.guidePreviewChannelId) {
            if (!isPhoneCompact && state.previewInGuide && state.guidePreviewChannelId != null) {
                viewModel.playerPool.getSlot(0)?.player
            } else {
                null
            }
        }
        var spotlightCollapsed by remember { mutableStateOf(false) }
        val firstVisibleRow by remember { androidx.compose.runtime.derivedStateOf { listState.firstVisibleItemIndex } }
        LaunchedEffect(firstVisibleRow, previewPlayer) {
            spotlightCollapsed = when {
                previewPlayer != null -> false
                firstVisibleRow == 0 -> false
                firstVisibleRow >= 2 -> true
                else -> spotlightCollapsed
            }
        }
        if (!isPhoneCompact && (!spotlightCollapsed || previewPlayer != null)) {
            val activeLocale = rememberActiveDialbirdLocale()
            val titleFontFamily = if (DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif
            Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .clip(RoundedCornerShape(10.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (previewPlayer != null && !isPhoneCompact) {
                Box(
                    modifier = Modifier
                        .width(132.dp)
                        .height(74.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.5.dp, com.dialbird.app.ui.theme.PlexAccentText, RoundedCornerShape(8.dp)),
                ) {
                    HardwareVideoSurface(
                        player = previewPlayer,
                        aspectMode = VideoAspectMode.FILL,
                        videoWidth = 16,
                        videoHeight = 9,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (viewModel.playerPool.getSlot(0)?.renderedChannel?.value != state.guidePreviewChannelId)
                        Box(Modifier.matchParentSize().background(Color.Black))
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (fCh != null) {
                        Text(
                            text = buildString {
                                fCh.channelNumber?.let { append("$it  ·  ") }
                                append(fCh.title)
                            },
                            modifier = Modifier.weight(1f, fill = false),
                            color = com.dialbird.app.ui.theme.PlexAccentText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (fProg != null) {
                        val isPastCatchup = fProg.endEpochSec <= nowSec && StreamUrlResolver.isCatchupAvailable(fCh, fProg, nowSec)
                        val isLiveProg = nowSec in fProg.startEpochSec until fProg.endEpochSec
                        if (isLiveProg) PlexMetadataTag(stringResource(R.string.common_live), PlexLiveGreen)
                        if (isPastCatchup) PlexMetadataTag(stringResource(R.string.common_catchup), com.dialbird.app.ui.theme.PlexAccentText)
                        if (fProg.isNew) PlexMetadataTag(stringResource(R.string.common_new), com.dialbird.app.ui.theme.PlexAccentText)
                    }
                }
                Text(
                    fontFamily = titleFontFamily,
                    text = fProg?.title?.ifBlank { stringResource(R.string.guide_live_broadcast) } ?: stringResource(R.string.guide_schedule_unavailable),
                    color = PlexWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val timeInfo = if (fProg != null) {
                    "${formatEpochClock(fProg.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)} – ${formatEpochClock(fProg.endEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}" +
                        if (fProg.description.isNotBlank()) " · ${fProg.description}" else ""
                } else {
                    fCh?.bucket?.let { DialbirdStringMappers.localizedBucketLabel(it) }.orEmpty()
                }
                if (timeInfo.isNotBlank()) {
                    Text(
                        text = timeInfo,
                        color = PlexTextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (fCh != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlexActionPill(stringResource(R.string.guide_watch_live), accentTint = PlexLiveGreen) {
                        viewModel.openChannelInSinglePlayer(fCh)
                    }
                    PlexFavoritePill(
                        isFavorite = fCh.channelId in state.favoriteChannelIds,
                        onClick = { onToggleFavorite(fCh) },
                    )
                }
            }
        }
        }

        // Date Jump & 3-hour Time Window Paging Strip
        val activeLocale = rememberActiveDialbirdLocale()
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val dayJumps = listOf(
            -96 to stringResource(R.string.guide_day_jump_minus_2d),
            -48 to stringResource(R.string.common_yesterday),
            0 to stringResource(R.string.common_now),
            48 to stringResource(R.string.common_tomorrow),
        )
        val earlier2hDesc = stringResource(R.string.a11y_earlier_2h)
        val later2hDesc = stringResource(R.string.a11y_later_2h)
        val currentSlotDesc = stringResource(R.string.a11y_current_time_slot)
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(dayJumps) { (step, label) ->
                PlexActionPill(
                    label = label,
                    selected = if (step == 0) windowStepOffset == 0 else (windowStepOffset in (step - 12)..(step + 12)),
                    accentTint = PlexGold,
                    onClick = { windowStepOffset = step },
                )
            }
            item {
                PlexActionPill(
                    label = stringResource(R.string.guide_time_jump_minus_2h),
                    modifier = Modifier.semantics { contentDescription = earlier2hDesc },
                ) { windowStepOffset = (windowStepOffset - 4).coerceAtLeast(-144) }
            }
            item {
                PlexActionPill(
                    label = stringResource(R.string.guide_time_jump_plus_2h),
                    modifier = Modifier.semantics { contentDescription = later2hDesc },
                ) { windowStepOffset = (windowStepOffset + 4).coerceAtMost(96) }
            }
        }

        // Virtualized Time Header Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(PlexDrawerBlack)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(8.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(channelColWidth).padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.guide_column_channel), color = PlexTextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Row(modifier = Modifier.weight(1f).then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)) {
                for (i in 0 until slotCount) {
                    val slotSec = windowStartSec + i * 1800L
                    val isNowSlot = nowSec in slotSec until (slotSec + 1800L)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .border(0.5.dp, PlexCardDivider)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = formatEpochClock(slotSec, activeTimeZone, state.use24HourTime, activeLocale),
                            modifier = Modifier.semantics { if (isNowSlot) stateDescription = currentSlotDesc },
                            color = if (isNowSlot) com.dialbird.app.ui.theme.PlexAccentText else PlexTextMuted,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                            fontSize = 11.sp,
                            fontWeight = if (isNowSlot) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Virtualized Channel + Program Grid with isolated Now Line overlay
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(channels, key = { it.channelId }) { ch ->
                    val rawProgs = lazyWindowPrograms[ch.channelId] ?: state.epgByChannelId[ch.channelId].orEmpty()
                    val progs = remember(rawProgs, windowStartSec, windowEndSec) {
                        rawProgs.filter { it.endEpochSec > windowStartSec && it.startEpochSec < windowEndSec }
                            .sortedBy { it.startEpochSec }
                    }
                    TimelineChannelRowVirtualized(
                        channel = ch,
                        programs = progs,
                        windowStartSec = windowStartSec,
                        windowEndSec = windowEndSec,
                        nowSec = nowSec,
                        channelColWidth = channelColWidth,
                        pan = if (isPhoneCompact) pan else null,
                        gridWidth = gridWidth,
                        showOptions = !state.isTvDevice,
                        isFavorite = ch.channelId in state.favoriteChannelIds,
                        isOffline = ch.channelId in state.unhealthyChannelIds,
                        isPreviewing = state.guidePreviewChannelId == ch.channelId,
                        focusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                        restoreStart = focusedProgramStart.takeIf { ch.channelId == focusedChannelId && progs.any { it.startEpochSec == focusedProgramStart } },
                        onFocusItem = { prog ->
                            focusedChannelId = ch.channelId
                            focusedProgramStart = prog?.startEpochSec
                        },
                        onOpenLive = { onOpenLive(ch) },
                        onOpenProgramDetail = { prog -> onOpenProgramDetail(ch, prog) },
                        onLongClickChannel = { onChannelLongClick(ch) },
                    )
                }
            }

            // Isolated Current-Time Red Line Canvas (no grid recompose on time tick!)
            if (nowSec in windowStartSec until windowEndSec) {
                val frac = (nowSec - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()
                val colOffset = channelColWidth
                val nowLineColor = PlexRose.copy(alpha = 0.78f)
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val colPx = colOffset.toPx()
                    val timelinePx = if (isPhoneCompact) gridWidth.toPx() else (size.width - colPx).coerceAtLeast(1f)
                    val panPx = if (isPhoneCompact) pan.value else 0
                    val x = if (isRtl) {
                        (size.width - colPx) - timelinePx * frac + panPx
                    } else {
                        colPx + timelinePx * frac - panPx
                    }
                    val visibleInTimeline = if (isRtl) {
                        x >= 0f && x <= (size.width - colPx)
                    } else {
                        x >= colPx && x <= size.width
                    }
                    if (!visibleInTimeline) return@Canvas
                    drawLine(
                        color = nowLineColor,
                        start = Offset(x, 0f),
                        end = Offset(x, (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.let { it.offset + it.size }
                            ?: 0).toFloat().coerceIn(0f, size.height)),
                        strokeWidth = 2.dp.toPx(),
                    )
                }
            }
        }
    }
}

@Composable
private fun TimelineChannelRowVirtualized(
    channel: ChannelEntity,
    programs: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSec: Long,
    channelColWidth: Dp,
    pan: ScrollState?,
    gridWidth: Dp,
    showOptions: Boolean,
    isFavorite: Boolean,
    isOffline: Boolean,
    isPreviewing: Boolean,
    focusRequester: FocusRequester?,
    restoreStart: Long?,
    onFocusItem: (EpgProgramEntity?) -> Unit,
    onOpenLive: () -> Unit,
    onOpenProgramDetail: (EpgProgramEntity) -> Unit,
    onLongClickChannel: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    val titleLineHeight = if (isTallScript) 18.sp else 16.sp
    val rowHeight = if (pan != null) with(LocalDensity.current) {
        (titleLineHeight.toDp() * 2 + 14.sp.toDp() + 20.dp).coerceAtLeast(if (isTallScript) 72.dp else 66.dp)
    } else {
        if (isTallScript) 64.dp else 58.dp
    }
    Row(
        modifier = Modifier.fillMaxWidth().height(rowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlexDoubleRingCard(
            modifier = Modifier
                .width(channelColWidth)
                .fillMaxHeight()
                .then(if (focusRequester != null && restoreStart == null) Modifier.focusRequester(focusRequester) else Modifier),
            onFocused = { onFocusItem(null) },
            onLongClick = onLongClickChannel,
            onClick = onOpenLive,
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pan == null) ChannelBadgeOrLogo(channel = channel, size = 34.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = buildString {
                                channel.channelNumber?.let { append("$it ") }
                                append(channel.title)
                            },
                            color = when {
                                isOffline -> PlexRose
                                isPreviewing -> com.dialbird.app.ui.theme.PlexAccentText
                                else -> PlexWhite
                            },
                            fontSize = 12.sp,
                            lineHeight = titleLineHeight,
                            fontWeight = FontWeight.Bold,
                            maxLines = if (pan != null) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isFavorite) {
                            PlexFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.PlexAccentText, size = 11.dp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (channel.heightPx > 0) Text(
                            text = ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier),
                            color = com.dialbird.app.ui.theme.PlexAccentText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (channel.hasCatchup) {
                            Text(stringResource(R.string.guide_catchup_badge), color = PlexLiveGreen, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (showOptions) {
                    val optionsDesc = stringResource(R.string.a11y_channel_options_for, channel.title)
                    PlexActionPill("⋮", modifier = Modifier.width(48.dp).semantics { contentDescription = optionsDesc }, onClick = onLongClickChannel)
                }
            }
        }

        // Virtualized fixed-width weighted cells over [windowStartSec..windowEndSec]
        val spanSec = (windowEndSec - windowStartSec).coerceAtLeast(1L).toFloat()
        Row(
            modifier = Modifier.weight(1f).fillMaxHeight().then(if (pan != null) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (programs.isEmpty()) {
                TimelineProgramCellWeighted(
                    title = stringResource(R.string.guide_live_broadcast_channel, channel.title),
                    isLive = nowSec in windowStartSec until windowEndSec,
                    isPastCatchup = false,
                    weight = 1f,
                    onFocused = { onFocusItem(null) },
                    onLongClick = onLongClickChannel,
                    onClick = onOpenLive,
                )
            } else {
                var cursorSec = windowStartSec
                for (prog in programs) {
                    val segStart = maxOf(prog.startEpochSec, cursorSec)
                    val segEnd = minOf(prog.endEpochSec, windowEndSec)
                    if (segEnd <= segStart) continue
                    if (segStart > cursorSec) {
                        val gapWeight = ((segStart - cursorSec) / spanSec).coerceAtLeast(0.03f)
                        TimelineProgramCellWeighted(
                            title = stringResource(R.string.guide_no_schedule_info),
                            isLive = nowSec in cursorSec until segStart,
                            isPastCatchup = false,
                            weight = gapWeight,
                            onFocused = { onFocusItem(null) },
                            onLongClick = onLongClickChannel,
                            onClick = onOpenLive,
                        )
                    }
                    val segWeight = ((segEnd - segStart) / spanSec).coerceAtLeast(0.04f)
                    val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
                    val isPast = prog.endEpochSec <= nowSec
                    val canCatchup = isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, nowSec)
                    TimelineProgramCellWeighted(
                        cellRequester = focusRequester.takeIf { restoreStart == prog.startEpochSec },
                        title = prog.title,
                        isLive = isLive,
                        isPastCatchup = canCatchup,
                        weight = segWeight,
                        onFocused = { onFocusItem(prog) },
                        onLongClick = onLongClickChannel,
                        onClick = { onOpenProgramDetail(prog) },
                    )
                    cursorSec = segEnd
                }
                if (cursorSec < windowEndSec) {
                    val remWeight = ((windowEndSec - cursorSec) / spanSec).coerceAtLeast(0.03f)
                    TimelineProgramCellWeighted(
                        title = stringResource(R.string.guide_schedule_pending),
                        isLive = nowSec in cursorSec until windowEndSec,
                        isPastCatchup = false,
                        weight = remWeight,
                        onFocused = { onFocusItem(null) },
                        onLongClick = onLongClickChannel,
                        onClick = onOpenLive,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun androidx.compose.foundation.layout.RowScope.TimelineProgramCellWeighted(
    title: String,
    cellRequester: FocusRequester? = null,
    isLive: Boolean,
    isPastCatchup: Boolean,
    weight: Float,
    onFocused: () -> Unit,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    var focused by remember { mutableStateOf(false) }
    var okDownArmed by remember { mutableStateOf(false) }
    var longConsumed by remember { mutableStateOf(false) }
    var menuKeyArmed by remember { mutableStateOf(false) }
    var longPressJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)

    fun cancelPendingKeys() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longConsumed = false
        menuKeyArmed = false
    }

    DisposableEffect(Unit) {
        onDispose { cancelPendingKeys() }
    }

    val bg = when {
        focused -> PlexCardSurfaceFocused
        isLive -> PlexCardSurfaceFocused
        isPastCatchup -> PlexCardSurfaceFocused.copy(alpha = 0.72f)
        else -> PlexCardSurface
    }
    val borderColor = when {
        focused -> PlexWhite
        isLive -> PlexGold.copy(alpha = 0.55f)
        isPastCatchup -> PlexLiveGreen.copy(alpha = 0.35f)
        else -> PlexCardDivider
    }
    val channelOptionsActionLabel = stringResource(R.string.guide_channel_options)
    Box(
        modifier = Modifier
            .weight(weight)
            .then(if (cellRequester != null) Modifier.focusRequester(cellRequester) else Modifier)
            .fillMaxHeight()
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction(channelOptionsActionLabel) {
                        currentOnLongClick()
                        true
                    },
                )
            }
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(if (focused) 2.dp else 1.dp, borderColor, RoundedCornerShape(6.dp))
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) cancelPendingKeys()
                if (it.hasFocus) onFocused()
            }
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                val kc = native.keyCode
                if (kc == KeyEvent.KEYCODE_MENU || kc == KeyEvent.KEYCODE_INFO) {
                    return@onPreviewKeyEvent when (native.action) {
                        KeyEvent.ACTION_DOWN -> {
                            if (native.repeatCount == 0) menuKeyArmed = true
                            true
                        }
                        KeyEvent.ACTION_UP -> {
                            val fire = menuKeyArmed && !native.isCanceled
                            menuKeyArmed = false
                            if (fire) currentOnLongClick()
                            true
                        }
                        else -> false
                    }
                }
                if (!isConfirmKey(kc)) return@onPreviewKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) {
                            okDownArmed = true
                            longConsumed = false
                            longPressJob?.cancel()
                            longPressJob = scope.launch {
                                delay(560L)
                                if (okDownArmed && !longConsumed) {
                                    longConsumed = true
                                    okDownArmed = false
                                    currentOnLongClick()
                                }
                            }
                        } else if (okDownArmed && !longConsumed &&
                            (native.isLongPress || native.repeatCount >= 4)
                        ) {
                            longPressJob?.cancel()
                            longPressJob = null
                            longConsumed = true
                            okDownArmed = false
                            currentOnLongClick()
                        }
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        longPressJob?.cancel()
                        longPressJob = null
                        val shouldClick = okDownArmed && !longConsumed && !native.isCanceled
                        okDownArmed = false
                        longConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = if (isPastCatchup) "↺ $title" else title,
            color = if (focused || isLive) PlexWhite else PlexTextMuted,
            fontSize = 12.sp,
            lineHeight = if (isTallScript) 17.sp else 15.sp,
            fontWeight = if (isLive || focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProgramDetailDialog(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    reminders: List<ReminderEntity>,
    onRecord: () -> Unit,
    onWatchLive: () -> Unit,
    onPlayCatchup: () -> Unit,
    onToggleReminder: (ReminderEntity?) -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    val isLive = nowSec in program.startEpochSec until program.endEpochSec
    val watchFocus = remember { FocusRequester() }
    val isPast = program.endEpochSec <= nowSec
    val isFuture = program.startEpochSec > nowSec
    val canArchive = StreamUrlResolver.isCatchupAvailable(channel, program, nowSec)
    val existingReminder = reminders.firstOrNull {
        it.channelId == channel.channelId && it.triggerEpochSec == program.startEpochSec
    }

    AdaptiveDialog(
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(14.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ChannelBadgeOrLogo(channel, size = 36.dp)
                    Column(Modifier.weight(1f)) {
                        Text(channel.title, color = com.dialbird.app.ui.theme.PlexAccentText, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = "${formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(program.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                            color = PlexTextMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
                PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
            }
            Text(program.title, color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (isPast && channel.hasCatchup && !canArchive) {
                Text(stringResource(R.string.guide_outside_catchup_window), color = PlexTextMuted)
            }
            if (program.description.isNotBlank()) {
                Text(program.description, color = PlexTextMuted, fontSize = 13.sp, lineHeight = if (isTallScript) 22.sp else 19.sp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isLive) {
                    LaunchedEffect(program.startEpochSec) { watchFocus.requestFocus() }
                    PlexActionPill(stringResource(R.string.guide_watch_live_title), focusRequester = watchFocus, selected = true, accentTint = PlexLiveGreen, onClick = onWatchLive)
                } else {
                    PlexActionPill(stringResource(R.string.guide_tune_channel), selected = !isPast, accentTint = PlexLiveGreen, onClick = onWatchLive)
                }
                if (canArchive) {
                    PlexActionPill(
                        label = stringResource(if (isLive) R.string.guide_start_over_catchup else R.string.guide_play_catchup_replay),
                        selected = true,
                        accentTint = PlexGold,
                        onClick = onPlayCatchup,
                    )
                }
                if (isFuture) {
                    PlexActionPill(
                        label = stringResource(if (existingReminder != null) R.string.guide_cancel_reminder else R.string.guide_set_reminder),
                        selected = existingReminder != null,
                        accentTint = PlexGold,
                        onClick = { onToggleReminder(existingReminder) },
                    )
                }
                if (!isPast) PlexActionPill(stringResource(if (isFuture) R.string.guide_schedule_recording else R.string.guide_record_program), onClick = onRecord)
                PlexActionPill(stringResource(R.string.guide_channel_options), onClick = onOpenChannelOptions)
            }
        }
    }
}

@Composable
fun ChannelGuideRow(
    channel: ChannelEntity,
    modifier: Modifier = Modifier,
    showOptions: Boolean = false,
    programs: List<EpgProgramEntity>,
    nowSec: Long = System.currentTimeMillis() / 1000L,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24Hour: Boolean = false,
    isPhoneCompact: Boolean = false,
    isFavorite: Boolean = false,
    isUnhealthy: Boolean = false,
    cardFocusRequester: FocusRequester? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val (nowProg, nextProg) = remember(programs, nowSec) {
        EpgSelectionPolicy.selectCurrentAndNext(programs, nowSec)
    }
    val progressFraction = if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
        ((nowSec - nowProg.startEpochSec).toFloat() / (nowProg.endEpochSec - nowProg.startEpochSec).toFloat()).coerceIn(0f, 1f)
    } else 0f

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cardMod = Modifier.weight(1f).let {
            if (cardFocusRequester != null) it.focusRequester(cardFocusRequester) else it
        }
        PlexDoubleRingCard(modifier = cardMod, onLongClick = onLongClick, onClick = onClick) {
            if (isPhoneCompact) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ChannelBadgeOrLogo(channel = channel, size = 36.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = buildString {
                                        channel.channelNumber?.let { append("#$it ") }
                                        append(channel.title)
                                    },
                                    color = PlexWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isFavorite) {
                                    PlexFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.PlexAccentText, size = 13.dp)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), modifier = Modifier.weight(1f, fill = false), color = PlexTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (channel.heightPx > 0) PlexMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), com.dialbird.app.ui.theme.PlexAccentText)
                                if (channel.hasCatchup) PlexMetadataTag(stringResource(R.string.common_catchup), PlexLiveGreen)
                                if (isUnhealthy) PlexMetadataTag(stringResource(R.string.common_offline), PlexRose)
                            }
                        }
                    }
                    Text(
                        text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.guide_live_broadcast_title),
                        color = if (nowProg != null) PlexWhite else PlexTextMuted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(PlexCardDivider)
                            ) {
                                Box(modifier = Modifier.fillMaxWidth(progressFraction).fillMaxHeight().background(com.dialbird.app.ui.theme.PlexAccentText))
                            }
                        }
                    }
                    if (nextProg != null) {
                        Text(
                            text = stringResource(R.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                            color = PlexTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelBadgeOrLogo(channel = channel, size = 44.dp)
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.36f).widthIn(min = 160.dp, max = 270.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = buildString {
                                    channel.channelNumber?.let { append("#$it ") }
                                    append(channel.title)
                                },
                                color = PlexWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isFavorite) {
                                PlexFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.PlexAccentText, size = 14.dp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), modifier = Modifier.weight(1f, fill = false), color = PlexTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (channel.heightPx > 0) PlexMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), com.dialbird.app.ui.theme.PlexAccentText)
                            if (channel.hasCatchup) PlexMetadataTag(stringResource(R.string.common_catchup), PlexLiveGreen)
                            if (isUnhealthy) PlexMetadataTag(stringResource(R.string.common_offline), PlexRose)
                        }
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(0.64f)) {
                        Text(
                            text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.guide_live_broadcast_title),
                            color = if (nowProg != null) PlexWhite else PlexTextMuted,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                            Spacer(modifier = Modifier.height(5.dp))
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Box(
                                    modifier = Modifier.fillMaxWidth(0.75f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(PlexCardDivider)
                                ) {
                                    Box(modifier = Modifier.fillMaxWidth(progressFraction).fillMaxHeight().background(com.dialbird.app.ui.theme.PlexAccentText))
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        if (nextProg != null) {
                            Text(
                                text = stringResource(R.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                                color = PlexTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        val channelOptionsDesc = stringResource(R.string.a11y_channel_options_for, channel.title)
        if (isPhoneCompact && onLongClick != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onToggleFavorite != null) PlexFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
                PlexActionPill("⋮", modifier = Modifier.semantics { contentDescription = channelOptionsDesc }, onClick = onLongClick)
            }
        } else {
            if (showOptions && onLongClick != null) {
                PlexActionPill("⋮", modifier = Modifier.semantics { contentDescription = channelOptionsDesc }, onClick = onLongClick)
            }
            if (onToggleFavorite != null) PlexFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
        }
    }
}

@Composable
fun RestoreChannelFocusEffect(
    pendingRestore: Boolean,
    focusSeq: Int,
    targetChannelId: String?,
    listItemIndex: Int,
    scrollToItem: suspend (Int) -> Unit,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    onConsumed: () -> Unit,
) {
    LaunchedEffect(pendingRestore, focusSeq, targetChannelId) {
        if (!pendingRestore || focusSeq <= 0) return@LaunchedEffect
        delay(24L)
        if (listItemIndex >= 0) {
            scrollToItem(listItemIndex)
            delay(24L)
            if (runCatching { targetFocusRequester.requestFocus() }.isFailure) {
                runCatching { fallbackFocusRequester.requestFocus() }
            }
        } else {
            runCatching { fallbackFocusRequester.requestFocus() }
        }
        onConsumed()
    }
}
