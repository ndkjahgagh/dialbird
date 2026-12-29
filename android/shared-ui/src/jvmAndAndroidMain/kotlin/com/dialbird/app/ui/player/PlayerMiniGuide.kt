package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.heading
import com.dialbird.app.ui.theme.LocalIsTvDevice
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.isEscapeKey
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.a11y_now_playing
import com.dialbird.shared.ui.generated.resources.bucket_live_tv
import com.dialbird.shared.ui.generated.resources.common_close
import com.dialbird.shared.ui.generated.resources.guide_all_count
import com.dialbird.shared.ui.generated.resources.guide_favorites_count
import com.dialbird.shared.ui.generated.resources.guide_next_program
import com.dialbird.shared.ui.generated.resources.guide_no_group_channels_title
import com.dialbird.shared.ui.generated.resources.guide_schedule_unavailable
import com.dialbird.shared.ui.generated.resources.player_mini_guide
import com.dialbird.shared.ui.generated.resources.player_recent_channels
import com.dialbird.shared.ui.generated.resources.player_recent_empty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal data class MiniGuideBaseChannels(
    val allChannels: List<ChannelEntity> = emptyList(),
    val favorites: List<ChannelEntity> = emptyList(),
    val activeBucket: String? = null,
    val isReady: Boolean = false,
)

internal data class MiniGuideFilteredState(
    val groupChannels: List<ChannelEntity> = emptyList(),
    val activeIdx: Int = 0,
    val isReady: Boolean = false,
    val filterKey: Pair<Boolean, String?>? = null,
)

private data class RecentStripState(
    val channels: List<ChannelEntity> = emptyList(),
    val isReady: Boolean = false,
)

/**
 * Synchronous O(|favorites|) fast-path for unfiltered Mini-Guide entry (`AND-PERF-1`).
 */
internal fun computeMiniGuideUnfilteredBaseOrNull(
    visibleChannels: List<ChannelEntity>,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    favoriteIds: Set<String>,
    activeChannelId: String,
    positions: Map<String, Int>,
): MiniGuideBaseChannels? {
    if (!showUnhealthyFeeds && unhealthyChannelIds.isNotEmpty()) return null
    if (visibleChannels.isEmpty()) return MiniGuideBaseChannels(isReady = true)
    if (positions.size != visibleChannels.size) return null
    val favorites = if (favoriteIds.isEmpty()) {
        emptyList()
    } else {
        val matched = ArrayList<Pair<Int, ChannelEntity>>(favoriteIds.size)
        for (favId in favoriteIds) {
            val idx = positions[favId] ?: continue
            if (idx in visibleChannels.indices) matched.add(idx to visibleChannels[idx])
        }
        if (matched.size > 1) matched.sortBy { it.first }
        matched.map { it.second }
    }
    val activeBucket = positions[activeChannelId]?.takeIf { it in visibleChannels.indices }?.let { visibleChannels[it].bucket }
    return MiniGuideBaseChannels(
        allChannels = visibleChannels,
        favorites = favorites,
        activeBucket = activeBucket,
        isReady = true,
    )
}

internal fun computeMiniGuideBaseChannels(
    visibleChannels: List<ChannelEntity>,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    favoriteIds: Set<String>,
    activeChannelId: String,
): MiniGuideBaseChannels {
    val navChannels = if (showUnhealthyFeeds || unhealthyChannelIds.isEmpty()) {
        visibleChannels
    } else {
        visibleChannels.filterNot { it.channelId != activeChannelId && it.channelId in unhealthyChannelIds }
    }
    val favorites = ArrayList<ChannelEntity>()
    var activeBucket: String? = null
    for (ch in navChannels) {
        if (ch.channelId in favoriteIds) {
            favorites.add(ch)
        }
        if (activeBucket == null && ch.channelId == activeChannelId) {
            activeBucket = ch.bucket
        }
    }
    return MiniGuideBaseChannels(
        allChannels = navChannels,
        favorites = favorites,
        activeBucket = activeBucket,
        isReady = true,
    )
}

