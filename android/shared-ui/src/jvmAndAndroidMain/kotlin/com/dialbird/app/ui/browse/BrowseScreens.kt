package com.dialbird.app.ui.browse

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.LocalCastChannel
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ChannelContextMenuDialog

// 90 dp for a preview, 86 dp for one channel, and two 10 dp section gaps.
// Only text grows with the font, not the video thumbnail.
internal fun browsePreviewBudget(fontScale: Float): Dp =
    196.dp + 80.dp * (fontScale - 1f).coerceAtLeast(0f)

internal val BrowseDialogRowShape = RoundedCornerShape(8.dp)
internal val BrowseSwitchRingShape = RoundedCornerShape(18.dp)
private val DIRECTORY_TOKEN_SPLIT_RE = Regex("[\\s_./:-]+")

/**
 * Tracks an in-flight reorder mutation until the ordered key list actually reflects the new index,
 * avoiding premature 24ms focus restoration races before async Room mutations emit (UI-SH-P1-07).
 */
internal data class ReorderFocusTarget(
    val itemKey: String,
    val direction: Int,
    val previousIndex: Int,
    // Multiple remote clicks can precede the first Room emission.
    val requestedIndex: Int? = null,
)

@Composable
internal fun BindReorderFocusEffect(
    orderedKeys: List<String>,
    target: ReorderFocusTarget?,
    focusRequester: FocusRequester,
    enabled: Boolean = true,
    fallback: FocusRequester? = null,
    reveal: (suspend (Int) -> Unit)? = null,
    onConsumed: () -> Unit,
) {
    LaunchedEffect(orderedKeys, target, enabled) {
        if (!enabled || target == null) return@LaunchedEffect
        val currentIndex = orderedKeys.indexOf(target.itemKey)
        if (currentIndex < 0) {
            withFrameNanos { }
            fallback?.requestFocusSafely()
            onConsumed()
            return@LaunchedEffect
        }
        if (currentIndex != target.previousIndex) {
            withFrameNanos { }
            // A pinned lazy row may still own focus while completely outside
            // the viewport. A successful request alone cannot prove visibility.
            reveal?.invoke(currentIndex)
            if (!focusRequester.requestFocusSafely()) {
                withFrameNanos { }
                if (!focusRequester.requestFocusSafely()) fallback?.requestFocusSafely()
            }
            val destination = target.requestedIndex?.coerceAtMost(orderedKeys.lastIndex)
            if (destination == null || currentIndex == destination) onConsumed()
        }
    }
}

/**
 * Shared [ChannelContextMenuDialog] wiring for [FavoritesScreen] and [AllChannelsScreen] (P3-02).
 */
