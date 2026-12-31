package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexOwnership
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.ui.vod.artworkTarget
import com.dialbird.app.ui.vod.buildJellyfinCacheAccountKey
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalTopNavigation
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.ui.vod.PlexHomeShelf
import com.dialbird.app.ui.vod.PlexShelfKind
import com.dialbird.app.ui.vod.VodPosterArtwork
import com.dialbird.app.ui.vod.episodeCaption
import com.dialbird.app.ui.vod.hasResumePosition
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup

import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

internal data class HomeTile(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val position: Long = 0,
    val duration: Long = 0,
    val plex: PlexMediaItem? = null,
    val jellyfin: JellyfinItem? = null,
    val channel: ChannelEntity? = null,
    val recording: Recording? = null,
    val workCopyGroup: UnifiedWorkCopyGroup? = null,
    val details: (() -> Unit)? = null,
    val activate: () -> Unit,
)

internal fun findMatchingWorkCopyGroup(
    groups: List<UnifiedWorkCopyGroup>,
    unifiedKey: String? = null,
    plexRatingKey: String? = null,
    jellyfinItemId: String? = null,
    recordingId: String? = null,
): UnifiedWorkCopyGroup? {
    if (groups.isEmpty()) return null
    return groups.firstOrNull { group ->
        group.copies.any { copy ->
            (unifiedKey != null && copy.underlyingItem?.key == unifiedKey) ||
                (plexRatingKey != null && copy.itemId == plexRatingKey) ||
                (jellyfinItemId != null && copy.itemId == jellyfinItemId) ||
                (recordingId != null && copy.itemId == recordingId)
        }
    }
}

/** Home recording cards only surface items that can open directly by ID without falling back to the full list. */
internal fun isDirectlyOpenableHomeRecording(rec: Recording): Boolean =
    rec.status == Recording.COMPLETE || rec.status == Recording.PARTIAL

internal data class HomeFeed(
    val hero: HomeTile?,
    val continuing: List<HomeTile>,
    val live: List<HomeTile>,
    val recent: List<HomeTile>,
    val favorites: List<HomeTile>,
)

/** A hub can omit media details. Only an explicit negative should block an otherwise valid resume. */
internal fun PlexMediaItem.availableForHomeResume(): Boolean =
    primaryPart?.let { it.exists && it.accessible } != false