internal fun computeMiniGuideGroupChannels(
    base: MiniGuideBaseChannels,
    favoritesOnly: Boolean,
    selectedGroup: String?,
    activeChannelId: String,
): MiniGuideFilteredState {
    val groupChannels = when {
        favoritesOnly -> base.favorites
        selectedGroup == null -> base.allChannels
        else -> base.allChannels.filter { it.bucket == selectedGroup }
    }
    val activeIdx = groupChannels.indexOfFirst { it.channelId == activeChannelId }.coerceAtLeast(0)
    return MiniGuideFilteredState(
        groupChannels = groupChannels,
        activeIdx = activeIdx,
        isReady = base.isReady,
        filterKey = favoritesOnly to selectedGroup,
    )
}

internal fun resolveRecentChannels(
    recentChannelIds: List<String>,
    visibleChannels: List<ChannelEntity>,
    limit: Int = 12,
): List<ChannelEntity> {
    val wantedIds = recentChannelIds.take(limit)
    if (wantedIds.isEmpty()) return emptyList()
    val wantedSet = wantedIds.toHashSet()
    val found = HashMap<String, ChannelEntity>(wantedSet.size * 2)
    for (ch in visibleChannels) {
        if (ch.channelId in wantedSet) {
            found[ch.channelId] = ch
            if (found.size == wantedSet.size) break
        }
    }
    return wantedIds.mapNotNull { found[it] }
}

