package com.dialbird.app.player

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Ordered per-slot FIFO command queue backed by an unbounded [Channel] drained by a single
 * sequential worker coroutine, eliminating out-of-order races between back-to-back commands.
 */
open class SharedMpvSlotCommandDispatcher(
    scope: CoroutineScope,
    private val mutex: Mutex = Mutex(),
    private val isClosed: () -> Boolean = { false },
    private val loggerName: String = "DialbirdPlayer",
) {
    private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val workerJob = scope.launch {
        for (task in channel) {
            if (closed.get() || isClosed()) continue
            try {
                mutex.withLock {
                    if (!closed.get() && !isClosed()) task()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Logger.getLogger(loggerName).warning("Slot command failed (" + error.javaClass.simpleName + ")")
            }
        }
    }.also { job ->
        job.invokeOnCompletion {
            closed.set(true)
            channel.cancel()
        }
    }

    fun enqueue(block: suspend () -> Unit): Boolean {
        if (closed.get() || isClosed()) return false
        return channel.trySend(block).isSuccess
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        channel.close()
        workerJob.cancel()
    }
}

/**
 * Parallel slot teardown helper with a single bounded global shutdown deadline so Multi-View
 * tiles tear down concurrently within a fixed budget instead of sequentially blocking.
 */
object SharedMpvParallelShutdown {
    const val DEFAULT_GLOBAL_SHUTDOWN_DEADLINE_MS: Long = 5_000L

    fun <T> releaseAllBounded(
        items: List<T>,
        globalDeadlineMs: Long = DEFAULT_GLOBAL_SHUTDOWN_DEADLINE_MS,
        threadNamePrefix: String = "dialbird-mpv-shutdown",
        releaseAction: (item: T, remainingBudgetMs: Long) -> Unit,
    ): Boolean {
        if (items.isEmpty()) return true
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(globalDeadlineMs.coerceAtLeast(100L))
        val latch = CountDownLatch(items.size)
        for ((idx, item) in items.withIndex()) {
            Thread(
                {
                    try {
                        val remMs = TimeUnit.NANOSECONDS.toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))
                        releaseAction(item, remMs.coerceAtLeast(100L))
                    } finally {
                        latch.countDown()
                    }
                },
                "$threadNamePrefix-$idx",
            ).apply {
                isDaemon = true
                start()
            }
        }
        val waitMs = TimeUnit.NANOSECONDS.toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))
        return try {
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

/**
 * Shared JVM/Android `libmpv` option/property formatting, S/PDIF codec ordering, Plex stability
 * options, caption styling, stream format guessing, and engine diagnostics helpers.
 */
object SharedMpvOptions {
    /** Fast-zap FFmpeg probe bounds shared across Android, Desktop, and Apple (avoiding 5 MB / 5 s defaults). */
    const val DEFAULT_DEMUXER_PROBESIZE: String = "1048576"
    const val DEFAULT_DEMUXER_ANALYZE_DURATION: String = "1.2"

    /** Plex-validated `libmpv` audio/demuxer stability options shared across Android and Desktop. */
    val PLEX_STABILITY_OPTIONS: Map<String, String> = linkedMapOf(
        "audio-fallback-to-null" to "yes",
        "ad-lavc-downmix" to "no",
        "demuxer-mkv-probe-start-time" to "no",
        "af-defaults" to "lavrresample:o=[surround_mix_level=1]",
        "audio-swresample-o" to "surround_mix_level=1",
    )

    val COMMON_RUNTIME_NETWORK_OPTION_KEYS: List<String> = listOf(
        "user-agent",
        "referrer",
        "http-header-fields",
        "stream-lavf-o",
        "demuxer-lavf-o",
        "tls-verify",
        "tls-ca-file",
    )

    val DESKTOP_RUNTIME_NETWORK_OPTION_KEYS: List<String> = listOf(
        "user-agent",
        "referrer",
        "http-header-fields",
        "stream-lavf-o",
        "tls-verify",
        "tls-ca-file",
        "load-unsafe-playlists",
        "ordered-chapters",
    )

    /** Strips CR/LF/NUL from libmpv option values to prevent header or option injection. */
    fun sanitizeMpvOptionValue(raw: String): String =
        raw.replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()

    /** Length-prefixed (`%n%value`) mpv key/value-list value, safe for any `,`, `=`, `;` or newline inside. */
    fun encodeMpvKeyValueListValue(value: String): String =
        "%${value.encodeToByteArray().size}%$value"

    /**
     * Builds the `audio-spdif` codec list for `libmpv` HDMI bitstreaming (Android `ao_audiotrack`
     * and Desktop WASAPI Exclusive).
     *
     * CRITICAL ordering rule: NEVER include `dts` alongside or before `dts-hd`, or libmpv/FFmpeg
     * will match lossy DTS core instead of lossless DTS-HD MA / DTS:X.
     */
    fun buildAudioSpdifString(
        codecs: Set<PlexAudioPassthroughCodec>,
        forceTrueHd: Boolean = false,
        bluetoothAudioActive: Boolean = false,
    ): String {
        if (bluetoothAudioActive) return ""
        val ordered = ArrayList<String>(4)
        if (PlexAudioPassthroughCodec.AC3 in codecs) {
            ordered.add("ac3")
        }
        if (PlexAudioPassthroughCodec.EAC3 in codecs || PlexAudioPassthroughCodec.EAC3_JOC in codecs) {
            ordered.add("eac3")
        }
        if (PlexAudioPassthroughCodec.DTS_HD in codecs) {
            ordered.add("dts-hd")
        } else if (PlexAudioPassthroughCodec.DTS in codecs) {
            ordered.add("dts")
        }
        if (PlexAudioPassthroughCodec.TRUEHD in codecs || forceTrueHd) {
            ordered.add("truehd")
        }
        return ordered.joinToString(",")
    }

    /**
     * Builds an FFmpeg/mpv `vf` chain combining optional BWDIF deinterlacing and platform filters.
     */
    fun buildVideoFilterChain(
        deinterlaceActive: Boolean,
        deintInterlacedOnly: Boolean = false,
        extraFilters: List<String> = emptyList(),
    ): String {
        val filters = ArrayList<String>(1 + extraFilters.size)
        if (deinterlaceActive) {
            filters.add(
                if (deintInterlacedOnly) "bwdif=mode=send_field:deint=interlaced"
                else "bwdif=mode=send_field",
            )
        }
        for (filter in extraFilters) {
            if (filter.isNotBlank()) filters.add(filter)
        }
        return filters.joinToString(",")
    }

    /** Maps [CaptionStylePrefs] and HDR subtitle dimming factor (`0.1..1.0`) to `libmpv` subtitle options. */
    fun buildMpvCaptionStyleOptions(
        style: CaptionStylePrefs,
        subtitleDimmingFactor: Float = 1.0f,
    ): LinkedHashMap<String, String> {
        val norm = style.normalized()
        val argb = norm.textColorArgb
        val a = ((argb ushr 24) and 0xFF) / 255f
        val dim = subtitleDimmingFactor.coerceIn(0.1f, 1.0f)
        val r = (((argb ushr 16) and 0xFF) / 255f) * dim
        val g = (((argb ushr 8) and 0xFF) / 255f) * dim
        val b = ((argb and 0xFF) / 255f) * dim
        val subColor = String.format(Locale.US, "%.3f/%.3f/%.3f/%.3f", r, g, b, a)
        val scale = String.format(Locale.US, "%.3f", norm.textScalePercent / 100.0)
        val bgAlpha = norm.bgAlphaPercent / 100f
        val borderStyle = if (bgAlpha > 0f) "background-box" else "outline-and-shadow"
        val backColor = String.format(Locale.US, "0.000/0.000/0.000/%.3f", bgAlpha)
        val borderSize = when (norm.edgeType) {
            0 -> "0"
            1 -> "2.5"
            else -> "1.0"
        }
        val shadowOffset = when (norm.edgeType) {
            2 -> "2.0"
            else -> "0"
        }
        return linkedMapOf(
            "sub-scale" to scale,
            "sub-color" to subColor,
            "sub-border-style" to borderStyle,
            "sub-back-color" to backColor,
            "sub-border-size" to borderSize,
            "sub-shadow-offset" to shadowOffset,
        )
    }

    fun formatSecondsMillis(ms: Long): String =
        String.format(Locale.US, "%.3f", ms / 1000.0)

    fun formatSecondsDouble(seconds: Double): String =
        String.format(Locale.US, "%.3f", seconds)

    /** Returns `(video-aspect-override, panscan)` values for [VideoAspectMode]. */
    fun aspectModeProperties(mode: VideoAspectMode): Pair<String, Double> = when (mode) {
        VideoAspectMode.RATIO_16_9 -> "16:9" to 0.0
        VideoAspectMode.RATIO_4_3 -> "4:3" to 0.0
        VideoAspectMode.FILL -> "-1" to 1.0
        VideoAspectMode.FIT -> "-1" to 0.0
    }

    /** Guesses [StreamFormat] from a URL path while ignoring query strings and fragments. */
    fun guessStreamFormat(url: String, isLive: Boolean = false): StreamFormat {
        val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
        val lastSegment = path.substringAfterLast('/')
        val isExtensionless = lastSegment.isNotEmpty() && '.' !in lastSegment
        return when {
            path.endsWith(".m3u8") || path.contains(".m3u8/") -> StreamFormat.HLS
            path.endsWith(".mpd") || path.contains(".mpd/") -> StreamFormat.DASH
            path.endsWith(".ts") || path.contains(".ts/") -> StreamFormat.PROGRESSIVE_TS
            isLive && isExtensionless &&
                (path.contains("/proxy/ts/stream/") || path.contains("/live/")) -> StreamFormat.PROGRESSIVE_TS
            else -> StreamFormat.PROGRESSIVE_GENERIC
        }
    }

    fun isEngineLibraryLoadFailure(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.take(8).any { it is LinkageError }

    fun describeEngineInitFailure(t: Throwable, loadDiagnostic: String?): String {
        val detail = if (t is LinkageError && !loadDiagnostic.isNullOrBlank()) {
            loadDiagnostic
        } else {
            t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        return "Video engine (libmpv) failed to start: $detail"
    }

    fun isCacheBufferingDispatchable(st: PlayerSlotState): Boolean =
        !st.isConnecting && (st.status == SlotPlaybackStatus.BUFFERING || st.status == SlotPlaybackStatus.READY)

    fun applyCacheBufferingChange(st: PlayerSlotState, buffering: Boolean, isEdge: Boolean): PlayerSlotState {
        val updated = st.copy(
            isBuffering = buffering,
            isPlaying = st.playWhenReady && !buffering && st.hasMediaItem,
        )
        if (!isEdge || !isCacheBufferingDispatchable(st)) return updated
        val status = when {
            buffering -> SlotPlaybackStatus.BUFFERING
            st.hasMediaItem -> SlotPlaybackStatus.READY
            else -> st.status
        }
        return updated.copy(status = status)
    }
}
