package com.dialbird.app.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.guide.GUIDE_PREVIEW_PENDING_DELAY_MS
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy.PreviewSurfaceMode
import com.dialbird.app.ui.guide.GuidePreviewVisualState
import com.dialbird.app.ui.guide.resolveGuidePreviewVisualState
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberDialbirdDisplayFontFamily
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.a11y_stop_preview
import com.dialbird.shared.ui.generated.resources.common_live
import com.dialbird.shared.ui.generated.resources.common_loading
import com.dialbird.shared.ui.generated.resources.common_retry
import com.dialbird.shared.ui.generated.resources.guide_no_schedule_info
import com.dialbird.shared.ui.generated.resources.guide_watch_live
import com.dialbird.shared.ui.generated.resources.provider_health_unavailable
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.TimeZone

private val ChannelPreviewBannerShape = RoundedCornerShape(10.dp)
private val ChannelPreviewVideoShape = RoundedCornerShape(8.dp)

private data class PreviewSlotProjection(
    val hasSlot: Boolean,
    val slotChannelId: String?,
    val status: SlotPlaybackStatus,
    val firstFrameRendered: Boolean,
)

private fun extractPreviewSlotProjection(slots: Map<Int, PlayerSlotState>): PreviewSlotProjection {
    val slot0 = slots[0]
    return PreviewSlotProjection(
        hasSlot = slot0 != null,
        slotChannelId = slot0?.channelId?.takeIf { it.isNotBlank() },
        status = slot0?.status ?: SlotPlaybackStatus.IDLE,
        firstFrameRendered = slot0?.firstFrameRendered == true,
    )
}

/**
 * Isolates channel-list preview focus state so D-pad, hover, or scroll-settle changes recompose
 * only the preview banner rather than every row inside LazyColumn / LazyVerticalGrid.
 */
@Stable
class ChannelListPreviewController {
    var focusedChannelId by mutableStateOf<String?>(null)

    fun onChannelFocused(channelId: String) {
        focusedChannelId = channelId
    }

    fun onChannelPointerEnter(
        channelId: String,
        autoPreviewEnabled: Boolean,
        isTvDevice: Boolean,
        isScrollInProgress: Boolean = false,
    ) {
        if (!isTvDevice && autoPreviewEnabled && !isScrollInProgress) {
            focusedChannelId = channelId
        }
    }

    fun activateChannel(
        channel: ChannelEntity,
        canShowPreview: Boolean,
        autoPreviewEnabled: Boolean,
        currentPreviewChannelId: String?,
        viewModel: DialbirdStore,
    ) {
        focusedChannelId = channel.channelId
        if (canShowPreview && !autoPreviewEnabled && currentPreviewChannelId != channel.channelId) {
            viewModel.previewChannelInGuide(channel)
        } else {
            viewModel.openChannelInSinglePlayer(channel)
        }
    }
}

private fun stripBrowseItemKeyPrefix(raw: String): String = when {
    raw.startsWith("fav_") -> raw.removePrefix("fav_")
    raw.startsWith("all_") -> raw.removePrefix("all_")
    else -> raw
}

private fun resolveVisibleChannel(
    rawKey: Any?,
    itemIndex: Int,
    channels: List<ChannelEntity>,
    positions: Map<String, Int>?,
): ChannelEntity? {
    val raw = rawKey?.toString()
    if (raw != null) {
        val stripped = stripBrowseItemKeyPrefix(raw)
        val atIdx = channels.getOrNull(itemIndex)
        if (atIdx != null && (atIdx.channelId == raw || atIdx.channelId == stripped)) {
            return atIdx
        }
        if (positions != null) {
            positions[raw]?.let(channels::getOrNull)?.let { return it }
            if (stripped != raw) {
                positions[stripped]?.let(channels::getOrNull)?.let { return it }
            }
            return null
        }
        // Only reached when a list has non-channel headers shifting indices AND no position index was passed.
        return channels.firstOrNull { it.channelId == raw || it.channelId == stripped }
    }
    return channels.getOrNull(itemIndex)
}