@Composable
internal fun PlayerMiniGuide(
    viewModel: DialbirdStore,
    previewOwner: Pair<String, ParentRules>,
    visibleChannels: List<ChannelEntity>,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    useSideDrawer: Boolean,
    favoriteIds: Set<String>,
    buckets: List<String>,
    activeChannelId: String,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    epgSummaryEpochSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    onSelectChannel: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val narrowDrawer = maxWidth < 600.dp
    val filtersAbove = useSideDrawer || narrowDrawer
    val drawerWidth = when {
        useSideDrawer -> (maxWidth * 0.36f).coerceIn(260.dp, 390.dp).coerceAtMost(maxWidth)
        narrowDrawer -> maxWidth
        else -> (maxWidth * 0.64f).coerceIn(400.dp, 620.dp)
    }

    val visiblePositions = remember(viewModel, visibleChannels) { viewModel.visiblePositions(visibleChannels) }
    val fastBaseChannels = remember(
        visibleChannels,
        unhealthyChannelIds,
        showUnhealthyFeeds,
        favoriteIds,
        activeChannelId,
        visiblePositions,
    ) {
        computeMiniGuideUnfilteredBaseOrNull(
            visibleChannels = visibleChannels,
            unhealthyChannelIds = unhealthyChannelIds,
            showUnhealthyFeeds = showUnhealthyFeeds,
            favoriteIds = favoriteIds,
            activeChannelId = activeChannelId,
            positions = visiblePositions,
        )
    }
    // UI-PB-P2-1 / AND-PERF-1: Synchronous fast-path when unfiltered; offload O(20k) unhealthy filtering otherwise.
    val asyncBaseChannels by produceState(
        initialValue = fastBaseChannels ?: MiniGuideBaseChannels(isReady = visibleChannels.isEmpty()),
        visibleChannels,
        unhealthyChannelIds,
        showUnhealthyFeeds,
        favoriteIds,
        activeChannelId,
        fastBaseChannels,
    ) {
        if (fastBaseChannels != null) {
            value = fastBaseChannels
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            computeMiniGuideBaseChannels(
                visibleChannels = visibleChannels,
                unhealthyChannelIds = unhealthyChannelIds,
                showUnhealthyFeeds = showUnhealthyFeeds,
                favoriteIds = favoriteIds,
                activeChannelId = activeChannelId,
            )
        }
    }
    val baseChannels = fastBaseChannels ?: asyncBaseChannels

    var favoritesOnly by remember { mutableStateOf(false) }
    var userSelectedGroup by remember { mutableStateOf(false) }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    val effectiveSelectedGroup = if (userSelectedGroup) {
        selectedGroup
    } else {
        baseChannels.activeBucket.takeUnless { useSideDrawer }
    }

    val fastFilteredState = remember(baseChannels, favoritesOnly, effectiveSelectedGroup, activeChannelId, visiblePositions) {
        if (!baseChannels.isReady) {
            null
        } else if (favoritesOnly) {
            val activeIdx = baseChannels.favorites.indexOfFirst { it.channelId == activeChannelId }.coerceAtLeast(0)
            MiniGuideFilteredState(
                groupChannels = baseChannels.favorites,
                activeIdx = activeIdx,
                isReady = true,
                filterKey = true to effectiveSelectedGroup,
            )
        } else if (effectiveSelectedGroup == null) {
            val activeIdx = if (baseChannels.allChannels === visibleChannels) {
                visiblePositions[activeChannelId] ?: 0
            } else {
                baseChannels.allChannels.indexOfFirst { it.channelId == activeChannelId }.coerceAtLeast(0)
            }
            MiniGuideFilteredState(
                groupChannels = baseChannels.allChannels,
                activeIdx = activeIdx,
                isReady = true,
                filterKey = false to null,
            )
        } else {
            null
        }
    }
    val asyncFilteredState by produceState(
        initialValue = fastFilteredState ?: MiniGuideFilteredState(isReady = false),
        baseChannels,
        favoritesOnly,
        effectiveSelectedGroup,
        activeChannelId,
        fastFilteredState,
    ) {
        if (fastFilteredState != null) {
            value = fastFilteredState
            return@produceState
        }
        if (!baseChannels.isReady) {
            value = MiniGuideFilteredState(isReady = false)
        } else {
            value = withContext(Dispatchers.Default) {
                computeMiniGuideGroupChannels(
                    base = baseChannels,
                    favoritesOnly = favoritesOnly,
                    selectedGroup = effectiveSelectedGroup,
                    activeChannelId = activeChannelId,
                )
            }
        }
    }
    val filteredState = fastFilteredState ?: asyncFilteredState

    val allChannels = baseChannels.allChannels
    val favorites = baseChannels.favorites
    val groupChannels = filteredState.groupChannels
    val activeIdx = filteredState.activeIdx

    val listState = rememberLazyListState()
    val focusReq = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    val nowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
    val nowPlayingA11y = stringResource(Res.string.a11y_now_playing)
    val liveTvFallbackLabel = stringResource(Res.string.bucket_live_tv)
    val scheduleUnavailableLabel = stringResource(Res.string.guide_schedule_unavailable)
    // The global summary retains only one future programme. Read a small local window for
    // the viewport without fetching guide data from a provider or responding to every key.
    var previewRows by remember(previewOwner, groupChannels, epgSummaryEpochSec) {
        mutableStateOf<Map<String, List<EpgProgramEntity>>>(emptyMap())
    }
    LaunchedEffect(viewModel, previewOwner, groupChannels, epgSummaryEpochSec) {
        snapshotFlow { listState.firstVisibleItemIndex / 8 }.collectLatest { page ->
            delay(160L)
            val from = (page * 8).coerceAtMost(groupChannels.size)
            val visible = groupChannels.subList(from, minOf(from + 24, groupChannels.size))
            val now = nowSecState.value
            previewRows = try {
                viewModel.loadProgramsForWindow(visible, now, now + 18 * 3600L)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyMap()
            }
        }
    }

    fun LazyListScope.groupFilters() {
        item(key = "mg_g_all", contentType = "mg_group") {
            DialbirdActionPill(
                stringResource(Res.string.guide_all_count, allChannels.size),
                selected = !favoritesOnly && effectiveSelectedGroup == null,
                selectable = true,
                role = Role.Tab,
            ) {
                favoritesOnly = false
                userSelectedGroup = true
                selectedGroup = null
            }
        }
        item(key = "mg_g_favs", contentType = "mg_group") {
            DialbirdActionPill(
                stringResource(Res.string.guide_favorites_count, favorites.size),
                selected = favoritesOnly,
                selectable = true,
                role = Role.Tab,
            ) {
                favoritesOnly = true
                userSelectedGroup = true
            }
        }
        items(buckets, key = { "mg_b_$it" }, contentType = { "mg_group" }) { bucket ->
            DialbirdActionPill(
                DialbirdStringMappers.localizedBucketLabel(bucket),
                selected = !favoritesOnly && effectiveSelectedGroup == bucket,
                selectable = true,
                role = Role.Tab,
            ) {
                favoritesOnly = false
                userSelectedGroup = true
                selectedGroup = bucket
            }
        }
    }

    // M245: Key scroll-to-active on the computed snapshot's filterKey so filter switches wait for the new list.
    LaunchedEffect(filteredState.filterKey, filteredState.isReady) {
        val s = filteredState
        if (s.isReady && s.filterKey == (favoritesOnly to effectiveSelectedGroup) && s.groupChannels.isNotEmpty()) {
            listState.scrollToItem(s.activeIdx)
        }
    }
    // A single initial focus handoff once background channel filtering finishes keeps filter changes from stealing the D-pad.
    var didInitialFocus by remember { mutableStateOf(false) }
    LaunchedEffect(filteredState.isReady) {
        if (!filteredState.isReady || didInitialFocus) return@LaunchedEffect
        didInitialFocus = true
        if (groupChannels.isNotEmpty()) listState.scrollToItem(activeIdx)
        withFrameNanos { }
        val target = if (groupChannels.isEmpty()) closeFocus else focusReq
        if (!runCatching { target.requestFocus() }.getOrDefault(false)) {
            withFrameNanos { }
            runCatching { target.requestFocus() }
        }
    }

    val drawerShape = if (narrowDrawer && !useSideDrawer) RectangleShape else PlayerDrawerShape
    Column(
        modifier = Modifier
            .align(if (useSideDrawer) Alignment.CenterEnd else Alignment.CenterStart)
            .padding(horizontal = if (useSideDrawer) 14.dp else 0.dp, vertical = if (useSideDrawer) 12.dp else 0.dp)
            .width(drawerWidth).fillMaxHeight()
            .clip(drawerShape)
            .background(PlayerSheetBackdrop)
            .pointerInput(Unit) { detectTapGestures(onTap = { }, onDoubleTap = { }) }
            .border(1.dp, PlayerBorderSubtle, drawerShape)
            .focusGroup()
            .onPreviewKeyEvent { ev ->
                if (ev.isEscapeKey()) {
                    if (ev.type == KeyEventType.KeyUp && !ev.dialbirdIsCanceled) {
                        onDismiss()
                    }
                    true
                } else {
                    false
                }
            }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.player_mini_guide),
                Modifier.weight(1f).padding(end = 8.dp).semantics { heading() },
                color = PlayerWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DialbirdActionPill(label = stringResource(Res.string.common_close), focusRequester = closeFocus, onClick = onDismiss)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
        if (filtersAbove) {
            LazyRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) { groupFilters() }
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!filtersAbove) {
                LazyColumn(
                    modifier = Modifier.width(142.dp).fillMaxHeight().selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { groupFilters() }
                Box(Modifier.width(1.dp).fillMaxHeight().background(PlayerDividerHairline))
            }

            // Right Channels Column
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (filteredState.isReady && groupChannels.isEmpty()) {
                    item(key = "mg_empty", contentType = "mg_empty") {
                        Text(stringResource(Res.string.guide_no_group_channels_title), color = PlayerTextMuted, fontSize = 14.sp)
                    }
                }
                itemsIndexed(groupChannels, key = { _, ch -> "mg_${ch.channelId}" }, contentType = { _, _ -> "mg_channel" }) { idx, ch ->
                    val isCurrent = ch.channelId == activeChannelId
                    val chProgs = previewRows[ch.channelId] ?: epgByChannelId[ch.channelId].orEmpty()
                    val currentProg by remember(chProgs, nowSecState) {
                        derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(chProgs, nowSecState.value).first }
                    }
                    DialbirdDoubleRingCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (idx == activeIdx) it.focusRequester(focusReq) else it }
                            .then(
                                if (useSideDrawer) {
                                    Modifier.focusProperties {
                                        end = FocusRequester.Cancel
                                    }
                                } else {
                                    Modifier
                                },
                            )
                            .let { if (isCurrent) it.semantics { stateDescription = nowPlayingA11y } else it },
                        onClick = { onSelectChannel(ch) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ChannelBadgeOrLogo(ch, size = 34.dp)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (isCurrent) {
                                        // UI-P1-08: Non-color-only visual indicator for currently playing channel.
                                        DialbirdPlayGlyph(tint = PlayerLiveGreen, size = 11.dp)
                                    }
                                    if (ch.channelNumber != null) {
                                        Text("${ch.channelNumber}", color = PlayerAccent, style = TabularTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(
                                        text = ch.title,
                                        color = if (isCurrent) PlayerLiveGreen else PlayerWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val sub = if (currentProg != null) {
                                    "${formatEpochClock(currentProg!!.startEpochSec, activeTimeZone, use24Hour, activeLocale)} · ${currentProg!!.title}"
                                } else {
                                    if (ch.bucket.isNotBlank()) DialbirdStringMappers.localizedBucketLabel(ch.bucket)
                                    else liveTvFallbackLabel
                                }
                                Text(
                                    text = sub,
                                    color = PlayerTextSubtle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                currentProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                    val barFill = if (isCurrent) PlayerLiveGreen else PlayerAccent
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(2.5.dp)
                                                .drawBehind {
                                                    val frac = ((nowSecState.value - prog.startEpochSec).toFloat() /
                                                        (prog.endEpochSec - prog.startEpochSec).toFloat()).coerceIn(0f, 1f)
                                                    val r = size.height / 2f
                                                    drawRoundRect(Color(0x33FFFFFF), cornerRadius = CornerRadius(r, r))
                                                    val w = (size.width * frac).coerceAtLeast(0f)
                                                    if (w > 0f) {
                                                        drawRoundRect(
                                                            barFill,
                                                            size = Size(w, size.height),
                                                            cornerRadius = CornerRadius(r, r),
                                                        )
                                                    }
                                                },
                                        )
                                    }
                                }
                                // Keep row height independent of transient TV focus.
                                if (chProgs.isNotEmpty() || !useSideDrawer) {
                                    val upcoming by remember(chProgs, nowSecState, currentProg) {
                                        derivedStateOf {
                                            miniGuideUpcoming(chProgs, currentProg?.endEpochSec ?: nowSecState.value)
                                        }
                                    }
                                    if (upcoming.isEmpty()) {
                                        Text(scheduleUnavailableLabel, color = PlayerTextSubtle, fontSize = 11.sp)
                                    }
                                    for (program in upcoming) {
                                        Text(
                                            stringResource(
                                                Res.string.guide_next_program,
                                                formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale),
                                                program.title,
                                            ),
                                            color = PlayerTextSubtle,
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerRecentChannelsStrip(
    recentChannelIds: List<String>,
    visibleChannels: List<ChannelEntity>,
    activeChannelId: String,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    epgSummaryEpochSec: Long,
    onSelectChannel: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val recentFirstFocus = remember { FocusRequester() }
    val recentCloseFocus = remember { FocusRequester() }
    val recState by produceState(
        initialValue = RecentStripState(channels = emptyList(), isReady = recentChannelIds.isEmpty()),
        recentChannelIds,
        visibleChannels,
    ) {
        value = if (recentChannelIds.isEmpty()) {
            RecentStripState(channels = emptyList(), isReady = true)
        } else {
            val resolved = withContext(Dispatchers.Default) {
                resolveRecentChannels(recentChannelIds, visibleChannels)
            }
            RecentStripState(channels = resolved, isReady = true)
        }
    }
    val recChannels = recState.channels
    val recNowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
    LaunchedEffect(recState.isReady, recChannels.size) {
        if (!recState.isReady) return@LaunchedEffect
        delay(35L)
        if (recChannels.isNotEmpty()) {
            runCatching { recentFirstFocus.requestFocus() }
        } else {
            runCatching { recentCloseFocus.requestFocus() }
        }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(PlayerRecentSheetShape)
            .background(PlayerSheetBackdrop)
            .pointerInput(Unit) { detectTapGestures(onTap = { }, onDoubleTap = { }) }
            .border(1.dp, PlayerBorderSubtle, PlayerRecentSheetShape)
            .onPreviewKeyEvent { ev ->
                if (ev.isEscapeKey()) {
                    if (ev.type == KeyEventType.KeyUp && !ev.dialbirdIsCanceled) {
                        onDismiss()
                    }
                    true
                } else {
                    false
                }
            }
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.player_recent_channels),
                modifier = Modifier.weight(1f).semantics { heading() },
                color = PlayerAccent, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            DialbirdActionPill(stringResource(Res.string.common_close), focusRequester = recentCloseFocus, onClick = onDismiss)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
        if (recState.isReady && recChannels.isEmpty()) {
            Text(stringResource(Res.string.player_recent_empty), color = PlayerTextMuted, fontSize = 13.sp)
        } else if (recChannels.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.focusGroup().focusRestorer(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(recChannels, key = { _, ch -> "recp_${ch.channelId}" }, contentType = { _, _ -> "recent_ch" }) { idx, ch ->
                    val isActiveRec = ch.channelId == activeChannelId
                    val recProgs = epgByChannelId[ch.channelId].orEmpty()
                    val currentRecProg by remember(recProgs, recNowSecState) {
                        derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(recProgs, recNowSecState.value).first }
                    }
                    DialbirdDoubleRingCard(
                        modifier = if (idx == 0) Modifier.focusRequester(recentFirstFocus) else Modifier,
                        onClick = { onSelectChannel(ch) },
                    ) {
                        Column(
                            modifier = Modifier.widthIn(min = 180.dp, max = 240.dp).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ChannelBadgeOrLogo(ch, size = 32.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (isActiveRec) {
                                            DialbirdPlayGlyph(tint = PlayerLiveGreen, size = 10.dp)
                                        }
                                        Text(
                                            text = ch.title,
                                            color = if (isActiveRec) PlayerLiveGreen else PlayerWhite,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = currentRecProg?.title?.ifBlank { null }
                                            ?: DialbirdStringMappers.localizedBucketLabel(ch.bucket),
                                        color = PlayerTextSubtle,
                                        fontSize = if (LocalIsTvDevice.current) 14.sp else 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            currentRecProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                val barFill = if (isActiveRec) PlayerLiveGreen else PlayerAccent
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(2.5.dp)
                                            .drawBehind {
                                                val frac = ((recNowSecState.value - prog.startEpochSec).toFloat() /
                                                    (prog.endEpochSec - prog.startEpochSec).toFloat()).coerceIn(0f, 1f)
                                                val r = size.height / 2f
                                                drawRoundRect(Color(0x33FFFFFF), cornerRadius = CornerRadius(r, r))
                                                val w = (size.width * frac).coerceAtLeast(0f)
                                                if (w > 0f) {
                                                    drawRoundRect(barFill, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                                                }
                                            },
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
