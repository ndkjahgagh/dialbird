package com.dialbird.app.ui.vod

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.watchlistKind
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.TALL_SCRIPT_LANGS
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlin.math.ceil
import org.jetbrains.compose.resources.stringResource

/**
 * AND-PERF-5: O(1) per-card watchlist lookup index matching `FollowAndWatchlistDelegate.isInVodWatchlist`
 * and `DialbirdStore.isInJellyfinWatchlist` without scanning `state.vodWatchlist` on every grid/shelf card.
 */
@Immutable
internal class VodWatchlistIndex(entries: List<VodWatchlistItem>) {
    private val itemKeys: Set<String>
    private val exactTriples: Set<String>
    private val sourcelessPairs: Set<String>
    private val anySourcePairs: Set<String>

    init {
        val activeCount = entries.count { !it.deleted }
        if (activeCount == 0) {
            itemKeys = emptySet()
            exactTriples = emptySet()
            sourcelessPairs = emptySet()
            anySourcePairs = emptySet()
        } else {
            val keys = HashSet<String>(activeCount * 2)
            val triples = HashSet<String>(activeCount * 2)
            val sourceless = HashSet<String>(minOf(activeCount, 16) * 2)
            val anySource = HashSet<String>(activeCount * 2)
            for (entry in entries) {
                if (entry.deleted) continue
                if (entry.itemKey.isNotEmpty()) keys.add(entry.itemKey)
                val kindLower = entry.itemKind.lowercase()
                val pair = "$kindLower\u0000${entry.itemId}"
                anySource.add(pair)
                if (entry.sourceId.isEmpty()) {
                    sourceless.add(pair)
                } else {
                    triples.add("$kindLower\u0000${entry.sourceId}\u0000${entry.itemId}")
                }
            }
            itemKeys = keys
            exactTriples = triples
            sourcelessPairs = sourceless
            anySourcePairs = anySource
        }
    }

    fun contains(itemId: String, kind: String, sourceId: String = ""): Boolean {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) return false
        val cleanKind = kind.trim()
        val kindLower = cleanKind.lowercase()
        val cleanSrc = sourceId.trim()
        val canonicalKind = watchlistKind(cleanKind, cleanSrc)
        val canonicalKey = if (cleanSrc.isNotEmpty()) "$canonicalKind:$cleanSrc:$cleanId" else "$canonicalKind:$cleanId"
        val legacyKey = "$kindLower:$cleanId"
        if (canonicalKey in itemKeys || legacyKey in itemKeys) return true
        val pair = "$kindLower\u0000$cleanId"
        if (cleanSrc.isEmpty()) return pair in anySourcePairs
        return "$kindLower\u0000$cleanSrc\u0000$cleanId" in exactTriples || pair in sourcelessPairs
    }

    fun containsJellyfin(item: JellyfinItem): Boolean {
        val kind = if (item.type.equals("Series", ignoreCase = true) ||
            item.type.equals("Episode", ignoreCase = true)
        ) {
            "jellyfin_series"
        } else {
            "jellyfin_movie"
        }
        val primaryId = if (item.type.equals("Episode", ignoreCase = true)) {
            item.seriesId.trim().ifEmpty { item.id }
        } else {
            item.id
        }
        return contains(primaryId, kind, "jellyfin") ||
            (primaryId != item.id && contains(item.id, kind, "jellyfin"))
    }
}

@Composable
internal fun rememberVodWatchlistIndex(watchlist: List<VodWatchlistItem>): VodWatchlistIndex =
    remember(watchlist) { VodWatchlistIndex(watchlist) }

@OptIn(ExperimentalFoundationApi::class)
internal class TvPosterGridBringIntoViewSpec(
    private val bottomClearancePx: Float,
) : BringIntoViewSpec {
    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float {
        if (containerSize <= 0f || size <= 0f) return 0f
        if (size >= containerSize) return offset
        val maxBottom = (containerSize - bottomClearancePx).coerceAtLeast(size)
        val trailingEdge = offset + size
        return when {
            offset < 0f -> offset
            trailingEdge > maxBottom -> trailingEdge - maxBottom
            else -> 0f
        }
    }
}

