package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelGuideRow(
    channel: ChannelEntity,
    modifier: Modifier = Modifier,
    showOptions: Boolean = false,
    programs: List<EpgProgramEntity>,
    nowSec: Long = Long.MIN_VALUE,
    nowSecState: State<Long>? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24Hour: Boolean = false,
    isPhoneCompact: Boolean = false,
    isFavorite: Boolean = false,
    isUnhealthy: Boolean = false,
    isPreviewing: Boolean = false,
    isNowPlaying: Boolean = false,
    verifiedBadge: String? = null,
    cardFocusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
    onPointerEnter: (() -> Unit)? = null,
    onPointerExit: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val palette = LocalDialbirdColors.current
    val effectiveNowSec = if (nowSecState != null || nowSec != Long.MIN_VALUE) {
        nowSec
    } else {
        remember { System.currentTimeMillis() / 1000L }
    }
    val programPair by remember(programs, nowSecState, effectiveNowSec) {
        derivedStateOf {
            EpgSelectionPolicy.selectCurrentAndNext(programs, nowSecState?.value ?: effectiveNowSec)
        }
    }
    val (nowProg, nextProg) = programPair
    val timeRangeLabel = remember(nowProg?.startEpochSec, nowProg?.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(nowProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(nowProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        } else {
            ""
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val currentOnPointerEnter by rememberUpdatedState(onPointerEnter)
        val currentOnPointerExit by rememberUpdatedState(onPointerExit)
        val hasPointerEnter = onPointerEnter != null || onPointerExit != null
        val cardMod = Modifier.weight(1f)
            .let {
                if (cardFocusRequester != null) it.focusRequester(cardFocusRequester) else it
            }
            .let {
                if (!isTv && hasPointerEnter) {
                    it.pointerInput(hasPointerEnter) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                when (ev.type) {
                                    PointerEventType.Enter -> currentOnPointerEnter?.invoke()
                                    PointerEventType.Exit -> currentOnPointerExit?.invoke()
                                    else -> Unit
                                }
                            }
                        }
                    }
                } else {
                    it
                }
            }
        val previewRailColor = palette.liveGreen
        val channelOptionsLabel = stringResource(Res.string.guide_channel_options)
        DialbirdDoubleRingCard(
            modifier = cardMod,
            onFocused = onFocused,
            onLongClick = onLongClick,
            longClickLabel = channelOptionsLabel,
            onClick = onClick,
        ) {
            if (isPhoneCompact) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                                channel.channelNumber?.let { num ->
                                    Text(
                                        text = num.toString(),
                                        color = if (isPreviewing) DialbirdAccentText else DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    text = channel.title,
                                    color = if (isPreviewing) DialbirdAccentText else DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isFavorite) {
                                    DialbirdFavoriteStarGlyph(filled = true, tint = DialbirdAccentText, size = 13.dp)
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isPreviewing) {
                                    Box(Modifier.width(6.dp).height(6.dp).clip(CircleShape).background(DialbirdLiveGreen))
                                }
                                Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (isNowPlaying) DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                                if (verifiedBadge != null) DialbirdMetadataTag(verifiedBadge, DialbirdLiveGreen)
                                else if (channel.heightPx > 0) DialbirdMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), DialbirdAccentText)
                                if (channel.hasCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdLiveGreen)
                                if (isUnhealthy) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                            }
                        }
                    }
                    Text(
                        text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.guide_live_broadcast_title),
                        color = if (nowProg != null) DialbirdWhite else DialbirdTextMuted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val trackColor = palette.cardDivider
                            val fillColor = palette.accentText
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(3.dp)
                                    .drawBehind {
                                        val cur = nowSecState?.value ?: effectiveNowSec
                                        val dur = (nowProg.endEpochSec - nowProg.startEpochSec).coerceAtLeast(1L).toFloat()
                                        val frac = ((cur - nowProg.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                        val r = CornerRadius(size.height / 2f)
                                        drawRoundRect(trackColor, cornerRadius = r)
                                        val fw = size.width * frac
                                        if (fw > 0f) {
                                            val left = if (isRtl) size.width - fw else 0f
                                            drawRoundRect(fillColor, Offset(left, 0f), Size(fw, size.height), r)
                                        }
                                    },
                            )
                            if (timeRangeLabel.isNotEmpty()) {
                                Text(
                                    text = timeRangeLabel,
                                    color = DialbirdTextSubtle,
                                    style = TabularTextStyle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    if (nextProg != null) {
                        Text(
                            text = stringResource(Res.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                            color = DialbirdTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelBadgeOrLogo(channel = channel, size = 44.dp)
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.36f).widthIn(min = 160.dp, max = 270.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            channel.channelNumber?.let { num ->
                                Text(
                                    text = num.toString(),
                                    color = if (isPreviewing) DialbirdAccentText else DialbirdTextMuted,
                                    style = TabularTextStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = channel.title,
                                color = if (isPreviewing) DialbirdAccentText else DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isFavorite) {
                                DialbirdFavoriteStarGlyph(filled = true, tint = DialbirdAccentText, size = 14.dp)
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (isPreviewing) {
                                Box(Modifier.width(6.dp).height(6.dp).clip(CircleShape).background(DialbirdLiveGreen))
                            }
                            Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isNowPlaying) DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                            if (verifiedBadge != null) DialbirdMetadataTag(verifiedBadge, DialbirdLiveGreen)
                            else if (channel.heightPx > 0) DialbirdMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), DialbirdAccentText)
                            if (channel.hasCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdLiveGreen)
                            if (isUnhealthy) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Spacer(modifier = Modifier.width(1.dp).height(36.dp).background(DialbirdCardDivider.copy(alpha = 0.65f)))
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.64f)) {
                        Text(
                            text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.guide_live_broadcast_title),
                            color = if (nowProg != null) DialbirdWhite else DialbirdTextMuted,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                            Spacer(modifier = Modifier.height(5.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(0.88f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val trackColor = palette.cardDivider
                                val fillColor = palette.accentText
                                Spacer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(3.dp)
                                        .drawBehind {
                                            val cur = nowSecState?.value ?: effectiveNowSec
                                            val dur = (nowProg.endEpochSec - nowProg.startEpochSec).coerceAtLeast(1L).toFloat()
                                            val frac = ((cur - nowProg.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                            val r = CornerRadius(size.height / 2f)
                                            drawRoundRect(trackColor, cornerRadius = r)
                                            val fw = size.width * frac
                                            if (fw > 0f) {
                                                val left = if (isRtl) size.width - fw else 0f
                                                drawRoundRect(fillColor, Offset(left, 0f), Size(fw, size.height), r)
                                            }
                                        },
                                )
                                if (timeRangeLabel.isNotEmpty()) {
                                    Text(
                                        text = timeRangeLabel,
                                        color = DialbirdTextSubtle,
                                        style = TabularTextStyle,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        if (nextProg != null) {
                            Text(
                                text = stringResource(Res.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        val channelOptionsDesc = stringResource(Res.string.a11y_channel_options_for, channel.title)
        if (isPhoneCompact && onLongClick != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
        } else {
            if (showOptions && onLongClick != null) {
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
            if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
        }
    }
}

internal fun restoreChannelOrFallbackFocus(
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
): Boolean {
    val restored = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
    if (restored) return true
    return runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false)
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
    deferRestore: Boolean = false,
) {
    val currentListItemIndex by rememberUpdatedState(listItemIndex)
    val currentScrollToItem by rememberUpdatedState(scrollToItem)
    val currentOnConsumed by rememberUpdatedState(onConsumed)
    LaunchedEffect(pendingRestore, focusSeq, targetChannelId, deferRestore) {
        if (!pendingRestore || focusSeq <= 0 || deferRestore) return@LaunchedEffect
        delay(24L)
        val idx = currentListItemIndex
        val resolved = if (idx >= 0) {
            currentScrollToItem(idx)
            delay(24L)
            val firstTry = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
            if (firstTry) {
                true
            } else {
                delay(24L)
                restoreChannelOrFallbackFocus(targetFocusRequester, fallbackFocusRequester)
            }
        } else {
            runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false) || true
        }
        if (resolved) {
            currentOnConsumed()
        }
    }
}
