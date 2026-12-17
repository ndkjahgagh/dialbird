package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalReimagined
import com.dialbird.app.ui.theme.LocalReimaginedColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Stable
internal class GuideSpotlightFocusState(
    initialChannelId: String? = null,
    initialProgramStart: Long? = null,
    initialAnchorEpoch: Long = 0L,
) {
    var focusedChannelId by mutableStateOf(initialChannelId)
    var focusedProgramStart by mutableStateOf(initialProgramStart)
    // Navigation bookkeeping fields read only in key handlers / vertical jumps (no lazy row recomposition).
    var focusedRowIndex: Int by mutableIntStateOf(0)
    var anchorTimeEpoch: Long = initialAnchorEpoch
    var isVerticalJumping: Boolean = false
}

internal data class GuidePreviewSlotVisualState(
    val hasSlot: Boolean = false,
    val renderedChannelId: String? = null,
)

internal fun mapGuidePreviewSlotVisualState(slot0: PlayerSlotState?): GuidePreviewSlotVisualState =
    GuidePreviewSlotVisualState(
        hasSlot = slot0 != null,
        renderedChannelId = slot0?.channelId?.takeIf {
            slot0.status != SlotPlaybackStatus.ERROR && slot0.firstFrameRendered
        },
    )

internal fun shouldShowPinnedGuideSpotlight(
    isPhoneCompact: Boolean,
    previewInGuide: Boolean,
    autoPreviewInGuide: Boolean,
    isCastActive: Boolean,
    guidePreviewChannelId: String?,
): Boolean {
    if (isPhoneCompact) return false
    val pinPermanently = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
        isPhoneCompact = false,
        previewInGuideEnabled = previewInGuide,
        autoPreviewOnScrollEnabled = autoPreviewInGuide,
        isCastActive = isCastActive,
    )
    val hasActivePreview = previewInGuide && !isCastActive && guidePreviewChannelId != null
    return hasActivePreview || pinPermanently
}