@Composable
internal fun BrowseChannelContextMenuHost(
    channel: ChannelEntity,
    state: MainUiState,
    viewModel: DialbirdStore,
    onDismiss: () -> Unit,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val chPref = state.channelPrefs[channel.channelId]
    val castChannel = LocalCastChannel.current
    val restricted = state.isMutationRestricted
    ChannelContextMenuDialog(
        channel = channel,
        isFavorite = channel.channelId in state.favoriteChannelIds,
        pref = chPref,
        hasAcknowledgedExternalWarning = viewModel.hasAcknowledgedExternalPlayerWarning(),
        onAcknowledgeExternalWarning = { viewModel.acknowledgeExternalPlayerWarning() },
        onToggleFavorite = { viewModel.toggleFavorite(channel.channelId, channel.title) },
        onToggleHidden = if (restricted) null else ({
            val curHidden = chPref?.hidden == true
            viewModel.setChannelHidden(channel.channelId, !curHidden, channel.title)
        }),
        onSetDecoderOverride = if (restricted) null else ({ mode -> viewModel.setChannelDecoderOverride(channel.channelId, mode) }),
        onSetEpgOffset = if (restricted) null else ({ offset -> viewModel.setChannelEpgOffset(channel.channelId, offset) }),
        onSetAudioModeOverride = if (restricted) null else ({ mode -> viewModel.setChannelAudioModeOverride(channel.channelId, mode) }),
        onSetAudioOffsetMs = if (restricted) null else ({ offsetMs -> viewModel.setChannelAudioOffsetMs(channel.channelId, offsetMs) }),
        onSetCustomEpgTvgId = if (restricted) null else ({ tvgId -> viewModel.setChannelCustomEpgTvgId(channel.channelId, tvgId) }),
        currentCustomTitle = chPref?.customTitle,
        originalTitle = viewModel.resolveAuthoritativeChannel(channel).title,
        onRenameChannel = if (restricted) null else ({ customTitle -> viewModel.renameChannel(channel.channelId, customTitle) }),
        currentCustomGroup = chPref?.customGroup,
        availableCustomGroups = state.availableCustomGroups,
        onAssignCustomGroup = if (restricted) null else ({ customGroup -> viewModel.assignChannelCustomGroup(channel.channelId, customGroup) }),
        onSearchEpgChannels = if (restricted) null else ({ query -> viewModel.searchEpgChannels(query) }),
        onSuggestEpgChannel = if (restricted) null else ({
            viewModel.epg.previewFuzzyEpgRemap(sourceId = channel.sourceId, channelId = channel.channelId)
                .singleOrNull()?.suggestedTvgId
        }),
        backupCandidates = if (restricted) emptyList() else state.allEnabledChannels,
        backupSources = if (restricted) emptyList() else state.sources,
        grouping = state.channelGrouping,
        onEditGrouping = if (restricted || state.channelGroupingProfileId != state.activeProfile.id) null
            else ({ edit -> viewModel.editChannelGrouping(state.activeProfile.id, edit) }),
        onSetBackupChannelId = if (restricted) null else ({ backupId -> viewModel.setChannelBackupChannelId(channel.channelId, backupId) }),
        onCastChannel = if (state.allowsHandoff(channel.sourceId) && !state.isTvDevice && state.cast.isSupported && castChannel != null) ({
            castChannel(channel)
        }) else null,
        onOpenExternal = if (!state.allowsHandoff(channel.sourceId)) null else ({
            platformUi.openChannelInExternalPlayer(viewModel, channel)
        }),
        onDismiss = onDismiss,
    )
}