private inline fun <T> pickSettledVisibleChannel(
    visibleItems: List<T>,
    channels: List<ChannelEntity>,
    positions: Map<String, Int>?,
    keyOf: (T) -> Any?,
    indexOf: (T) -> Int,
    midpointOf: (T) -> Int,
    minBottom: Int,
): ChannelEntity? {
    var fallback: ChannelEntity? = null
    for (item in visibleItems) {
        val ch = resolveVisibleChannel(keyOf(item), indexOf(item), channels, positions) ?: continue
        if (fallback == null) fallback = ch
        if (midpointOf(item) >= minBottom) return ch
    }
    return fallback
}

@Composable
fun BindLazyListScrollPreviewEffect(
    listState: LazyListState,
    channels: List<ChannelEntity>,
    canShowPreview: Boolean,
    autoPreviewEnabled: Boolean,
    isTvDevice: Boolean,
    controller: ChannelListPreviewController,
    positions: Map<String, Int>? = null,
) {
    val eligibleForScrollSettle = !isTvDevice && canShowPreview && autoPreviewEnabled && channels.isNotEmpty()
    LaunchedEffect(listState, channels, positions, eligibleForScrollSettle) {
        if (!eligibleForScrollSettle) return@LaunchedEffect
        var wasScrolling = listState.isScrollInProgress
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                val info = listState.layoutInfo
                val settled = pickSettledVisibleChannel(
                    visibleItems = info.visibleItemsInfo,
                    channels = channels,
                    positions = positions,
                    keyOf = { it.key },
                    indexOf = { it.index },
                    midpointOf = { it.offset + it.size / 2 },
                    minBottom = info.viewportStartOffset,
                )
                if (settled != null) {
                    controller.onChannelFocused(settled.channelId)
                }
            }
            wasScrolling = scrolling
        }
    }
}

@Composable
fun BindLazyGridScrollPreviewEffect(
    gridState: LazyGridState,
    channels: List<ChannelEntity>,
    canShowPreview: Boolean,
    autoPreviewEnabled: Boolean,
    isTvDevice: Boolean,
    controller: ChannelListPreviewController,
    positions: Map<String, Int>? = null,
) {
    val eligibleForScrollSettle = !isTvDevice && canShowPreview && autoPreviewEnabled && channels.isNotEmpty()
    LaunchedEffect(gridState, channels, positions, eligibleForScrollSettle) {
        if (!eligibleForScrollSettle) return@LaunchedEffect
        var wasScrolling = gridState.isScrollInProgress
        snapshotFlow { gridState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                val info = gridState.layoutInfo
                val settled = pickSettledVisibleChannel(
                    visibleItems = info.visibleItemsInfo,
                    channels = channels,
                    positions = positions,
                    keyOf = { it.key },
                    indexOf = { it.index },
                    midpointOf = { it.offset.y + it.size.height / 2 },
                    minBottom = info.viewportStartOffset,
                )
                if (settled != null) {
                    controller.onChannelFocused(settled.channelId)
                }
            }
            wasScrolling = scrolling
        }
    }
}

@Composable
fun rememberIsCompactKeyboardOpen(isPhoneCompact: Boolean): Boolean {
    if (!isPhoneCompact) return false
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val open by remember(isPhoneCompact, density, imeInsets) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    return open
}

