package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.PlexOwnership
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.TvFocusRestoreScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.shared.ui.generated.resources.*
import com.dialbird.app.ui.guide.SnapshotKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

@Composable
internal fun vodDownloadStatusLabel(status: String): String = when (status) {
    VodDownloadEntity.STATUS_QUEUED -> stringResource(Res.string.vod_download_status_queued)
    VodDownloadEntity.STATUS_DOWNLOADING -> stringResource(Res.string.vod_download_status_downloading)
    VodDownloadEntity.STATUS_PAUSED -> stringResource(Res.string.vod_download_status_paused)
    VodDownloadEntity.STATUS_COMPLETED -> stringResource(Res.string.vod_download_status_completed)
    VodDownloadEntity.STATUS_FAILED -> stringResource(Res.string.vod_download_status_failed)
    VodDownloadEntity.STATUS_CANCELLED -> stringResource(Res.string.vod_download_status_cancelled)
    else -> status
}

@Composable
internal fun formatLocalizedDownloadBytes(
    bytes: Long,
    locale: Locale = rememberActiveDialbirdLocale(),
): String {
    val numberLocale = LocaleFormatters.westernDigitLocale(locale)
    val b = bytes.coerceAtLeast(0L)
    return when {
        b >= 1_073_741_824L -> stringResource(
            Res.string.settings_unit_gb_fmt,
            String.format(numberLocale, "%.2f", b / 1_073_741_824.0),
        )
        b >= 1_048_576L -> stringResource(
            Res.string.settings_unit_mb_fmt,
            String.format(numberLocale, "%.1f", b / 1_048_576.0),
        )
        b >= 1_024L -> stringResource(
            Res.string.settings_unit_kb_fmt,
            String.format(numberLocale, "%.0f", b / 1_024.0),
        )
        else -> stringResource(
            Res.string.settings_unit_bytes_fmt,
            String.format(numberLocale, "%d", b),
        )
    }
}

private fun parseCatchupChannelId(itemId: String): String? = runCatching {
    (Json.parseToJsonElement(itemId) as? JsonObject)
        ?.get("channelId")
        ?.let { (it as? JsonPrimitive)?.contentOrNull }
        ?.takeIf(String::isNotEmpty)
}.getOrNull()

/** Null while resolving a new catalog. Byte progress cannot invalidate the channel lookup. */
@Composable
internal fun rememberCatchupDownloadChannels(
    downloads: List<VodDownloadEntity>,
    channels: List<ChannelEntity>,
): Map<String, ChannelEntity>? {
    val references = remember(SnapshotKey(downloads)) {
        downloads.mapNotNull { dl ->
            if (dl.itemKind == com.dialbird.app.vod.VodDownloadManager.CATCHUP) dl.itemId to dl.sourceId else null
        }.toSet()
    }
    if (references.isEmpty()) return emptyMap()
    var resolved by remember(references, SnapshotKey(channels)) {
        mutableStateOf<Map<String, ChannelEntity>?>(null)
    }
    LaunchedEffect(references, SnapshotKey(channels)) {
        resolved = withContext(Dispatchers.Default) {
            val wanted = HashMap<String, String>()
            for ((item, source) in references) {
                parseCatchupChannelId(item)?.let { wanted.putIfAbsent(it, source) }
            }
            buildMap<String, ChannelEntity> {
                if (wanted.isNotEmpty()) for (ch in channels) {
                    if (wanted[ch.channelId] == ch.sourceId) put(ch.channelId, ch)
                    if (size == wanted.size) break
                }
            }
        }
    }
    return resolved
}

internal fun canMutateOfflineDownload(
    dl: VodDownloadEntity,
    state: MainUiState?,
    channelById: Map<String, ChannelEntity>? = null,
): Boolean = state != null && !state.isMutationRestricted && OfflineDownloadPolicy.canMutate(dl, state, channelById)

internal fun canDeleteOrPauseOfflineDownload(dl: VodDownloadEntity, state: MainUiState?): Boolean =
    state != null && !state.isMutationRestricted && OfflineDownloadPolicy.canDeleteOrPause(dl, state)