/**
 * Shared pull-to-refresh wrapper for Live Guide, All Channels, and Favorites screens (`AND-MOD-2`).
 * Remembers `hasEnabledSources` instead of re-scanning `sources` on every recomposition.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DialbirdPullToRefreshBox(
    isTvDevice: Boolean,
    sources: List<PlaylistSourceEntity>,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val hasEnabledSources = remember(sources) { sources.any { it.enabled } }
    if (!isTvDevice && hasEnabledSources) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier,
            content = content,
        )
    } else {
        Box(modifier = modifier, content = content)
    }
}

internal class DirectoryFilterKey(
    val baseChannels: List<ChannelEntity>,
    val query: String,
    val ftsSearchChannelIds: Set<String>?,
    val favoriteIds: Set<String>,
    val favoritesOnly: Boolean,
    val channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    val unhealthyChannelIds: Set<String> = emptySet(),
    val showUnhealthyFeeds: Boolean = true,
) {
    override fun equals(other: Any?): Boolean =
        other is DirectoryFilterKey &&
            baseChannels === other.baseChannels &&
            query == other.query &&
            ftsSearchChannelIds == other.ftsSearchChannelIds &&
            favoriteIds == other.favoriteIds &&
            favoritesOnly == other.favoritesOnly &&
            channelPrefs === other.channelPrefs &&
            unhealthyChannelIds == other.unhealthyChannelIds &&
            showUnhealthyFeeds == other.showUnhealthyFeeds

    override fun hashCode(): Int {
        var result = System.identityHashCode(baseChannels)
        result = 31 * result + query.hashCode()
        result = 31 * result + (ftsSearchChannelIds?.hashCode() ?: 0)
        result = 31 * result + favoriteIds.hashCode()
        result = 31 * result + favoritesOnly.hashCode()
        result = 31 * result + System.identityHashCode(channelPrefs)
        result = 31 * result + unhealthyChannelIds.hashCode()
        result = 31 * result + showUnhealthyFeeds.hashCode()
        return result
    }
}

internal fun effectiveChannelGroup(
    channel: ChannelEntity,
    channelPrefs: Map<String, ChannelPrefEntity>,
): String = channelPrefs[channel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket

internal fun filterDirectoryChannels(
    baseChannels: List<ChannelEntity>,
    query: String,
    ftsSearchChannelIds: Set<String>?,
    favoriteIds: Set<String>,
    favoritesOnly: Boolean,
    channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    unhealthyChannelIds: Set<String> = emptySet(),
    showUnhealthyFeeds: Boolean = true,
): List<ChannelEntity> {
    val q = query.trim()
    val hideUnhealthy = !showUnhealthyFeeds && unhealthyChannelIds.isNotEmpty()
    return when {
        q.isNotEmpty() && ftsSearchChannelIds != null -> {
            baseChannels.filter { ch ->
                if (hideUnhealthy && ch.channelId in unhealthyChannelIds) return@filter false
                if (favoritesOnly && ch.channelId !in favoriteIds) return@filter false
                if (ch.channelId in ftsSearchChannelIds) return@filter true
                val pref = channelPrefs[ch.channelId] ?: return@filter false
                pref.customTitle?.contains(q, ignoreCase = true) == true ||
                    pref.customGroup?.contains(q, ignoreCase = true) == true
            }
        }
        q.isNotEmpty() -> {
            val rawTokens = q.split(DIRECTORY_TOKEN_SPLIT_RE).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map {
                SmartChannelMapper.normalizeProviderText(it).uppercase()
            }
            baseChannels.filter { ch ->
                if (hideUnhealthy && ch.channelId in unhealthyChannelIds) return@filter false
                if (favoritesOnly && ch.channelId !in favoriteIds) return@filter false
                if (ch.channelNumber?.toString() == q) return@filter true
                val pref = channelPrefs[ch.channelId]
                val customTitle = pref?.customTitle.orEmpty()
                val customGroup = pref?.customGroup.orEmpty()
                rawTokens.indices.all { idx ->
                    val rawTok = rawTokens[idx]
                    val normTok = normTokens.getOrElse(idx) { "" }
                    ch.title.contains(rawTok, ignoreCase = true) ||
                        customTitle.contains(rawTok, ignoreCase = true) ||
                        ch.tvgName.contains(rawTok, ignoreCase = true) ||
                        ch.callSign.contains(rawTok, ignoreCase = true) ||
                        ch.network.contains(rawTok, ignoreCase = true) ||
                        ch.bucket.contains(rawTok, ignoreCase = true) ||
                        customGroup.contains(rawTok, ignoreCase = true) ||
                        ch.rawGroup.contains(rawTok, ignoreCase = true) ||
                        ch.channelNumber?.toString()?.contains(rawTok, ignoreCase = true) == true ||
                        (normTok.isNotEmpty() && ch.normBlob.ifEmpty { ch.paddedBlob }.contains(normTok, ignoreCase = true))
                }
            }
        }
        else -> {
            if (!hideUnhealthy) {
                ChannelDirectoryPolicy.filterChannels(
                    channels = baseChannels,
                    query = query,
                    favoriteIds = favoriteIds,
                    favoritesOnly = favoritesOnly,
                )
            } else if (!favoritesOnly) {
                baseChannels.filterNot { it.channelId in unhealthyChannelIds }
            } else {
                baseChannels.filter { ch ->
                    ch.channelId !in unhealthyChannelIds && ch.channelId in favoriteIds
                }
            }
        }
    }
}