/** Inputs are already account- and policy-filtered by WatchNowHomeScreen. Never query a provider here. */
internal fun buildHomeFeed(
    store: DialbirdStore,
    shelves: List<PlexHomeShelf>,
    jellyfin: List<JellyfinItem>,
    unified: List<UnifiedContinueWatchingItem>,
    progress: List<PlaybackProgressEntity>,
    localResume: PlaybackProgressEntity?,
    featured: ChannelEntity?,
    channels: List<ChannelEntity>,
    favorites: List<ChannelEntity>,
    watchedThreshold: Int,
    isRtl: Boolean = false,
    workCopyGroups: List<UnifiedWorkCopyGroup> = emptyList(),
): HomeFeed {
    fun plexTile(media: PlexMediaItem, resume: Boolean): HomeTile {
        val episode = media.episodeCaption(isRtl = isRtl)
        val matchedGroup = if (resume) {
            findMatchingWorkCopyGroup(workCopyGroups, plexRatingKey = media.ratingKey)
        } else {
            null
        }
        val detail: () -> Unit = {
            store.selectOnDemandSource("plex")
            store.selectSection(NavSection.VOD_LIBRARY)
            store.openPlexItemDetail(media)
        }
        return HomeTile(
            "plex:${media.ratingKey}", episode?.title ?: media.title,
            episode?.subtitle ?: listOfNotNull(media.year?.toString(), media.editionTitle.takeIf(String::isNotBlank)).joinToString(" · "),
            media.viewOffsetMs.takeIf { media.hasResumePosition(watchedThreshold) } ?: 0L,
            media.durationMs, plex = media, workCopyGroup = matchedGroup, details = detail,
        ) { if (resume) store.openPlexPlayback(media) else detail() }
    }

    fun jellyfinTile(media: JellyfinItem): HomeTile {
        val episode = media.seasonNumber?.let { season ->
            media.episodeNumber?.let { LocaleFormatters.isolateLtr("S${season}E$it", isRtl) }
        }
        val matchedGroup = findMatchingWorkCopyGroup(workCopyGroups, jellyfinItemId = media.id)
        return HomeTile(
            "jellyfin:${media.id}", media.seriesName.ifBlank { media.name },
            if (media.seriesName.isNotBlank()) listOfNotNull(episode, media.name).joinToString(" · ")
            else media.productionYear?.toString().orEmpty(),
            media.resumePositionMs, media.durationMs, jellyfin = media, workCopyGroup = matchedGroup,
            details = {
                store.selectOnDemandSource("jellyfin")
                store.selectSection(NavSection.VOD_LIBRARY)
                store.openJellyfinDetail(media)
            },
        ) { store.openJellyfinPlayback(media) }
    }

    fun localTile(item: PlaybackProgressEntity) =
        HomeTile(
            item.itemKey,
            item.title,
            position = item.positionMs,
            duration = item.durationMs,
            workCopyGroup = findMatchingWorkCopyGroup(workCopyGroups, unifiedKey = item.itemKey),
        ) {
            store.openContinueWatchingItem(item)
        }

    fun channelTile(item: ChannelEntity) = HomeTile("ch:${item.channelId}", item.title, channel = item) {
        store.openChannelInSinglePlayer(item)
    }

    val plex = shelves.firstOrNull { it.kind == PlexShelfKind.CONTINUE }?.items.orEmpty()
        .filter(PlexMediaItem::availableForHomeResume)
        .map { plexTile(it, true) }
    val recent = shelves.firstOrNull { it.kind == PlexShelfKind.RECENT }?.items.orEmpty().map { plexTile(it, false) }
    val jf = jellyfin.map(::jellyfinTile)
    val hero = plex.firstOrNull() ?: jf.firstOrNull() ?: localResume?.let(::localTile) ?: featured?.let(::channelTile)
    // Keep the server's on-deck ordering, including unwatched next episodes without a local offset.
    val continuing = buildList {
        addAll(plex)
        for (item in unified) {
            if (item.plexItem?.availableForHomeResume() == false) continue
            val matchedGroup = findMatchingWorkCopyGroup(
                workCopyGroups,
                unifiedKey = item.key,
                plexRatingKey = item.plexItem?.ratingKey,
                jellyfinItemId = item.jellyfinItem?.id,
                recordingId = item.recording?.id,
            )
            val tile = item.plexItem?.let { plexTile(it, true) }
                ?: item.jellyfinItem?.let(::jellyfinTile)
                ?: HomeTile(
                    item.key,
                    item.title,
                    item.subtitle,
                    item.positionMs,
                    item.durationMs,
                    recording = item.recording,
                    workCopyGroup = matchedGroup,
                ) {
                    store.openUnifiedContinueWatchingItem(item)
                }
            add(if (tile.workCopyGroup == null && matchedGroup != null) tile.copy(workCopyGroup = matchedGroup) else tile)
        }
        addAll(jf)
        if (unified.isEmpty()) addAll(progress.map(::localTile))
        val representedGroupKeys = mapNotNullTo(HashSet()) { it.workCopyGroup?.workGroupKey }
        for (group in workCopyGroups) {
            if (group.workGroupKey !in representedGroupKeys) {
                val primary = group.primaryCopy
                add(
                    HomeTile(
                        key = "work:${group.workGroupKey}",
                        title = group.title,
                        subtitle = group.editionLabel,
                        position = primary.resumePositionMs,
                        duration = primary.durationMs,
                        workCopyGroup = group,
                    ) {
                        store.openUnifiedContinueWatchingCopy(primary, startOver = false)
                    },
                )
            }
        }
    }.distinctBy { it.key }
    return HomeFeed(hero, continuing, channels.map(::channelTile), recent, favorites.map(::channelTile))
}

internal fun useCompactHomeFeature(width: Dp, fontScale: Float, tv: Boolean): Boolean =
    if (tv) width < 600.dp else width < 700.dp * fontScale.coerceAtLeast(1f)

@Composable
private fun BindHomeEntry(entry: FocusRequester, attachment: (Any, Boolean) -> Unit) {
    // Lazy items can coexist for a frame while the first shelf gives way to a loaded hero.
    DisposableEffect(entry, attachment) {
        val token = Any()
        attachment(token, true)
        onDispose { attachment(token, false) }
    }
}