/** Reuse the library's account-scoped renditions. A server-relative Plex
 * path belongs to the active Plex route, never to the default URL resolver.
 */
internal fun downloadArtwork(dl: VodDownloadEntity, state: MainUiState?): Pair<String, String?> {
    val path = dl.posterUrl
    if (path.isBlank()) return "" to null
    if (dl.sourceId != "plex" && dl.sourceId != "jellyfin") return path to null
    if (state == null || dl.profileId != state.activeProfile.id) return "" to null
    if (state.hideUnstartedEpisodeSpoilers && dl.itemKind.endsWith("_episode")) {
        val started = state.progressByKey["${dl.sourceId}:${dl.itemId}"]?.positionMs?.let { it > 0L } == true
        if (!started) return "" to null
    }
    if (dl.sourceId == "plex") {
        val plex = state.plex
        if (plex.homeSessionLocked || plex.activeBaseUrl.isBlank() ||
            (dl.plexServerMachineId.isNotEmpty() && dl.plexServerMachineId != plex.serverMachineId) ||
            (dl.plexUserUuid.isNotEmpty() && dl.plexUserUuid != plex.activeHomeUserUuid)
        ) return "" to null
        val media = PlexMediaItem(ratingKey = dl.itemId, key = "", title = dl.title, type = dl.itemKind.removePrefix("plex_"))
        return PlexClient.buildImageUrl(plex.activeBaseUrl, path, "", 400, 600) to
            PlexOwnership.artwork(plex, media, path, "poster:400x600:280x420")
    }
    val jf = state.jellyfin
    if (jf.serverUrl.isBlank() || !path.startsWith(jf.serverUrl.trimEnd('/') + "/Items/")) return "" to null
    val uri = path.toHttpUrlOrNull() ?: return "" to null
    val segments = uri.pathSegments
    val index = segments.lastIndexOf("Images")
    if (index < 1 || index == segments.lastIndex) return "" to null
    val target = JellyfinArtworkTarget(
        segments[index - 1], segments.drop(index + 1).joinToString("/"), uri.queryParameter("tag").orEmpty(),
    )
    val account = buildJellyfinCacheAccountKey(state.activeProfile.id, jf.serverUrl, jf.username)
    return target.url(jf.serverUrl, 280) to target.cacheKey(account, 280)
}

