package com.dialbird.app.ui.sports

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.confidenceColor
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BroadcastPickerDialog(
    title: String,
    feeds: List<GameFeedOption>,
    recommendedIndex: Int,
    activeIndex: Int,
    isInPlayer: Boolean = true,
    unhealthyIds: Set<String> = emptySet(),
    onSelectFeed: (Int) -> Unit,
    onOfflineSelected: () -> Unit = {},
    onAddToMultiView: ((Int) -> Unit)? = null,
    onOpenBoxScore: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val activeFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val safeActive = activeIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val targetIdx = if (isInPlayer) safeActive else recommendedIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val hasFooterActions = onOpenBoxScore != null
    val stableFeedKeys = remember(feeds) {
        val seen = HashMap<String, Int>(feeds.size)
        feeds.map { feed ->
            val base = feed.channelId.ifBlank { feed.title }
            val count = (seen[base] ?: 0) + 1
            seen[base] = count
            if (count == 1) "feed_$base" else "feed_${base}_$count"
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.sports_choose_broadcast),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        closeFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        initialFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        autoFocusCloseOnTv = feeds.isEmpty(),
        footer = if (hasFooterActions) ({
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onOpenBoxScore != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.sports_box_score_button),
                        accentTint = DialbirdAccentText,
                        onClick = onOpenBoxScore,
                    )
                }
            }
        }) else null,
    ) {
        Text(title, color = DialbirdTextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

        val isKeyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
        LaunchedEffect(isTv, isKeyboardMode, targetIdx, feeds.size) {
            if (feeds.isNotEmpty()) {
                listState.scrollToItem(targetIdx)
                if (isTv || isKeyboardMode) {
                    withFrameNanos { }
                    runCatching { activeFocusRequester.requestFocus() }
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(feeds, key = { idx, _ -> stableFeedKeys[idx] }, contentType = { _, _ -> "broadcast_feed" }) { idx, feed ->
                val isCurrent = isInPlayer && idx == safeActive
                val isOffline = feed.channelId in unhealthyIds
                val isRec = !isOffline && idx == recommendedIndex
                val dimmed = isOffline && !isCurrent
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == targetIdx) it.focusRequester(activeFocusRequester) else it
                    },
                    onClick = {
                        if (dimmed) onOfflineSelected() else onSelectFeed(idx)
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = feed.title,
                                color = if (dimmed) DialbirdTextMuted else DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (isOffline) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                                if (isCurrent) DialbirdMetadataTag(stringResource(Res.string.sports_active_check), DialbirdLiveGreen)
                                else if (isRec) DialbirdMetadataTag(stringResource(Res.string.sports_recommended_badge), DialbirdAccentText)
                                DialbirdMetadataTag(DialbirdStringMappers.localizedFeedBadgeLabel(feed), confidenceColor(feed.carriageConfidence))
                                val hint = remember(feed.heightPx, feed.title) {
                                    ChannelDirectoryPolicy.formatChannelHint(feed.heightPx, feed.title, "")
                                }
                                if (hint.isNotEmpty()) DialbirdMetadataTag(hint, DialbirdTextMuted)
                            }
                        }
                        if (!isOffline && onAddToMultiView != null) {
                            val add = stringResource(Res.string.nav_multi_view)
                            val description = stringResource(
                                if (isRec) Res.string.sports_add_multiview else Res.string.multiview_add_feed,
                            )
                            DialbirdActionPill(
                                label = add,
                                contentDescription = "$description, ${feed.title}",
                                accentTint = DialbirdLiveGreen,
                                modifier = Modifier.weight(0.8f, fill = false),
                                onClick = { onAddToMultiView(idx) },
                            )
                        } else if (!isCurrent && !isOffline) {
                            Text(
                                text = stringResource(Res.string.common_watch),
                                color = if (isRec) DialbirdAccentText else DialbirdTextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}