@Composable
fun ChannelListPreviewSection(
    state: MainUiState,
    viewModel: DialbirdStore,
    previewableChannels: List<ChannelEntity>,
    defaultBannerChannels: List<ChannelEntity> = previewableChannels,
    targetChannelId: String?,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    controller: ChannelListPreviewController,
    onToggleFavorite: (ChannelEntity) -> Unit,
    isReorderMode: Boolean = false,
    onRestoreFocusAfterStop: (() -> Unit)? = null,
    positions: Map<String, Int>? = null,
    modifier: Modifier = Modifier,
    layoutAllowsPreview: Boolean = true,
) {
    val isTv = state.isTvDevice || LocalIsTvDevice.current
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    // Keep the stop effect mounted when the thumbnail itself disappears after a resize or reorder.
    val canShowPreview = layoutAllowsPreview && GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = isReorderMode,
        isCastActive = state.cast.isConnectingOrConnected,
    )

    // AND-PERF-3: Never build a 20k associateBy map on Main when preview is disabled or when
    // pre-indexed visiblePositions / caller positions already provide O(1) lookup.
    val lookupPreviewable: (String) -> ChannelEntity? = remember(
        viewModel,
        previewableChannels,
        state.visibleChannels,
        positions,
        canShowPreview,
    ) {
        val effectivePositions = positions ?: if (previewableChannels === state.visibleChannels) {
            viewModel.visiblePositions(previewableChannels)
        } else {
            null
        }
        val lookup: (String) -> ChannelEntity? = when {
            effectivePositions != null -> ({ id: String -> effectivePositions[id]?.let(previewableChannels::getOrNull) })
            !canShowPreview -> ({ id: String -> previewableChannels.firstOrNull { it.channelId == id } })
            else -> {
                val map = previewableChannels.associateBy { it.channelId }
                val byId: (String) -> ChannelEntity? = { id -> map[id] }
                byId
            }
        }
        lookup
    }
    val activePreview = remember(state.guidePreviewChannelId, lookupPreviewable) {
        state.guidePreviewChannelId?.let(lookupPreviewable)
    }

    LaunchedEffect(canShowPreview, state.guidePreviewChannelId, activePreview?.channelId) {
        if (state.guidePreviewChannelId != null && (!canShowPreview || activePreview == null)) {
            viewModel.stopGuidePreview()
        }
    }

    if (!canShowPreview) {
        return
    }

    var lastSyncedPreviewId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(previewableChannels, lookupPreviewable, defaultBannerChannels, targetChannelId, state.guidePreviewChannelId) {
        val currentId = controller.focusedChannelId
        val previewId = state.guidePreviewChannelId
        val previewAvailable = previewId != null && lookupPreviewable(previewId) != null
        val previewChanged = previewAvailable && previewId != lastSyncedPreviewId
        if (previewId == null || previewAvailable) {
            lastSyncedPreviewId = previewId
        }
        if (previewChanged || currentId == null || lookupPreviewable(currentId) == null) {
            controller.focusedChannelId = if (previewChanged) {
                previewId
            } else {
                state.guidePreviewChannelId?.takeIf { lookupPreviewable(it) != null }
                    ?: targetChannelId?.takeIf { lookupPreviewable(it) != null }
                    ?: defaultBannerChannels.firstOrNull()?.channelId
                    ?: previewableChannels.firstOrNull()?.channelId
            }
        }
    }

    var failedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var userStoppedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var lastObservedPreviewChannelId by remember { mutableStateOf(state.guidePreviewChannelId) }
    LaunchedEffect(controller.focusedChannelId) {
        val focusedId = controller.focusedChannelId
        if (focusedId != failedPreviewChannelId) failedPreviewChannelId = null
        if (focusedId != userStoppedPreviewChannelId) userStoppedPreviewChannelId = null
    }
    LaunchedEffect(state.guidePreviewChannelId, canShowPreview, state.singlePlayer.isSinglePlayerOpen, state.isHostForeground, lookupPreviewable) {
        val prev = lastObservedPreviewChannelId
        val curr = state.guidePreviewChannelId
        lastObservedPreviewChannelId = curr
        if (prev != null && curr == null && prev != userStoppedPreviewChannelId &&
            prev == controller.focusedChannelId && canShowPreview &&
            !state.singlePlayer.isSinglePlayerOpen && state.isHostForeground && lookupPreviewable(prev) != null
        ) {
            failedPreviewChannelId = prev
        }
    }

    val dwellTargetChannelId = GuideAutoPreviewPolicy.dwellTargetChannelId(
        focusedChannelId = controller.focusedChannelId,
        currentPreviewChannelId = state.guidePreviewChannelId,
        previewInGuideEnabled = state.previewInGuide,
        autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
        surfaceMode = PreviewSurfaceMode.CHANNEL_LIST,
        isGridMode = false,
        isPhoneCompact = isPhoneCompact,
        isCastActive = state.cast.isConnectingOrConnected,
        isSinglePlayerOpen = state.singlePlayer.isSinglePlayerOpen,
        isHostForeground = state.isHostForeground,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = isReorderMode,
    )?.takeIf { it != failedPreviewChannelId && it != userStoppedPreviewChannelId }
    LaunchedEffect(dwellTargetChannelId, lookupPreviewable) {
        val id = dwellTargetChannelId ?: return@LaunchedEffect
        delay(GuideAutoPreviewPolicy.DWELL_DELAY_MS)
        val ch = lookupPreviewable(id) ?: return@LaunchedEffect
        viewModel.previewChannelInGuide(ch)
    }

    val pinPermanently = GuideAutoPreviewPolicy.shouldPinPreviewBannerPermanently(
        surfaceMode = PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        previewInGuideEnabled = state.previewInGuide,
        autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = isReorderMode,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    // UI-SH-P2-03: Avoid subscribing to playbackEngine.slots when preview banner is inactive/hidden.
    if (previewableChannels.isEmpty() || (!pinPermanently && state.guidePreviewChannelId == null && failedPreviewChannelId == null)) {
        return
    }
    val initialSlotProjection = remember(viewModel.playbackEngine) {
        extractPreviewSlotProjection(viewModel.playbackEngine.slots.value)
    }
    val slotProjection by remember(viewModel.playbackEngine) {
        viewModel.playbackEngine.slots
            .map(::extractPreviewSlotProjection)
            .distinctUntilChanged()
    }.collectAsStateMultiplatform(initial = initialSlotProjection)
    LaunchedEffect(slotProjection.slotChannelId, slotProjection.status, state.guidePreviewChannelId) {
        if (state.guidePreviewChannelId != null &&
            slotProjection.slotChannelId == state.guidePreviewChannelId &&
            slotProjection.status == SlotPlaybackStatus.ERROR
        ) {
            failedPreviewChannelId = state.guidePreviewChannelId
        }
    }
    val previewHasSlot = state.guidePreviewChannelId != null && slotProjection.hasSlot

    val shouldShowBanner = pinPermanently || previewHasSlot || state.guidePreviewChannelId != null || failedPreviewChannelId != null
    if (!shouldShowBanner) return

    val bannerChannel = remember(
        controller.focusedChannelId,
        activePreview?.channelId,
        lookupPreviewable,
        previewableChannels,
        defaultBannerChannels,
    ) {
        val fId = controller.focusedChannelId
        (fId?.let(lookupPreviewable))
            ?: activePreview
            ?: defaultBannerChannels.firstOrNull()
            ?: previewableChannels.firstOrNull()
    } ?: return

    val activeTargetId = when {
        state.guidePreviewChannelId != null -> state.guidePreviewChannelId
        failedPreviewChannelId != null && failedPreviewChannelId == bannerChannel.channelId -> failedPreviewChannelId
        else -> null
    }
    var pendingDelayElapsed by remember(activeTargetId) { mutableStateOf(false) }
    val slotMatchesTarget = activeTargetId != null && slotProjection.slotChannelId == activeTargetId
    val visualState = remember(activeTargetId, slotMatchesTarget, slotProjection, failedPreviewChannelId, pendingDelayElapsed) {
        val slotState = if (slotMatchesTarget) {
            PlayerSlotState(
                slotId = 0,
                channelId = slotProjection.slotChannelId.orEmpty(),
                status = slotProjection.status,
                firstFrameRendered = slotProjection.firstFrameRendered,
            )
        } else null
        resolveGuidePreviewVisualState(
            targetChannelId = activeTargetId,
            slot0 = slotState,
            failedChannelId = failedPreviewChannelId,
            pendingDelayElapsed = pendingDelayElapsed,
        )
    }
    LaunchedEffect(activeTargetId, visualState) {
        if (activeTargetId != null && visualState == GuidePreviewVisualState.STARTING) {
            delay(GUIDE_PREVIEW_PENDING_DELAY_MS)
            pendingDelayElapsed = true
        }
    }

    ChannelListPreviewBanner(
        channel = bannerChannel,
        channelTitle = viewModel.resolveDisplayChannelTitle(bannerChannel, state),
        programs = state.epgByChannelId[bannerChannel.channelId].orEmpty(),
        isFavorite = bannerChannel.channelId in state.favoriteChannelIds,
        guidePreviewChannelId = state.guidePreviewChannelId,
        activePreviewChannel = activePreview,
        activePreviewTitle = activePreview?.let { viewModel.resolveDisplayChannelTitle(it, state) },
        previewHasSlot = previewHasSlot,
        visualState = visualState,
        nowSecState = nowSecState,
        activeTimeZone = activeTimeZone,
        use24HourTime = state.use24HourTime,
        isPhoneCompact = isPhoneCompact,
        onWatchLive = { progStartSec ->
            viewModel.openChannelInSinglePlayer(bannerChannel, guideProgramStartSec = progStartSec)
        },
        onRetryPreview = {
            failedPreviewChannelId = null
            userStoppedPreviewChannelId = null
            viewModel.previewChannelInGuide(bannerChannel)
        },
        onToggleFavorite = { onToggleFavorite(bannerChannel) },
        onStopPreview = {
            userStoppedPreviewChannelId = state.guidePreviewChannelId
            failedPreviewChannelId = null
            if (!state.isTvDevice && isTv) {
                onRestoreFocusAfterStop?.invoke()
            }
            viewModel.stopGuidePreview(restoreDirectoryFocus = isTv)
        },
        modifier = modifier,
    )
}

