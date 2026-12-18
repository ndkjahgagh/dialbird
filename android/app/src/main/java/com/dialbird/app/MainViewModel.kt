package com.dialbird.app

import com.dialbird.app.data.config.runSuspendCatching
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.i18n.AndroidStrings
import com.dialbird.app.player.AndroidDualPlaybackEngine
import com.dialbird.app.player.AndroidMedia3PlaybackEngine
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.LazyMpvPlaybackEngineProxy
import com.dialbird.app.player.AssOverlayController
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.AndroidDvrPlatform
import com.dialbird.app.vm.core.AndroidJellyfinPlatform
import com.dialbird.app.vm.core.AndroidLanPlatform
import com.dialbird.app.vm.core.AndroidLocaleHost
import com.dialbird.app.vm.core.AndroidMedia3TilePlayback
import com.dialbird.app.vm.core.AndroidMultiViewPlatform
import com.dialbird.app.vm.core.AndroidPlaybackServiceHook
import com.dialbird.app.vm.core.AndroidPlexPlatform
import com.dialbird.app.vm.core.AndroidReminderAlarms
import com.dialbird.app.vm.core.AndroidSourceSyncPlatform
import com.dialbird.app.vm.core.AndroidStorePlatformHost
import com.dialbird.app.vm.core.AndroidTvHomeHook
import com.dialbird.app.vm.core.AndroidVodDownloadPlatformHost
import com.dialbird.app.vm.core.CredentialJellyfinSecretStore
import com.dialbird.app.vm.core.CredentialPlexSecretStore
import com.dialbird.app.vm.core.CredentialSmbDvrSecretStore
import com.dialbird.app.vm.core.DialbirdCastDevice
import com.dialbird.app.vm.core.LazyCredentialStoreProxy
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.RoomMultiViewStore
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import com.dialbird.app.vm.core.SharedPrefsSportsPrefs
import com.dialbird.app.vm.core.SharedPrefsSyncPrefs
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodDownloadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Thin Android [AndroidViewModel] adapter owning Android-specific services ([IptvPlayerPool],
 * [CredentialStore], external player intent handoff, Cast UI bridge) and delegating shared
 * state and business logic to [DialbirdStore] in `:core-vm`.
 */
