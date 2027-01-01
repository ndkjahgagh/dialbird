package com.dialbird.app.family

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.KeyEvent as AndroidKey
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dialbird.app.R
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.applyApi34SurfaceLifecycle
import com.dialbird.app.ui.theme.TabularTextStyle
import java.io.FileInputStream
import java.text.NumberFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

internal fun familyPlaybackProgress(positionMs: Int, durationMs: Int): Float =
    if (durationMs <= 0) 0f else positionMs.coerceIn(0, durationMs).toFloat() / durationMs

@Composable
internal fun FamilyPlayer(clip: FamilyClip, onClose: () -> Unit) {
    BackHandler { onClose() }
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember(clip, context) { OfflinePlayback(context, clip) }
    var controlsVisible by remember(player) { mutableStateOf(true) }
    var activity by remember(player) { mutableIntStateOf(0) }
    val timeout = com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs(6_000)
    val focus = initialLibraryFocus(player.failed to controlsVisible)
    LaunchedEffect(player, activity, player.playing, timeout) {
        controlsVisible = true
        if (player.playing) {
            delay(timeout)
            controlsVisible = false
        }
    }
    // The controls use the family canvas. Hidden controls leave black video
    // behind both transparent bars, even on a phone using the light theme.
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.context as? android.app.Activity)?.window
    val bars = remember(window, view) { window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) } }
    LaunchedEffect(bars, controlsVisible, palette.isDark) {
        bars?.isAppearanceLightStatusBars = controlsVisible && !palette.isDark
        bars?.isAppearanceLightNavigationBars = controlsVisible && !palette.isDark
    }
    DisposableEffect(bars, palette.isDark) {
        onDispose {
            bars?.isAppearanceLightStatusBars = !palette.isDark
            bars?.isAppearanceLightNavigationBars = !palette.isDark
        }
    }
    DisposableEffect(player, lifecycle) {
        player.bindSurface()
        lifecycle.addObserver(player)
        onDispose {
            lifecycle.removeObserver(player)
            player.unbindSurface()
        }
    }
    LaunchedEffect(player, player.playing) {
        while (player.playing) {
            delay(400)
            player.tick()
        }
    }

    Column(
        Modifier.fillMaxSize().background(Color.Black)
            .then(if (controlsVisible) Modifier.background(palette.canvas).safeDrawingPadding().padding(12.dp) else Modifier)
            .pointerInput(player) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!controlsVisible) event.changes.forEach { it.consume() }
                        activity++
                    }
                }
            }
            .onPreviewKeyEvent {
                val key = it.nativeKeyEvent
                if (key.action == AndroidKey.ACTION_DOWN) activity++
                player.handleKey(key) || (!controlsVisible && key.keyCode in setOf(
                    AndroidKey.KEYCODE_DPAD_CENTER, AndroidKey.KEYCODE_ENTER, AndroidKey.KEYCODE_DPAD_LEFT,
                    AndroidKey.KEYCODE_DPAD_RIGHT, AndroidKey.KEYCODE_DPAD_UP, AndroidKey.KEYCODE_DPAD_DOWN,
                ))
            },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.weight(1f).fillMaxWidth().background(Color.Black)
                .then(if (controlsVisible) Modifier else Modifier.focusRequester(focus).focusable()),
            contentAlignment = Alignment.Center,
        ) {
            if (player.failed) {
                Text(stringResource(R.string.family_lib_error), color = Color.White)
            } else {
                AndroidView(factory = { player.view }, modifier = Modifier.aspectRatio(player.ratio).clipToBounds())
            }
        }
        if (!controlsVisible) return@Column
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(familyTime(player.position / 1000), color = palette.textPrimary, style = TabularTextStyle, maxLines = 1)
                LinearProgressIndicator(
                    progress = { familyPlaybackProgress(player.position, player.duration) },
                    modifier = Modifier.weight(1f),
                )
                Text(familyTime(player.duration / 1000), color = palette.textPrimary, style = TabularTextStyle, maxLines = 1)
            }
        }
        val backLabel = stringResource(R.string.family_lib_back)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 380.dp || LocalDensity.current.fontScale >= 1.5f
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (compact || player.failed) {
                    DialbirdActionPill(
                        label = backLabel, maxLines = 1,
                        focusRequester = if (player.failed) focus else null, onClick = onClose,
                    )
                }
                if (!player.failed) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!compact) {
                            DialbirdActionPill(
                                label = backLabel, modifier = Modifier.weight(1f), maxLines = 1, onClick = onClose,
                            )
                        }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            FamilyTransport(player, focus, Modifier.weight(if (compact) 1f else 2.5f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FamilyTransport(player: OfflinePlayback, focus: FocusRequester, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val locale = LocalConfiguration.current.locales[0]
        val seconds = remember(locale) { NumberFormat.getIntegerInstance(locale).format(10) }
        DialbirdActionPill(
            "−$seconds", modifier = Modifier.weight(1f), maxLines = 1,
            contentDescription = stringResource(R.string.family_lib_rewind), enabled = player.ready,
        ) { player.skip(-10_000) }
        DialbirdActionPill(
            label = "",
            contentDescription = stringResource(
                when {
                    player.playing -> R.string.family_lib_pause
                    player.finished -> R.string.family_lib_replay
                    else -> R.string.family_lib_play
                },
            ),
            selected = true, modifier = Modifier.weight(1f), focusRequester = focus,
            leadingIcon = { tint ->
                when {
                    player.playing -> DialbirdPauseGlyph(tint)
                    player.finished -> DialbirdReplayGlyph(tint, 18.dp)
                    else -> DialbirdPlayGlyph(tint)
                }
            },
        ) { player.toggle() }
        DialbirdActionPill(
            "+$seconds", modifier = Modifier.weight(1f), maxLines = 1,
            contentDescription = stringResource(R.string.family_lib_forward), enabled = player.ready,
        ) { player.skip(10_000) }
    }
}

/** Main-thread ownership. Only the media worker signals the latch after detaching the surface. */
internal class FamilySurfaceHandoff {
    private var pending: CountDownLatch? = null
    val isPending get() = pending != null

    fun begin(): CountDownLatch {
        check(!isPending)
        return CountDownLatch(1).also { pending = it }
    }

    fun complete(detached: CountDownLatch): Boolean {
        if (pending !== detached || detached.count != 0L) return false
        pending = null
        return true
    }

    fun awaitDestruction(timeoutMs: Long = 500L): Boolean {
        val current = pending ?: return true
        return try {
            current.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

// This player cannot accept a URL or provider URI. The platform receives only the approved
// private file range. There are no remote routes, media links, playlists or player handoffs.
private class OfflinePlayback(context: Context, private val clip: FamilyClip) : SurfaceHolder.Callback, DefaultLifecycleObserver {
    val view = SurfaceView(context).apply {
        isFocusable = false
        applyApi34SurfaceLifecycle()
    }
    var ratio by mutableFloatStateOf(16f / 9f)
    var duration by mutableIntStateOf(clip.seconds.coerceIn(0, Int.MAX_VALUE / 1000) * 1000)
    var position by mutableIntStateOf(0)
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var finished by mutableStateOf(false)
    private var resumed = false
    private var autoStart = true
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { if (it < 0) pause() }.build()

    private val handoff = FamilySurfaceHandoff()
    private var bound = false

    fun bindSurface() {
        bound = true
        view.holder.addCallback(this)
    }

    fun unbindSurface() {
        bound = false
        resumed = false
        close()
        // Keep receiving destruction events until the worker has detached.
        if (!handoff.isPending) view.holder.removeCallback(this)
    }

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        open()
    }

    override fun onPause(owner: LifecycleOwner) {
        resumed = false
        autoStart = false
        close()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = open()

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        close()
        if (!handoff.awaitDestruction()) android.util.Log.w("FamilyPlayer", "Surface detach timed out")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null
    private var seekGeneration = 0L

    // One Looper owns all MediaPlayer calls, including construction and release.
    // A new surface never inherits callbacks or queued work from a retired player.
    private inner class Session {
        private val thread = HandlerThread("DialbirdFamilyVideo").apply { start() }
        private val worker = Handler(thread.looper)
        private val binding = Any()
        private var bindingStarted = false
        @Volatile private var closed = false
        private var media: MediaPlayer? = null

        private fun publish(block: () -> Unit) {
            main.post { if (session === this && !closed) block() }
        }

        fun prepare(surface: android.view.Surface) {
            worker.post {
                if (closed) return@post
                try {
                    val p = MediaPlayer()
                    media = p
                    p.setAudioAttributes(attributes)
                    p.setOnErrorListener { _, _, _ ->
                        publish { fail() }
                        true
                    }
                    p.setOnVideoSizeChangedListener { _, w, h ->
                        if (w > 0 && h > 0) publish { ratio = w.toFloat() / h }
                    }
                    p.setOnPreparedListener { source ->
                        if (!closed) {
                            val length = runCatching { source.duration }.getOrNull()
                            publish {
                                if (length == null) {
                                    fail()
                                } else if (resumed) {
                                    duration = length.coerceAtLeast(1)
                                    ready = true
                                    if (position > 0 || !autoStart) {
                                        // A paused replacement surface needs a decoded frame even at zero.
                                        seek(position.coerceIn(0, duration - 1))
                                    }
                                    if (autoStart) play()
                                }
                            }
                        }
                    }
                    p.setOnCompletionListener {
                        publish {
                            finished = true
                            position = duration
                            releaseFocus()
                        }
                    }
                    FileInputStream(clip.file).use { p.setDataSource(it.fd, 0L, it.channel.size()) }
                    synchronized(binding) {
                        if (closed) return@post
                        bindingStarted = true
                    }
                    p.setSurface(surface)
                    p.prepareAsync()
                } catch (_: Exception) {
                    publish { fail() }
                }
            }
        }

        fun command(block: (MediaPlayer) -> Unit) {
            worker.post {
                if (closed) return@post
                try {
                    media?.let(block)
                } catch (_: IllegalStateException) {
                    publish { fail() }
                }
            }
        }

        fun sample(generation: Long) = command { player ->
            val value = player.currentPosition
            publish {
                if (generation == seekGeneration && !finished) position = value.coerceIn(0, duration)
            }
        }

        fun retire() {
            val detachNeeded = synchronized(binding) {
                closed = true
                bindingStarted
            }
            val detached = if (detachNeeded) handoff.begin() else null
            worker.postAtFrontOfQueue {
                val p = media
                media = null
                try {
                    if (detachNeeded) runCatching { p?.setSurface(null) }
                } finally {
                    if (detached != null) {
                        detached.countDown()
                        main.post {
                            if (handoff.complete(detached)) {
                                if (bound) open() else view.holder.removeCallback(this@OfflinePlayback)
                            }
                        }
                    }
                    try {
                        p?.release()
                    } finally {
                        thread.quitSafely()
                    }
                }
            }
        }
    }

    private fun open() {
        if (session != null || handoff.isPending || !bound || !resumed || failed || !view.holder.surface.isValid) return
        val next = Session()
        session = next
        next.prepare(view.holder.surface)
    }

    private fun seek(target: Int) {
        seekGeneration++
        session?.command { it.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST) }
    }

    private fun play() {
        val active = session ?: return
        if (!resumed || !ready || playing) return
        if (audio?.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        if (finished) {
            seek(0)
            position = 0
            finished = false
        }
        active.command { it.start() }
        playing = true
        autoStart = false
        view.keepScreenOn = true
    }

    private fun releaseFocus() {
        playing = false
        view.keepScreenOn = false
        audio?.abandonAudioFocusRequest(focus)
    }

    private fun pause() {
        if (!playing) return
        session?.command { it.pause() }
        session?.sample(seekGeneration)
        releaseFocus()
    }

    fun tick() {
        if (playing) session?.sample(seekGeneration)
    }

    fun toggle() = if (playing) pause() else play()

    fun skip(by: Int) {
        if (!ready) return
        position = (position.toLong() + by).coerceIn(0L, duration - 1L).toInt()
        finished = false
        seek(position)
    }

    fun handleKey(event: AndroidKey): Boolean {
        val act = event.action == AndroidKey.ACTION_DOWN && event.repeatCount == 0
        when (event.keyCode) {
            AndroidKey.KEYCODE_MEDIA_PLAY_PAUSE -> if (act) toggle()
            AndroidKey.KEYCODE_MEDIA_PLAY -> if (act) play()
            AndroidKey.KEYCODE_MEDIA_PAUSE, AndroidKey.KEYCODE_MEDIA_STOP -> if (act) pause()
            AndroidKey.KEYCODE_MEDIA_FAST_FORWARD -> if (act) skip(10_000)
            AndroidKey.KEYCODE_MEDIA_REWIND -> if (act) skip(-10_000)
            else -> return false
        }
        return true
    }

    private fun fail() {
        failed = true
        close()
    }

    private fun close() {
        val retiring = session ?: return
        session = null
        ready = false
        releaseFocus()
        retiring.retire()
    }
}
