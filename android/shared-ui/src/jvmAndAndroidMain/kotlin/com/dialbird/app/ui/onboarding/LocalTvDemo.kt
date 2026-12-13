package com.dialbird.app.ui.onboarding

import com.dialbird.app.ui.theme.PlayBird
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
import org.jetbrains.compose.resources.stringResource

private enum class DemoPage { SETUP, GUIDE, WATCH }

@Composable
internal fun LocalTvDemo(onExit: () -> Unit) {
    var page by remember { mutableStateOf(DemoPage.SETUP) }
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
        withFrameNanos { }
        focus.requestFocusSafely()
    }

    Box(
        Modifier.fillMaxSize().background(DialbirdObsidian).safeDrawingPadding().padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (page == DemoPage.WATCH) {
            DemoPlayback(focus, onBack = { page = DemoPage.GUIDE })
            return@Box
        }
        val setup = page == DemoPage.SETUP
        Column(
            Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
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
            Column(
                Modifier.fillMaxWidth().background(DialbirdCardSurface, RoundedCornerShape(18.dp)).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(if (setup) Res.string.demo_source else Res.string.demo_channel),
                    color = DialbirdAccentText,
                    fontWeight = FontWeight.SemiBold,
                )
                if (setup) {
                    Text(stringResource(Res.string.demo_channel), color = DialbirdWhite)
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(Res.string.common_now), color = DialbirdLiveGreen)
                            Text(stringResource(Res.string.demo_clip), color = DialbirdWhite, fontWeight = FontWeight.Bold)
                            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                            Text(LocaleFormatters.formatDuration(15_000L, isRtl = isRtl), color = DialbirdTextMuted)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(Res.string.player_next_program), color = DialbirdTextMuted)
                            Text(stringResource(Res.string.demo_clip), color = DialbirdWhite)
                            Text(stringResource(Res.string.common_replay), color = DialbirdTextMuted)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                DialbirdActionPill(stringResource(Res.string.common_close), onClick = onExit)
                DialbirdActionPill(
                    stringResource(if (setup) Res.string.nav_tv_guide else Res.string.common_play),
                    selected = true, focusRequester = focus,
                    modifier = Modifier.weight(1f, fill = false),
                ) { page = if (setup) DemoPage.GUIDE else DemoPage.WATCH }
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
            runDemoClip(platform, checkNotNull(factory)) { player = it }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } finally {
            player = null
        }
    }
    val active = player
    val state = active?.state?.collectAsStateMultiplatform()?.value
    val error = failed || state?.hasError == true
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                error -> Text(stringResource(Res.string.demo_error), color = Color.White)
                active == null -> Text(stringResource(Res.string.common_loading), color = Color.White)
                else -> PlatformSavedVideoSurface(active, Modifier.fillMaxSize())
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(Res.string.demo_clip), color = DialbirdWhite,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            DialbirdActionPill(stringResource(Res.string.common_back), focusRequester = focus, onClick = onBack)
            if (active != null && state != null && !error) {
                val action = when {
                    state.isEnded -> Res.string.common_replay
                    state.isPlaying -> Res.string.common_pause
                    else -> Res.string.common_play
                }
                DialbirdActionPill(stringResource(action), selected = true) {
                    when {
                        state.isEnded -> { active.seekTo(0, 0L); active.prepareAndPlay() }
                        state.isPlaying -> active.pause()
                        else -> active.play()
                    }
                }
            }
        }
    }
}

// This dedicated player never opens a channel or goes through history, DVR or sync.
internal suspend fun runDemoClip(
    platform: PlatformUiBridge,
    factory: SavedRecordingPlayerFactory,
    readSample: suspend () -> ByteArray = { Res.readBytes("files/dialbird-demo.mp4") },
    bind: (PlatformSavedRecordingPlayer) -> Unit,
) {
    var clip: File? = null
    var player: PlatformSavedRecordingPlayer? = null
    try {
        val uri = withContext(Dispatchers.IO) {
            val bytes = readSample()
            val file = checkNotNull(platform.createDemoClipFile())
            clip = file
            file.writeBytes(bytes)
            file.toURI().toASCIIString()
        }
        val local = factory.create(null, "", "", { false }, emptyMap(), null)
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