@Composable
private fun ChannelListPreviewBanner(
    channel: ChannelEntity,
    channelTitle: String = channel.title,
    programs: List<com.dialbird.app.data.db.EpgProgramEntity>,
    isFavorite: Boolean,
    guidePreviewChannelId: String?,
    activePreviewChannel: ChannelEntity? = null,
    activePreviewTitle: String? = null,
    previewHasSlot: Boolean,
    visualState: GuidePreviewVisualState = GuidePreviewVisualState.IDLE,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    isPhoneCompact: Boolean,
    onWatchLive: (Long?) -> Unit,
    onRetryPreview: () -> Unit = {},
    onToggleFavorite: () -> Unit,
    onStopPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTv = LocalIsTvDevice.current
    val palette = LocalDialbirdColors.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val nowProg by remember(programs, nowSecState) {
        derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(programs, nowSecState.value).first }
    }
    val isLiveProg by remember(nowProg, nowSecState) {
        derivedStateOf {
            val cur = nowSecState.value
            val p = nowProg
            p != null && cur in p.startEpochSec until p.endEpochSec
        }
    }
    val timeRangeText = remember(nowProg?.startEpochSec, nowProg?.endEpochSec, activeTimeZone, use24HourTime, activeLocale, isRtl) {
        val p = nowProg ?: return@remember ""
        if (p.endEpochSec <= p.startEpochSec) return@remember ""
        LocaleFormatters.bidiWrap(
            "${formatEpochClock(p.startEpochSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(p.endEpochSec, activeTimeZone, use24HourTime, activeLocale)}",
            isRtl,
        )
    }
    val titleFontFamily = rememberDialbirdDisplayFontFamily(activeLocale)
    val previewDiffersFromBanner = guidePreviewChannelId != null && guidePreviewChannelId != channel.channelId
    val matchingPreview = previewHasSlot && visualState != GuidePreviewVisualState.UNAVAILABLE
    val overlayColors = CinemaGlassDarkPalette
    val previewW = if (isTv || isPhoneCompact) 112.dp else 132.dp
    val previewH = if (isTv || isPhoneCompact) 63.dp else 74.dp

    val previewBox: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .width(previewW)
                .height(previewH)
                .clip(ChannelPreviewVideoShape)
                .border(
                    1.5.dp,
                    when {
                        visualState == GuidePreviewVisualState.UNAVAILABLE -> palette.error.copy(alpha = 0.72f)
                        matchingPreview -> DialbirdAccentText
                        else -> DialbirdBorderSubtle
                    },
                    ChannelPreviewVideoShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (matchingPreview) {
                PlatformVideoSurface(
                    slotId = 0,
                    aspectMode = VideoAspectMode.FILL,
                    // The preview must follow its rounded Compose clip and placeholder.
                    useTextureView = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (previewDiffersFromBanner && activePreviewChannel != null && visualState == GuidePreviewVisualState.PLAYING) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(overlayColors.overlayPanel)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = activePreviewTitle ?: activePreviewChannel.title,
                        color = overlayColors.overlayText,
                        fontSize = if (isTv) 12.sp else 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (visualState != GuidePreviewVisualState.PLAYING) {
                val placeholderChannel = if (previewDiffersFromBanner && activePreviewChannel != null) {
                    activePreviewChannel
                } else {
                    channel
                }
                Box(
                    modifier = Modifier.matchParentSize().background(overlayColors.overlayCard),
                    contentAlignment = Alignment.Center,
                ) {
                    CompositionLocalProvider(LocalVideoOverlaySurface provides true) {
                        ChannelBadgeOrLogo(channel = placeholderChannel, size = if (isPhoneCompact) 34.dp else 40.dp)
                    }
                    when (visualState) {
                        GuidePreviewVisualState.PENDING -> {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(4.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(overlayColors.overlayPanel)
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Text(
                                    text = stringResource(Res.string.common_loading),
                                    color = overlayColors.overlayText,
                                    fontSize = if (isTv) 12.sp else 11.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                        GuidePreviewVisualState.UNAVAILABLE -> {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(3.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(overlayColors.overlayPanel)
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Text(
                                    text = stringResource(Res.string.provider_health_unavailable),
                                    color = overlayColors.overlayErrorText,
                                    fontSize = if (isTv) 12.sp else 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .clip(ChannelPreviewBannerShape)
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 10.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val railW = 2.5.dp.toPx()
                val railX = if (isRtl) size.width - railW else 0f
                val fill = palette.card
                val border = palette.cardDivider
                val rail = palette.accentText.copy(alpha = 0.85f)
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRect(rail, topLeft = Offset(railX, 0f), size = Size(railW, size.height))
                    drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(
                start = if (isPhoneCompact) 10.dp else 14.dp,
                end = if (isPhoneCompact) 8.dp else 12.dp,
                top = if (isTv || isPhoneCompact) 5.dp else 8.dp,
                bottom = if (isTv || isPhoneCompact) 5.dp else 8.dp,
            ),
    ) {
        val stacked = maxWidth < 580.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val actions: @Composable () -> Unit = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_watch_live),
                        accentTint = DialbirdLiveGreen,
                        maxLines = 1,
                    ) {
                        onWatchLive(nowProg?.startEpochSec)
                    }
                    if (!isPhoneCompact) {
                        DialbirdFavoritePill(
                            isFavorite = isFavorite,
                            onClick = onToggleFavorite,
                        )
                    }
                    if (visualState == GuidePreviewVisualState.UNAVAILABLE) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_retry),
                            maxLines = 1,
                            onClick = onRetryPreview,
                        )
                    }
                    if (guidePreviewChannelId != null) {
                        DialbirdActionPill(
                            label = "✕",
                            maxLines = 1,
                            contentDescription = stringResource(Res.string.a11y_stop_preview),
                            onClick = onStopPreview,
                        )
                    }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (isPhoneCompact) 8.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isTv) previewBox()
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        channel.channelNumber?.let { num ->
                            Text(
                                text = num.toString(),
                                color = DialbirdTextMuted,
                                style = TabularTextStyle,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                        Text(
                            // Keep accessibility layout bounds aligned with the rendered title.
                            text = remember(channelTitle) { AnnotatedString(channelTitle) },
                            modifier = Modifier.weight(1f, fill = false),
                            color = DialbirdAccentText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isLiveProg && !stacked) {
                            DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                        }
                    }
                    val headline = nowProg?.title?.takeIf { it.isNotBlank() }
                        ?: if (channel.bucket.isNotBlank()) DialbirdStringMappers.localizedBucketLabel(channel.bucket)
                        else stringResource(Res.string.guide_no_schedule_info)
                    Text(
                        fontFamily = titleFontFamily,
                        text = remember(headline) { AnnotatedString(headline) },
                        color = DialbirdWhite,
                        fontSize = if (isTv || isPhoneCompact) 14.sp else 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val prog = nowProg
                    if (!isPhoneCompact && !stacked && prog != null && timeRangeText.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = timeRangeText,
                                color = DialbirdTextMuted,
                                style = TabularTextStyle,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                            if (isLiveProg && prog.endEpochSec > prog.startEpochSec) {
                                val trackCol = palette.cardDivider
                                val fillCol = palette.accentText
                                Spacer(
                                    modifier = Modifier
                                        .width(68.dp)
                                        .height(3.dp)
                                        .drawBehind {
                                            val dur = (prog.endEpochSec - prog.startEpochSec).coerceAtLeast(1L).toFloat()
                                            val frac = ((nowSecState.value - prog.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                            val r = CornerRadius(size.height / 2f)
                                            drawRoundRect(trackCol, cornerRadius = r)
                                            val fw = size.width * frac
                                            if (fw > 0f) {
                                                // Elapsed media time advances left to right independently of reading direction.
                                                drawRoundRect(fillCol, topLeft = Offset.Zero, size = Size(fw, size.height), cornerRadius = r)
                                            }
                                        },
                                )
                            }
                        }
                    }
                }
                if (!stacked) actions()
                if (isTv) previewBox()
            }
            if (stacked) actions()
        }
    }
}
