package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.NavSection
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.*
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

private enum class DemoPage { SETUP, GUIDE, WATCH }
private const val DemoAspectRatio = 16f / 9f
private const val DemoDurationMs = 15_000L

/** Standalone local library for the family screen, with no channel or account setup. */
@Composable
fun FamilyDemo(onExit: () -> Unit) {
    LocalTvDemo(onExit)
}

@Composable
internal fun LocalTvDemo(onExit: () -> Unit) {
    var page by remember { mutableStateOf(DemoPage.SETUP) }
    // Retain each screen's position while watching. In a narrow large-text
    // window, Back must bring Play back into view where the user left it.
    val setupScroll = rememberScrollState()
    val guideScroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    fun back() {
        when (page) {
            DemoPage.SETUP -> onExit()
            DemoPage.GUIDE -> page = DemoPage.SETUP
            DemoPage.WATCH -> page = DemoPage.GUIDE
        }
    }
    PlatformBackHandler(enabled = true) { back() }
    LaunchedEffect(page) {
        if (page == DemoPage.WATCH) return@LaunchedEffect
        withFrameNanos { }
        focus.requestFocusSafely()
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(DialbirdObsidian).safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        val tv = LocalIsTvDevice.current
        val safe = Modifier.padding(
            horizontal = if (tv) maxOf(16.dp, maxWidth * 0.05f) else 16.dp,
            vertical = if (tv) maxOf(16.dp, maxHeight * 0.05f) else minOf(16.dp, maxHeight * 0.05f),
        )
        if (page == DemoPage.WATCH) {
            Box(Modifier.fillMaxSize().then(safe)) {
                DemoPlayback(focus, onBack = { page = DemoPage.GUIDE })
            }
            return@BoxWithConstraints
        }
        val setup = page == DemoPage.SETUP
        Column(
            safe.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(if (setup) setupScroll else guideScroll),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayBird(Modifier.size(44.dp))
                Text(
                    stringResource(if (setup) Res.string.demo_title else Res.string.nav_tv_guide),
                    style = MaterialTheme.typography.headlineSmall,
                    color = DialbirdWhite,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(stringResource(if (setup) Res.string.demo_info else Res.string.demo_summary), color = DialbirdTextMuted)
            BoxWithConstraints(
                Modifier.fillMaxWidth().clip(DialbirdShapeCard)
                    .background(DialbirdCardSurface).border(1.dp, DialbirdCardDivider, DialbirdShapeCard),
            ) {
                if (maxWidth >= 560.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DemoPoster(Modifier.fillMaxWidth(0.38f).aspectRatio(DemoAspectRatio))
                        DemoListing(setup, Modifier.weight(1f))
                    }
                } else {
                    val posterHeight = minOf(maxWidth / DemoAspectRatio, 186.dp)
                    Column {
                        DemoPoster(Modifier.fillMaxWidth().height(posterHeight))
                        DemoListing(setup, Modifier.fillMaxWidth())
                    }
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_close), onClick = onExit)
                DialbirdActionPill(
                    stringResource(if (setup) Res.string.nav_tv_guide else Res.string.common_play),
                    selected = true, focusRequester = focus,
                    leadingIcon = { tint ->
                        if (setup) DialbirdSectionIcon(NavSection.TV_GUIDE, tint, 16.dp)
                        else DialbirdPlayGlyph(tint, 14.dp)
                    },
                ) { page = if (setup) DemoPage.GUIDE else DemoPage.WATCH }
            }
        }
    }
}

@Composable
private fun DemoPoster(modifier: Modifier) {
    Image(
        painter = painterResource(Res.drawable.dialbird_demo),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier,
    )
}