internal fun LazyListScope.reimaginedHomeItems(
    feed: HomeFeed,
    state: MainUiState,
    store: DialbirdStore,
    now: State<Long>,
    imageLoader: ImageLoader,
    jellyfinLoader: ImageLoader?,
    entryFocus: FocusRequester,
    focusFor: (String) -> Modifier,
    canShowVod: Boolean,
    onEntryAttachedChanged: (Any, Boolean) -> Unit,
    resumeHandoffFocus: FocusRequester? = null,
    topRecordings: List<Recording>? = null,
    onOpenCopyChooser: ((UnifiedWorkCopyGroup) -> Unit)? = null,
) {
    val recordings = if (state.enabledModules.effectiveDvr) {
        val sourceRecordings = topRecordings ?: state.recordings
            .filterNot { it.id in state.trashedRecordingIds }
            .filter(::isDirectlyOpenableHomeRecording)
            .take(8)
        sourceRecordings.map { rec ->
            HomeTile("rec:${rec.id}", rec.title, rec.channelTitle, recording = rec) {
                store.playback.openRecording(rec.id)
            }
        }
    } else emptyList()
    var first = true
    feed.hero?.let { hero ->
        first = false
        item("home_featured", contentType = "home_hero") {
            BindHomeEntry(entryFocus, onEntryAttachedChanged)
            val nav = LocalTopNavigation.current
            val upTarget = resumeHandoffFocus ?: nav
            HomeFeature(
                hero, state, now, imageLoader, jellyfinLoader,
                focusFor("hero").focusRequester(entryFocus).focusProperties { up = upTarget ?: FocusRequester.Default },
                if (canShowVod) hero.details else null,
                secondaryModifier = focusFor("hero_secondary"),
                storeGuide = { store.selectSection(NavSection.TV_GUIDE) },
                upFocusTarget = upTarget,
                onOpenCopyChooser = onOpenCopyChooser,
            )
        }
    }
    fun row(
        key: String,
        headingRes: StringResource,
        cards: List<HomeTile>,
        action: StringResource?,
        open: () -> Unit,
    ) {
        if (cards.isEmpty()) return
        val firstRow = first
        first = false
        item(key, contentType = "home_row") {
            val palette = LocalDialbirdColors.current
            val nav = LocalTopNavigation.current
            val upTarget = resumeHandoffFocus ?: nav
            val firstAction = if (firstRow && action != null) remember(key) { FocusRequester() } else null
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                val inset = (maxWidth * .028f - 16.dp).coerceIn(5.dp, 46.dp)
                val gap = (maxWidth * .012f).coerceIn(9.dp, 22.dp)
                val usable = maxWidth - inset * 2
                val headingSize = (maxWidth.value * .019f).coerceIn(20f, 34f).sp
                val minimum = if (state.isTvDevice) 154f else 184f
                val count = ((usable + gap).value / (minimum * scale + gap.value)).toInt().coerceIn(1, 5)
                val width = if (count == 1) usable * .78f else (usable - gap * (count - 1)) / count
                Column {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = inset).heightIn(min = 46.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(headingRes), Modifier.weight(1f).semantics { heading() },
                            color = palette.textPrimary, fontSize = headingSize,
                            fontWeight = FontWeight.Bold,
                        )
                        if (action != null) {
                            HomeButton(
                                stringResource(if (action == Res.string.nav_all_channels && usable < 360.dp * scale) Res.string.nav_channels_short else action),
                                false, focusFor("$key:open").widthIn(max = usable * .49f)
                                    .then(if (firstAction != null) Modifier.focusRequester(firstAction) else Modifier)
                                    .focusProperties {
                                        if (firstRow && upTarget != null) up = upTarget
                                        if (firstRow) down = entryFocus
                                    },
                                onClick = open,
                            )
                        }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = inset, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        itemsIndexed(cards, key = { _, card -> card.key }, contentType = { _, _ -> "home_media_card" }) { index, card ->
                            val firstItem = index == 0 && firstRow
                            if (firstItem) BindHomeEntry(entryFocus, onEntryAttachedChanged)
                            HomeMediaCard(
                                card, state, now, imageLoader, jellyfinLoader, width,
                                focusFor("$key:${card.key}")
                                    .then(if (firstItem) Modifier.focusRequester(entryFocus) else Modifier)
                                    .focusProperties {
                                        if (firstRow) up = firstAction ?: upTarget ?: FocusRequester.Default
                                        if (index == 0 && state.isTvDevice) start = FocusRequester.Cancel
                                        if (index == cards.lastIndex) end = FocusRequester.Cancel
                                    },
                                onOpenCopyChooser = onOpenCopyChooser,
                            )
                        }
                    }
                }
            }
        }
    }
    row("resume", Res.string.vod_continue_watching, feed.continuing,
        if (canShowVod) DialbirdNavPolicy.navLabelRes(NavSection.VOD_LIBRARY, state.enabledModules) else null,
    ) { store.selectSection(NavSection.VOD_LIBRARY) }
    val liveDestination = if (state.isTvDevice) NavSection.TV_GUIDE else NavSection.ALL_CHANNELS
    // VP2-09: Avoid duplicating the Hero live channel immediately as Card #1 in On Now, and avoid
    // repeating a second "TV Guide" CTA when the Hero already shows it.
    val heroLiveKey = feed.hero?.takeIf { it.channel != null }?.key
    val liveCards = if (heroLiveKey != null && feed.live.size > 1) {
        feed.live.filterNot { it.key == heroLiveKey }
    } else {
        feed.live
    }
    val liveRowAction = if (heroLiveKey != null && liveDestination == NavSection.TV_GUIDE) {
        null
    } else {
        DialbirdNavPolicy.navLabelRes(liveDestination, state.enabledModules)
    }
    row("live", Res.string.home_on_now, liveCards, liveRowAction) {
        store.selectSection(liveDestination)
    }
    row("recent", Res.string.home_plex_recently_added, feed.recent, if (canShowVod) Res.string.home_plex_open_btn else null) {
        store.selectOnDemandSource("plex")
        store.selectSection(NavSection.VOD_LIBRARY)
    }
    row("favorites", Res.string.nav_favorites, feed.favorites, if (state.isTvDevice) null else Res.string.nav_favorites) {
        store.selectSection(NavSection.FAVORITES)
    }
    row("recordings", Res.string.home_recordings_heading, recordings, Res.string.nav_recordings) { store.selectSection(NavSection.RECORDINGS) }
}

