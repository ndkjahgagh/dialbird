package com.dialbird.app.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.AndroidMpvPlaybackEngine.DirectAudioProbeResult
import com.dialbird.app.player.AndroidMpvPlaybackEngine.MpvAudioFocusTracker
import com.dialbird.app.player.AndroidMpvPlaybackEngine.MpvPlaybackSystemResourceGuard
import com.dialbird.app.player.api.PlaybackEngineListener
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Manages Android `libmpv` audio passthrough stage routing & fallback, `lavfi` loudness/gain
 * filters, `AudioManager` focus/ducking, `ACTION_AUDIO_BECOMING_NOISY`, and wake/Wi-Fi locks.
 */
@OptIn(UnstableApi::class)
internal class AndroidMpvAudioDelegate(
    private val appContext: Context,
    private val mainHandler: Handler,
    private val stateLock: Any,
    private val slotHolders: LinkedHashMap<Int, AndroidMpvSlotHolder>,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val runOnMain: (() -> Unit) -> Unit,
    private val publishSlotState: (AndroidMpvSlotHolder) -> Unit,
    private val startTelemetryJob: (AndroidMpvSlotHolder) -> Unit,
    private val pauseSlot: (Int) -> Unit,
    val resumeAudioRoute: (AndroidMpvSlotHolder) -> Unit,
) {
    private val audioFocusTracker = MpvAudioFocusTracker()

    val audioDuckFactor: Float
        get() = audioFocusTracker.audioDuckFactor

    val hasAudioFocus: Boolean
        get() = audioFocusTracker.hasAudioFocus

    val audioFocusRegistered: Boolean
        get() = audioFocusTracker.audioFocusRegistered

    private var activeAudioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        runOnMain { handleAudioFocusChange(focusChange) }
    }

    private var partialWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            val wl = partialWakeLock ?: return
            if (wl.isHeld) {
                runCatching { wl.acquire(PLAYBACK_WAKE_LOCK_TIMEOUT_MS) }
                mainHandler.postDelayed(this, PLAYBACK_WAKE_LOCK_RENEW_MS)
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                handleAudioBecomingNoisy()
            }
        }
    }

    private val playbackResourceGuard = MpvPlaybackSystemResourceGuard(
        onRegisterNoisyReceiver = {
            ContextCompat.registerReceiver(
                appContext,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        },
        onUnregisterNoisyReceiver = {
            appContext.unregisterReceiver(becomingNoisyReceiver)
        },
        onAcquireWakeAndWifiLocks = {
            runCatching {
                val wl = partialWakeLock ?: appContext.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:MpvPlayback")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { partialWakeLock = it }
                if (wl != null && !wl.isHeld) {
                    wl.acquire(PLAYBACK_WAKE_LOCK_TIMEOUT_MS)
                    mainHandler.removeCallbacks(wakeLockRenewRunnable)
                    mainHandler.postDelayed(wakeLockRenewRunnable, PLAYBACK_WAKE_LOCK_RENEW_MS)
                }
            }
            runCatching {
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                val wifi = wifiLock ?: appContext.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(mode, "Dialbird:MpvWifi")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wifiLock = it }
                if (wifi != null && !wifi.isHeld) {
                    wifi.acquire()
                }
            }
        },
        onReleaseWakeAndWifiLocks = {
            mainHandler.removeCallbacks(wakeLockRenewRunnable)
            runCatching {
                partialWakeLock?.let { wl ->
                    if (wl.isHeld) wl.release()
                }
            }
            runCatching {
                wifiLock?.let { wifi ->
                    if (wifi.isHeld) wifi.release()
                }
            }
        },
    )

    companion object {
        private const val PLAYBACK_WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val PLAYBACK_WAKE_LOCK_RENEW_MS = 15L * 60L * 1000L
    }

    fun clearTransientPause(slotId: Int) {
        audioFocusTracker.clearTransientPause(slotId)
    }

    fun releaseSystemResources() {
        playbackResourceGuard.releaseAll()
    }

    fun isPcmAudioFilterEligible(
        holder: AndroidMpvSlotHolder,
        audioStage: AudioPassthroughStage = synchronized(holder.aoFallbackLock) { holder.audioStage },
    ): Boolean {
        if (holder.bluetoothAudioActive ||
            audioStage == AudioPassthroughStage.LPCM_7_1_FALLBACK ||
            holder.engineConfig.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            holder.engineConfig.stereoDownmix ||
            MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
        ) {
            return true
        }
        val spdif = MpvOptionsBuilder.buildAudioSpdifString(
            codecs = holder.engineConfig.plexAudioPassthroughCodecs,
            forceTrueHd = holder.engineConfig.forceTrueHdPassthrough,
            bluetoothAudioActive = holder.bluetoothAudioActive,
        )
        return spdif.isEmpty()
    }

    fun resolveAudioFiltersAndVolume(
        holder: AndroidMpvSlotHolder,
        audioStage: AudioPassthroughStage = synchronized(holder.aoFallbackLock) { holder.audioStage },
    ): Pair<String, Int> {
        val clampedGain = PlaybackConstants.clampAudioGainPercent(holder.audioGainPercent)
        val pcmEligible = isPcmAudioFilterEligible(holder, audioStage)
        val afChain = if (pcmEligible) {
            MpvOptionsBuilder.buildMpvAudioFilterChain(holder.loudnessMode, clampedGain)
        } else {
            ""
        }
        val useLavfiGain = afChain.isNotEmpty() && clampedGain > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        val volumeBase = if (useLavfiGain) 100f else clampedGain.toFloat()
        val effectiveVol = (holder.volumeFactor.coerceIn(0f, 1f) * audioDuckFactor.coerceIn(0f, 1f) * volumeBase)
            .roundToInt()
            .coerceIn(0, 200)
        return afChain to effectiveVol
    }

    fun applyAudioFiltersAndVolume(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val (afChain, effectiveVol) = resolveAudioFiltersAndVolume(holder)
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyString("af", afChain) }
            runCatching { holder.mpv.setPropertyInt("volume", effectiveVol) }
        }
    }

    fun applyEffectiveVolume(holder: AndroidMpvSlotHolder) {
        applyAudioFiltersAndVolume(holder)
    }

    fun applyResolvedAudioRoutingNativeAsync(
        holder: AndroidMpvSlotHolder,
        config: PlayerEngineConfig,
        probe: DirectAudioProbeResult,
    ) {
        val btActive = probe.bluetoothAudioActive
        val effectiveConfig = config.copy(
            broadcastLoudnessMode = holder.loudnessMode,
            audioGainPercent = holder.audioGainPercent,
        )
        val spdif = MpvOptionsBuilder.buildAudioSpdifString(
            codecs = effectiveConfig.plexAudioPassthroughCodecs,
            forceTrueHd = effectiveConfig.forceTrueHdPassthrough,
            bluetoothAudioActive = btActive,
        )
        val targetStage = MpvOptionsBuilder.selectInitialAudioPassthroughStage(
            config = effectiveConfig,
            bluetoothAudioActive = btActive,
            supportsIec192k8ch = probe.supportsIec192k8ch,
            supportsRawDirectBitstream = probe.supportsRawDirectBitstream,
            loudnessMode = holder.loudnessMode,
        )
        synchronized(holder.aoFallbackLock) {
            holder.audioFallbackGate.onRoutingReloadQueued()
            holder.audioStage = targetStage
        }
        submitAudioStageReload(holder, effectiveConfig, targetStage, spdif, btActive)
    }

    fun triggerAudioStageFallback(holder: AndroidMpvSlotHolder, failedAttempt: Int) {
        val nextStage = synchronized(holder.aoFallbackLock) {
            if (holder.isDisposedOrDestroying()) return
            val next = holder.audioFallbackGate.nextStage(
                failedAttempt = failedAttempt,
                current = holder.audioStage,
                bluetoothAudioActive = holder.bluetoothAudioActive,
            ) ?: return
            holder.audioStage = next
            holder.structuralReuseKey = null
            next
        }
        val engineConfig = holder.engineConfig
        val btActive = holder.bluetoothAudioActive
        val spdif = MpvOptionsBuilder.buildAudioSpdifString(
            codecs = engineConfig.plexAudioPassthroughCodecs,
            forceTrueHd = engineConfig.forceTrueHdPassthrough,
            bluetoothAudioActive = btActive,
        )
        submitAudioStageReload(holder, engineConfig, nextStage, spdif, btActive)
    }

    private fun submitAudioStageReload(
        holder: AndroidMpvSlotHolder,
        config: PlayerEngineConfig,
        stage: AudioPassthroughStage,
        spdif: String,
        btActive: Boolean,
    ) {
        val (afChain, effectiveVol) = resolveAudioFiltersAndVolume(holder, stage)
        holder.nativeExecutor.submit {
            runCatching {
                when (stage) {
                    AudioPassthroughStage.IEC_CARRIER_8CH_192K -> {
                        holder.mpv.setPropertyString("audio-spdif", spdif)
                        holder.mpv.setPropertyString("audio-channels", "7.1,5.1,stereo")
                        holder.mpv.setPropertyInt("audio-samplerate", 192_000)
                    }
                    AudioPassthroughStage.RAW_DIRECT_FORMAT -> {
                        holder.mpv.setPropertyString("audio-spdif", spdif)
                        holder.mpv.setPropertyString("audio-channels", "7.1,5.1,stereo")
                        holder.mpv.setPropertyInt("audio-samplerate", 0)
                    }
                    AudioPassthroughStage.LPCM_7_1_FALLBACK -> {
                        holder.mpv.setPropertyString("audio-spdif", "")
                        holder.mpv.setPropertyInt("audio-samplerate", 0)
                        holder.mpv.setPropertyString(
                            "audio-channels",
                            if (config.stereoDownmix || btActive) "stereo" else "7.1,5.1,stereo",
                        )
                        holder.mpv.setPropertyString("audio-format", "s24")
                    }
                }
                holder.mpv.setPropertyString("af", afChain)
                holder.mpv.setPropertyInt("volume", effectiveVol)
            }
            holder.audioFallbackGate.onReloadStarting()
            runCatching { holder.mpv.command(arrayOf("ao-reload")) }
        }
    }

    fun syncPlaybackSystemResources() {
        val (hasPlaying, hasActive) = synchronized(stateLock) {
            var playing = false
            var active = false
            for (h in slotHolders.values) {
                if (h.released) continue
                if (h.isPlaying) {
                    playing = true
                    active = true
                    break
                }
                if (h.playWhenReady && h.isBuffering) {
                    active = true
                }
            }
            playing to active
        }
        playbackResourceGuard.sync(hasPlayingSlot = hasPlaying, hasActivePlayback = hasActive)
    }

    private fun handleAudioBecomingNoisy() {
        runOnMain {
            val activeSlotIds = synchronized(stateLock) {
                slotHolders.values
                    .filter { !it.released && (it.isPlaying || (it.playWhenReady && it.isBuffering)) }
                    .map { it.slotId }
            }
            for (slotId in activeSlotIds) {
                pauseSlot(slotId)
                listeners.forEach { it.onExternalPlaybackCommand(slotId, false) }
            }
            syncPlaybackSystemResources()
        }
    }

    private fun shouldHoldAudioFocus(): Boolean = synchronized(stateLock) {
        slotHolders.values.any { holder ->
            !holder.released &&
                holder.playWhenReady &&
                (holder.isPlaying || holder.isBuffering) &&
                (!holder.isMultiView || holder.volumeFactor > 0f)
        }
    }

    private fun pauseHolderForAudioFocus(holder: AndroidMpvSlotHolder, markTransient: Boolean) {
        if (markTransient) {
            audioFocusTracker.markTransientPaused(holder.slotId)
        } else {
            holder.desiredPlayWhenReady = false
        }
        holder.playWhenReady = false
        holder.isPlaying = false
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.audioRoutingUpdateJob?.cancel()
        holder.audioRoutingUpdateJob = null
        holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyBoolean("pause", true) }
        }
        publishSlotState(holder)
    }

    fun updateAudioFocusForActiveHolders() {
        val am = runCatching { appContext.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        if (shouldHoldAudioFocus()) {
            if (hasAudioFocus) return
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = activeAudioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                .build()
                .also { activeAudioFocusRequest = it }
            val result = runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            audioFocusTracker.onRequestResult(result)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED || !hasAudioFocus) {
                val transient = result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady && (!holder.isMultiView || holder.volumeFactor > 0f)) {
                        pauseHolderForAudioFocus(holder, markTransient = transient)
                    }
                }
            }
        } else if (synchronized(stateLock) {
                audioFocusTracker.shouldAbandonOnIdle(shouldHoldFocus = false) { id -> slotHolders[id]?.released == false }
            }
        ) {
            abandonAudioFocusIfIdle(am)
        }
    }

    fun abandonAudioFocusIfIdle(audioManager: AudioManager? = null) {
        val req = activeAudioFocusRequest
        if (audioFocusRegistered && req != null) {
            val am = audioManager ?: runCatching { appContext.getSystemService(AudioManager::class.java) }.getOrNull()
            if (am != null) {
                runCatching { am.abandonAudioFocusRequest(req) }
            }
        }
        audioFocusTracker.onAbandoned()
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                val pausedSlots = audioFocusTracker.onFocusGain()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    applyAudioFiltersAndVolume(holder)
                    if (holder.slotId in pausedSlots) {
                        holder.desiredPlayWhenReady = true
                        holder.playWhenReady = true
                        resumeAudioRoute(holder)
                        if (holder.hasMediaItem && !holder.isBuffering) {
                            holder.isPlaying = true
                            startTelemetryJob(holder)
                        }
                        holder.nativeExecutor.submit {
                            runCatching { holder.mpv.setPropertyBoolean("pause", false) }
                        }
                        publishSlotState(holder)
                        listeners.forEach {
                            it.onPlayWhenReadyChanged(holder.slotId, true)
                            it.onPlaybackActivityChanged()
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                audioFocusTracker.onDuck()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (!holder.isDisposedOrDestroying()) {
                        applyAudioFiltersAndVolume(holder)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                audioFocusTracker.onTransientLoss()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady && (holder.isPlaying || holder.isBuffering)) {
                        pauseHolderForAudioFocus(holder, markTransient = true)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                audioFocusTracker.onPermanentLoss()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady || holder.isPlaying) {
                        pauseHolderForAudioFocus(holder, markTransient = false)
                    }
                }
                abandonAudioFocusIfIdle()
            }
        }
    }
}
