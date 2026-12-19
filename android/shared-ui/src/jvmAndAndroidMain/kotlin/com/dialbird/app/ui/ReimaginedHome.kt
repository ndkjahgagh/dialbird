package com.dialbird.app.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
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
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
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
import com.dialbird.app.ui.vod.jellyfinWatchlistPosterUrl
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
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
    val details: (() -> Unit)? = null,
    val activate: () -> Unit,
)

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
): HomeFeed {
    fun plexTile(media: PlexMediaItem, resume: Boolean): HomeTile {
        val episode = media.episodeCaption()
        val detail: () -> Unit = {
            store.selectOnDemandSource("plex")
            store.selectSection(NavSection.VOD_LIBRARY)
            store.openPlexItemDetail(media)
        }
        return HomeTile(
            "plex:${media.ratingKey}", episode?.title ?: media.title,
            episode?.subtitle ?: listOfNotNull(media.year?.toString(), media.editionTitle.takeIf(String::isNotBlank)).joinToString(" · "),
            media.viewOffsetMs.takeIf { media.hasResumePosition(watchedThreshold) } ?: 0L,
            media.durationMs, plex = media, details = detail,
        ) { if (resume) store.openPlexPlayback(media) else detail() }
    }

    fun jellyfinTile(media: JellyfinItem): HomeTile {
        val episode = media.seasonNumber?.let { season -> media.episodeNumber?.let { "S${season}E$it" } }
        return HomeTile(
            "jellyfin:${media.id}", media.seriesName.ifBlank { media.name },
            if (media.seriesName.isNotBlank()) listOfNotNull(episode, media.name).joinToString(" · ")
            else media.productionYear?.toString().orEmpty(),
            media.resumePositionMs, media.durationMs, jellyfin = media,
            details = {
                store.selectOnDemandSource("jellyfin")
                store.selectSection(NavSection.VOD_LIBRARY)
                store.openJellyfinDetail(media)
            },
        ) { store.openJellyfinPlayback(media) }
    }

    fun localTile(item: PlaybackProgressEntity) =
        HomeTile(item.itemKey, item.title, position = item.positionMs, duration = item.durationMs) {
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
            val tile = item.plexItem?.let { plexTile(it, true) } ?: item.jellyfinItem?.let(::jellyfinTile)
            add(tile ?: HomeTile(item.key, item.title, item.subtitle, item.positionMs, item.durationMs) {
                store.openUnifiedContinueWatchingItem(item)
            })
        }
        addAll(jf)
        if (unified.isEmpty()) addAll(progress.map(::localTile))
    }.distinctBy { it.key }
    return HomeFeed(hero, continuing, channels.map(::channelTile), recent, favorites.map(::channelTile))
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
    onEntryAttachedChanged: (Boolean) -> Unit = {},
) {
    val recordings = if (state.enabledModules.effectiveDvr) {
        state.recordings.filterNot { it.id in state.trashedRecordingIds }.take(8).map {
            HomeTile("rec:${it.id}", it.title, it.channelTitle) { store.selectSection(NavSection.RECORDINGS) }
        }
    } else emptyList()
    var first = true
    feed.hero?.let { hero ->
        first = false
        item("home_featured") {
            DisposableEffect(Unit) {
                onEntryAttachedChanged(true)
                onDispose { onEntryAttachedChanged(false) }
            }
            val nav = LocalTopNavigation.current
            HomeFeature(
                hero, state, now, imageLoader, jellyfinLoader,
                focusFor("hero").focusRequester(entryFocus).focusProperties { up = nav ?: FocusRequester.Default },
                if (canShowVod) hero.details else null,
                storeGuide = { store.selectSection(NavSection.TV_GUIDE) },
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
        item(key) {
            val palette = LocalDialbirdColors.current
            val nav = LocalTopNavigation.current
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
                                stringResource(action), false, focusFor("$key:open").widthIn(max = usable * .49f)
                                    .focusProperties { if (firstRow && nav != null) up = nav },
                                onClick = open,
                            )
                        }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = inset, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        itemsIndexed(cards, key = { _, card -> card.key }) { index, card ->
                            val firstItem = index == 0 && firstRow
                            if (firstItem) {
                                DisposableEffect(Unit) {
                                    onEntryAttachedChanged(true)
                                    onDispose { onEntryAttachedChanged(false) }
                                }
                            }
                            HomeMediaCard(
                                card, state, now, imageLoader, jellyfinLoader, width,
                                focusFor("$key:${card.key}")
                                    .then(if (firstItem) Modifier.focusRequester(entryFocus) else Modifier)
                                    .focusProperties {
                                        if (firstRow && nav != null) up = nav
                                        if (index == 0) start = FocusRequester.Cancel
                                        if (index == cards.lastIndex) end = FocusRequester.Cancel
                                    },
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
) {
    // P29: Bucket decode/transcode size to measured card/hero width (64-px steps) to cut bitmap memory on TV boxes.
    val w = with(LocalDensity.current) {
        ((targetWidthDp.roundToPx().coerceIn(if (hero) 320 else 192, if (hero) 1280 else 640) + 63) / 64) * 64
    }
    val h = (w * 9 / 16).coerceAtLeast(1)
    val (url, cache) = remember(plex, jellyfin, program?.iconUrl, state.plex.activeBaseUrl, state.plex.artworkScope,
        state.plex.artworkProfileId, state.plex.activeHomeUserUuid, state.plex.sessionRevision, state.plex.serverMachineId,
        state.jellyfin.serverUrl, state.jellyfin.sessionRevision, state.jellyfin.username, hero, w, h,
    ) {
        when {
            plex != null -> {
                val path = plex.art.ifBlank { plex.grandparentArt }.ifBlank { plex.thumb }
                PlexClient.buildImageUrl(state.plex.activeBaseUrl, path, "", w, h) to
                    PlexOwnership.artwork(state.plex, plex, path, "home:${w}x$h")
            }
            jellyfin != null && jfLoader != null -> {
                val server = state.jellyfin.serverUrl
                val art = if (jellyfin.backdropImageTag.isNotBlank()) {
                    JellyfinClient.buildItemImageUrl(
                        serverUrl = server, itemId = jellyfin.id, imageType = "Backdrop",
                        tag = jellyfin.backdropImageTag, maxWidth = w,
                    )
                } else jellyfinWatchlistPosterUrl(server, jellyfin)
                art to "jf4:home:${server.hashCode()}:${state.jellyfin.username.hashCode()}:${state.jellyfin.sessionRevision}:${art.hashCode()}:$w"
            }
            else -> program?.iconUrl?.takeIf {
                it.isNotBlank() && '@' !in it.substringBefore('?') && StreamUrlResolver.isSafeHttpUrl(it)
            }.orEmpty() to null
        }
    }
    Box(modifier.clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (url.isNotBlank()) {
            VodPosterArtwork(
                title, url, if (jellyfin != null) jfLoader else loader, w, h, cache, Modifier.fillMaxSize(),
            )
        } else if (channel != null) {
            ChannelBadgeOrLogo(channel, size = if (hero) 96.dp else 50.dp)
        } else if (!hero) {
            Text(title.take(1), color = LocalDialbirdColors.current.textMuted, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        }
    }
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
    storeGuide: () -> Unit,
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
    val synopsis = (program?.description ?: tile.plex?.summary ?: tile.jellyfin?.overview).orEmpty()
    val nav = LocalTopNavigation.current
    val primary = stringResource(when {
        live -> Res.string.guide_watch_live
        tile.position > 0 -> Res.string.common_resume
        else -> Res.string.common_play
    })
    BoxWithConstraints(Modifier.fillMaxWidth().background(palette.canvas), contentAlignment = Alignment.CenterStart) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compact = maxWidth.value < 700 * scale
        val inset = (maxWidth * .028f - 16.dp).coerceIn(5.dp, 46.dp)
        val artHeight = if (compact) (maxWidth * .47f).coerceAtMost(265.dp) else 0.dp
        val tv = state.isTvDevice
        val minHeight = when {
            compact -> 0.dp
            tv -> (maxWidth * .242f).coerceIn(196.dp, 465.dp)
            else -> (maxWidth * .29f).coerceIn(245.dp, 508.dp)
        }
        val typeSize = (maxWidth.value * if (tv) .049f else .055f).coerceIn(32f, 92f)
        val synopsisSize = (maxWidth.value * .014f).coerceIn(15f, 23f).sp
        val scrim = listOf(palette.canvas, palette.canvas.copy(alpha = .95f), palette.canvas.copy(alpha = .76f), Color.Transparent, Color.Transparent)
        val media = if (compact) Modifier.fillMaxWidth().height(artHeight).align(Alignment.TopCenter)
            else Modifier.matchParentSize()
        val heroArtWidthDp = (if (compact) maxWidth else maxWidth * .66f).coerceAtLeast(128.dp)
        Box(media) {
            tile.artwork(
                state, program, loader, jfLoader, true,
                targetWidthDp = heroArtWidthDp,
                modifier = Modifier.align(Alignment.CenterEnd)
                    .fillMaxHeight().fillMaxWidth(if (compact) 1f else .66f).background(palette.card),
            )
            if (!compact) Box(Modifier.matchParentSize().background(Brush.horizontalGradient(if (rtl) scrim.reversed() else scrim)))
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to Color.Transparent, .65f to Color.Transparent, 1f to palette.canvas,
            )))
        }
        Column(
            Modifier.fillMaxWidth(if (compact) 1f else .51f).heightIn(min = minHeight)
                .padding(start = inset, top = artHeight + if (compact) 0.dp else 16.dp, end = inset, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 5.dp else 8.dp, Alignment.CenterVertically),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                if (details != null || live) {
                    HomeButton(
                        stringResource(if (live) Res.string.nav_tv_guide else Res.string.common_more), false,
                        Modifier.focusProperties { if (nav != null) up = nav },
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
    val shape = RoundedCornerShape(10.dp)
    val innerShape = RoundedCornerShape(7.dp)
    var focused by remember { mutableStateOf(false) }
    val ink = if (primary) palette.onAccent else palette.textPrimary
    val minHeight = if (LocalIsTvDevice.current) 40.dp else 48.dp
    // VP1-04: Never draw a detached outer focus ring on unfocused buttons (prevents dual-focus illusion).
    Row(
        modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
            .border(if (focused) 3.dp else 1.dp, if (focused) palette.focusRing else Color.Transparent, shape).padding(4.dp)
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
        if (primary) Canvas(Modifier.size(14.dp)) {
            drawPath(Path().apply {
                moveTo(0f, 0f)
                lineTo(size.width, size.height / 2)
                lineTo(0f, size.height)
                close()
            }, ink)
        }
        Text(text, color = ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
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
) {
    val palette = LocalDialbirdColors.current
    var focused by remember { mutableStateOf(false) }
    val program = tile.program(state, now)
    val duration = if (program != null) program.endEpochSec - program.startEpochSec else tile.duration
    val offset = if (program != null) now.value - program.startEpochSec else tile.position
    val progress = if (duration > 0) (offset.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val title = program?.title?.takeIf { it.isNotBlank() } ?: tile.title
    val source = when {
        tile.plex != null -> stringResource(Res.string.plex_label)
        tile.jellyfin != null -> stringResource(Res.string.jellyfin_label)
        tile.channel != null -> if (tile.title != title) tile.title else stringResource(Res.string.bucket_live_tv)
        else -> ""
    }
    val subtitle = listOf(source, tile.subtitle).filter(String::isNotBlank).joinToString(" · ")
    val isDark = palette.isDark
    val cardShape = RoundedCornerShape(9.dp)
    Column(
        modifier.width(width).onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = tile.activate),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // VP1-04: Transparent unfocused outer moat + crisp inner card border in Light mode.
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .border(if (focused) 3.dp else 1.dp, if (focused) palette.focusRing else Color.Transparent, RoundedCornerShape(12.dp))
                .padding(4.dp)
                .clip(cardShape)
                .background(palette.card)
                .then(if (!isDark) Modifier.border(1.dp, palette.cardDivider, cardShape) else Modifier),
        ) {
            tile.artwork(
                state, program, loader, jfLoader, false,
                targetWidthDp = (width - 8.dp).coerceAtLeast(64.dp),
                modifier = Modifier.matchParentSize(),
            )
            if (progress > 0f && progress < 1f) {
                val unit = if (program != null) 60L else 60_000L
                val minutes = (1L + (duration - offset - 1L) / unit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                Text(
                    stringResource(Res.string.library_minutes_left, minutes),
                    Modifier.align(Alignment.BottomEnd).padding(7.dp)
                        .background(Color.Black.copy(alpha = .78f), RoundedCornerShape(5.dp))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                )
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color.Black.copy(alpha = .58f))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(if (isDark) palette.accent else palette.focusRing))
                }
            }
        }
        Text(title, Modifier.padding(horizontal = 4.dp), color = if (focused) palette.focusRing else palette.textPrimary,
            fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, Modifier.padding(horizontal = 4.dp), color = palette.textMuted,
            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