private fun HomeTile.resolveArtworkUrlAndCache(
    state: MainUiState,
    program: EpgProgramEntity?,
    jfLoader: ImageLoader?,
    w: Int,
    h: Int,
): Pair<String, String?> = when {
    plex != null -> {
        val hideEpStill = state.hideUnstartedEpisodeSpoilers &&
            plex.type.equals("episode", ignoreCase = true) &&
            !plex.isWatched &&
            plex.viewOffsetMs <= 0L
        val path = if (hideEpStill) {
            plex.grandparentArt.ifBlank { plex.grandparentThumb }.ifBlank { plex.parentThumb }
        } else {
            plex.art.ifBlank { plex.grandparentArt }.ifBlank { plex.thumb }
        }
        PlexClient.buildImageUrl(state.plex.activeBaseUrl, path, "", w, h) to
            PlexOwnership.artwork(state.plex, plex, path, "home:${w}x$h")
    }
    jellyfin != null && jfLoader != null -> {
        val server = state.jellyfin.serverUrl
        val target = jellyfin.artworkTarget(wide = true, hideSpoilers = state.hideUnstartedEpisodeSpoilers)
        val account = buildJellyfinCacheAccountKey(state.activeProfile.id, server, state.jellyfin.username)
        target?.url(server, w).orEmpty() to target?.cacheKey("home:$account:${state.jellyfin.sessionRevision}", w)
    }
    else -> program?.iconUrl?.takeIf {
        it.isNotBlank() && '@' !in it.substringBefore('?') && StreamUrlResolver.isSafeHttpUrl(it)
    }.orEmpty() to null
}

private fun HomeTile.hasHeroVisual(state: MainUiState, program: EpgProgramEntity?, jfLoader: ImageLoader?): Boolean {
    return resolveArtworkUrlAndCache(state, program, jfLoader, 320, 180).first.isNotBlank()
}

@Composable
private fun HomeTile.program(state: MainUiState, now: State<Long>): EpgProgramEntity? {
    val programs = channel?.let { state.epgByChannelId[it.channelId] } ?: return null
    val program by remember(programs, now) { derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(programs, now.value).first } }
    return program
}