/**
 * AND-MOD-7: Unified VOD poster grid scaffold with TV [TvPosterGridBringIntoViewSpec] bottom clearance,
 * optional row-edge focus containment, and M260 "Load more" focus continuation onto the first appended card.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun <T> VodPosterGridScaffold(
    items: List<T>,
    itemKey: (T) -> Any,
    itemFocusKey: (T) -> String,
    itemContentType: Any,
    isTvDevice: Boolean,
    minCellWidth: Dp,
    hasMore: Boolean,
    isLoading: Boolean,
    loadMoreKey: String,
    onLoadMore: () -> Unit,
    focusRestore: TvFocusRestoreScope,
    modifier: Modifier = Modifier,
    gridState: LazyGridState = rememberLazyGridState(),
    entryFocusRequester: FocusRequester? = null,
    leadingItemsCount: Int = 0,
    loadMoreFailed: Boolean = false,
    loadMoreSelected: Boolean = false,
    loadMoreContinuationEnabled: Boolean = true,
    constrainRowEdges: Boolean = true,
    navigationFocusRequester: FocusRequester? = null,
    contentPadding: PaddingValues = PaddingValues(
        start = 4.dp,
        top = 4.dp,
        end = 4.dp,
        bottom = if (isTvDevice) 72.dp else 24.dp,
    ),
    leadingContent: (LazyGridScope.() -> Unit)? = null,
    trailingContent: (LazyGridScope.() -> Unit)? = null,
    itemContent: @Composable (index: Int, item: T, itemModifier: Modifier) -> Unit,
) {
    // M260: Keep focused "Load more" pill mounted while loading and continue focus onto the first appended item.
    var loadMoreFocused by remember { mutableStateOf(false) }
    var loadMoreRequestedFrom by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(isLoading, items.size, hasMore, loadMoreFailed, loadMoreContinuationEnabled) {
        if (isLoading || !loadMoreContinuationEnabled) return@LaunchedEffect
        val previousSize = loadMoreRequestedFrom ?: return@LaunchedEffect
        loadMoreRequestedFrom = null
        if (loadMoreFailed || items.isEmpty() || (items.size <= previousSize && hasMore)) {
            return@LaunchedEffect
        }
        val target = previousSize.coerceAtMost(items.lastIndex)
        gridState.scrollToItem(target + leadingItemsCount)
        withFrameNanos { }
        focusRestore.rememberRequester(itemFocusKey(items[target])).requestFocusSafely()
    }
    val tvBottomClearance = 24.dp
    val tvBottomClearancePx = with(LocalDensity.current) { tvBottomClearance.toPx() }
    val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
    val gridBringIntoViewSpec = remember(isTvDevice, tvBottomClearancePx, defaultBringIntoViewSpec) {
        if (isTvDevice) TvPosterGridBringIntoViewSpec(tvBottomClearancePx) else defaultBringIntoViewSpec
    }
    BoxWithConstraints(modifier = modifier) {
        val gridSpacing = 10.dp
        val gridWidth = maxWidth - 8.dp
        val preferredColumns = ((gridWidth + gridSpacing) / (minCellWidth + gridSpacing)).toInt().coerceAtLeast(1)
        // A short TV viewport cannot bring an oversized focused card fully into view.
        // Reserve the two title lines, metadata and padding in VodPosterCardBase,
        // then fit a 2:3 poster at the focused scale. Keep the wider cells on tall TVs.
        val tallScript = rememberActiveDialbirdLocale().language in TALL_SCRIPT_LANGS
        val columns = if (isTvDevice && constraints.hasBoundedHeight) {
            val titleLineHeight = if (tallScript) 21.sp else 18.sp
            val subtitleLineHeight = if (tallScript) 18.sp else 15.sp
            val caption = with(LocalDensity.current) { titleLineHeight.toDp() * 2 + subtitleLineHeight.toDp() } + 14.dp
            val cardHeight = (maxHeight - tvBottomClearance) / CinemaTokens.FOCUS_SCALE_ARTWORK
            val maxPosterWidth = ((cardHeight - caption) * (2f / 3f)).coerceAtLeast(64.dp)
            val fittingColumns = ceil((gridWidth + gridSpacing) / (maxPosterWidth + gridSpacing)).toInt()
            maxOf(preferredColumns, fittingColumns)
        } else {
            preferredColumns
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides gridBringIntoViewSpec) {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(columns),
                horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = contentPadding,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (entryFocusRequester != null) Modifier.focusRequester(entryFocusRequester) else Modifier)
                    .focusGroup(),
            ) {
                leadingContent?.invoke(this)
                gridItemsIndexed(
                    items = items,
                    key = { _, it -> itemKey(it) },
                    contentType = { _, _ -> itemContentType },
                ) { idx, item ->
                    val isFirstCol = (idx % columns) == 0
                    val isLastCol = (idx % columns) == (columns - 1) || idx == items.lastIndex
                    val itemModifier = Modifier
                        .focusRequester(focusRestore.rememberRequester(itemFocusKey(item)))
                        .then(
                            if (constrainRowEdges) {
                                Modifier.focusProperties {
                                    start = if (isFirstCol) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                    end = if (isLastCol) FocusRequester.Cancel else FocusRequester.Default
                                }
                            } else {
                                Modifier
                            },
                        )
                    itemContent(idx, item, itemModifier)
                }
                if (hasMore) {
                    item(
                        span = { GridItemSpan(maxLineSpan) },
                        key = loadMoreKey,
                        contentType = "vod_load_more",
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            DialbirdActionPill(
                                label = stringResource(
                                    when {
                                        isLoading -> Res.string.common_loading
                                        loadMoreFailed -> Res.string.common_retry
                                        else -> Res.string.vod_load_more
                                    },
                                ),
                                selected = loadMoreSelected,
                                accentTint = DialbirdGold,
                                onPillFocusChanged = { focused ->
                                    loadMoreFocused = focused
                                    if (!focused && isLoading) loadMoreRequestedFrom = null
                                },
                                modifier = if (constrainRowEdges) {
                                    Modifier.focusProperties {
                                        start = navigationFocusRequester ?: FocusRequester.Cancel
                                        end = FocusRequester.Cancel
                                    }
                                } else {
                                    Modifier
                                },
                                onClick = {
                                    if (!isLoading) {
                                        if (loadMoreFocused) loadMoreRequestedFrom = items.size
                                        onLoadMore()
                                    }
                                },
                            )
                        }
                    }
                }
                trailingContent?.invoke(this)
            }
        }
    }
}