@Composable
internal fun rememberWatchlistPoster(entry: VodWatchlistItem, state: MainUiState): String {
    if (entry.sourceId != "jellyfin" || !state.hideUnstartedEpisodeSpoilers || entry.itemKind == "jellyfin_movie") {
        return entry.posterUrl
    }
    val jf = state.jellyfin
    // Legacy rows also used the series kind for episodes whose series ID
    // was missing. Do not trust a persisted URL with no verified owner.
    return remember(entry, jf) {
        val item = (sequenceOf(jf.selectedDetailItem).filterNotNull() + jf.resumeItems + jf.nextUpItems +
            jf.latestItems + jf.browseItems + jf.detailEpisodes).firstOrNull { it.id == entry.itemId }
        item?.artworkTarget(wide = false, hideSpoilers = true)?.url(jf.serverUrl, 360).orEmpty()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodDownloadsBody(
    downloads: List<VodDownloadEntity>,
    imageLoader: ImageLoader,
    directoryUsage: (suspend () -> Long?)? = null,
    subtitleWarning: (VodDownloadEntity) -> String? = { com.dialbird.app.vod.VodDownloadManager.missingMandatorySubtitleWarning(it) },
    state: MainUiState? = null,
    catchupChannelById: Map<String, ChannelEntity>? = null,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int = 0,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    upFocusResolver: (() -> FocusRequester?)? = null,
    onChoosePlexProfile: (() -> Unit)? = null,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onPlayOffline: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val uniqueDownloads = remember(downloads) { downloads.distinctBy { it.downloadId } }
    var pendingDelete by remember { mutableStateOf<VodDownloadEntity?>(null) }

    LaunchedEffect(uniqueDownloads, state?.isMutationRestricted, state == null) {
        val current = pendingDelete ?: return@LaunchedEffect
        val stillPresent = uniqueDownloads.any { it.downloadId == current.downloadId }
        if (!stillPresent || !canDeleteOrPauseOfflineDownload(current, state)) {
            pendingDelete = null
        }
    }

    if (entryFocusRequester != null) {
        RestoreFocusOnOverlayDismiss(
            overlayOpen = pendingDelete != null,
            restoreTarget = entryFocusRequester,
            fallbackTarget = upFocusRequester ?: entryFocusRequester,
            enabled = state?.isTvDevice == true,
        )
    }

    val showPlexProfileHint = state?.plex?.isConfigured == true && state.plex.homeSessionLocked && onChoosePlexProfile != null
    if (uniqueDownloads.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.widthIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (showPlexProfileHint) {
                    DialbirdInfoCard(
                        title = stringResource(Res.string.plex_choose_profile),
                        body = stringResource(Res.string.plex_downloads_unlock_hint),
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.plex_choose_profile),
                        selected = true,
                        accentTint = DialbirdGold,
                        modifier = if (entryFocusRequester != null) Modifier.focusRequester(entryFocusRequester) else Modifier,
                        onClick = { onChoosePlexProfile?.invoke() },
                    )
                } else {
                    DialbirdInfoCard(
                        title = stringResource(Res.string.vod_downloads_empty_title),
                        body = stringResource(Res.string.vod_downloads_empty_body),
                    )
                }
            }
        }
        return
    }
    val hasActiveDownloads = remember(uniqueDownloads) {
        uniqueDownloads.any {
            it.status == VodDownloadEntity.STATUS_DOWNLOADING || it.status == VodDownloadEntity.STATUS_QUEUED
        }
    }
    val usageStructureKey = remember(uniqueDownloads) {
        uniqueDownloads.map { it.downloadId to it.status }
    }
    var directoryBytes by remember(directoryUsage) { mutableStateOf<Long?>(null) }
    PlatformRepeatWhileStarted(
        key1 = directoryUsage,
        key2 = hasActiveDownloads,
        key3 = usageStructureKey,
    ) {
        val usage = directoryUsage ?: return@PlatformRepeatWhileStarted
        while (true) {
            directoryBytes = try {
                usage()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!hasActiveDownloads) break
            kotlinx.coroutines.delay(5_000L)
        }
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val totalUsedBytes = directoryBytes ?: 0L
    val storageCapGb = state?.offlineMaxStorageGb ?: 0
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .let { if (entryFocusRequester != null) it.focusRequester(entryFocusRequester) else it }
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = if (state?.isTvDevice == true) 72.dp else 24.dp),
    ) {
        if (showPlexProfileHint) {
            item(key = "plex_downloads_unlock_hint", contentType = "plex_unlock_hint") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdInfoCard(
                        title = stringResource(Res.string.plex_choose_profile),
                        body = stringResource(Res.string.plex_downloads_unlock_hint),
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.plex_choose_profile),
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = { onChoosePlexProfile?.invoke() },
                    )
                }
            }
        }
        if (state != null && directoryBytes != null && (totalUsedBytes > 0L || storageCapGb > 0)) {
            item(key = "vod_downloads_quota_summary", contentType = "vod_downloads_quota") {
                val capLabel = if (storageCapGb > 0) {
                    val formattedGb = String.format(numberLocale, "%d", storageCapGb)
                    LocaleFormatters.isolateLtr(stringResource(Res.string.settings_unit_gb_fmt, formattedGb), isRtl)
                } else {
                    stringResource(Res.string.settings_offline_max_storage_unlimited)
                }
                val usedBytesCap = storageCapGb.toLong() * 1024L * 1024L * 1024L
                val overCap = storageCapGb > 0 && totalUsedBytes >= usedBytesCap
                Text(
                    text = stringResource(
                        Res.string.vod_downloads_quota_summary,
                        stringResource(Res.string.settings_offline_max_storage_title),
                        LocaleFormatters.isolateLtr(formatLocalizedDownloadBytes(totalUsedBytes, activeLocale), isRtl),
                        capLabel,
                    ),
                    style = TabularTextStyle,
                    color = if (overCap) DialbirdRose else DialbirdTextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
        itemsIndexed(uniqueDownloads, key = { _, dl -> dl.downloadId }, contentType = { _, _ -> "vod_download" }) { idx, dl ->
            val statusColor = when (dl.status) {
                VodDownloadEntity.STATUS_COMPLETED -> DialbirdLiveGreen
                VodDownloadEntity.STATUS_FAILED -> DialbirdRose
                VodDownloadEntity.STATUS_DOWNLOADING -> DialbirdGold
                VodDownloadEntity.STATUS_PAUSED -> DialbirdTextMuted
                VodDownloadEntity.STATUS_CANCELLED -> DialbirdTextSubtle
                else -> DialbirdAccentText
            }
            val progressText = if (dl.totalBytes > 0L) {
                val pct = ((dl.bytesDownloaded * 100L) / dl.totalBytes).coerceIn(0L, 100L).toInt()
                val pctLabel = stringResource(Res.string.common_percent_value, pct)
                val downloadedLabel = LocaleFormatters.isolateLtr(formatLocalizedDownloadBytes(dl.bytesDownloaded, activeLocale), isRtl)
                val totalLabel = LocaleFormatters.isolateLtr(formatLocalizedDownloadBytes(dl.totalBytes, activeLocale), isRtl)
                "$downloadedLabel / $totalLabel · $pctLabel"
            } else if (dl.bytesDownloaded > 0L) {
                LocaleFormatters.isolateLtr(formatLocalizedDownloadBytes(dl.bytesDownloaded, activeLocale), isRtl)
            } else {
                ""
            }
            val progressFraction = if (dl.totalBytes > 0L) {
                (dl.bytesDownloaded.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DialbirdShapeCard)
                    .background(DialbirdCardSurface)
                    .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dl.posterUrl.isNotBlank()) {
                    val (url, cacheKey) = remember(
                        dl.sourceId, dl.itemId, dl.itemKind, dl.profileId, dl.posterUrl, dl.plexServerMachineId, dl.plexUserUuid,
                        state?.activeProfile?.id, state?.plex, state?.jellyfin, state?.hideUnstartedEpisodeSpoilers, state?.progressByKey,
                    ) { downloadArtwork(dl, state) }
                    VodPosterArtwork(
                        title = dl.title,
                        posterUrl = url,
                        imageLoader = if (dl.sourceId == "jellyfin") jfImageLoader else imageLoader,
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 120,
                        decodeHeightPx = 180,
                        cacheKey = cacheKey,
                        isJellyfinArtwork = dl.sourceId == "jellyfin",
                        modifier = Modifier
                            .width(52.dp)
                            .height(78.dp)
                            .clip(VodHeroPosterShape),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = dl.title,
                            color = DialbirdWhite,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        DialbirdMetadataTag(
                            text = vodDownloadStatusLabel(dl.status),
                            tint = statusColor,
                        )
                    }
                    if (dl.subtitle.isNotBlank()) {
                        Text(
                            text = dl.subtitle,
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (progressText.isNotBlank()) {
                        Text(
                            text = LocaleFormatters.isolateLtr(progressText, LocalLayoutDirection.current == LayoutDirection.Rtl),
                            color = DialbirdTextSubtle,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                        )
                    }
                    if (dl.totalBytes > 0L) {
                        val trackColor = DialbirdCardDivider
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .semantics { progressBarRangeInfo = ProgressBarRangeInfo(progressFraction, 0f..1f) }
                                    .drawBehind {
                                        val r = size.height / 2f
                                        drawRoundRect(trackColor, cornerRadius = CornerRadius(r, r))
                                        if (progressFraction > 0f) {
                                            drawRoundRect(statusColor, size = Size(size.width * progressFraction, size.height), cornerRadius = CornerRadius(r, r))
                                        }
                                    },
                            )
                        }
                    } else if (dl.status == VodDownloadEntity.STATUS_DOWNLOADING || dl.status == VodDownloadEntity.STATUS_QUEUED) {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = statusColor)
                    }
                    val localizedErrorReason = when (dl.status) {
                        VodDownloadEntity.STATUS_FAILED -> dl.errorDetail.trim().takeIf { it.isNotEmpty() }?.let { detail ->
                            stringResource(
                                when (detail) {
                                    com.dialbird.app.vod.VodDownloadManager.ERR_WIFI_REQUIRED -> Res.string.vod_download_wifi
                                    com.dialbird.app.vod.VodDownloadManager.ERR_QUOTA_EXCEEDED -> Res.string.vod_download_quota
                                    com.dialbird.app.vod.VodDownloadManager.ERR_INSUFFICIENT_STORAGE -> Res.string.vod_download_storage
                                    com.dialbird.app.vod.VodDownloadManager.ERR_PLEX_VERSION_MISSING -> Res.string.plex_download_version_missing
                                    else -> Res.string.vod_download_failed
                                },
                            )
                        }
                        VodDownloadEntity.STATUS_PAUSED -> when (dl.errorDetail.trim()) {
                            com.dialbird.app.vod.VodDownloadManager.ERR_WIFI_REQUIRED -> stringResource(Res.string.vod_download_wifi)
                            com.dialbird.app.vod.VodDownloadManager.ERR_QUOTA_EXCEEDED -> stringResource(Res.string.vod_download_quota)
                            com.dialbird.app.vod.VodDownloadManager.ERR_INSUFFICIENT_STORAGE -> stringResource(Res.string.vod_download_storage)
                            else -> null
                        }
                        else -> null
                    }
                    if (!localizedErrorReason.isNullOrBlank()) {
                        Text(
                            text = localizedErrorReason,
                            color = if (dl.status == VodDownloadEntity.STATUS_PAUSED) DialbirdGold else DialbirdRose,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // P04: Persist missing mandatory subtitle warning on completed offline downloads.
                    val missingSubWarning = remember(dl.status, dl.subtitleSidecarsJson, activeLocale, subtitleWarning) {
                        if (dl.status == VodDownloadEntity.STATUS_COMPLETED) {
                            subtitleWarning(dl)
                        } else {
                            null
                        }
                    }
                    if (!missingSubWarning.isNullOrBlank()) {
                        Column(
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            DialbirdMetadataTag(
                                text = stringResource(Res.string.vod_download_missing_subtitles_badge),
                                tint = DialbirdGold,
                            )
                            Text(
                                text = missingSubWarning,
                                color = DialbirdGold,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val firstUpModifier = if (idx == 0 && upFocusRequester != null) {
                            Modifier.focusProperties { up = upFocusResolver?.invoke() ?: upFocusRequester }
                        } else {
                            Modifier
                        }
                        val canMutateDl = canMutateOfflineDownload(dl, state, catchupChannelById)
                        val canDeleteOrPauseDl = canDeleteOrPauseOfflineDownload(dl, state)
                        if (dl.status == VodDownloadEntity.STATUS_COMPLETED) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_play_offline),
                                selected = true,
                                accentTint = DialbirdLiveGreen,
                                modifier = firstUpModifier,
                                onClick = { onPlayOffline(dl.downloadId) },
                            )
                        }
                        if (canDeleteOrPauseDl &&
                            (dl.status == VodDownloadEntity.STATUS_DOWNLOADING || dl.status == VodDownloadEntity.STATUS_QUEUED)
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_pause),
                                accentTint = DialbirdGold,
                                modifier = firstUpModifier,
                                onClick = { onPause(dl.downloadId) },
                            )
                        }
                        if (canMutateDl &&
                            (dl.status == VodDownloadEntity.STATUS_PAUSED ||
                                dl.status == VodDownloadEntity.STATUS_FAILED ||
                                dl.status == VodDownloadEntity.STATUS_CANCELLED)
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_resume),
                                accentTint = DialbirdGold,
                                modifier = firstUpModifier,
                                onClick = { onResume(dl.downloadId) },
                            )
                        }
                        if (canDeleteOrPauseDl) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_delete),
                                accentTint = DialbirdRose,
                                modifier = firstUpModifier,
                                onClick = { pendingDelete = dl },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        val sizeBytes = target.bytesDownloaded.takeIf { it > 0L } ?: target.totalBytes.takeIf { it > 0L }
        val details = listOfNotNull(
            target.title.takeIf { it.isNotBlank() },
            target.subtitle.takeIf { it.isNotBlank() },
            sizeBytes?.let { LocaleFormatters.isolateLtr(formatLocalizedDownloadBytes(it, activeLocale), isRtl) },
        ).joinToString(" · ")
        DialbirdConfirmDialog(
            title = stringResource(
                Res.string.common_source_status_pair,
                stringResource(Res.string.common_delete),
                stringResource(Res.string.vod_downloads_tab),
            ),
            body = details,
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = target.downloadId
                pendingDelete = null
                if (canDeleteOrPauseOfflineDownload(target, state)) {
                    onDelete(id)
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

// M107: Resolve server-relative Plex thumb paths to absolute transcode URLs with ownership-scoped cache keys.
@Composable
internal fun rememberUnifiedContinueArtwork(
    item: UnifiedContinueWatchingItem,
    state: MainUiState,
): Pair<String, String?> {
    val plex = state.plex
    val jf = item.jellyfinItem
    if (item.source == ContinueWatchingSource.JELLYFIN && jf != null) {
        val server = state.jellyfin.serverUrl
        val account = remember(server, state.activeProfile.id, state.jellyfin.username) {
            buildJellyfinCacheAccountKey(state.activeProfile.id, server, state.jellyfin.username)
        }
        return remember(account, jf, state.hideUnstartedEpisodeSpoilers) {
            val wide = jf.type.equals("Episode", ignoreCase = true)
            val width = if (wide) 448 else 280
            val target = jf.artworkTarget(wide, state.hideUnstartedEpisodeSpoilers)
            target?.url(server, width).orEmpty() to target?.cacheKey(account, width)
        }
    }
    val px = item.plexItem
    if (item.source == ContinueWatchingSource.PLEX && px != null) {
        return rememberPlexShelfArtwork(
            plex, px, px.type.equals("episode", true), state.hideUnstartedEpisodeSpoilers,
        )
    }
    val serverItem = item.source == ContinueWatchingSource.PLEX || item.source == ContinueWatchingSource.JELLYFIN
    return if (serverItem && state.hideUnstartedEpisodeSpoilers) "" to null else item.posterUrl to null
}

@Composable
internal fun UnifiedContinueWatchingShelf(
    items: List<UnifiedContinueWatchingItem>,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    state: MainUiState,
    focusRestore: TvFocusRestoreScope,
    upFocus: FocusRequester? = null,
    retryGeneration: Int,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    rowEntryFocusRequester: FocusRequester? = null,
    onOpenItem: (UnifiedContinueWatchingItem) -> Unit,
) {
    val uniqueItems = remember(items) { items.distinctBy { it.source to it.key } }
    if (uniqueItems.isEmpty()) return
    val cardWidth = if (isTvDevice) 144.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(Res.string.vod_continue_watching),
            color = DialbirdWhite,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            modifier = Modifier
                .then(if (rowEntryFocusRequester != null) Modifier.focusRequester(rowEntryFocusRequester) else Modifier)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = if (isTvDevice) 10.dp else 4.dp),
        ) {
            items(uniqueItems, key = { "ucw_${it.source}:${it.key}" }, contentType = { "resume" }) { item ->
                val frac = (item.completionPercent / 100f).coerceIn(0f, 1f)
                val (resolvedPosterUrl, resolvedCacheKey) = rememberUnifiedContinueArtwork(item, state)
                val focusKey = "ucw:${item.source}:${item.key}"
                val episode = item.plexItem?.type.equals("episode", true) || item.jellyfinItem?.type.equals("Episode", true)
                VodPosterCardBase(
                    title = item.title,
                    subtitle = item.subtitle,
                    rating = "",
                    posterUrl = resolvedPosterUrl,
                    imageLoader = if (item.source == ContinueWatchingSource.JELLYFIN) jfImageLoader else imageLoader,
                    cacheKey = resolvedCacheKey,
                    retryGeneration = retryGeneration,
                    progressFraction = frac,
                    isJellyfinArtwork = item.source == ContinueWatchingSource.JELLYFIN,
                    landscape = episode,
                    modifier = Modifier.width(if (episode) 224.dp else cardWidth)
                        .focusRequester(focusRestore.rememberRequester(focusKey))
                        .focusProperties { up = upFocus ?: FocusRequester.Default },
                    onClick = {
                        focusRestore.mark(focusKey)
                        onOpenItem(item)
                    },
                )
            }
        }
    }
}