@Composable
private fun HomeTile.artwork(
    state: MainUiState,
    program: EpgProgramEntity?,
    loader: ImageLoader,
    jfLoader: ImageLoader?,
    hero: Boolean,
    targetWidthDp: Dp,
    modifier: Modifier,
    protectBottomEdge: Boolean = false,
) {
    // P29: Bucket decode/transcode size to measured card/hero width (64-px steps) to cut bitmap memory on TV boxes.
    val w = with(LocalDensity.current) {
        ((targetWidthDp.roundToPx().coerceIn(if (hero) 320 else 192, if (hero) 1280 else 640) + 63) / 64) * 64
    }
    val h = (w * 9 / 16).coerceAtLeast(1)
    val (url, cache) = remember(plex, jellyfin, program?.iconUrl, state.plex.activeBaseUrl, state.plex.artworkScope,
        state.plex.artworkProfileId, state.plex.activeHomeUserUuid, state.plex.sessionRevision, state.plex.serverMachineId,
        state.activeProfile.id, state.jellyfin.serverUrl, state.jellyfin.sessionRevision, state.jellyfin.username, jfLoader,
        state.hideUnstartedEpisodeSpoilers, hero, w, h,
    ) {
        resolveArtworkUrlAndCache(state, program, jfLoader, w, h)
    }
    Box(modifier.clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (url.isNotBlank()) {
            VodPosterArtwork(
                title, url, if (jellyfin != null) jfLoader else loader, w, h, cache, Modifier.fillMaxSize(),
            )
        } else if (channel != null) {
            val palette = LocalDialbirdColors.current
            val pillShape = RoundedCornerShape(if (hero) 20.dp else 14.dp)
            // LA-04b: Give dark monochrome station logos a subtle light-backed pill + neutral slate backing
            // on dark TV Home cards so dark ink (e.g. black KFAA 29) and white ink both stay crisp and readable.
            Box(
                modifier = Modifier
                    .padding(bottom = if (protectBottomEdge) 8.dp else 0.dp)
                    .then(
                        if (palette.isDark && channel.logoUrl.isNotBlank()) {
                            Modifier
                                .clip(pillShape)
                                .background(Color.White.copy(alpha = 0.14f))
                                .border(1.dp, Color.White.copy(alpha = 0.20f), pillShape)
                                .padding(if (hero) 10.dp else 6.dp)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                ChannelBadgeOrLogo(
                    channel = channel,
                    size = if (hero) 96.dp else 50.dp,
                    logoBackingOverride = if (palette.isDark) Color(0xFF7D899B) else null,
                )
            }
        } else if (!hero) {
            Text(takeGraphemes(title, 1), color = LocalDialbirdColors.current.textMuted, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Preserve the muted label through the last pixel of the 51% text column, including in RTL. */
internal fun homeHeroScrim(canvas: Color, rtl: Boolean): List<Color> {
    val ramp = listOf(
        canvas,
        canvas.copy(alpha = 0.95f),
        canvas.copy(alpha = 0.92f),
        canvas.copy(alpha = 0f),
        canvas.copy(alpha = 0f),
    )
    return if (rtl) ramp.reversed() else ramp
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeFeature(
    tile: HomeTile,
    state: MainUiState,
    now: State<Long>,
    loader: ImageLoader,
    jfLoader: ImageLoader?,
    modifier: Modifier,
    details: (() -> Unit)?,
    secondaryModifier: Modifier,
    storeGuide: () -> Unit,
    upFocusTarget: FocusRequester? = null,
    onOpenCopyChooser: ((UnifiedWorkCopyGroup) -> Unit)? = null,
) {
    val palette = LocalDialbirdColors.current
    val program = tile.program(state, now)
    val live = tile.channel != null
    val title = program?.title?.takeIf { it.isNotBlank() } ?: tile.title
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val meta = if (program != null) {
        val zone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
            resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
        }
        val locale = rememberActiveDialbirdLocale()
        val start = formatEpochClock(program.startEpochSec, zone, state.use24HourTime, locale)
        val end = formatEpochClock(program.endEpochSec, zone, state.use24HourTime, locale)
        val timeRange = LocaleFormatters.bidiWrap("$start – $end", rtl)
        listOf(timeRange, program.subtitle.ifBlank { program.category }).filter(String::isNotBlank).joinToString(" · ")
    } else tile.subtitle
    val hideSpoilerSynopsis = state.hideUnstartedEpisodeSpoilers && (
        (tile.plex?.let { it.type.equals("episode", true) && !it.isWatched && it.viewOffsetMs <= 0L } == true) ||
            (tile.jellyfin?.let { it.type.equals("Episode", true) && !it.played && it.resumePositionMs <= 0L } == true)
        )
    val synopsis = if (hideSpoilerSynopsis) {
        ""
    } else {
        (program?.description ?: tile.plex?.summary ?: tile.jellyfin?.overview).orEmpty()
    }
    val nav = LocalTopNavigation.current
    val primary = stringResource(when {
        live -> Res.string.guide_watch_live
        tile.position > 0 -> Res.string.common_resume
        else -> Res.string.common_play
    })
    val hasHeroVisual = remember(tile, state.plex, state.jellyfin, state.hideUnstartedEpisodeSpoilers, program?.iconUrl, jfLoader) {
        tile.hasHeroVisual(state, program, jfLoader)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().background(palette.canvas), contentAlignment = Alignment.CenterStart) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compact = useCompactHomeFeature(maxWidth, scale, state.isTvDevice)
        val inset = (maxWidth * .028f - 16.dp).coerceIn(5.dp, 46.dp)
        val artHeight = if (compact && hasHeroVisual) (maxWidth * .47f).coerceAtMost(265.dp) else 0.dp
        val tv = state.isTvDevice
        val minHeight = when {
            compact || !hasHeroVisual -> 0.dp
            tv -> (maxWidth * .242f).coerceIn(196.dp, 465.dp)
            else -> (maxWidth * .29f).coerceIn(245.dp, 508.dp)
        }
        val typeSize = (maxWidth.value * if (tv) .049f else .055f)
            .coerceIn(if (compact && !hasHeroVisual) 26f else 32f, if (hasHeroVisual) 92f else 52f)
        val synopsisSize = (maxWidth.value * .014f).coerceIn(15f, 23f).sp
        if (hasHeroVisual) {
            val media = if (compact) Modifier.fillMaxWidth().height(artHeight).align(Alignment.TopCenter)
                else Modifier.matchParentSize()
            val heroArtWidthDp = (if (compact) maxWidth else maxWidth * .66f).coerceAtLeast(128.dp)
            Box(media) {
                tile.artwork(
                    state, program, loader, jfLoader, true,
                    targetWidthDp = heroArtWidthDp,
                    modifier = Modifier.align(Alignment.CenterEnd)
                        .fillMaxHeight().fillMaxWidth(if (compact) 1f else .66f).background(palette.card),
                    protectBottomEdge = tile.channel != null,
                )
                if (!compact) {
                    val horizontal = remember(palette.canvas, rtl) {
                        Brush.horizontalGradient(homeHeroScrim(palette.canvas, rtl))
                    }
                    Box(Modifier.matchParentSize().background(horizontal))
                }
                val vertical = remember(palette.canvas) {
                    val clear = palette.canvas.copy(alpha = 0f)
                    Brush.verticalGradient(0f to clear, 0.65f to clear, 1f to palette.canvas)
                }
                Box(Modifier.matchParentSize().background(vertical))
            }
        }
        Column(
            Modifier.fillMaxWidth(if (compact || !hasHeroVisual) 1f else .51f).heightIn(min = minHeight)
                .padding(start = inset, top = artHeight + if (compact) 0.dp else 16.dp, end = inset, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 5.dp else 8.dp, Alignment.CenterVertically),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hasHeroVisual && tile.channel != null) {
                    ChannelBadgeOrLogo(tile.channel, size = if (compact) 34.dp else 44.dp)
                }
                if (live) Text(
                    stringResource(Res.string.common_live),
                    Modifier.background(palette.liveGreen, RoundedCornerShape(4.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    color = palette.onAccent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    tile.channel?.title?.takeIf { it != title } ?: stringResource(when {
                        live -> Res.string.bucket_live_tv
                        tile.plex != null -> Res.string.plex_label
                        tile.jellyfin != null -> Res.string.jellyfin_label
                        else -> Res.string.vod_continue_watching
                    }),
                    color = palette.textMuted, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                title, Modifier.semantics { heading() }, color = palette.textPrimary, fontSize = typeSize.sp,
                lineHeight = (typeSize * 1.08f).sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotBlank()) Text(meta, color = palette.textPrimary, fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!hasHeroVisual && program != null && tile.channel != null) {
                HomeMediaCardProgressBar(program, 0L, 0L, now, Modifier.widthIn(max = 420.dp))
                val schedule = state.epgByChannelId[tile.channel.channelId].orEmpty()
                val next = remember(program, schedule) { schedule.firstOrNull { it.startEpochSec >= program.endEpochSec } }
                if (next != null) Text(
                    stringResource(Res.string.vod_next_up_badge) + "  ·  " + next.title,
                    color = palette.textMuted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (synopsis.isNotBlank() && scale < 1.45f) Text(
                synopsis, color = palette.textPrimary, fontSize = synopsisSize,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                modifier = Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HomeButton(primary, true, modifier, tile.activate)
                val workGroup = tile.workCopyGroup
                val multiCopyGroup = workGroup?.takeIf { it.hasMultipleCopies }
                if (multiCopyGroup != null && onOpenCopyChooser != null) {
                    val secondaryUp = upFocusTarget ?: nav
                    HomeButton(
                        "${stringResource(Res.string.work_copies_choose_btn)} (${stringResource(Res.string.work_copies_badge_count, multiCopyGroup.copies.size)})",
                        false,
                        Modifier.focusProperties { if (secondaryUp != null) up = secondaryUp },
                    ) { onOpenCopyChooser(multiCopyGroup) }
                } else if (workGroup != null && state.unifiedWorkCopyGroups.size > 1 && onOpenCopyChooser != null) {
                    val secondaryUp = upFocusTarget ?: nav
                    HomeButton(
                        stringResource(Res.string.work_copies_link_another_btn),
                        false,
                        Modifier.focusProperties { if (secondaryUp != null) up = secondaryUp },
                    ) { onOpenCopyChooser(workGroup) }
                }
                if (details != null || live) {
                    val secondaryUp = upFocusTarget ?: nav
                    HomeButton(
                        stringResource(if (live) Res.string.nav_tv_guide else Res.string.common_more), false,
                        secondaryModifier.focusProperties { if (secondaryUp != null) up = secondaryUp },
                    ) { if (live) storeGuide() else details?.invoke() }
                }
            }
        }
    }
}

@Composable
private fun HomeButton(text: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val palette = LocalDialbirdColors.current
    val isDark = palette.isDark
    val shape = RoundedCornerShape(CinemaTokens.RadiusControl)
    val innerShape = RoundedCornerShape(7.dp)
    var focused by remember { mutableStateOf(false) }
    val ink = if (primary) palette.onAccent else palette.textPrimary
    val minHeight = if (LocalIsTvDevice.current) 40.dp else 48.dp
    // VP1-04: Never draw a detached outer focus ring on unfocused buttons (prevents dual-focus illusion).
    Row(
        modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
            .border(if (focused) CinemaTokens.FocusWidthHero else CinemaTokens.BorderWidthHairline, if (focused) palette.focusRing else Color.Transparent, shape).padding(CinemaTokens.FocusGapHome)
            .clip(innerShape)
            .background(if (primary) palette.accent else palette.card)
            .then(
                if (!primary) {
                    Modifier.border(
                        1.dp,
                        if (isDark) palette.textMuted.copy(alpha = 0.28f) else palette.cardDivider,
                        innerShape,
                    )
                } else {
                    Modifier
                },
            )
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = minHeight)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (primary) {
            Spacer(
                Modifier.size(14.dp).drawWithCache {
                    val triangle = Path().apply {
                        moveTo(0f, 0f)
                        lineTo(size.width, size.height / 2)
                        lineTo(0f, size.height)
                        close()
                    }
                    onDrawBehind { drawPath(triangle, ink) }
                },
            )
        }
        Text(
            text = text,
            color = ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun computeHomeMediaProgress(
    program: EpgProgramEntity?,
    position: Long,
    duration: Long,
    nowSec: Long,
): Float {
    val total = if (program != null) program.endEpochSec - program.startEpochSec else duration
    if (total <= 0L) return 0f
    val offset = if (program != null) nowSec - program.startEpochSec else position
    return (offset.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

private fun computeHomeMediaMinutesLeft(
    program: EpgProgramEntity?,
    position: Long,
    duration: Long,
    nowSec: Long,
): Int? {
    val total = if (program != null) program.endEpochSec - program.startEpochSec else duration
    if (total <= 0L) return null
    val offset = if (program != null) nowSec - program.startEpochSec else position
    val progress = (offset.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    if (progress <= 0f || progress >= 1f) return null
    val unit = if (program != null) 60L else 60_000L
    return (1L + (total - offset - 1L) / unit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

@Composable
private fun HomeMediaCardProgressBar(
    program: EpgProgramEntity?,
    position: Long,
    duration: Long,
    now: State<Long>,
    modifier: Modifier = Modifier,
) {
    // AND-PERF-3: Read now.value only in draw/semantics phases so 30s clock ticks never recompose HomeMediaCard.
    Box(
        modifier
            .fillMaxWidth()
            .height(4.dp)
            .semantics {
                val progress = computeHomeMediaProgress(program, position, duration, now.value)
                if (progress > 0f && progress < 1f) {
                    progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                }
            }
            .drawBehind {
                drawRect(color = CinemaGlassDarkPalette.overlayCard)
                val progress = computeHomeMediaProgress(program, position, duration, now.value)
                if (progress > 0f) {
                    drawRect(
                        color = CinemaGlassDarkPalette.accent,
                        size = Size(width = size.width * progress, height = size.height),
                    )
                }
            },
    )
}

@Composable
private fun HomeMediaCardSubtitle(
    baseSubtitle: String,
    program: EpgProgramEntity?,
    position: Long,
    duration: Long,
    now: State<Long>,
    color: Color,
) {
    // AND-PERF-3: Isolate minute countdown into a leaf keyed on integer minutes left.
    val minutesLeft by remember(program, position, duration, now) {
        derivedStateOf { computeHomeMediaMinutesLeft(program, position, duration, now.value) }
    }
    val minutesLeftText = minutesLeft?.let { pluralStringResource(Res.plurals.library_minutes_left, it, it) }
    val subtitle = when {
        baseSubtitle.isBlank() -> minutesLeftText.orEmpty()
        minutesLeftText.isNullOrBlank() -> baseSubtitle
        else -> "$baseSubtitle · $minutesLeftText"
    }
    Text(
        text = subtitle,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .semantics {
                if (minutesLeftText != null) stateDescription = minutesLeftText
            },
        color = color,
        fontSize = 13.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun HomeMediaCard(
    tile: HomeTile,
    state: MainUiState,
    now: State<Long>,
    loader: ImageLoader,
    jfLoader: ImageLoader?,
    width: Dp,
    modifier: Modifier,
    onOpenCopyChooser: ((UnifiedWorkCopyGroup) -> Unit)? = null,
) {
    val palette = LocalDialbirdColors.current
    var focused by remember { mutableStateOf(false) }
    val program = tile.program(state, now)
    // AND-PERF-3: Derive boolean hasProgress so 30s EPG clock ticks never recompose artwork/title/border.
    val hasProgress by remember(program, tile.position, tile.duration, now) {
        derivedStateOf {
            val progress = computeHomeMediaProgress(program, tile.position, tile.duration, now.value)
            progress > 0f && progress < 1f
        }
    }
    val title = program?.title?.takeIf { it.isNotBlank() } ?: tile.title
    val source = when {
        tile.recording != null -> stringResource(DialbirdStringMappers.recordingStatusLabelRes(tile.recording))
        tile.plex != null -> stringResource(Res.string.plex_label)
        tile.jellyfin != null -> stringResource(Res.string.jellyfin_label)
        tile.channel != null -> if (tile.title != title) tile.title else stringResource(Res.string.bucket_live_tv)
        else -> ""
    }
    val baseSubtitle = listOf(source, tile.subtitle)
        .filter(String::isNotBlank)
        .joinToString(" · ")
    val isDark = palette.isDark
    val cardShape = RoundedCornerShape(CinemaTokens.RadiusHeaderTab)
    Column(
        modifier.width(width).onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(
                topStart = CinemaTokens.RadiusCard,
                topEnd = CinemaTokens.RadiusCard,
                bottomStart = 4.dp,
                bottomEnd = 4.dp,
            ))
            .clickable(role = Role.Button, onClick = tile.activate),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // VP1-04: Transparent unfocused outer moat + crisp inner card border in Light mode.
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .border(if (focused) CinemaTokens.FocusWidthHero else CinemaTokens.BorderWidthHairline, if (focused) palette.focusRing else Color.Transparent, RoundedCornerShape(CinemaTokens.RadiusCard))
                .padding(CinemaTokens.FocusGapHome)
                .clip(cardShape)
                .background(palette.card)
                .then(if (!isDark) Modifier.border(CinemaTokens.BorderWidthHairline, palette.cardDivider, cardShape) else Modifier),
        ) {
            tile.artwork(
                state, program, loader, jfLoader, false,
                targetWidthDp = (width - 8.dp).coerceAtLeast(64.dp),
                modifier = Modifier.matchParentSize(),
                protectBottomEdge = hasProgress && tile.channel != null,
            )
            val multiCopyGroup = tile.workCopyGroup?.takeIf { it.hasMultipleCopies }
            if (multiCopyGroup != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(CinemaGlassDarkPalette.overlayPanel.copy(alpha = 0.92f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    DialbirdMetadataTag(
                        text = stringResource(Res.string.work_copies_badge_count, multiCopyGroup.copies.size),
                        tint = DialbirdGold,
                    )
                }
            }
            // H02 / H04: Fixed dark track + overlay teal in both modes (10.43:1+ on dark art plate),
            // LTR direction matching VOD progress bars, and minutes-left shown once in the subtitle instead of over the logo.
            if (hasProgress) {
                HomeMediaCardProgressBar(
                    program = program,
                    position = tile.position,
                    duration = tile.duration,
                    now = now,
                    modifier = Modifier.align(Alignment.BottomStart),
                )
            }
        }
        Text(title, Modifier.padding(horizontal = 4.dp), color = if (focused) palette.focusRing else palette.textPrimary,
            fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        HomeMediaCardSubtitle(
            baseSubtitle = baseSubtitle,
            program = program,
            position = tile.position,
            duration = tile.duration,
            now = now,
            color = palette.textMuted,
        )
        val cardWorkGroup = tile.workCopyGroup
        val chooserGroup = cardWorkGroup?.takeIf { it.hasMultipleCopies }
        if (chooserGroup != null && onOpenCopyChooser != null) {
            DialbirdActionPill(
                label = stringResource(Res.string.work_copies_choose_btn),
                accentTint = DialbirdGold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                onClick = { onOpenCopyChooser(chooserGroup) },
            )
        } else if (cardWorkGroup != null && state.unifiedWorkCopyGroups.size > 1 && onOpenCopyChooser != null) {
            DialbirdActionPill(
                label = stringResource(Res.string.work_copies_link_another_btn),
                accentTint = DialbirdAccentText,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                onClick = { onOpenCopyChooser(cardWorkGroup) },
            )
        }
    }
}
