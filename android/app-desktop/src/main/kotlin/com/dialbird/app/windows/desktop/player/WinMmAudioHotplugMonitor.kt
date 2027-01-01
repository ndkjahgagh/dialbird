package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Structure
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AudioEndpointSnapshot(
    val endpointCount: Int,
    val fingerprint: String,
)

interface DesktopAudioEndpointMonitor {
    fun snapshot(): AudioEndpointSnapshot?
}

/**
 * Windows WinMM audio endpoint monitor (`winmm.dll`) used to detect default playback endpoint
 * changes or USB DAC / HDMI audio hotplugs cleanly so [LibMpvPlaybackEngine] can issue `ao-reload`
 * without interrupting video playback.
 *
 * Uses [BaseTSD.ULONG_PTR] for `UINT_PTR` (`waveOutGetDevCapsW`) so 32-bit and 64-bit Win32 ABI
 * pointer widths match cleanly.
 */
internal object Win32AudioEndpointMonitor : DesktopAudioEndpointMonitor {
    private val WAVE_MAPPER_ID = BaseTSD.ULONG_PTR(0xFFFFFFFFL)

    @Structure.FieldOrder(
        "wMid", "wPid", "vDriverVersion", "szPname", "dwFormats", "wChannels", "wReserved1", "dwSupport",
    )
    internal class WAVEOUTCAPSW : Structure() {
        @JvmField var wMid: Short = 0
        @JvmField var wPid: Short = 0
        @JvmField var vDriverVersion: Int = 0
        @JvmField var szPname: CharArray = CharArray(32)
        @JvmField var dwFormats: Int = 0
        @JvmField var wChannels: Short = 0
        @JvmField var wReserved1: Short = 0
        @JvmField var dwSupport: Int = 0
    }

    internal interface WinmmApi : StdCallLibrary {
        fun waveOutGetNumDevs(): Int
        fun waveOutGetDevCapsW(uDeviceID: BaseTSD.ULONG_PTR, pwoc: WAVEOUTCAPSW, cbwoc: Int): Int

        companion object {
            val INSTANCE: WinmmApi? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("winmm", WinmmApi::class.java, W32APIOptions.UNICODE_OPTIONS) }.getOrNull()
            }
        }
    }

    override fun snapshot(): AudioEndpointSnapshot? {
        if (!Platform.isWindows()) return null
        val api = WinmmApi.INSTANCE ?: return null
        return runCatching {
            val count = api.waveOutGetNumDevs().coerceAtLeast(0)
            val sb = StringBuilder(128)
            val mapperCaps = WAVEOUTCAPSW()
            if (api.waveOutGetDevCapsW(WAVE_MAPPER_ID, mapperCaps, mapperCaps.size()) == 0) {
                mapperCaps.read()
                sb.append("default=").append(Native.toString(mapperCaps.szPname).trim())
                    .append(':').append(mapperCaps.wChannels).append(';')
            }
            for (idx in 0 until count.coerceAtMost(16)) {
                val caps = WAVEOUTCAPSW()
                if (api.waveOutGetDevCapsW(BaseTSD.ULONG_PTR(idx.toLong()), caps, caps.size()) == 0) {
                    caps.read()
                    sb.append(idx).append('=').append(Native.toString(caps.szPname).trim())
                        .append(':').append(caps.wChannels).append(';')
                }
            }
            AudioEndpointSnapshot(endpointCount = count, fingerprint = sb.toString())
        }.getOrNull()
    }
}

/**
 * Activity-gated audio endpoint hotplug monitor.
 *
 * Unlike an always-on startup timer, this monitor schedules periodic WinMM polling ONLY while at
 * least one playback slot is allocated/active and cancels the scheduled task immediately once the
 * slot pool becomes empty (idle or hidden in tray), avoiding idle CPU/battery wakeups.
 */
internal class WinMmAudioHotplugMonitor(
    private val monitor: DesktopAudioEndpointMonitor?,
    private val hasActiveSlots: () -> Boolean,
    private val onHotplugChanged: () -> Unit,
    private val pollIntervalMs: Long = LibMpvPlaybackEngine.AUDIO_HOTPLUG_POLL_INTERVAL_MS,
    private val osProvider: () -> DesktopOs = ::detectDesktopOs,
) : Closeable {
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private var executor: ScheduledExecutorService? = null
    private var scheduledFuture: ScheduledFuture<*>? = null

    @Volatile
    private var lastSnapshot: AudioEndpointSnapshot? = null

    internal val isPollingScheduled: Boolean
        get() = synchronized(lock) {
            val f = scheduledFuture
            f != null && !f.isCancelled && !f.isDone
        }

    private var session = 0L

    fun updateActiveSlots(active: Boolean) {
        if (closed.get()) return
        val activeMonitor = monitor ?: return
        if (activeMonitor === Win32AudioEndpointMonitor && osProvider() != DesktopOs.WINDOWS) {
            return
        }
        synchronized(lock) {
            if (closed.get()) return
            if (active) {
                if (scheduledFuture == null || scheduledFuture?.isCancelled == true || scheduledFuture?.isDone == true) {
                    val currentSession = ++session
                    lastSnapshot = null
                    val exec = executor ?: Executors.newSingleThreadScheduledExecutor { r ->
                        Thread(r, "dialbird-audio-hotplug").apply { isDaemon = true }
                    }.also { executor = it }
                    scheduledFuture = runCatching {
                        exec.scheduleWithFixedDelay(
                            { pollOnce(activeMonitor, currentSession) },
                            0L,
                            pollIntervalMs,
                            TimeUnit.MILLISECONDS,
                        )
                    }.getOrNull()
                }
            } else {
                session++
                scheduledFuture?.cancel(false)
                scheduledFuture = null
            }
        }
    }

    private fun pollOnce(activeMonitor: DesktopAudioEndpointMonitor, expected: Long) {
        if (closed.get() || !hasActiveSlots()) return
        val current = runCatching { activeMonitor.snapshot() }.getOrNull() ?: return
        val changed = synchronized(lock) {
            if (closed.get() || expected != session) return
            val previous = lastSnapshot
            lastSnapshot = current
            previous != null && previous != current
        }
        if (changed) onHotplugChanged()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            scheduledFuture?.cancel(false)
            scheduledFuture = null
            executor?.shutdownNow()
            executor = null
        }
    }
}