@Composable
internal fun VodWatchlistShelf(
    items: List<VodWatchlistItem>,
    state: MainUiState,
    focusRestore: TvFocusRestoreScope,
    upFocus: FocusRequester? = null,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    rowEntryFocusRequester: FocusRequester? = null,
    onOpenItem: (VodWatchlistItem) -> Unit,
    onToggleWatchlist: (VodWatchlistItem) -> Unit,
) {
    val active = remember(items) { items.filter { !it.deleted }.distinctBy { it.itemKey } }
    if (active.isEmpty()) return
    val cardWidth = if (isTvDevice) 144.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(Res.string.vod_watchlist_title),
            color = DialbirdWhite,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            modifier = Modifier
                .then(if (rowEntryFocusRequester != null) Modifier.focusRequester(rowEntryFocusRequester) else Modifier)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = if (isTvDevice) 10.dp else 4.dp),
        ) {
            items(active, key = { "wl_${it.itemKey}" }, contentType = { "watchlist" }) { entry ->
                val focusKey = "wl:${entry.itemKey}"
                VodPosterCardBase(
                    title = entry.title,
                    subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                    rating = "",
                    posterUrl = rememberWatchlistPoster(entry, state),
                    imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader else imageLoader,
                    retryGeneration = retryGeneration,
                    progressFraction = 0f,
                    isInWatchlist = true,
                    onToggleWatchlist = { onToggleWatchlist(entry) },
                    isJellyfinArtwork = entry.sourceId == "jellyfin",
                    modifier = Modifier.width(cardWidth).focusRequester(focusRestore.rememberRequester(focusKey))
                        .focusProperties { up = upFocus ?: FocusRequester.Default },
                    onClick = {
                        focusRestore.mark(focusKey)
                        onOpenItem(entry)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodWatchlistAndContinueBody(
    continueWatching: List<UnifiedContinueWatchingItem>,
    watchlist: List<VodWatchlistItem>,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int,
    entryFocusRequester: FocusRequester,
    upFocusRequester: FocusRequester,
    state: MainUiState,
    upFocusResolver: (() -> FocusRequester?)? = null,
    onOpenContinueWatching: (UnifiedContinueWatchingItem) -> Unit,
    onOpenWatchlistItem: (VodWatchlistItem) -> Unit,
    onRemoveWatchlistItem: (VodWatchlistItem) -> Unit,
) {
    val uniqueContinue = remember(continueWatching) { continueWatching.distinctBy { it.source to it.key } }
    val uniqueWatchlist = remember(watchlist) { watchlist.distinctBy { it.itemKey } }
    val listState = rememberLazyListState()
    val rowRequesters = rememberTvFocusRestoreScope()
    var pendingRemoval by remember { mutableStateOf<Pair<String, Int>?>(null) }

    LaunchedEffect(pendingRemoval, uniqueWatchlist, uniqueContinue, state.isTvDevice) {
        val (removedKey, removedIdx) = pendingRemoval ?: return@LaunchedEffect
        if (!state.isTvDevice || uniqueWatchlist.any { it.itemKey == removedKey }) return@LaunchedEffect
        rowRequesters.evict("wl_rm_$removedKey")
        val fallback = upFocusResolver?.invoke() ?: upFocusRequester
        if (uniqueWatchlist.isNotEmpty()) {
            val nextIdx = removedIdx.coerceAtMost(uniqueWatchlist.lastIndex)
            val target = rowRequesters.rememberRequester("wl_rm_${uniqueWatchlist[nextIdx].itemKey}")
            withFrameNanos { }
            if (!target.requestFocusSafely()) {
                val continueOffset = if (uniqueContinue.isNotEmpty()) uniqueContinue.size + 1 else 0
                listState.scrollToItem(continueOffset + 1 + nextIdx)
                withFrameNanos { }
                if (!target.requestFocusSafely()) fallback.requestFocusSafely()
            }
        } else if (uniqueContinue.isNotEmpty()) {
            val last = uniqueContinue.last()
            val target = rowRequesters.rememberRequester("cw_${last.source}:${last.key}")
            withFrameNanos { }
            if (!target.requestFocusSafely()) {
                listState.scrollToItem(uniqueContinue.size)
                withFrameNanos { }
                if (!target.requestFocusSafely()) fallback.requestFocusSafely()
            }
        } else {
            withFrameNanos { }
            fallback.requestFocusSafely()
        }
        pendingRemoval = null
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(entryFocusRequester)
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = if (state.isTvDevice) 72.dp else 24.dp),
    ) {
        if (uniqueContinue.isNotEmpty()) {
            item(key = "wl_tab_continue") {
                Text(
                    text = stringResource(Res.string.vod_continue_watching),
                    color = DialbirdWhite,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            itemsIndexed(uniqueContinue, key = { _, it -> "wl_cw_${it.source}:${it.key}" }, contentType = { _, _ -> "resume" }) { idx, item ->
                DialbirdDoubleRingCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(rowRequesters.rememberRequester("cw_${item.source}:${item.key}"))
                        .let { mod ->
                            if (idx == 0) mod.focusProperties { up = upFocusResolver?.invoke() ?: upFocusRequester } else mod
                        },
                    onClick = { onOpenContinueWatching(item) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.title,
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.subtitle.isNotBlank()) {
                                Text(
                                    text = item.subtitle,
                                    color = DialbirdTextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        DialbirdMetadataTag(
                            stringResource(Res.string.common_percent_value, item.completionPercent),
                            DialbirdLiveGreen,
                        )
                    }
                }
            }
        }
        if (uniqueWatchlist.isNotEmpty()) {
            item(key = "wl_tab_watchlist") {
                Text(
                    text = stringResource(Res.string.vod_watchlist_title),
                    color = DialbirdWhite,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            itemsIndexed(uniqueWatchlist, key = { _, it -> "wl_item_${it.itemKey}" }, contentType = { _, _ -> "watchlist" }) { idx, entry ->
                val itemLoader = if (entry.sourceId == "jellyfin") jfImageLoader else imageLoader
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdDoubleRingCard(
                        modifier = Modifier.weight(1f).let { mod ->
                            if (uniqueContinue.isEmpty() && idx == 0) mod.focusProperties { up = upFocusResolver?.invoke() ?: upFocusRequester } else mod
                        },
                        onClick = { onOpenWatchlistItem(entry) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (entry.posterUrl.isNotBlank()) {
                                VodPosterArtwork(
                                    title = entry.title,
                                    posterUrl = rememberWatchlistPoster(entry, state),
                                    imageLoader = itemLoader,
                                    retryGeneration = retryGeneration,
                                    decodeWidthPx = 96,
                                    decodeHeightPx = 144,
                                    cacheKey = null,
                                    isJellyfinArtwork = entry.sourceId == "jellyfin",
                                    modifier = Modifier
                                        .width(36.dp)
                                        .height(54.dp)
                                        .clip(VodHeroPosterShape),
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = entry.title,
                                    color = DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val kindLabel = DialbirdStringMappers.localizedWatchlistKind(entry.itemKind)
                                val sub = listOf(entry.year, kindLabel).filter { it.isNotBlank() }.joinToString(" · ")
                                if (sub.isNotBlank()) {
                                    Text(
                                        text = sub,
                                        color = DialbirdTextMuted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            DialbirdMetadataTag(stringResource(Res.string.common_watch), DialbirdGold)
                        }
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_watchlist_remove),
                        accentTint = DialbirdRose,
                        focusRequester = rowRequesters.rememberRequester("wl_rm_${entry.itemKey}"),
                        modifier = Modifier.focusProperties {
                            if (uniqueContinue.isEmpty() && idx == 0) up = upFocusResolver?.invoke() ?: upFocusRequester
                        },
                        onClick = {
                            if (state.isTvDevice) pendingRemoval = entry.itemKey to idx
                            onRemoveWatchlistItem(entry)
                        },
                    )
                }
            }
        }
    }
}