@Composable
private fun DemoListing(setup: Boolean, modifier: Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(if (setup) Res.string.demo_source else Res.string.demo_channel),
            color = DialbirdAccentText,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        if (setup) {
            Text(
                stringResource(Res.string.demo_channel),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = DialbirdWhite,
            )
        } else {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(Res.string.common_now), color = DialbirdLiveGreen, style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(Res.string.demo_clip), color = DialbirdWhite, fontWeight = FontWeight.Bold)
                    Text(LocaleFormatters.formatDuration(DemoDurationMs, isRtl), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 12.sp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(Res.string.player_next_program), color = DialbirdTextMuted, style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(Res.string.demo_clip), color = DialbirdWhite)
                    Text(stringResource(Res.string.common_replay), color = DialbirdTextMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun DemoPlayback(focus: FocusRequester, onBack: () -> Unit) {
    val platform = LocalDialbirdPlatformUi.current
    val factory = LocalSavedRecordingPlayerFactory.current
    var player by remember { mutableStateOf<PlatformSavedRecordingPlayer?>(null) }
    var failed by remember { mutableStateOf(false) }
    PlatformLifecycleObserver(onStop = onBack)
    PlatformRepeatWhileStarted(platform, factory) {
        try {
            runDemoClip(platform, factory) { player = it }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } finally {
            player = null
        }
    }
    DemoPlaybackFrame(player, failed, focus, onBack)
}

private val SavedRecordingPlaybackState?.demoDuration: Long
    get() = this?.durationMs?.takeIf { it > 0L } ?: DemoDurationMs

private val SavedRecordingPlaybackState?.demoPosition: Long
    get() = if (this?.isEnded == true) demoDuration else (this?.currentPositionMs ?: 0L).coerceIn(0L, demoDuration)

@Composable
internal fun DemoPlaybackFrame(
    active: PlatformSavedRecordingPlayer?,
    failed: Boolean,
    focus: FocusRequester,
    onBack: () -> Unit,
) {
    val ticker = active?.state?.collectAsStateMultiplatform()
    // Position ticks only redraw the progress bar. The caption changes once per
    // second and the transport only needs a new label on a playback transition.
    val action by remember(ticker) {
        derivedStateOf(structuralEqualityPolicy()) {
            val state = ticker?.value
            when {
                state == null || state.hasError -> null
                state.isEnded -> Res.string.common_replay
                state.playWhenReady || state.isPlaying -> Res.string.common_pause
                else -> Res.string.common_play
            }
        }
    }
    val error = failed || (active != null && action == null)
    val canControl = active != null && !error
    LaunchedEffect(canControl, error) {
        if (!canControl && !error) return@LaunchedEffect
        withFrameNanos { }
        focus.requestFocusSafely()
    }
    fun setPlayback(play: Boolean? = null) {
        val state = active?.state?.value ?: return
        val playing = !state.isEnded && (state.playWhenReady || state.isPlaying)
        when {
            state.hasError || failed || play == playing -> return
            state.isEnded -> { active.seekTo(0, 0L); active.prepareAndPlay() }
            playing -> active.pause()
            else -> active.play()
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            if (!canControl || (!event.isMediaPlayPauseKey() && !event.isMediaPauseKey() && !event.isMediaPlayKey())) {
                return@onPreviewKeyEvent false
            }
            val repeat = event.dialbirdRepeatCount
            if (event.type == KeyEventType.KeyDown && repeat == 0) {
                when {
                    event.isMediaPlayKey() -> setPlayback(true)
                    event.isMediaPauseKey() -> setPlayback(false)
                    else -> setPlayback()
                }
            }
            true
        },
        contentAlignment = Alignment.Center,
    ) {
        // The weighted video receives the space left by the actual controls. Never
        // estimate the height of a translated, potentially multi-line action.
        val stackControls = maxWidth < 480.dp || (maxWidth < 640.dp && LocalDensity.current.fontScale > 1.3f)
        val playerWidth = minOf(maxWidth, maxHeight * DemoAspectRatio)
        val controlsLimit = (maxHeight * 0.45f).coerceAtLeast(56.dp)
        Column(Modifier.width(playerWidth), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.weight(1f, fill = false).aspectRatio(DemoAspectRatio).background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    error -> Text(
                        stringResource(Res.string.demo_error),
                        color = Color.White,
                        modifier = Modifier.padding(8.dp).verticalScroll(rememberScrollState())
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    active == null -> Text(stringResource(Res.string.common_loading), color = Color.White)
                    else -> PlatformSavedVideoSurface(active, Modifier.fillMaxSize())
                }
            }
            val tint = DialbirdGold
            Spacer(
                Modifier.fillMaxWidth().height(3.dp).background(DialbirdCardDivider).drawBehind {
                    if (error) return@drawBehind
                    val snapshot = ticker?.value
                    val width = size.width * (snapshot.demoPosition.toFloat() / snapshot.demoDuration)
                    // Playback progress fills left-to-right across locales to match PlayerTimeline and preview banners.
                    drawRect(tint, Offset.Zero, Size(width, size.height))
                },
            )
            Spacer(Modifier.height(7.dp))
            Column(
                Modifier.fillMaxWidth().heightIn(max = controlsLimit).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!stackControls) DemoCaption(ticker, error, Modifier.weight(1f))
                    DialbirdActionPill(
                        stringResource(Res.string.common_back),
                        focusRequester = if (error) focus else null, onClick = onBack,
                    )
                    if (canControl) {
                        action?.let { label ->
                            DialbirdActionPill(stringResource(label), selected = true, focusRequester = focus) { setPlayback() }
                        }
                    }
                }
                if (stackControls) DemoCaption(ticker, error, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun DemoCaption(ticker: State<SavedRecordingPlaybackState>?, error: Boolean, modifier: Modifier) {
    Column(modifier) {
        Text(
            stringResource(Res.string.demo_clip), color = DialbirdWhite, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (!error) {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val elapsedSeconds by remember(ticker) { derivedStateOf { ticker?.value.demoPosition / 1_000L } }
            val duration by remember(ticker) { derivedStateOf { ticker?.value.demoDuration } }
            val elapsed = remember(elapsedSeconds, isRtl) { LocaleFormatters.formatDuration(elapsedSeconds * 1_000L, isRtl) }
            val total = remember(duration, isRtl) { LocaleFormatters.formatDuration(duration, isRtl) }
            Text(
                "$elapsed / $total", color = DialbirdTextMuted, style = TabularTextStyle,
                fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// This dedicated player never opens a channel or goes through history, DVR or sync.
internal suspend fun runDemoClip(
    platform: PlatformUiBridge,
    factory: SavedRecordingPlayerFactory?,
    readSample: suspend () -> ByteArray = { Res.readBytes("files/dialbird-demo.mp4") },
    bind: (PlatformSavedRecordingPlayer) -> Unit,
) {
    var clip: File? = null
    var player: PlatformSavedRecordingPlayer? = null
    try {
        val sample = withContext(Dispatchers.IO) {
            val bytes = readSample()
            val file = checkNotNull(platform.createDemoClipFile())
            clip = file
            file.writeBytes(bytes)
            file
        }
        val uri = sample.toURI().toASCIIString()
        val local = platform.createDemoPlayer(sample, factory)
        player = local
        local.setMediaItems(listOf(uri), 0, 0L)
        local.prepareAndPlay()
        bind(local)
        awaitCancellation()
    } finally {
        runCatching { player?.release() }
        withContext(NonCancellable + Dispatchers.IO) {
            val file = clip ?: return@withContext
            // Desktop native video teardown may briefly hold a handle after release.
            repeat(5) {
                if (file.delete() || !file.exists()) return@withContext
                delay(100)
            }
        }
    }
}
