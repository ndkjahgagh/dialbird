package com.dialbird.app.player

import android.app.ActivityManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.StreamCapacity
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates Android `libmpv` slot open pipeline, warm handle reuse vs native creation,
 * SMB loopback proxy & DoH routing, holder disposal/retirement, stop, and MediaSession binding.
 */
@OptIn(UnstableApi::class)
internal class AndroidMpvLifecycleDelegate(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val cleanupScope: CoroutineScope,
    private val stateLock: Any,
    private val lifecycleCoordinator: SlotLifecycleCoordinator,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val pendingOpens: MutableMap<Int, AndroidMpvPendingOpen>,
    private val slotHolders: LinkedHashMap<Int, AndroidMpvSlotHolder>,
    private val slotsFlow: MutableStateFlow<Map<Int, PlayerSlotState>>,
    private val surfaceCoordinator: MpvSurfaceCoordinator,
    private val sessionAdapter: MpvSessionAdapter,
    private val audioDelegate: AndroidMpvAudioDelegate,
    private val subtitleDelegate: AndroidMpvSubtitleDelegate,
    private val seekAndRangeTracker: AndroidMpvPlaybackEngine.AndroidMpvSeekAndRangeTracker,
    private val nextPrepGen: AtomicLong,
    private val isBackgroundAudioOnly: () -> Boolean,
    private val globalCaptionOffsetMsProvider: () -> Long,
    private val globalLoudnessModeProvider: () -> BroadcastLoudnessMode,
    private val globalPictureControlsProvider: () -> PictureAdjustments,
    private val runOnMain: (() -> Unit) -> Unit,
    private val publishSlotState: (AndroidMpvSlotHolder) -> Unit,
    private val attachMpvObservers: (AndroidMpvSlotHolder, Boolean) -> Unit,
    smbLoopbackResolverOverride: (suspend (ResolvedPlaybackRequest) -> String?)? = null,
    smbLoopbackRevokerOverride: ((String?) -> Unit)? = null,
) {
    private val dohRouter = MpvDohRouter()
    private val allowGpuNext by lazy {
        val activityManager = appContext.getSystemService(ActivityManager::class.java)
        MpvOptionsBuilder.allowGpuNext(activityManager?.deviceConfigurationInfo?.reqGlEsVersion)
    }
    private val caBundleExporter = AndroidCaBundleExporter(
        outputFile = File(File(appContext.noBackupFilesDir ?: appContext.filesDir, "mpv"), "cacerts.pem"),
    )

    @Volatile
    private var smbLoopbackResolver: (suspend (ResolvedPlaybackRequest) -> String?)? = smbLoopbackResolverOverride

    @Volatile
    private var smbLoopbackRevoker: ((String?) -> Unit)? = smbLoopbackRevokerOverride

    private val smbLoopbackProxyLock = Any()

    @Volatile
    private var smbLoopbackProxyInstance: SmbLoopbackHttpProxy? = null

    fun prewarmCaBundle() {
        scope.launch(Dispatchers.IO) {
            runCatching { caBundleExporter.ensureCaBundlePem() }
        }
    }

    fun configureSmbLoopback(
        resolver: (suspend (ResolvedPlaybackRequest) -> String?)?,
        revoker: ((String?) -> Unit)?,
    ) {
        if (resolver != null) smbLoopbackResolver = resolver
        if (revoker != null) smbLoopbackRevoker = revoker
    }

    private fun getOrCreateSmbLoopbackProxy(): SmbLoopbackHttpProxy {
        smbLoopbackProxyInstance?.let { return it }
        return synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance ?: SmbLoopbackHttpProxy().also { smbLoopbackProxyInstance = it }
        }
    }

    private suspend fun resolveSmbLoopbackUrlOffMain(request: ResolvedPlaybackRequest): String? {
        val customResolver = smbLoopbackResolver
        if (customResolver != null) {
            return runSuspendCatching { customResolver(request) }.getOrNull()
        }
        return getOrCreateSmbLoopbackProxy().registerAnySmbUriOffMain(
            smbUri = request.url,
            plexConfigProvider = { runCatching { CredentialStore.getInstance(appContext).getPlexConfig() }.getOrNull() },
            fallbackSmbDvrConfigProvider = { runCatching { CredentialStore.getInstance(appContext).getSmbDvrConfig() }.getOrNull() },
        )
    }

    fun revokeSmbLoopbackRoute(proxyUrl: String?) {
        if (proxyUrl.isNullOrBlank()) return
        val customRevoker = smbLoopbackRevoker
        if (customRevoker != null) {
            runCatching { customRevoker(proxyUrl) }
        } else {
            runCatching { smbLoopbackProxyInstance?.revokeUrl(proxyUrl) }
        }
    }

    fun takeSmbLoopbackProxyForClose(): SmbLoopbackHttpProxy? = synchronized(smbLoopbackProxyLock) {
        smbLoopbackProxyInstance.also { smbLoopbackProxyInstance = null }
    }

    fun closeDohRouter() {
        runCatching { dohRouter.close() }
    }

    fun releaseDohSession(holder: AndroidMpvSlotHolder): MpvDohRouter.Session? {
        val session = synchronized(stateLock) {
            if (holder.subtitleSessions.isNotEmpty()) {
                val subtitles = holder.subtitleSessions.toList()
                holder.subtitleSessions.clear()
                cleanupScope.launch { subtitles.forEach { it.close() } }
            }
            holder.dohSession?.let { holder.closingDohSession = it }
            holder.dohSession = null
            holder.closingDohSession
        }
        if (session != null) cleanupScope.launch { session.close() }
        return session
    }

    fun createAndPublishMediaSessionIfEligible(holder: AndroidMpvSlotHolder) {
        if (holder.slotId != 0 || holder.isMultiView || !holder.enableMediaSession || holder.isDisposedOrDestroying()) {
            return
        }
        if (holder.mediaSession != null) return
        val binding = sessionAdapter.createAndPublish(
            slotId = holder.slotId,
            prepGen = holder.prepGen,
            initialSnapshot = holder.toSessionSnapshot(),
        ) ?: return
        holder.sessionPlayer = binding.sessionPlayer
        holder.mediaSession = binding.mediaSession
    }

    fun releaseHolderMediaSession(holder: AndroidMpvSlotHolder) {
        val session = holder.mediaSession
        val sessionPlayer = holder.sessionPlayer
        holder.mediaSession = null
        holder.sessionPlayer = null
        sessionAdapter.release(session, sessionPlayer, holder.slotId)
    }

    fun disposeHolder(holder: AndroidMpvSlotHolder) {
        if (holder.released) return
        holder.released = true
        seekAndRangeTracker.remove(holder)
        holder.stoppingIntentionally = true
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.audioRoutingUpdateJob?.cancel()
        holder.audioRoutingUpdateJob = null
        // M191: Register ViewerTransport drain BEFORE releasing StreamCapacity lease so Media3 awaits mpv teardown.
        holder.providerDrain.begin()
        StreamCapacity.device.release(holder)
        val routedSession = releaseDohSession(holder)
        holder.pendingSmbFallbackRequest = null
        holder.pendingSmbFallbackConfig = null
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        releaseHolderMediaSession(holder)
        val eventObs = holder.eventObserver
        holder.eventObserver = null
        val logObs = holder.logObserver
        holder.logObserver = null
        holder.nativeSurface.retire()
        holder.surfaceAttachedToMpv = false
        holder.attachedSurfaceView = null
        val mpvToDestroy = holder.mpv
        holder.providerDrain.disposeRouted(
            executor = holder.nativeExecutor,
            session = routedSession,
            detachObservers = {
                eventObs?.let { obs -> runCatching { mpvToDestroy.removeObserver(obs) } }
                logObs?.let { obs -> runCatching { mpvToDestroy.removeLogObserver(obs) } }
                // Disposing skips queued commands. Release any pending surface before potentially
                // slow routed-session close or stop, then wake all waiting surface callbacks.
                surfaceCoordinator.detachNative(holder)
                holder.nativeSurface.finishDisposal()
            },
            stop = { runCatching { mpvToDestroy.command(arrayOf("stop")) } },
            destroy = { runCatching { mpvToDestroy.destroy() } },
        )
        audioDelegate.clearTransientPause(holder.slotId)
        audioDelegate.updateAudioFocusForActiveHolders()
        audioDelegate.syncPlaybackSystemResources()
    }

    fun retireHolderForReuse(holder: AndroidMpvSlotHolder) {
        if (holder.released) return
        holder.released = true
        seekAndRangeTracker.remove(holder)
        holder.stoppingIntentionally = true
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.audioRoutingUpdateJob?.cancel()
        holder.audioRoutingUpdateJob = null
        holder.providerDrain.begin()
        StreamCapacity.device.release(holder)
        val routedSession = releaseDohSession(holder)
        holder.pendingSmbFallbackRequest = null
        holder.pendingSmbFallbackConfig = null
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        releaseHolderMediaSession(holder)
        val eventObs = holder.eventObserver
        holder.eventObserver = null
        val logObs = holder.logObserver
        holder.logObserver = null
        val mpv = holder.mpv
        holder.providerDrain.stopRouted(
            executor = holder.nativeExecutor,
            session = routedSession,
            detachObservers = {
                eventObs?.let { obs -> runCatching { mpv.removeObserver(obs) } }
                logObs?.let { obs -> runCatching { mpv.removeLogObserver(obs) } }
            },
            stop = {
                runCatching { mpv.command(arrayOf("stop")) }
                for (key in MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS) {
                    runCatching { mpv.setOptionString(key, "") }
                }
                runCatching { mpv.setPropertyString("af", "") }
                runCatching { mpv.setPropertyDouble("audio-delay", 0.0) }
                runCatching { mpv.setPropertyDouble("sub-delay", 0.0) }
                runCatching { mpv.setPropertyDouble("speed", 1.0) }
                runCatching { mpv.setPropertyString("aid", "auto") }
                runCatching { mpv.setPropertyString("sid", "auto") }
            },
        )
        audioDelegate.clearTransientPause(holder.slotId)
    }

    fun emitOpenFailure(
        slotId: Int,
        config: SlotPlaybackConfig,
        errorCode: PlaybackErrorCode,
        message: String,
    ) {
        val errState = PlayerSlotState(
            slotId = slotId,
            channelId = config.channelId.ifBlank { "slot-$slotId" },
            isLive = config.isLive,
            isMultiView = config.isMultiView,
            status = SlotPlaybackStatus.ERROR,
            errorCode = errorCode,
            errorMessage = message,
            activeEngineBackend = AndroidMpvPlaybackEngine.BACKEND_NAME,
        )
        slotsFlow.update { it + (slotId to errState) }
        val errEvent = SlotErrorEvent(
            errorCode = errorCode,
            localizedMessage = message,
        )
        listeners.forEach {
            it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
            it.onSlotError(slotId, errEvent)
            it.onStreamUnavailable(slotId, errorCode, message)
        }
    }

    fun failActiveHolder(
        holder: AndroidMpvSlotHolder,
        errorCode: PlaybackErrorCode,
        message: String,
        retryable: Boolean = false,
    ) {
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.audioRoutingUpdateJob?.cancel()
        holder.audioRoutingUpdateJob = null
        audioDelegate.clearTransientPause(holder.slotId)
        StreamCapacity.device.release(holder)
        releaseDohSession(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        holder.status = SlotPlaybackStatus.ERROR
        if (!retryable) {
            holder.playWhenReady = false
        }
        holder.isBuffering = false
        holder.isPlaying = false
        holder.errorCode = errorCode
        holder.errorMessage = message
        audioDelegate.updateAudioFocusForActiveHolders()
        publishSlotState(holder)
        val errEvent = SlotErrorEvent(
            errorCode = errorCode,
            localizedMessage = message,
            isTransientTransportError = retryable,
        )
        listeners.forEach {
            it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ERROR)
            it.onSlotError(holder.slotId, errEvent)
            if (!retryable) {
                it.onStreamUnavailable(holder.slotId, errorCode, message)
            }
        }
    }

    fun stopSlot(slotId: Int, clearItems: Boolean) {
        runOnMain {
            val holder = synchronized(stateLock) {
                if (pendingOpens.remove(slotId) != null) lifecycleCoordinator.beginReleaseSlot(slotId)
                slotHolders[slotId]
            } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            seekAndRangeTracker.clearPendingAndRange(holder)
            holder.stoppingIntentionally = true
            holder.desiredPlayWhenReady = false
            holder.openJob?.cancel()
            holder.openJob = null
            holder.swFallbackJob?.cancel()
            holder.swFallbackJob = null
            holder.telemetryJob?.cancel()
            holder.telemetryJob = null
            holder.audioRoutingUpdateJob?.cancel()
            holder.audioRoutingUpdateJob = null
            audioDelegate.clearTransientPause(slotId)
            holder.providerDrain.begin()
            StreamCapacity.device.release(holder)
            val routedSession = releaseDohSession(holder)
            holder.pendingSmbFallbackRequest = null
            holder.pendingSmbFallbackConfig = null
            holder.activeSmbProxyUrl?.let { proxyUrl ->
                holder.activeSmbProxyUrl = null
                revokeSmbLoopbackRoute(proxyUrl)
            }
            holder.playWhenReady = false
            holder.isPlaying = false
            holder.isBuffering = false
            holder.status = SlotPlaybackStatus.IDLE
            if (clearItems) {
                holder.hasMediaItem = false
                releaseHolderMediaSession(holder)
            }
            holder.providerDrain.stopRouted(holder.nativeExecutor, routedSession) {
                runCatching { holder.mpv.command(arrayOf("stop")) }
            }
            audioDelegate.updateAudioFocusForActiveHolders()
            publishSlotState(holder)
        }
    }

    suspend fun openPending(
        slotId: Int,
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        openToken: SlotLifecycleCoordinator.OpenToken,
    ) {
        val openStartMs = SystemClock.elapsedRealtime()
        val initialUrlBlank = request.url.isBlank()
        val hasPortalResolver = request.resolvePortalLinkSuspend != null || request.resolvePortalLink != null
        val initialVerifiedLocal = !initialUrlBlank && !hasPortalResolver && MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, request.url)
        if (!hasPortalResolver && (initialUrlBlank ||
                !MpvStreamSecurity.isAllowedPlaybackUrl(request.url, isVerifiedLocalFile = initialVerifiedLocal))
        ) {
            withContext(Dispatchers.Main.immediate) {
                if (!synchronized(stateLock) { lifecycleCoordinator.isOpenStillCurrent(slotId, openToken) }) return@withContext
                synchronized(stateLock) { slotHolders.remove(slotId) }?.let(::disposeHolder)
                val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
            }
            return
        }

        // Export pure PEM CA bundle ONCE off the main thread before initializing libmpv.
        val caResult = withContext(Dispatchers.IO) { caBundleExporter.ensureCaBundlePem() }
        val caBundlePath = (caResult as? AndroidCaBundleExporter.CaBundleResult.Success)?.pemFile?.absolutePath
        if (!hasPortalResolver &&
            MpvStreamSecurity.requiresMpvTlsCaBundle(request.url, usingHttpProxy = false) &&
            caBundlePath.isNullOrBlank()
        ) {
            withContext(Dispatchers.Main.immediate) {
                if (!synchronized(stateLock) { lifecycleCoordinator.isOpenStillCurrent(slotId, openToken) }) return@withContext
                synchronized(stateLock) { slotHolders.remove(slotId) }?.let(::disposeHolder)
                val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
            }
            return
        }

        val normalizedEngineCfg = config.engineConfig.normalized()
        val initialLoudness = when {
            config.loudnessMode != BroadcastLoudnessMode.OFF -> config.loudnessMode
            normalizedEngineCfg.broadcastLoudnessMode != BroadcastLoudnessMode.OFF -> normalizedEngineCfg.broadcastLoudnessMode
            else -> globalLoudnessModeProvider()
        }
        val envSnapshot = withContext(Dispatchers.IO) {
            AndroidMpvOpenEnvSnapshot(
                audioProbe = MpvOptionsBuilder.probeDirectAudioCapabilities(
                    context = appContext,
                    config = normalizedEngineCfg,
                    loudnessModeOverride = initialLoudness,
                ),
                memoryTier = DeviceProfile.tier(appContext),
                hwdecCodecs = MpvOptionsBuilder.probeDeviceHwdecCodecs(appContext),
                allowGpuNext = allowGpuNext,
            )
        }

        withContext(Dispatchers.Main.immediate) {
            if (!synchronized(stateLock) { lifecycleCoordinator.isOpenStillCurrent(slotId, openToken) }) return@withContext

            val initialStage = MpvOptionsBuilder.selectInitialAudioPassthroughStage(
                config = normalizedEngineCfg,
                bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                supportsIec192k8ch = envSnapshot.audioProbe.supportsIec192k8ch,
                supportsRawDirectBitstream = envSnapshot.audioProbe.supportsRawDirectBitstream,
                loudnessMode = initialLoudness,
            )
            val initialVo = if (envSnapshot.allowGpuNext &&
                normalizedEngineCfg.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10 &&
                envSnapshot.memoryTier != DeviceMemoryTier.LOW
            ) {
                "gpu-next"
            } else {
                "gpu"
            }
            val initialPicture = globalPictureControlsProvider().clamped()
            val requestedDecoder = config.videoDecoderOverride ?: normalizedEngineCfg.videoDecoderMode
            val preInitOptions = MpvOptionsBuilder.buildRuntimeMpvOptions(
                request = request,
                config = config,
                audioAttemptStage = initialStage,
                caBundlePath = caBundlePath,
                bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                memoryTier = envSnapshot.memoryTier,
                useGpuNext = initialVo == "gpu-next",
                hwdecCodecs = envSnapshot.hwdecCodecs,
                pictureControls = initialPicture,
                loudnessMode = initialLoudness,
            ).apply {
                keys.removeAll(MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS_SET)
            }
            val candidateReuseKey = MpvOptionsBuilder.buildStructuralReuseKey(
                preInitOptions = preInitOptions,
                doviProfile7Mode = normalizedEngineCfg.doviProfile7Mode,
                isLive = config.isLive,
                isMultiView = config.isMultiView,
                enableMediaSession = config.enableMediaSession,
                memoryTier = envSnapshot.memoryTier,
            )
            val existingHolder = synchronized(stateLock) { slotHolders[slotId] }
            val canReuse = existingHolder != null &&
                AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                    holderReleased = existingHolder.released,
                    executorDisposed = existingHolder.nativeExecutor.isDisposedOrDestroying,
                    existingKey = existingHolder.structuralReuseKey,
                    candidateKey = candidateReuseKey,
                    existingActiveVo = existingHolder.activeVo,
                    candidateVo = initialVo,
                    existingDecoderMode = existingHolder.decoderMode,
                    candidateDecoderMode = requestedDecoder,
                    voFallbackAttempted = existingHolder.voFallbackAttempted,
                    swFallbackAttempted = existingHolder.swFallbackAttempted,
                    loadfileSubmitted = existingHolder.loadfileSubmitted,
                    hasMediaItem = existingHolder.hasMediaItem,
                    firstFrameRendered = existingHolder.firstFrameRendered,
                    status = existingHolder.status,
                    stoppingIntentionally = existingHolder.stoppingIntentionally,
                )
            val audioOnly = isBackgroundAudioOnly()

            val gen: Long
            val nativeExecutor: MpvSerialExecutor
            val activeMpv: MPVLib
            val reusedHandle: Boolean
            val inheritedSurfaceView: SurfaceView?
            val inheritedSurfaceAttached: Boolean
            val nativeSurface: MpvNativeSurfaceState
            val cacheLimits: MpvCacheLimits
            val inheritedVoPassesSubPropUnsupported: Boolean
            val inheritedVoPassesUnsupported: Boolean
            val inheritedVideoPtsSupport: Boolean?
            val inheritedDhdr10PlusUnsupported: Boolean

            if (canReuse) {
                val removed = synchronized(stateLock) {
                    if (slotHolders[slotId] === existingHolder) slotHolders.remove(slotId) else null
                }
                if (removed !== existingHolder) return@withContext
                inheritedSurfaceView = existingHolder.attachedSurfaceView
                inheritedSurfaceAttached = existingHolder.surfaceAttachedToMpv
                nativeSurface = existingHolder.nativeSurface
                cacheLimits = MpvCacheLimits.fromOptions(preInitOptions)
                inheritedVoPassesSubPropUnsupported = existingHolder.voPassesSubPropUnsupported
                inheritedVoPassesUnsupported = existingHolder.voPassesUnsupported
                inheritedVideoPtsSupport = existingHolder.supportsVideoPts
                inheritedDhdr10PlusUnsupported = existingHolder.dhdr10PlusUnsupported
                retireHolderForReuse(existingHolder)
                gen = nextPrepGen.getAndIncrement()
                nativeExecutor = existingHolder.nativeExecutor
                activeMpv = existingHolder.mpv
                reusedHandle = true
            } else {
                val previousHolder = synchronized(stateLock) { slotHolders.remove(slotId) }
                previousHolder?.let(::disposeHolder)
                if (previousHolder != null) {
                    withContext(Dispatchers.IO) {
                        previousHolder.nativeExecutor.awaitQuiesce(timeoutMs = 500L)
                    }
                }
                if (!synchronized(stateLock) { lifecycleCoordinator.isOpenStillCurrent(slotId, openToken) }) return@withContext
                gen = nextPrepGen.getAndIncrement()
                nativeExecutor = MpvSerialExecutor(slotId, gen)
                val createdMpv = createNativeMpvInstance(nativeExecutor, preInitOptions, audioOnly)
                val stillCurrentAfterInit = synchronized(stateLock) {
                    lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                }
                if (!stillCurrentAfterInit) {
                    nativeExecutor.dispose(
                        quiesce = {},
                        destroy = { createdMpv?.let { runCatching { it.destroy() } } },
                    )
                    return@withContext
                }
                if (createdMpv == null) {
                    nativeExecutor.dispose(quiesce = {}, destroy = {})
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                    emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
                    return@withContext
                }
                activeMpv = createdMpv
                reusedHandle = false
                inheritedSurfaceView = null
                inheritedSurfaceAttached = false
                nativeSurface = MpvNativeSurfaceState()
                cacheLimits = MpvCacheLimits.fromOptions(preInitOptions)
                inheritedVoPassesSubPropUnsupported = false
                inheritedVoPassesUnsupported = false
                inheritedVideoPtsSupport = null
                inheritedDhdr10PlusUnsupported = false
            }

            val startPos = config.startPositionMs?.takeIf {
                it > 0L && it != C.TIME_UNSET && it != PlaybackConstants.TIME_UNSET
            } ?: PlaybackConstants.TIME_UNSET

            val holder = AndroidMpvSlotHolder(
                slotId = slotId,
                prepGen = gen,
                openToken = openToken,
                requiresLease = request.quota != null,
                audioProbe = envSnapshot.audioProbe,
                mpv = activeMpv,
                nativeExecutor = nativeExecutor,
                channelId = config.channelId.ifBlank { "slot-$slotId" },
                streamUrl = request.url,
                isLive = config.isLive,
                isMultiView = config.isMultiView,
                playWhenReady = config.playWhenReady,
                status = SlotPlaybackStatus.BUFFERING,
                isBuffering = true,
                audioGainPercent = normalizedEngineCfg.clampedAudioGainPercent,
                loudnessMode = initialLoudness,
                pictureControls = initialPicture,
                audioDelayMs = normalizedEngineCfg.audioSyncOffsetMs.coerceIn(-1000, 1000).toLong(),
                captionOffsetMs = globalCaptionOffsetMsProvider(),
                pendingSeekMs = startPos,
                aspectMode = config.aspectMode,
                decoderMode = requestedDecoder,
                activeVo = initialVo,
                allowGpuNext = envSnapshot.allowGpuNext,
                engineConfig = normalizedEngineCfg,
                audioStage = initialStage,
                bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                memoryTier = envSnapshot.memoryTier,
                enableMediaSession = config.enableMediaSession,
                voPassesSubPropUnsupported = inheritedVoPassesSubPropUnsupported,
                voPassesUnsupported = inheritedVoPassesUnsupported,
                supportsVideoPts = inheritedVideoPtsSupport,
                dhdr10PlusUnsupported = inheritedDhdr10PlusUnsupported,
                attachedSurfaceView = inheritedSurfaceView,
                surfaceAttachedToMpv = inheritedSurfaceAttached,
                nativeSurface = nativeSurface,
                cacheLimits = cacheLimits,
                structuralReuseKey = candidateReuseKey,
                reusedHandle = reusedHandle,
                awaitingStartFile = reusedHandle,
                loadfileSubmitted = false,
                openStartElapsedMs = openStartMs,
            )
            var registered = false
            var boundSurface: SurfaceView? = null
            synchronized(stateLock) {
                if (lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)) {
                    pendingOpens.remove(slotId)?.let { intent ->
                        holder.playWhenReady = intent.play
                        holder.desiredPlayWhenReady = intent.play
                    }
                    slotHolders[slotId] = holder
                    boundSurface = surfaceCoordinator.boundSurfaceLocked(slotId)
                    registered = true
                }
            }
            if (!registered) {
                disposeHolder(holder)
                return@withContext
            }
            val bgNow = isBackgroundAudioOnly()
            if (reusedHandle || bgNow != audioOnly) {
                holder.nativeExecutor.submit {
                    MpvSurfaceCoordinator.resolveForegroundRestoreVo(bgNow, holder.nativeSurfaceAttached, holder.activeVo)?.let { vo ->
                        holder.mpv.setPropertyString("vo", vo)
                    }
                    holder.mpv.setPropertyString("vid", if (bgNow) "no" else "auto")
                }
            }
            createAndPublishMediaSessionIfEligible(holder)
            attachMpvObservers(holder, !reusedHandle)
            surfaceCoordinator.applyAspectMode(holder)
            audioDelegate.applyAudioFiltersAndVolume(holder)
            subtitleDelegate.applyPictureControlsNativeAsync(holder)
            subtitleDelegate.applyVideoFiltersNativeAsync(holder)
            audioDelegate.updateAudioFocusForActiveHolders()

            // Refresh callback ownership even when reusing an already attached native handle.
            boundSurface?.let { sv -> surfaceCoordinator.attachSurfaceToHolder(holder, sv) }
            publishSlotState(holder)
            listeners.forEach { it.onPoolChanged() }

            val quota = request.quota
            if (quota != null) {
                val acquired = StreamCapacity.device.watch(
                    holder,
                    quota,
                    isAudible = { holder.playWhenReady && holder.volumeFactor > 0f },
                ) {
                    holder.providerDrain.begin()
                    runOnMain {
                        val isCurrent = synchronized(stateLock) { slotHolders[slotId] === holder }
                        if (isCurrent && !holder.isDisposedOrDestroying()) {
                            holder.stoppingIntentionally = true
                            holder.openJob?.cancel()
                            holder.openJob = null
                            releaseHolderMediaSession(holder)
                            val routedSession = releaseDohSession(holder)
                            holder.providerDrain.stopRouted(holder.nativeExecutor, routedSession) {
                                runCatching { holder.mpv.command(arrayOf("stop")) }
                            }
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_recording_handoff)
                            failActiveHolder(holder, PlaybackErrorCode.RECORDING_HANDOFF, msg, false)
                        }
                    }
                }
                if (!acquired) {
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_provider_conn_limit)
                    failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, false)
                    return@withContext
                }
                holder.providerDrain.onLeaseAcquired(quota.account)
            }

            holder.openJob = scope.launch {
                resolveAndLoadStream(
                    slotId = slotId,
                    holder = holder,
                    request = request,
                    config = config,
                    openToken = openToken,
                    hasPortalResolver = hasPortalResolver,
                    caBundlePath = caBundlePath,
                    envSnapshot = envSnapshot,
                    openStartMs = openStartMs,
                )
            }
        }
    }

    private suspend fun createNativeMpvInstance(
        nativeExecutor: MpvSerialExecutor,
        preInitOptions: Map<String, String>,
        audioOnly: Boolean,
    ): MPVLib? {
        val destroyedMpv = AtomicBoolean(false)
        val createdInstanceRef = AtomicReference<MPVLib?>(null)
        return try {
            nativeExecutor.executeSuspend(
                onDropped = { droppedMpv ->
                    val toDestroy = createdInstanceRef.getAndSet(null) ?: droppedMpv
                    val disposedHere = nativeExecutor.dispose(
                        quiesce = {},
                        destroy = {
                            if (toDestroy != null && destroyedMpv.compareAndSet(false, true)) {
                                runCatching { toDestroy.destroy() }
                            }
                        },
                    )
                    if (!disposedHere && toDestroy != null && destroyedMpv.compareAndSet(false, true)) {
                        runCatching { toDestroy.destroy() }
                    }
                },
            ) {
                val options = if (audioOnly) preInitOptions else MpvSubtitleFonts.configure(preInitOptions, appContext.cacheDir)
                val instance = MPVLib.create(appContext) ?: return@executeSuspend null
                for ((k, v) in options) {
                    instance.setOptionString(k, v)
                }
                if (audioOnly) {
                    instance.setOptionString("vid", "no")
                }
                val ok = runCatching {
                    instance.init()
                    true
                }.getOrDefault(false)
                if (!ok) {
                    runCatching { instance.destroy() }
                    null
                } else {
                    createdInstanceRef.set(instance)
                    instance
                }
            }?.also { createdInstanceRef.set(null) }
        } catch (c: CancellationException) {
            val leaked = createdInstanceRef.getAndSet(null)
            val disposedHere = nativeExecutor.dispose(
                quiesce = {},
                destroy = {
                    if (leaked != null && destroyedMpv.compareAndSet(false, true)) {
                        runCatching { leaked.destroy() }
                    }
                },
            )
            if (!disposedHere && leaked != null && destroyedMpv.compareAndSet(false, true)) {
                runCatching { leaked.destroy() }
            }
            throw c
        }
    }

    private suspend fun CoroutineScope.resolveAndLoadStream(
        slotId: Int,
        holder: AndroidMpvSlotHolder,
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        openToken: SlotLifecycleCoordinator.OpenToken,
        hasPortalResolver: Boolean,
        caBundlePath: String?,
        envSnapshot: AndroidMpvOpenEnvSnapshot,
        openStartMs: Long,
    ) {
        val quota = request.quota
        if (quota != null && !ViewerTransport.awaitHandoffForQuota(quota.account, quota.limit)) {
            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_prev_stream_closing)
            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, true)
            return
        }
        holder.handoffElapsedMs = SystemClock.elapsedRealtime() - openStartMs
        val resolvedResult = if (!hasPortalResolver) {
            Result.success(request)
        } else {
            withContext(Dispatchers.IO) {
                runSuspendCatching {
                    SyncRequests.run { request.materializeAsync() }
                }
            }
        }
        if (!isOpenHolderStillActive(slotId, holder, openToken)) return

        val resolved = resolvedResult.getOrElse { err ->
            val transportErr = CredentialTransportException.find(err)
            val localized = AppLocaleContext.wrap(appContext)
            val code = if (transportErr != null) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE
            val msg = localized.getString(
                if (transportErr != null) R.string.err_provider_requires_https else R.string.err_portal_open_channel,
            )
            failActiveHolder(holder, code, msg, false)
            return
        }

        val resolvedIsVerifiedLocal = !hasPortalResolver &&
            MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, resolved.url)
        if (!MpvStreamSecurity.isAllowedPlaybackUrl(resolved.url, isVerifiedLocalFile = resolvedIsVerifiedLocal)) {
            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, false)
            return
        }

        var activeSmbProxyUrl: String? = null
        var logicalStreamUrl = resolved.url
        var playbackRequestForLoad = resolved
        var skipExternalRedirectValidation = false
        val safPfdRef = AtomicReference<ParcelFileDescriptor?>(null)

        try {
        val isVerifiedSafContentUri = resolvedIsVerifiedLocal &&
            resolved.url.trim().startsWith("content://", ignoreCase = true)
        if (isVerifiedSafContentUri) {
            val openedPfd = withContext(Dispatchers.IO) {
                MpvStreamSecurity.openValidatedSafReadOnlyFd(appContext, resolved.url)
            }
            if (!isOpenHolderStillActive(slotId, holder, openToken)) {
                runCatching { openedPfd?.close() }
                return
            }
            if (openedPfd == null) {
                val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, false)
                return
            }
            safPfdRef.set(openedPfd)
            skipExternalRedirectValidation = true
            playbackRequestForLoad = resolved.copy(headers = emptyMap())
        }

        if (PlexSmbUri.isAnySmbUri(resolved.url)) {
            val proxyUrl = withContext(Dispatchers.IO) {
                val route = resolveSmbLoopbackUrlOffMain(resolved)
                val adopted = synchronized(stateLock) {
                    if (isActive && !holder.isDisposedOrDestroying() &&
                        slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    ) {
                        holder.activeSmbProxyUrl = route
                        true
                    } else false
                }
                if (!adopted) revokeSmbLoopbackRoute(route)
                route.takeIf { adopted }
            }
            if (!isOpenHolderStillActive(slotId, holder, openToken)) return
            if (!proxyUrl.isNullOrBlank()) {
                activeSmbProxyUrl = proxyUrl
                skipExternalRedirectValidation = true
                val fallbackHttpUrl = SharedMpvStreamSecurity.extractSmbFallbackHeader(resolved.headers)
                    ?.takeIf { MpvStreamSecurity.isHttpOrHttpsUrl(it) }
                if (fallbackHttpUrl != null) {
                    holder.pendingSmbFallbackRequest = resolved.copy(
                        url = fallbackHttpUrl,
                        headers = SharedMpvStreamSecurity.stripSmbFallbackHeader(resolved.headers),
                        resolvePortalLink = null,
                        resolvePortalLinkSuspend = null,
                    )
                    holder.pendingSmbFallbackConfig = config
                    holder.pendingSmbFallbackResumePosMs = if (!holder.isLive) {
                        holder.pendingSeekMs.takeIf { it > 0L && it != C.TIME_UNSET && it != PlaybackConstants.TIME_UNSET }
                            ?: PlaybackConstants.TIME_UNSET
                    } else {
                        PlaybackConstants.TIME_UNSET
                    }
                } else {
                    holder.pendingSmbFallbackRequest = null
                    holder.pendingSmbFallbackConfig = null
                    holder.pendingSmbFallbackResumePosMs = PlaybackConstants.TIME_UNSET
                }
                playbackRequestForLoad = resolved.copy(
                    url = proxyUrl,
                    headers = emptyMap(),
                )
            } else {
                val fallbackHttpUrl = SharedMpvStreamSecurity.extractSmbFallbackHeader(resolved.headers)
                    ?.takeIf { MpvStreamSecurity.isHttpOrHttpsUrl(it) }
                if (fallbackHttpUrl != null) {
                    playbackRequestForLoad = resolved.copy(
                        url = fallbackHttpUrl,
                        headers = SharedMpvStreamSecurity.stripSmbFallbackHeader(resolved.headers),
                        resolvePortalLink = null,
                        resolvePortalLinkSuspend = null,
                    )
                    logicalStreamUrl = fallbackHttpUrl
                } else {
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                    failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, false)
                    return
                }
            }
        }

        val subtitleMainRequest: ResolvedPlaybackRequest
        val finalRequest = if (skipExternalRedirectValidation) {
            val subMainRequest = MpvOptionsBuilder.resolveSubtitleValidationRequest(
                resolved = resolved,
                playbackRequestForLoad = playbackRequestForLoad,
            )
            subtitleMainRequest = subMainRequest
            playbackRequestForLoad
        } else {
            val redirectResult = withContext(Dispatchers.IO) {
                MpvStreamSecurity.resolveAuthenticatedRedirects(
                    request = playbackRequestForLoad,
                    isLive = config.isLive,
                    isVerifiedLocalFile = resolvedIsVerifiedLocal,
                )
            }
            holder.redirectElapsedMs = SystemClock.elapsedRealtime() - openStartMs
            if (!isOpenHolderStillActive(slotId, holder, openToken)) return

            val resolvedFinal = when (redirectResult) {
                is MpvStreamSecurity.RedirectResolutionResult.Success -> redirectResult.request
                is MpvStreamSecurity.RedirectResolutionResult.NetworkFailure -> {
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                    failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, true)
                    return
                }
                is MpvStreamSecurity.RedirectResolutionResult.Blocked -> {
                    val transportErr = redirectResult.cause?.let { CredentialTransportException.find(it) }
                    val code = if (transportErr != null) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE
                    val msg = AppLocaleContext.wrap(appContext).getString(
                        if (transportErr != null) R.string.err_provider_requires_https else R.string.err_channel_could_not_play,
                    )
                    failActiveHolder(holder, code, msg, false)
                    return
                }
            }
            val subMainRequest = MpvStreamSecurity.subtitleRequestAfterRedirects(playbackRequestForLoad, resolvedFinal)
            subtitleMainRequest = subMainRequest
            logicalStreamUrl = resolvedFinal.url
            resolvedFinal
        }

        if (!isOpenHolderStillActive(slotId, holder, openToken)) {
            revokeSmbLoopbackRoute(activeSmbProxyUrl)
            return
        }

        if (!skipExternalRedirectValidation &&
            MpvStreamSecurity.requiresMpvTlsCaBundle(finalRequest.url, usingHttpProxy = false) &&
            caBundlePath.isNullOrBlank()
        ) {
            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, false)
            return
        }

        holder.activeSmbProxyUrl?.takeIf { it != activeSmbProxyUrl }?.let(::revokeSmbLoopbackRoute)
        holder.activeSmbProxyUrl = activeSmbProxyUrl
        val routed = withContext(Dispatchers.IO) {
            runSuspendCatching {
                val session = dohRouter.register(
                    request = finalRequest,
                    subtitles = emptyList(),
                    subtitleMainRequest = subtitleMainRequest,
                )
                if (session != null) {
                    val adopted = synchronized(stateLock) {
                        if (isActive && !holder.stoppingIntentionally && !holder.isDisposedOrDestroying() &&
                            slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                        ) {
                            holder.dohSession = session
                            true
                        } else false
                    }
                    if (!adopted) {
                        session.close()
                        throw CancellationException("Playback superseded")
                    }
                }
                session
            }
        }
        if (holder.stoppingIntentionally || !isOpenHolderStillActive(slotId, holder, openToken)) return
        val session = routed.getOrElse { failure ->
            val blocked = failure is IllegalArgumentException
            val msg = AppLocaleContext.wrap(appContext).getString(
                if (blocked) R.string.err_stream_target_blocked else R.string.err_channel_could_not_play,
            )
            failActiveHolder(
                holder,
                if (blocked) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE,
                msg,
                !blocked,
            )
            return
        }
        val loadRequest = session?.request ?: finalRequest
        holder.validatedExternalSubtitles = emptyList()
        holder.streamUrl = logicalStreamUrl
        val (rewrittenUrl, _) = if (skipExternalRedirectValidation) {
            loadRequest.url to null
        } else {
            LanHostAddressPolicy.rewritePlexDirectForMpv(loadRequest.url)
        }
        val resolvedOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = loadRequest,
            config = config,
            audioAttemptStage = holder.audioStage,
            caBundlePath = caBundlePath,
            bluetoothAudioActive = holder.bluetoothAudioActive,
            memoryTier = holder.memoryTier,
            useGpuNext = holder.activeVo == "gpu-next",
            hwdecCodecs = envSnapshot.hwdecCodecs,
            pictureControls = holder.pictureControls,
            loudnessMode = holder.loudnessMode,
        )
        session?.applyDemuxerOptions(resolvedOpts)
        val playWhenReady = holder.desiredPlayWhenReady
        val hasPendingResumeSeek = !holder.isLive &&
            holder.pendingSeekMs > 0L &&
            holder.pendingSeekMs != C.TIME_UNSET &&
            holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
        val handedSafPfdRef = AtomicReference<ParcelFileDescriptor?>(safPfdRef.getAndSet(null))
        val submitted = holder.nativeExecutor.submit {
            val ownedPfd = handedSafPfdRef.getAndSet(null)
            if (holder.isDisposedOrDestroying() || holder.stoppingIntentionally) {
                runCatching { ownedPfd?.close() }
                return@submit
            }
            val effectiveLoadTarget = if (ownedPfd != null) {
                formatSafFdCloseUrl(ownedPfd.detachFd()) ?: run {
                    return@submit
                }
            } else {
                rewrittenUrl
            }
            for (key in MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS) {
                runCatching { holder.mpv.setOptionString(key, resolvedOpts[key] ?: "") }
            }
            val shouldPauseAtLoad = !playWhenReady ||
                hasPendingResumeSeek ||
                ((!holder.isMultiView || holder.volumeFactor > 0f) && !audioDelegate.hasAudioFocus)
            runCatching { holder.mpv.setPropertyBoolean("pause", shouldPauseAtLoad) }
            config.mpvSubtitleSelection?.let { sid ->
                runCatching { holder.mpv.setPropertyString("sid", sid) }
            }
            holder.loadfileSubmitted = true
            runCatching { holder.mpv.command(arrayOf("loadfile", effectiveLoadTarget, "replace")) }
        }
        if (!submitted) {
            runCatching { handedSafPfdRef.getAndSet(null)?.close() }
        }
        holder.loadfileElapsedMs = SystemClock.elapsedRealtime() - openStartMs
        publishSlotState(holder)
        scheduleSwDecoderFallbackWatchdog(slotId, holder)

        // Video is already submitted. Prioritize the selected language and give
        // all optional tracks one deadline, tied to this holder's openJob.
        if (config.activeSubtitles.isNotEmpty()) kotlinx.coroutines.withTimeoutOrNull(12_000L) {
            for (sub in config.activeSubtitles.sortedByDescending { it.isDefault }) {
                if (!isOpenHolderStillActive(slotId, holder, openToken) || holder.stoppingIntentionally) break
                val tracks = runSuspendCatching {
                    withContext(Dispatchers.IO) {
                        val validated = subtitleDelegate.validateSidecar(
                            sub, subtitleMainRequest, resolvedIsVerifiedLocal,
                        )
                        if (validated.isEmpty()) return@withContext validated
                        val sidecar = dohRouter.register(
                            finalRequest, validated, subtitleMainRequest = subtitleMainRequest, subtitlesOnly = true,
                        ) ?: return@withContext validated
                        val adopted = synchronized(stateLock) {
                            if (!isActive || holder.stoppingIntentionally || holder.isDisposedOrDestroying() ||
                                slotHolders[slotId] !== holder || !lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                            ) false else holder.subtitleSessions.add(sidecar)
                        }
                        if (!adopted) sidecar.close()
                        if (adopted) sidecar.subtitles else emptyList()
                    }
                }.getOrNull().orEmpty()
                if (tracks.isEmpty() || !isOpenHolderStillActive(slotId, holder, openToken) || holder.stoppingIntentionally) continue
                holder.validatedExternalSubtitles += tracks
                // FILE_LOADED consumes earlier tracks. Later results join the same native queue.
                if (holder.externalSubtitlesApplied) holder.nativeExecutor.submit {
                    if (!holder.isDisposedOrDestroying() && !holder.stoppingIntentionally) {
                        subtitleDelegate.applyExternalSubtitlesOnNativeThread(holder, tracks)
                    }
                }
            }
        }
        } finally {
            runCatching { safPfdRef.getAndSet(null)?.close() }
        }
    }

    private fun scheduleSwDecoderFallbackWatchdog(slotId: Int, holder: AndroidMpvSlotHolder) {
        val hwEnabled = holder.decoderMode != VideoDecoderMode.SOFTWARE
        holder.swFallbackJob?.cancel()
        if (!hwEnabled || !holder.playWhenReady || holder.swFallbackAttempted) return
        holder.swFallbackJob = scope.launch {
            var lastPosition = holder.lastKnownPositionMs
            var lastBuffered = holder.lastKnownBufferSec
            var advancingSeconds = 0
            while (advancingSeconds < 10) {
                delay(1_000L)
                if (holder.isDisposedOrDestroying() || holder.firstFrameRendered ||
                    holder.videoWidth > 0 || holder.audioOnly || holder.radioConfirmed ||
                    holder.status == SlotPlaybackStatus.IDLE || holder.status == SlotPlaybackStatus.ERROR ||
                    synchronized(stateLock) { slotHolders[slotId] !== holder }
                ) return@launch
                val progressed = holder.lastKnownPositionMs > lastPosition ||
                    holder.lastKnownBufferSec > lastBuffered
                if (!holder.hasMediaItem || !holder.playWhenReady || isBackgroundAudioOnly()) {
                    advancingSeconds = 0
                } else if (progressed) {
                    advancingSeconds++
                }
                lastPosition = holder.lastKnownPositionMs
                lastBuffered = holder.lastKnownBufferSec
            }
            val active = synchronized(stateLock) { slotHolders[slotId] === holder }
            if (!active || holder.isDisposedOrDestroying() || holder.swFallbackAttempted) return@launch
            val metrics = withContext(Dispatchers.IO) {
                holder.nativeExecutor.executeSuspend { subtitleDelegate.readVideoMetricsNative(holder) }
            }
            val stillActive = synchronized(stateLock) { slotHolders[slotId] === holder }
            if (!stillActive || holder.isDisposedOrDestroying() || holder.swFallbackAttempted) return@launch
            if (metrics != null) {
                subtitleDelegate.applyVideoMetricsAndNotify(holder, metrics)
            }
            if (holder.videoWidth > 0 ||
                holder.firstFrameRendered ||
                !holder.playWhenReady || holder.audioOnly || isBackgroundAudioOnly() ||
                holder.status == SlotPlaybackStatus.ERROR ||
                holder.status == SlotPlaybackStatus.IDLE
            ) {
                return@launch
            }
            holder.swFallbackAttempted = true
            holder.decoderMode = VideoDecoderMode.SOFTWARE
            holder.nativeExecutor.submit {
                holder.mpv.setPropertyString("hwdec", "no")
            }
            publishSlotState(holder)
        }
    }

    private fun CoroutineScope.isOpenHolderStillActive(
        slotId: Int,
        holder: AndroidMpvSlotHolder,
        openToken: SlotLifecycleCoordinator.OpenToken,
    ): Boolean = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
        slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
    }

    companion object {
        internal fun formatSafFdCloseUrl(detachedFd: Int): String? =
            if (detachedFd > 0) "fdclose://$detachedFd" else null
    }
}