class MainViewModel(
    app: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : AndroidViewModel(app) {

    private val androidPrefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    private val db: DialbirdDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DialbirdDatabase.getInstance(app)
    }
    // Deferred so MainViewModel.<init> never blocks the UI thread on CredentialStore's Keystore lock
    // while DialbirdApplication warms EncryptedSharedPreferences on Dispatchers.IO (APP-P2-1).
    val secretStore: CredentialStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CredentialStore.getInstance(app)
    }
    private val lazySecretProxy = LazyCredentialStoreProxy { secretStore }
    private val initialCustomSeedPending = BuildConfig.HAS_CUSTOM_SEED ||
        androidPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)
    val playerPool = IptvPlayerPool(app)
    val media3PlaybackEngine = AndroidMedia3PlaybackEngine(playerPool)
    // Construct libmpv engine lazily so cold startup pays zero cost unless a stream routes/falls back to libmpv.
    val mpvPlaybackEngine: AndroidMpvPlaybackEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidMpvPlaybackEngine(app)
    }
    private val lazyMpvProxy = LazyMpvPlaybackEngineProxy(factory = { mpvPlaybackEngine })
    val assOverlayController = AssOverlayController()
    val playbackEngine = AndroidDualPlaybackEngine(media3PlaybackEngine, lazyMpvProxy)
    private val androidStrings = AndroidStrings(app)
    private lateinit var androidCastBridge: AndroidCastBridge

    sealed interface ExternalPlayerLaunchEvent {
        data class Launch(
            val request: com.dialbird.app.data.config.ResolvedPlaybackRequest,
            val title: String,
            val isCurrentStream: Boolean,
            val startPositionMs: Long = 0L,
        ) : ExternalPlayerLaunchEvent

        data object Aborted : ExternalPlayerLaunchEvent
    }

    private val _externalPlayerLaunchEvents = Channel<ExternalPlayerLaunchEvent>(Channel.BUFFERED)
    val externalPlayerLaunchEvents: Flow<ExternalPlayerLaunchEvent> = _externalPlayerLaunchEvents.receiveAsFlow()

    val store = DialbirdStore(
        parentScope = viewModelScope,
        prefs = AndroidSharedPreferencesStore(androidPrefs),
        parental = ParentalControls(app),
        secretStore = lazySecretProxy,
        smbSecretStore = CredentialSmbDvrSecretStore { secretStore },
        jellyfinSecretStore = CredentialJellyfinSecretStore { secretStore },
        dbProvider = { db },
        playbackEngine = playbackEngine,
        storePlatform = AndroidStorePlatformHost(app, savedStateHandle),
        playbackServiceHook = AndroidPlaybackServiceHook(app),
        tvHomeHook = AndroidTvHomeHook(app),
        localeHost = AndroidLocaleHost(app, viewModelScope),
        dvrPlatform = AndroidDvrPlatform(app, androidPrefs),
        jellyfinPlatform = AndroidJellyfinPlatform(app),
        sourceSyncPlatform = AndroidSourceSyncPlatform(app),
        syncPrefs = SharedPrefsSyncPrefs(androidPrefs),
        tilePlayback = AndroidMedia3TilePlayback(playerPool),
        multiViewPlatform = AndroidMultiViewPlatform(
            app = app,
            prefs = androidPrefs,
            savedStateHandle = savedStateHandle,
            tileIdsKey = DialbirdStoreKeys.KEY_MV_TILE_IDS,
        ),
        multiViewStore = RoomMultiViewStore { db },
        reminderAlarms = AndroidReminderAlarms(app),
        reminderStore = LazyRoomReminderStore { db },
        sportsPrefs = SharedPrefsSportsPrefs(androidPrefs),
        lanPlatform = AndroidLanPlatform(app),
        strings = androidStrings,
        httpClient = IptvHttpClient(),
        castBridgeFactory = { ops ->
            AndroidCastBridge(
                ops = ops,
                castDevice = DialbirdCastDevice(com.dialbird.app.cast.DialbirdCastController(app)),
                castPrefs = SharedPrefsCastPrefs(androidPrefs),
            ).also { androidCastBridge = it }
        },
        tmdbSecretStore = lazySecretProxy,
        userSyncSecretStore = lazySecretProxy,
        vodDownloadPlatform = AndroidVodDownloadPlatformHost(app),
        plexSecretStore = CredentialPlexSecretStore { secretStore },
        plexPlatform = AndroidPlexPlatform(app),
        initialCustomSeedPresent = initialCustomSeedPending,
        runCustomSeedBootstrap = if (!initialCustomSeedPending) null else {
            {
                runCatching {
                    CustomSeedApplier.applyIfNeededSuspend(
                        context = app,
                        prefs = androidPrefs,
                        dbProvider = { db },
                        secretStore = secretStore,
                        expectSeedAsset = BuildConfig.HAS_CUSTOM_SEED,
                    )
                    CustomSeedBootstrapResult(
                        state = CustomSeedBootstrapState.NONE_OR_DONE,
                        seedPresent = true,
                    )
                }.getOrElse { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    val scrubbed = com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
                        .scrubEndpointsAndCredentials(err.message.orEmpty())
                        .ifBlank { androidStrings.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED) }
                    CustomSeedBootstrapResult(
                        state = CustomSeedBootstrapState.FAILED,
                        errorMessage = scrubbed,
                        seedPresent = true,
                        recoveryRequired = androidPrefs.getBoolean(
                            CustomSeedImporter.PREF_SEED_RECOVERY_PENDING,
                            false,
                        ),
                    )
                }
            }
        },
    )

    val uiState: StateFlow<MainUiState> = store.uiState
    internal val isMultiViewSectionFlow: StateFlow<Boolean> = uiState
        .map { it.activeSection == NavSection.MULTI_VIEW && !it.singlePlayer.isSinglePlayerOpen }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            uiState.value.let { it.activeSection == NavSection.MULTI_VIEW && !it.singlePlayer.isSinglePlayerOpen },
        )
    internal val singlePlayerAspectFlow: StateFlow<com.dialbird.app.ui.SinglePlayerAspectInfo> = uiState
        .map {
            com.dialbird.app.ui.SinglePlayerAspectInfo(
                displayAspectRatio = it.singlePlayer.displayAspectRatio,
                decodedWidth = it.singlePlayer.decodedWidth,
                decodedHeight = it.singlePlayer.decodedHeight,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            uiState.value.singlePlayer.let {
                com.dialbird.app.ui.SinglePlayerAspectInfo(
                    displayAspectRatio = it.displayAspectRatio,
                    decodedWidth = it.decodedWidth,
                    decodedHeight = it.decodedHeight,
                )
            },
        )
    val castProgress: StateFlow<CastPlaybackProgress> get() = store.castProgress
    val playbackActive: StateFlow<Boolean> = store.playbackActive
    val playerPoolRevision: StateFlow<Int> = store.playerPoolRevision
    val activeEngineBackendFlow: StateFlow<String> = playbackEngine.slots
        .map { slots ->
            slots[0]?.activeEngineBackend?.takeIf { it.isNotBlank() } ?: AndroidMedia3PlaybackEngine.BACKEND_NAME
        }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            AndroidMedia3PlaybackEngine.BACKEND_NAME,
        )

    // Initialized AFTER uiState and all StateFlows above so early/concurrent NetworkCallback
    // invocations during cold start never observe an uninitialized uiState backing field.
    private val connectivityManager: ConnectivityManager? =
        runCatching { app.getSystemService(ConnectivityManager::class.java) }.getOrNull()
    private var plexNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkTracker = NetworkConnectivityTracker()
    private val networkCallbacksActive = AtomicBoolean(false)
    private val plexConnectivityDebounceJob = AtomicReference<Job?>(null)
    private val vodDownloadTimeoutListener = VodDownloadService.TimeoutListener { _, _ ->
        pauseActiveVodDownloadsForServiceTimeout()
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { runCatching { secretStore } }
        VodDownloadService.registerTimeoutListener(vodDownloadTimeoutListener)
        registerPlexConnectivityCallback()
    }

    private fun scheduleDebouncedPlexConnectivityRefresh() {
        val next = viewModelScope.launch {
            delay(PLEX_CONNECTIVITY_DEBOUNCE_MS)
            if (networkCallbacksActive.get() && uiState.value.enabledModules.plex) {
                store.onNetworkConnectivityChanged()
            }
        }
        plexConnectivityDebounceJob.getAndSet(next)?.cancel()
    }

    private fun registerPlexConnectivityCallback() {
        val cm = connectivityManager ?: return
        networkCallbacksActive.set(true)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!networkCallbacksActive.get()) return
                store.onConnectivityRestored()
                val decision = networkTracker.onAvailable(network.networkHandle)
                if (decision == NetworkTransitionDecision.REFRESH_PLEX) {
                    val currentState = runCatching { uiState.value }.getOrNull() ?: return
                    if (currentState.enabledModules.plex) {
                        scheduleDebouncedPlexConnectivityRefresh()
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!networkCallbacksActive.get()) return
                val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (hasInternet && validated) {
                    store.onConnectivityRestored()
                }
                val decision = networkTracker.onCapabilitiesChanged(
                    networkHandle = network.networkHandle,
                    transportMask = DialbirdApplication.extractTransportMask(networkCapabilities),
                    hasInternet = hasInternet,
                    validated = validated,
                )
                when (decision) {
                    NetworkTransitionDecision.REFRESH_PLEX -> {
                        val currentState = runCatching { uiState.value }.getOrNull() ?: return
                        if (currentState.enabledModules.plex) {
                            scheduleDebouncedPlexConnectivityRefresh()
                        }
                    }
                    NetworkTransitionDecision.CANCEL_PENDING -> {
                        plexConnectivityDebounceJob.getAndSet(null)?.cancel()
                    }
                    NetworkTransitionDecision.IGNORE -> Unit
                }
            }

            override fun onLost(network: Network) {
                if (!networkCallbacksActive.get()) return
                when (networkTracker.onLost(network.networkHandle)) {
                    NetworkTransitionDecision.CANCEL_PENDING -> {
                        plexConnectivityDebounceJob.getAndSet(null)?.cancel()
                    }
                    NetworkTransitionDecision.REFRESH_PLEX -> {
                        val currentState = runCatching { uiState.value }.getOrNull() ?: return
                        if (currentState.enabledModules.plex) {
                            scheduleDebouncedPlexConnectivityRefresh()
                        }
                    }
                    NetworkTransitionDecision.IGNORE -> Unit
                }
            }
        }
        val registered = runCatching {
            cm.registerDefaultNetworkCallback(cb)
            true
        }.getOrDefault(false)
        if (registered) {
            plexNetworkCallback = cb
        } else {
            networkCallbacksActive.set(false)
        }
    }

    private fun pauseActiveVodDownloadsForServiceTimeout() {
        val activeIds = uiState.value.vodDownloads
            .asSequence()
            .filter {
                it.status == VodDownloadEntity.STATUS_DOWNLOADING ||
                    it.status == VodDownloadEntity.STATUS_QUEUED
            }
            .map { it.downloadId }
            .toList()
        for (id in activeIds) {
            store.pauseVodDownloadForSystem(id)
        }
        store.cancelSmartSyncDownloadsForServiceTimeout()
    }

    // ==================== ANDROID RECORDING / MEDIA3 HELPERS ====================

    @OptIn(UnstableApi::class)
    fun createSavedRecordingPlayer(
        channelId: String? = null,
        smbRelativePath: String? = null,
        expectedTargetId: String? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
        isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
    ): ExoPlayer {
        val resolvedAllowPrivateLan = allowPrivateLan || (
            allowedHttpOriginBaseUrl?.trim()?.takeIf { it.isNotEmpty() }?.toParsedHttpUrlOrNull()?.let { parsed ->
                StreamUrlResolver.isPrivateLanHostString(parsed.host) ||
                    StreamUrlResolver.isConfiguredDispatcharrOrigin(parsed)
            } == true
            )
        return playerPool.createSavedRecordingPlayer(
            config = store.currentEngineConfig(channelId = channelId),
            smbDataSourceFactory = SmbDataSourceFactory(
                configProvider = { secretStore.getSmbDvrConfig() },
                relativePath = smbRelativePath,
                expectedTargetId = expectedTargetId,
                isGrowingProvider = isExternalPartGrowingProvider,
                sessionPool = playerPool.getOrCreateSmbMedia3SessionPool(),
            ),
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            allowPrivateLan = resolvedAllowPrivateLan,
            isExternalPartGrowingProvider = isExternalPartGrowingProvider,
        )
    }

    fun copyPlaybackDetails(context: Context) {
        val clean = store.buildRedactedPlaybackDetailsText()
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cb != null) {
            val copied = try {
                cb.setPrimaryClip(ClipData.newPlainText("Dialbird Playback Details", clean))
                true
            } catch (_: RuntimeException) {
                false
            }
            if (copied) {
                showToast(androidStrings.str(VmStringKey.PLAYER_DETAILS_COPIED))
            }
        }
    }

    private fun canHandOffExternally(): Boolean = uiState.value.let {
        !it.isMutationRestricted && ParentalGate.allowsExternalHandoff(it.effectiveParentRules)
    }

    /**
     * Resolves the current stream off-main without capturing any Activity reference (APP-P1-9),
     * then emits a one-shot [ExternalPlayerLaunchEvent] collected by the started [MainActivity].
     */
    fun requestOpenCurrentStreamInExternalPlayer(onNotLaunched: () -> Unit = {}) {
        if (!canHandOffExternally()) {
            onNotLaunched()
            _externalPlayerLaunchEvents.trySend(ExternalPlayerLaunchEvent.Aborted)
            showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        if (uiState.value.singlePlayer.errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED) {
            onNotLaunched()
            _externalPlayerLaunchEvents.trySend(ExternalPlayerLaunchEvent.Aborted)
            ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS.resolveMessage(getApplication())?.let(::showToast)
            return
        }
        val target = store.activeTarget
        viewModelScope.launch {
            var dispatched = false
            try {
                val resolvedPair = withContext(Dispatchers.IO) {
                    runSuspendCatching {
                        store.resolveCurrentPlaybackRequestCandidates(target)
                    }.getOrNull()
                }
                if (!store.isHostForeground || store.activeTarget != target) return@launch
                if (resolvedPair == null || resolvedPair.first.isEmpty()) {
                    if (uiState.value.singlePlayer.errorMessage == null) {
                        showToast(androidStrings.str(VmStringKey.ERR_EXTERNAL_URL_RESOLVE))
                    }
                    return@launch
                }
                val (candidates, title) = resolvedPair
                var selectedRequest: com.dialbird.app.data.config.ResolvedPlaybackRequest? = null
                var lastBlockReason: ExternalPlayerLauncher.Result? = null
                for (cand in candidates) {
                    val mat = withContext(Dispatchers.IO) {
                        runSuspendCatching { cand.materialize() }.getOrNull()
                    } ?: continue
                    val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(mat) }
                    if (blocked == null) {
                        selectedRequest = mat
                        break
                    }
                    lastBlockReason = blocked
                }
                if (!store.isHostForeground || store.activeTarget != target) return@launch
                if (selectedRequest == null) {
                    if (lastBlockReason != null) {
                        lastBlockReason.resolveMessage(getApplication())?.let(::showToast)
                    } else if (uiState.value.singlePlayer.errorMessage == null) {
                        showToast(androidStrings.str(VmStringKey.ERR_EXTERNAL_URL_RESOLVE))
                    }
                    return@launch
                }
                if (!canHandOffExternally()) {
                    showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                    return@launch
                }
                // M47: Pass current non-live playback position to the external player so it can resume
                // instead of restarting at 0:00 and overwriting the saved resume point on return.
                val startPosMs = if (target is ActivePlaybackTarget.LiveChannel) {
                    0L
                } else {
                    val slotPos = if (playbackEngine.hasSlot(0)) {
                        playbackEngine.acquireSlot(0).currentPositionMs()?.takeIf { it > 0L }
                    } else {
                        null
                    }
                    val rawPos = slotPos ?: 0L
                    when (target) {
                        is ActivePlaybackTarget.PlexItemTarget -> target.plan.partSpan?.titleTime(rawPos) ?: rawPos
                        else -> rawPos
                    }.coerceAtLeast(0L)
                }
                _externalPlayerLaunchEvents.send(
                    ExternalPlayerLaunchEvent.Launch(
                        request = selectedRequest,
                        title = title,
                        isCurrentStream = true,
                        startPositionMs = startPosMs,
                    ),
                )
                dispatched = true
            } finally {
                if (!dispatched) {
                    onNotLaunched()
                    _externalPlayerLaunchEvents.trySend(ExternalPlayerLaunchEvent.Aborted)
                }
            }
        }
    }

    fun requestOpenChannelInExternalPlayer(
        channel: ChannelEntity,
        onNotLaunched: () -> Unit = {},
    ) {
        if (!canHandOffExternally()) {
            onNotLaunched()
            _externalPlayerLaunchEvents.trySend(ExternalPlayerLaunchEvent.Aborted)
            showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        viewModelScope.launch {
            var dispatched = false
            try {
                val authoritative = store.resolveAuthoritativeChannel(channel)
                val hydrated = withContext(Dispatchers.IO) {
                    if (authoritative.streamRef.isEmpty()) {
                        db.channelDao().getById(authoritative.channelId) ?: authoritative
                    } else {
                        authoritative
                    }
                }
                if (!store.allowsChannelWithPrefs(hydrated)) return@launch
                val candidates = withContext(Dispatchers.IO) {
                    runSuspendCatching {
                        val sp = store.uiState.value.singlePlayer
                        val activeCandidates = if (sp.isSinglePlayerOpen && sp.activeChannelId == hydrated.channelId) {
                            store.resolveCurrentPlaybackRequestCandidates(store.activeTarget)?.first
                        } else {
                            null
                        }
                        if (activeCandidates != null) {
                            activeCandidates
                        } else {
                            val mvTileIdx = if (store.uiState.value.activeSection == NavSection.MULTI_VIEW) {
                                store.uiState.value.multiView.tileChannels.indexOfFirst { it.channelId == hydrated.channelId }
                            } else {
                                -1
                            }
                            val preferredDns = if (mvTileIdx >= 0) {
                                store.multiView.currentTileDnsIndex(mvTileIdx, hydrated.channelId)
                            } else {
                                0
                            }
                            store.liveRequestCandidates(hydrated, preferredDnsIndex = preferredDns)
                        }
                    }.getOrDefault(emptyList())
                }
                if (candidates.isEmpty()) {
                    showToast(androidStrings.str(VmStringKey.ERR_UNABLE_OPEN_CHANNEL))
                    return@launch
                }
                var req: com.dialbird.app.data.config.ResolvedPlaybackRequest? = null
                var lastBlocked: ExternalPlayerLauncher.Result? = null
                for (cand in candidates) {
                    val mat = withContext(Dispatchers.IO) {
                        runSuspendCatching { cand.materialize() }.getOrNull()
                    } ?: continue
                    val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(mat) }
                    if (blocked == null) {
                        req = mat
                        break
                    }
                    lastBlocked = blocked
                }
                if (req == null) {
                    if (lastBlocked != null) {
                        lastBlocked.resolveMessage(getApplication())?.let(::showToast)
                    } else {
                        showToast(androidStrings.str(VmStringKey.ERR_UNABLE_OPEN_CHANNEL))
                    }
                    return@launch
                }
                if (store.isHostForeground &&
                    canHandOffExternally() &&
                    store.allowsChannelWithPrefs(hydrated)
                ) {
                    _externalPlayerLaunchEvents.send(
                        ExternalPlayerLaunchEvent.Launch(
                            request = req,
                            title = hydrated.title,
                            isCurrentStream = false,
                        ),
                    )
                    dispatched = true
                }
            } finally {
                if (!dispatched) {
                    onNotLaunched()
                    _externalPlayerLaunchEvents.trySend(ExternalPlayerLaunchEvent.Aborted)
                }
            }
        }
    }

    internal fun onExternalPlayerLaunchOutcome(
        result: ExternalPlayerLauncher.Result,
        isCurrentStream: Boolean,
    ) {
        if (result == ExternalPlayerLauncher.Result.LAUNCHED) {
            if (isCurrentStream) {
                store.pauseSinglePlayerIfPlaying()
            }
        } else {
            result.resolveMessage(getApplication())?.let(::showToast)
        }
    }

    @Deprecated("Use requestOpenCurrentStreamInExternalPlayer() to avoid passing Activity across IO")
    fun openCurrentStreamInExternalPlayer(
        @Suppress("UNUSED_PARAMETER") context: Context,
        onNotLaunched: () -> Unit = {},
    ) = requestOpenCurrentStreamInExternalPlayer(onNotLaunched)

    @Deprecated("Use requestOpenChannelInExternalPlayer() to avoid passing Activity across IO")
    fun openChannelInExternalPlayer(
        @Suppress("UNUSED_PARAMETER") context: Context,
        channel: ChannelEntity,
        onNotLaunched: () -> Unit = {},
    ) = requestOpenChannelInExternalPlayer(channel, onNotLaunched)

    // ==================== ANDROID CAST UI HELPERS ====================

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) =
        androidCastBridge.showCastPicker(activity, isDarkPalette)

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean =
        androidCastBridge.handleCastVolumeKeyEvent(event)

    fun requestCastChannel(channel: ChannelEntity, activity: FragmentActivity, isDarkPalette: Boolean) =
        androidCastBridge.requestCastChannel(channel, activity, isDarkPalette)

    // ==================== STORE DELEGATES (MainActivity & androidTest) ====================

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") =
        store.handleReminderDeepLink(reminderId, channelId, gameId)
    fun handleDeepLinkChannel(channelId: String) = store.handleDeepLinkChannel(channelId)
    fun handleDeepLinkReplay(replayId: String) = store.handleDeepLinkReplay(replayId)
    fun handleDeepLinkRecording(recordingId: String) = store.handleDeepLinkRecording(recordingId)
    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) =
        store.handleDeepLinkCatchup(channelId, startEpochSec)
    fun handleDeepLinkOfflineVod(downloadId: String) =
        store.handleDeepLinkOfflineVod(downloadId)
    fun openPlexDeepLink(serverMachineId: String, ratingKey: String) =
        store.openPlexDeepLink(serverMachineId, ratingKey)
    fun recordExternalWatchProgress(
        profileId: String,
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
        legacyKey: String? = null,
    ) = store.recordExternalWatchProgress(
        profileId = profileId,
        itemType = itemType,
        itemId = itemId,
        title = title,
        channelId = channelId,
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
        legacyKey = legacyKey,
    )
    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean, tvPipSupported: Boolean = false) =
        store.configureDeviceFormFactor(isTv, pipSupported, tvPipSupported)
    fun canEnterPictureInPicture(): Boolean = store.canEnterPictureInPicture()
    fun relockForPictureInPicture() = store.relockForPictureInPicture()
    fun setInPictureInPictureMode(inPip: Boolean) = store.setInPictureInPictureMode(inPip)
    fun finishOnboarding() = store.finishOnboarding()
    suspend fun submitParentPin(pin: String, create: Boolean): String? = store.submitParentPin(pin, create)
    fun changeParentRules(rules: ParentRules) = store.changeParentRules(rules)
    fun setDvrSafTreeUri(uri: String?) = store.setDvrSafTreeUri(uri)
    fun canAccessRecording(item: Recording): Boolean = store.canAccessRecording(item)
    fun selectSection(section: NavSection) = store.selectSection(section)
    fun setDirectorySearchQuery(q: String) = store.setDirectorySearchQuery(q)
    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = store.searchGuidePrograms(query, includeCatchupDays, limit)
    fun closeSinglePlayer() = store.closeSinglePlayer()
    fun closeSinglePlayer(resumeGuidePreview: Boolean) = store.closeSinglePlayer(resumeGuidePreview)
    fun togglePauseSinglePlayer() = store.togglePauseSinglePlayer()
    fun seekToSinglePlayer(positionMs: Long) = store.seekToSinglePlayer(positionMs)
    fun shouldContinueBackgroundLiveAudio(): Boolean = store.shouldContinueBackgroundLiveAudio()
    fun toggleBackgroundLiveAudioPause(): Boolean = store.toggleBackgroundLiveAudioPause()
    fun stopBackgroundLiveAudio() = store.stopBackgroundLiveAudio()
    fun openCastRemotePlayer() = store.openCastRemotePlayer()
    fun setDefaultUserAgent(ua: String) = store.setDefaultUserAgent(ua)
    fun setAllowedCountries(codes: Set<String>) = store.setAllowedCountries(codes)
    fun setCountryFilterMode(mode: CountryFilterMode) = store.setCountryFilterMode(mode)
    fun showToast(msg: String, action: ToastAction? = null) = store.showToast(msg, action)
    fun completeAfrResyncPauseNow() = store.completeAfrResyncPauseNow()
    fun applyAfrResyncPause(delayMs: Int) = store.applyAfrResyncPause(delayMs)
    fun onForegroundStart() = store.onForegroundStart()
    fun onBackgroundStop(keepLiveAudioAlive: Boolean = false, bgHandoffAttemptId: Long = 0L) =
        store.onBackgroundStop(keepLiveAudioAlive, bgHandoffAttemptId)
    fun updateIptvVodSearchQuery(query: String) = store.updateIptvVodSearchQuery(query)
    fun updateJellyfinSearchQuery(query: String) = store.updateJellyfinSearchQuery(query)
    fun searchPlex(query: String) = store.searchPlex(query)

    override fun onCleared() {
        networkCallbacksActive.set(false)
        plexConnectivityDebounceJob.getAndSet(null)?.cancel()
        VodDownloadService.unregisterTimeoutListener(vodDownloadTimeoutListener)
        plexNetworkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        plexNetworkCallback = null
        store.onCleared()
        assOverlayController.release()
        playerPool.bindAssOverlayController(null)
        playbackEngine.detach()
        super.onCleared()
    }

    internal enum class NetworkTransitionDecision {
        IGNORE,
        REFRESH_PLEX,
        CANCEL_PENDING,
    }

    /**
     * Stateful network transition tracker suppressing the initial cold-start
     * `(onAvailable, onCapabilitiesChanged)` pair and Wi-Fi RSSI capability ticks, while
     * tracking known networks so `onLost` never queries `ConnectivityManager.activeNetwork`.
     */
    internal class NetworkConnectivityTracker {
        private val lock = Any()
        private val knownNetworks = HashMap<Long, DialbirdApplication.NetworkStateFingerprint>()
        private var activeNetworkHandle: Long? = null
        private var initialAvailableHandle: Long? = null
        private var initialCapabilitiesSeen = false

        fun onAvailable(networkHandle: Long): NetworkTransitionDecision = synchronized(lock) {
            val existing = knownNetworks[networkHandle]
            val next = existing?.copy(hasInternet = true) ?: DialbirdApplication.NetworkStateFingerprint(
                networkHandle = networkHandle,
                transportMask = DialbirdApplication.TRANSPORT_MASK_UNKNOWN,
                hasInternet = true,
                validated = false,
            )
            knownNetworks[networkHandle] = next
            if (initialAvailableHandle == null && !initialCapabilitiesSeen) {
                initialAvailableHandle = networkHandle
                activeNetworkHandle = networkHandle
                return@synchronized NetworkTransitionDecision.IGNORE
            }
            val switched = activeNetworkHandle != null && activeNetworkHandle != networkHandle
            activeNetworkHandle = networkHandle
            if (switched) NetworkTransitionDecision.REFRESH_PLEX else NetworkTransitionDecision.IGNORE
        }

        fun onCapabilitiesChanged(
            networkHandle: Long,
            transportMask: Int,
            hasInternet: Boolean,
            validated: Boolean,
        ): NetworkTransitionDecision = synchronized(lock) {
            val prev = knownNetworks[networkHandle]
            val next = DialbirdApplication.NetworkStateFingerprint(
                networkHandle = networkHandle,
                transportMask = transportMask,
                hasInternet = hasInternet,
                validated = validated,
            )
            knownNetworks[networkHandle] = next
            if (!initialCapabilitiesSeen) {
                initialCapabilitiesSeen = true
                if (initialAvailableHandle == null || initialAvailableHandle == networkHandle) {
                    initialAvailableHandle = networkHandle
                    activeNetworkHandle = networkHandle
                    return@synchronized if (hasInternet) {
                        NetworkTransitionDecision.IGNORE
                    } else {
                        NetworkTransitionDecision.CANCEL_PENDING
                    }
                }
            }
            if (!hasInternet) {
                return@synchronized if (knownNetworks.values.none { it.hasInternet }) {
                    NetworkTransitionDecision.CANCEL_PENDING
                } else {
                    NetworkTransitionDecision.IGNORE
                }
            }
            val switchedHandle = activeNetworkHandle != null && activeNetworkHandle != networkHandle
            activeNetworkHandle = networkHandle
            val meaningfulChange = switchedHandle ||
                prev == null ||
                (prev.transportMask != DialbirdApplication.TRANSPORT_MASK_UNKNOWN && prev.transportMask != transportMask) ||
                !prev.hasInternet ||
                (!prev.validated && validated)
            if (meaningfulChange) {
                NetworkTransitionDecision.REFRESH_PLEX
            } else {
                NetworkTransitionDecision.IGNORE
            }
        }

        fun onLost(networkHandle: Long): NetworkTransitionDecision = synchronized(lock) {
            knownNetworks.remove(networkHandle)
            val fallback = knownNetworks.values.firstOrNull { it.hasInternet }
            if (fallback == null) {
                if (activeNetworkHandle == networkHandle) {
                    activeNetworkHandle = null
                }
                NetworkTransitionDecision.CANCEL_PENDING
            } else {
                val changed = activeNetworkHandle == networkHandle
                activeNetworkHandle = fallback.networkHandle
                if (changed) NetworkTransitionDecision.REFRESH_PLEX else NetworkTransitionDecision.IGNORE
            }
        }
    }

    companion object {
        private const val PLEX_CONNECTIVITY_DEBOUNCE_MS = 500L

        internal fun handleNetworkCallbackEvent(
            hasInternetCapability: Boolean,
            callbacksActive: AtomicBoolean,
            initialCallbackSeen: AtomicBoolean,
            uiStateProvider: () -> StateFlow<MainUiState>?,
            onPlexConnectivityChanged: () -> Unit,
        ): Boolean {
            if (!callbacksActive.get()) return false
            if (initialCallbackSeen.compareAndSet(false, true)) return false
            if (!hasInternetCapability) return false
            val currentState = runCatching { uiStateProvider()?.value }.getOrNull() ?: return false
            if (!currentState.enabledModules.plex) return false
            onPlexConnectivityChanged()
            return true
        }
        internal suspend fun runAtomicBackupCommit(
            withLocks: suspend (suspend () -> Unit) -> Unit,
            validateUnderLocks: suspend () -> Unit,
            commitUnderLocks: suspend () -> Unit,
        ) = DialbirdStore.runAtomicBackupCommit(
            withLocks = withLocks,
            validateUnderLocks = validateUnderLocks,
            commitUnderLocks = commitUnderLocks,
        )

        internal fun resolveSmbPasswordSafely(
            existing: SmbDvrConfig,
            cleanHost: String,
            cleanShare: String,
            cleanUser: String,
            cleanDomain: String,
            allowUnencryptedSmb2Fallback: Boolean,
            incomingPassword: String,
        ): String = DialbirdStore.resolveSmbPasswordSafely(
            existing = existing,
            cleanHost = cleanHost,
            cleanShare = cleanShare,
            cleanUser = cleanUser,
            cleanDomain = cleanDomain,
            allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
            incomingPassword = incomingPassword,
        )
    }
}