@Composable
private fun GuidePreviewSlotHost(
    playbackEngine: PlaybackEngine,
    previewAllowed: Boolean,
    reservePreviewFrame: Boolean,
    guidePreviewChannelId: String?,
    bannerChannel: ChannelEntity?,
    isPhoneCompact: Boolean,
    isTv: Boolean,
) {
    if (isPhoneCompact) return
    val canQuerySlot = previewAllowed && guidePreviewChannelId != null
    val slotVisual by remember(playbackEngine, canQuerySlot) {
        if (canQuerySlot) {
            playbackEngine.slots
                .map { mapGuidePreviewSlotVisualState(it[0]) }
                .distinctUntilChanged()
        } else {
            flowOf(GuidePreviewSlotVisualState())
        }
    }.collectAsStateMultiplatform(
        initial = if (canQuerySlot) {
            mapGuidePreviewSlotVisualState(playbackEngine.slots.value[0])
        } else {
            GuidePreviewSlotVisualState()
        },
    )
    val previewHasSlot = canQuerySlot && slotVisual.hasSlot
    val bannerId = bannerChannel?.channelId
    val design = if (LocalReimagined.current) LocalReimaginedColors.current else null
    if (previewHasSlot || reservePreviewFrame || (design != null && previewAllowed)) {
        val previewW = if (design != null) 192.dp else if (isTv) 112.dp else 132.dp
        val previewH = if (design != null) 108.dp else if (isTv) 63.dp else 74.dp
        val matchingPreview = previewHasSlot && guidePreviewChannelId == bannerId
        Box(
            modifier = Modifier
                .width(previewW)
                .height(previewH)
                .clip(GuidePreviewShape)
                .border(
                    1.5.dp,
                    if (design != null) design.secondary.copy(alpha = 0.22f)
                    else if (matchingPreview) DialbirdAccentText else DialbirdBorderSubtle,
                    GuidePreviewShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (matchingPreview) {
                PlatformVideoSurface(
                    slotId = 0,
                    aspectMode = VideoAspectMode.FILL,
                    useTextureView = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (!matchingPreview || slotVisual.renderedChannelId != guidePreviewChannelId) {
                Box(
                    modifier = Modifier.matchParentSize().background(design?.card ?: DialbirdDrawerBlack),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bannerChannel != null) ChannelBadgeOrLogo(channel = bannerChannel, size = if (design != null) 64.dp else 40.dp)
                }
            }
        }
    } else if (bannerChannel != null) {
        ChannelBadgeOrLogo(channel = bannerChannel, size = 48.dp)
    }
}

@Composable
internal fun GuideSpotlightBanner(
    onRecordProgram: ((ChannelEntity, EpgProgramEntity) -> Unit)?,
    spotlightState: GuideSpotlightFocusState,
    channels: List<ChannelEntity>,
    activePreview: ChannelEntity?,
    previewAllowed: Boolean,
    guidePreviewChannelId: String?,
    autoPreviewEnabled: Boolean,
    reservePreviewFrame: Boolean,
    lazySliceSlot: (String) -> MutableState<LoadedGuideSlice?>,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    favoriteChannelIds: Set<String>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    isPhoneCompact: Boolean,
    viewModel: DialbirdStore,
    onToggleFavorite: (ChannelEntity) -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val design = if (LocalReimagined.current) LocalReimaginedColors.current else null
    val palette = LocalDialbirdColors.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val focusedId = spotlightState.focusedChannelId
    val focusedStart = spotlightState.focusedProgramStart
    val focusedRowIdx = spotlightState.focusedRowIndex
    val channelsById = remember(channels) {
        HashMap<String, ChannelEntity>(channels.size).apply {
            for (ch in channels) put(ch.channelId, ch)
        }
    }
    val explicitFocused = remember(channels, channelsById, focusedId, focusedRowIdx) {
        if (focusedId == null) {
            null
        } else {
            channels.getOrNull(focusedRowIdx)?.takeIf { it.channelId == focusedId }
                ?: channelsById[focusedId]
        }
    }
    val fCh = explicitFocused ?: activePreview ?: channels.firstOrNull()
    val bannerId = fCh?.channelId
    val bannerLazyPrograms = bannerId?.let { lazySliceSlot(it).value?.programs }
    val fProg by remember(bannerId, focusedId, focusedStart, bannerLazyPrograms, epgByChannelId[bannerId], nowSecState) {
        derivedStateOf {
            val id = bannerId ?: return@derivedStateOf null
            val currentPrograms = epgByChannelId[id].orEmpty()
            val explicitStart = focusedStart?.takeIf { id == focusedId }
            val selected = explicitStart?.let { start ->
                bannerLazyPrograms?.firstOrNull { it.startEpochSec == start }
                    ?: currentPrograms.firstOrNull { it.startEpochSec == start }
            }
            selected
                ?: EpgSelectionPolicy.selectCurrentAndNext(currentPrograms, nowSecState.value).first
                ?: bannerLazyPrograms?.let { EpgSelectionPolicy.selectCurrentAndNext(it, nowSecState.value).first }
        }
    }
    val titleFontFamily = if (design != null || isTv || DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif
    val isLiveProg by remember(fProg, nowSecState) {
        derivedStateOf {
            val cur = nowSecState.value
            val prog = fProg
            prog != null && cur in prog.startEpochSec until prog.endEpochSec
        }
    }
    val isPastCatchup by remember(fProg, fCh, nowSecState) {
        derivedStateOf {
            val cur = nowSecState.value
            val prog = fProg
            prog != null && fCh != null && prog.endEpochSec <= cur &&
                StreamUrlResolver.isCatchupAvailable(fCh, prog, cur)
        }
    }
    val timeRangeText = remember(fProg?.startEpochSec, fProg?.endEpochSec, activeTimeZone, use24HourTime, activeLocale, isRtl) {
        val prog = fProg ?: return@remember ""
        LocaleFormatters.bidiWrap(
            "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24HourTime, activeLocale)}",
            isRtl,
        )
    }
    @Composable
    fun Actions() {
        val channel = fCh ?: return
        val program = fProg
        Row(
            modifier = if (design != null) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.guide_watch_live),
                selected = design != null,
                accentTint = design?.action ?: DialbirdLiveGreen,
                maxLines = 1,
            ) { viewModel.openChannelInSinglePlayer(channel, guideProgramStartSec = program?.startEpochSec) }
            if (design != null && onRecordProgram != null && program != null && program.endEpochSec > nowSecState.value) {
                DialbirdActionPill(
                    label = stringResource(if (isLiveProg) Res.string.guide_record_program else Res.string.guide_schedule_recording),
                    maxLines = 1,
                    onClick = { onRecordProgram(channel, program) },
                )
            }
            DialbirdFavoritePill(
                isFavorite = channel.channelId in favoriteChannelIds,
                onClick = { onToggleFavorite(channel) },
            )
            if (!autoPreviewEnabled && guidePreviewChannelId != null) {
                DialbirdActionPill(
                    label = "✕",
                    maxLines = 1,
                    contentDescription = stringResource(Res.string.a11y_stop_preview),
                    onClick = { viewModel.stopGuidePreview(restoreDirectoryFocus = isTv) },
                )
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusGroup()
            .clip(GuideSpotlightShape)
            .drawWithCache {
                if (design != null) return@drawWithCache onDrawBehind { }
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
            .padding(start = if (design != null) 4.dp else 14.dp, end = 12.dp, top = if (isTv) 6.dp else 10.dp, bottom = if (isTv) 6.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(if (design != null) 20.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!isTv || design != null) {
            GuidePreviewSlotHost(
                playbackEngine = viewModel.playbackEngine,
                previewAllowed = previewAllowed,
                reservePreviewFrame = reservePreviewFrame,
                guidePreviewChannelId = guidePreviewChannelId,
                bannerChannel = fCh,
                isPhoneCompact = isPhoneCompact,
                isTv = isTv,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (design != null && isTv) 1.dp else 3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (fCh != null) {
                    fCh.channelNumber?.let { num ->
                        Text(
                            text = num.toString(),
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = fCh.title,
                        modifier = Modifier.weight(1f, fill = false),
                        color = design?.secondary ?: DialbirdAccentText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                fProg?.let { bannerProg ->
                    if (isLiveProg) DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                    if (isPastCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                    if (bannerProg.isNew) DialbirdMetadataTag(stringResource(Res.string.common_new), DialbirdAccentText)
                }
            }
            Text(
                fontFamily = titleFontFamily,
                text = fProg?.title?.ifBlank { stringResource(Res.string.guide_live_broadcast) } ?: stringResource(Res.string.guide_schedule_unavailable),
                color = design?.text ?: DialbirdWhite,
                fontSize = if (design != null && isTv) 21.sp else if (design != null) 24.sp else if (isTv) 16.sp else 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val prog = fProg
            if (prog != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (design != null && isTv && prog.subtitle.isNotBlank()) {
                            "$timeRangeText  ·  ${prog.subtitle}"
                        } else timeRangeText,
                        modifier = Modifier.weight(1f, fill = false),
                        overflow = TextOverflow.Ellipsis,
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (isLiveProg && prog.endEpochSec > prog.startEpochSec) {
                        val trackCol = palette.cardDivider
                        val fillCol = palette.accentText
                        Spacer(
                            modifier = Modifier
                                .width(72.dp)
                                .height(3.dp)
                                .drawBehind {
                                    val dur = (prog.endEpochSec - prog.startEpochSec).coerceAtLeast(1L).toFloat()
                                    val frac = ((nowSecState.value - prog.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                    val r = CornerRadius(size.height / 2f)
                                    drawRoundRect(trackCol, cornerRadius = r)
                                    val fw = size.width * frac
                                    if (fw > 0f) {
                                        val left = if (isRtl) size.width - fw else 0f
                                        drawRoundRect(fillCol, topLeft = Offset(left, 0f), size = Size(fw, size.height), cornerRadius = r)
                                    }
                                },
                        )
                    }
                }
                if (design != null && !isTv && prog.subtitle.isNotBlank()) {
                    Text(prog.subtitle, color = design.secondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!isTv && prog.description.isNotBlank()) {
                    Text(
                        text = prog.description,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (!isTv) {
                val bucketText = fCh?.bucket?.let { DialbirdStringMappers.localizedBucketLabel(it) }.orEmpty()
                if (bucketText.isNotBlank()) {
                    Text(
                        text = bucketText,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (design != null) Actions()
        }
        if (design == null) Actions()
        if (isTv && design == null) {
            GuidePreviewSlotHost(
                playbackEngine = viewModel.playbackEngine,
                previewAllowed = previewAllowed,
                reservePreviewFrame = reservePreviewFrame,
                guidePreviewChannelId = guidePreviewChannelId,
                bannerChannel = fCh,
                isPhoneCompact = isPhoneCompact,
                isTv = true,
            )
        }
    }
}
