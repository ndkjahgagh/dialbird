package com.dialbird.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.i18n.AndroidStrings
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AndroidMedia3PlaybackEngine
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.AndroidDvrPlatform
import com.dialbird.app.vm.core.AndroidJellyfinPlatform
import com.dialbird.app.vm.core.AndroidLanPlatform
import com.dialbird.app.vm.core.AndroidLocaleHost
import com.dialbird.app.vm.core.AndroidMedia3TilePlayback
import com.dialbird.app.vm.core.AndroidMultiViewPlatform
import com.dialbird.app.vm.core.AndroidPlaybackServiceHook
import com.dialbird.app.vm.core.AndroidReminderAlarms
import com.dialbird.app.vm.core.AndroidSourceSyncPlatform
import com.dialbird.app.vm.core.AndroidStorePlatformHost
import com.dialbird.app.vm.core.AndroidTvHomeHook
import com.dialbird.app.vm.core.CredentialJellyfinSecretStore
import com.dialbird.app.vm.core.CredentialSmbDvrSecretStore
import com.dialbird.app.vm.core.DialbirdCastDevice
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.app.vm.core.RoomMultiViewStore
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import com.dialbird.app.vm.core.SharedPrefsSportsPrefs
import com.dialbird.app.vm.core.SharedPrefsSyncPrefs
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/**
 * Thin Android [AndroidViewModel] adapter owning Android-specific services ([IptvPlayerPool],
 * [CredentialStore], Media3 cue conversion, external player intent handoff, Cast UI bridge) and
 * delegating all shared state and business logic to [DialbirdStore] in `:core-vm`.
 */
class MainViewModel(
    app: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : AndroidViewModel(app) {

    private val androidPrefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    private val db = DialbirdDatabase.getInstance(app)
    val secretStore = CredentialStore.getInstance(app)
    val playerPool = IptvPlayerPool(app)
    val playbackEngine = AndroidMedia3PlaybackEngine(playerPool)
    private val androidStrings = AndroidStrings(app)
    private lateinit var androidCastBridge: AndroidCastBridge

    val store = DialbirdStore(
        parentScope = viewModelScope,
        prefs = AndroidSharedPreferencesStore(androidPrefs),
        parental = ParentalControls(app),
        secretStore = secretStore,
        smbSecretStore = CredentialSmbDvrSecretStore(secretStore),
        jellyfinSecretStore = CredentialJellyfinSecretStore(secretStore),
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
    )

    // Preserved reflection fields for instrumentation UI tests (OnDemandTvFocusTest, Phase0aAndMultiViewTvTest).
    private val _uiState: MutableStateFlow<MainUiState> = store.mutableUiState
    private val jellyfin: JellyfinController = store.jellyfin

    val uiState: StateFlow<MainUiState> = store.uiState
    val castProgress: StateFlow<CastPlaybackProgress> get() = store.castProgress
    val subtitleCues: StateFlow<List<Cue>> = store.subtitleCues
        .map { cues ->
            cues.map { c ->
                Cue.Builder()
                    .setText(c.text)
                    .apply {
                        c.line?.let { setLine(it, Cue.LINE_TYPE_FRACTION) }
                        c.position?.let(::setPosition)
                        c.size?.let(::setSize)
                    }
                    .build()
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sleepTimerEndsAtMs: StateFlow<Long?> = store.sleepTimerEndsAtMs
    val syncStatusText: StateFlow<String> = store.syncStatusText
    val playbackActive: StateFlow<Boolean> = store.playbackActive
    val playerPoolRevision: StateFlow<Int> = store.playerPoolRevision
    val toastState: StateFlow<ToastState?> get() = store.toastState
    val recommendedMultiViewDecoderCap: Int get() = store.recommendedMultiViewDecoderCap
    val reminderCountdown: StateFlow<Int?> get() = store.reminderCountdown

    // ==================== ANDROID RECORDING / MEDIA3 HELPERS ====================

    @OptIn(UnstableApi::class)
    fun createSmbDataSourceFactory(
        smbRelativePath: String? = null,
        expectedTargetId: String? = null,
        isGrowingProvider: () -> Boolean = { false },
    ): DataSource.Factory =
        SmbDataSourceFactory(
            configProvider = { secretStore.getSmbDvrConfig() },
            relativePath = smbRelativePath,
            expectedTargetId = expectedTargetId,
            isGrowingProvider = isGrowingProvider,
        )

    @OptIn(UnstableApi::class)
    fun createSavedRecordingPlayer(
        channelId: String? = null,
        smbRelativePath: String? = null,
        expectedTargetId: String? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
    ): ExoPlayer =
        playerPool.createSavedRecordingPlayer(
            config = store.currentEngineConfig(channelId = channelId),
            smbDataSourceFactory = createSmbDataSourceFactory(
                smbRelativePath = smbRelativePath,
                expectedTargetId = expectedTargetId,
                isGrowingProvider = isGrowingProvider,
            ),
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
        )

    fun copyPlaybackDetails(context: Context) {
        val clean = buildRedactedPlaybackDetailsText()
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cb != null) {
            cb.setPrimaryClip(ClipData.newPlainText("Dialbird Playback Details", clean))
            showToast(androidStrings.str(VmStringKey.PLAYER_DETAILS_COPIED))
        }
    }

    fun openCurrentStreamInExternalPlayer(context: Context) {
        if (!ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
            showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        if (_uiState.value.singlePlayer.errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED) {
            ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS.resolveMessage(getApplication())?.let(::showToast)
            return
        }
        val target = store.activeTarget
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                runCatching {
                    store.resolveCurrentPlaybackRequest(target)?.let { it.first.materialize() to it.second }
                }.getOrNull()
            }
            if (!store.isHostForeground || store.activeTarget != target) return@launch
            if (resolved == null) {
                if (_uiState.value.singlePlayer.errorMessage == null) {
                    showToast(androidStrings.str(VmStringKey.ERR_EXTERNAL_URL_RESOLVE))
                }
                return@launch
            }
            val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(resolved.first) }
            if (!store.isHostForeground || store.activeTarget != target) return@launch
            if (blocked != null) {
                blocked.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            if (!ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
                showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            val result = ExternalPlayerLauncher.launchExternalPlayer(
                context,
                resolved.first,
                resolved.second,
                dnsPreValidated = true,
            )
            if (result == ExternalPlayerLauncher.Result.LAUNCHED) {
                pauseSinglePlayerIfPlaying()
            } else {
                result.resolveMessage(getApplication())?.let(::showToast)
            }
        }
    }

    fun openChannelInExternalPlayer(context: Context, channel: ChannelEntity) {
        if (!ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
            showToast(androidStrings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        viewModelScope.launch {
            val authoritative = store.resolveAuthoritativeChannel(channel)
            val hydrated = withContext(Dispatchers.IO) {
                if (authoritative.streamRef.isEmpty()) {
                    db.channelDao().getById(authoritative.channelId) ?: authoritative
                } else {
                    authoritative
                }
            }
            if (!store.allowsChannelWithPrefs(hydrated)) return@launch
            val req = withContext(Dispatchers.IO) {
                runCatching { store.liveRequest(hydrated)?.materialize() }.getOrNull()
            } ?: return@launch showToast(androidStrings.str(VmStringKey.ERR_UNABLE_OPEN_CHANNEL))
            val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(req) }
            if (blocked != null) {
                blocked.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            if (store.isHostForeground &&
                ParentalGate.allowsExternalHandoff(_uiState.value.parent) &&
                store.allowsChannelWithPrefs(hydrated)
            ) {
                ExternalPlayerLauncher.launchExternalPlayer(context, req, hydrated.title, dnsPreValidated = true)
                    .resolveMessage(getApplication())
                    ?.let(::showToast)
            }
        }
    }

    fun resolveRecordingPlaybackUris(item: Recording): List<Uri> =
        store.resolveRecordingPlaybackUriStrings(item).map(Uri::parse)

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<Uri, Map<String, String>, String>? =
        store.resolveDispatcharrRecordingPlayback(rec)?.let { (url, headers, title) ->
            Triple(Uri.parse(url), headers, title)
        }

    // ==================== ANDROID CAST UI HELPERS ====================

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) =
        androidCastBridge.showCastPicker(activity, isDarkPalette)

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean =
        androidCastBridge.handleCastVolumeKeyEvent(event)

    fun requestCastChannel(channel: ChannelEntity, activity: FragmentActivity, isDarkPalette: Boolean) =
        androidCastBridge.requestCastChannel(channel, activity, isDarkPalette)

    // ==================== REMINDERS & DEEP LINKS ====================

    fun dismissReminderBanner(acknowledge: Boolean = true) = store.dismissReminderBanner(acknowledge)
    fun setSavedRecordingOpen(open: Boolean) = store.setSavedRecordingOpen(open)
    fun tuneActiveReminderBanner() = store.tuneActiveReminderBanner()
    fun scheduleReminder(
        title: String,
        subtitle: String,
        channelId: String,
        gameId: String,
        triggerEpochSec: Long,
    ) = store.scheduleReminder(title, subtitle, channelId, gameId, triggerEpochSec)
    fun cancelReminder(reminderId: String) = store.cancelReminder(reminderId)
    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") =
        store.handleReminderDeepLink(reminderId, channelId, gameId)
    fun handleDeepLinkChannel(channelId: String) = store.handleDeepLinkChannel(channelId)
    fun handleDeepLinkReplay(replayId: String) = store.handleDeepLinkReplay(replayId)
    fun handleDeepLinkRecording(recordingId: String) = store.handleDeepLinkRecording(recordingId)
    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) =
        store.handleDeepLinkCatchup(channelId, startEpochSec)
    fun consumePendingOpenRecordingId() = store.consumePendingOpenRecordingId()

    // ==================== CATALOG, EPG & PARENTAL ====================

    fun buildUserMarketPrefs(): UserMarketPrefs = store.buildUserMarketPrefs()
    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = store.loadProgramsForWindow(channels, windowStartSec, windowEndSec)
    suspend fun loadChannelCatchupPrograms(channel: ChannelEntity): List<EpgProgramEntity> =
        store.loadChannelCatchupPrograms(channel)
    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean, tvPipSupported: Boolean = false) =
        store.configureDeviceFormFactor(isTv, pipSupported, tvPipSupported)
    fun isChannelAllowedByParental(channel: ChannelEntity): Boolean = store.isChannelAllowedByParental(channel)
    fun canEnterPictureInPicture(): Boolean = store.canEnterPictureInPicture()
    fun relockForPictureInPicture() = store.relockForPictureInPicture()
    fun setInPictureInPictureMode(inPip: Boolean) = store.setInPictureInPictureMode(inPip)
    fun openOnboardingWizard(startStep: Int = 0) = store.openOnboardingWizard(startStep)
    fun finishOnboarding() = store.finishOnboarding()
    fun toggleRegionSelection(region: String) = store.toggleRegionSelection(region)
    fun toggleMetroSelection(metroKey: String) = store.toggleMetroSelection(metroKey)
    fun toggleLeagueSelection(leagueKey: String) = store.toggleLeagueSelection(leagueKey)
    fun setEnabledLeagues(leagues: Set<String>) = store.setEnabledLeagues(leagues)
    suspend fun submitParentPin(pin: String, create: Boolean): String? = store.submitParentPin(pin, create)
    fun unlockParentalWithBiometric() = store.unlockParentalWithBiometric()
    fun changeParentRules(rules: ParentRules) = store.changeParentRules(rules)
    fun disableParentalControls() = store.disableParentalControls()
    fun lockParentalControls() = store.lockParentalControls()

    // ==================== DVR & NAS ====================

    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? = store.addRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)
    fun setDvrSafTreeUri(uri: String?) = store.setDvrSafTreeUri(uri)
    fun setDvrPadding(preMin: Int, postMin: Int) = store.setDvrPadding(preMin, postMin)
    fun setCommercialSkipMode(mode: CommercialSkipMode) = store.setCommercialSkipMode(mode)
    fun setCommercialJumpSeconds(sec: Int) = store.setCommercialJumpSeconds(sec)
    fun syncSharedNasDvrLibrary(silent: Boolean = false) = store.syncSharedNasDvrLibrary(silent)
    fun canChasePlayRecording(item: Recording): Boolean = store.canChasePlayRecording(item)
    fun canAccessRecording(item: Recording): Boolean = store.canAccessRecording(item)
    fun stopRecording(item: Recording) = store.stopRecording(item)
    fun removeRecording(item: Recording) = store.removeRecording(item)
    fun confirmForceRemoveRecordingFromList() = store.confirmForceRemoveRecordingFromList()
    fun dismissForceRemoveRecording() = store.dismissForceRemoveRecording()
    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean = store.canRecordOnDispatcharr(channel)
    fun refreshDispatcharrDvr(silent: Boolean = true) = store.refreshDispatcharrDvr(silent)
    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? = store.scheduleDispatcharrRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)
    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) = store.stopDispatcharrRecording(rec)
    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) = store.deleteDispatcharrRecording(rec)
    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) = store.addAutoDvrRule(label, ruleType, matchQuery, channelId, prePad, postPad)
    fun addMyTeamsAutoDvrRules() = store.addMyTeamsAutoDvrRules()
    fun toggleAutoDvrRule(id: String, enabled: Boolean) = store.toggleAutoDvrRule(id, enabled)
    fun deleteAutoDvrRule(id: String) = store.deleteAutoDvrRule(id)
    fun evaluateAutoDvrRules() = store.evaluateAutoDvrRules()
    fun saveSmbDvrConfig(
        enabled: Boolean,
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String = "",
        allowUnencryptedSmb2Fallback: Boolean = false,
    ) = store.saveSmbDvrConfig(
        enabled = enabled,
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        keepExistingPassword = keepExistingPassword,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )
    fun testSmbDvrConnection(
        host: String = _uiState.value.smbDvr.host,
        share: String = _uiState.value.smbDvr.share,
        subdir: String = _uiState.value.smbDvr.subdir,
        username: String = _uiState.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = _uiState.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = _uiState.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) = store.testSmbDvrConnection(
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        keepExistingPassword = keepExistingPassword,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )
    fun clearSmbDvrConfig() = store.clearSmbDvrConfig()

    // ==================== NAVIGATION, GUIDE, DIRECTORY & SOURCES ====================

    fun selectSection(section: NavSection) = store.selectSection(section)
    fun selectSportsSubTab(tab: SportsSubTab) = store.selectSportsSubTab(tab)
    fun selectBucket(bucket: String?) = store.selectBucket(bucket)
    fun setTvGuideGridMode(gridMode: Boolean) = store.setTvGuideGridMode(gridMode)
    fun refreshGuideHealth() = store.refreshGuideHealth()
    fun setTvGuideFavoritesOnly(favOnly: Boolean) = store.setTvGuideFavoritesOnly(favOnly)
    fun setTvGuideReplaysOnly(replaysOnly: Boolean) = store.setTvGuideReplaysOnly(replaysOnly)
    fun canOfferSoftwareDecodingForCurrentError(): Boolean = store.canOfferSoftwareDecodingForCurrentError()
    fun buildRedactedPlaybackDetailsText(): String = store.buildRedactedPlaybackDetailsText()
    fun setDirectorySearchQuery(q: String) = store.setDirectorySearchQuery(q)
    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = store.searchGuidePrograms(query, includeCatchupDays, limit)
    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> =
        store.searchEpgChannels(query, limit)
    fun setDirectoryFavoritesOnly(favOnly: Boolean) = store.setDirectoryFavoritesOnly(favOnly)
    fun setShowUnhealthyFeeds(show: Boolean) = store.setShowUnhealthyFeeds(show)
    fun selectLeague(leagueKey: String) = store.selectLeague(leagueKey)
    fun selectSubfilter(subfilter: String) = store.selectSubfilter(subfilter)
    fun toggleFavorite(channelId: String, channelTitle: String = "") =
        store.toggleFavorite(channelId, channelTitle)
    fun moveFavoriteOrder(channelId: String, delta: Int) = store.moveFavoriteOrder(channelId, delta)
    fun toggleGroupHidden(groupKey: String) = store.toggleGroupHidden(groupKey)
    fun moveGroupOrder(groupKey: String, delta: Int) = store.moveGroupOrder(groupKey, delta)
    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") =
        store.setChannelHidden(channelId, hidden, title)
    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) =
        store.setChannelDecoderOverride(channelId, mode)
    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) =
        store.setChannelEpgOffset(channelId, offsetMinutes)
    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) =
        store.setChannelAudioModeOverride(channelId, mode)
    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) =
        store.setChannelAudioOffsetMs(channelId, offsetMs)
    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) =
        store.setChannelCustomEpgTvgId(channelId, customTvgId)
    fun renameChannel(channelId: String, customTitle: String?) = store.renameChannel(channelId, customTitle)
    fun assignChannelCustomGroup(channelId: String, customGroup: String?) =
        store.assignChannelCustomGroup(channelId, customGroup)
    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) =
        store.setChannelBackupChannelId(channelId, backupChannelId)
    suspend fun discoverHdHomeRunTuners(): List<DiscoveredHdHomeRunTuner> = store.discoverHdHomeRunTuners()
    suspend fun testDispatcharrConnection(
        rawUrl: String,
        profile: String,
        username: String,
        password: String,
        apiUsername: String = "",
        apiPassword: String = "",
        apiToken: String = "",
    ): DispatcharrProbeResult = store.testDispatcharrConnection(
        rawUrl = rawUrl,
        profile = profile,
        username = username,
        password = password,
        apiUsername = apiUsername,
        apiPassword = apiPassword,
        apiToken = apiToken,
    )
    suspend fun discoverDispatcharrServers(): List<DiscoveredDispatcharr> = store.discoverDispatcharrServers()
    suspend fun probeHdHomeRunBase(rawBase: String): HdHomeRunDiscoverInfo? = store.probeHdHomeRunBase(rawBase)
    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> =
        store.fetchSourceAvailableGroups(sourceId)
    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) =
        store.updateSourceIncludedGroups(sourceId, selectedGroups)
    fun moveChannelOrder(channelId: String, delta: Int) = store.moveChannelOrder(channelId, delta)
    fun addExtraEpgSource(name: String, url: String): String? = store.addExtraEpgSource(name, url)
    fun toggleExtraEpgSource(id: String) = store.toggleExtraEpgSource(id)
    fun deleteExtraEpgSource(id: String) = store.deleteExtraEpgSource(id)
    fun syncExtraEpgSourcesNow() = store.syncExtraEpgSourcesNow()
    fun syncEpgOnlyNow() = store.syncEpgOnlyNow()
    fun toggleMyTeamEnabled(teamKey: String, enabled: Boolean) = store.toggleMyTeamEnabled(teamKey, enabled)
    fun setSourceCatchupOffsetMinutes(sourceId: String, offsetMinutes: Int) =
        store.setSourceCatchupOffsetMinutes(sourceId, offsetMinutes)
    fun syncAllSources() = store.syncAllSources()
    fun syncSingleSource(sourceId: String) = store.syncSingleSource(sourceId)
    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) =
        store.saveSourceAndSync(source, secrets, onSaved)
    fun deleteSource(sourceId: String) = store.deleteSource(sourceId)
    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) =
        store.toggleSourceEnabled(source, enabled)
    fun setScoreAlertsEnabled(enabled: Boolean) = store.setScoreAlertsEnabled(enabled)
    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) = store.setScoreAlertsSpoilerSafe(spoilerSafe)
    fun dismissScoreAlert() = store.dismissScoreAlert()
    fun refreshSportsData(force: Boolean = false) = store.refreshSportsData(force)

    // ==================== SINGLE PLAYER & PLAYBACK ====================

    fun recordingWillInterruptViewing(channel: ChannelEntity): Boolean = store.recordingWillInterruptViewing(channel)
    fun previewChannelInGuide(channel: ChannelEntity) = store.previewChannelInGuide(channel)
    fun stopGuidePreview() = store.stopGuidePreview()
    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
        guideProgramStartSec: Long? = null,
    ) = store.openChannelInSinglePlayer(
        channel = channel,
        feedOptions = feedOptions,
        activeFeedIdx = activeFeedIdx,
        gameId = gameId,
        originTeamKey = originTeamKey,
        guideProgramStartSec = guideProgramStartSec,
    )
    fun openGameInSinglePlayer(
        game: GameEventItem,
        feedIndex: Int = 0,
        originTeamKey: String? = null,
    ) = store.openGameInSinglePlayer(game, feedIndex, originTeamKey)
    fun openGameReplayIfAvailable(game: GameEventItem, originTeamKey: String? = null) =
        store.openGameReplayIfAvailable(game, originTeamKey)
    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) = store.openCatchupProgram(channel, program, gameId, originTeamKey, startOver, overrideStartPositionMs)
    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) = store.openSportsReplay(replay, gameId, originTeamKey, startOver, overrideStartPositionMs)
    fun startOverCurrentProgram() = store.startOverCurrentProgram()
    fun setPlaybackSpeed(speed: Float) = store.setPlaybackSpeed(speed)
    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        store.captureCurrentDiagnostics(slotIndex)
    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? =
        store.getSavedWatchProgress(itemType, itemId)
    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long =
        store.getSavedWatchProgressMs(itemType, itemId)
    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
    ) = store.saveRecordingWatchProgress(recording, positionMs, durationMs, partIndex, partPositionMs, isLastPart)
    fun clearWatchProgress(itemKey: String) = store.clearWatchProgress(itemKey)
    internal fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean = store.canPromoteHomeResume(item)
    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) =
        store.openContinueWatchingItem(item, startOver)
    fun zapChannel(delta: Int) = store.zapChannel(delta)
    fun recallLastChannel() = store.recallLastChannel()
    fun jumpToChannelNumber(number: Int) = store.jumpToChannelNumber(number)
    fun getActiveChannelNavigationList(): List<ChannelEntity> = store.getActiveChannelNavigationList()
    fun switchFeedInPlayer(feedIndex: Int) = store.switchFeedInPlayer(feedIndex)
    fun closeSinglePlayer() = store.closeSinglePlayer()
    fun consumePendingDirectoryFocusRestore() = store.consumePendingDirectoryFocusRestore()
    fun consumePendingContentFocusRestore() = store.consumePendingContentFocusRestore()
    fun togglePauseSinglePlayer() = store.togglePauseSinglePlayer()
    fun resumeSinglePlayerIfPaused() = store.resumeSinglePlayerIfPaused()
    fun pauseSinglePlayerIfPlaying() = store.pauseSinglePlayerIfPlaying()
    fun seekToSinglePlayer(positionMs: Long) = store.seekToSinglePlayer(positionMs)
    fun seekRelativeSinglePlayer(deltaMs: Long) = store.seekRelativeSinglePlayer(deltaMs)
    fun jumpToLiveEdge() = store.jumpToLiveEdge()
    fun shouldContinueBackgroundLiveAudio(): Boolean = store.shouldContinueBackgroundLiveAudio()
    fun toggleBackgroundLiveAudioPause(): Boolean = store.toggleBackgroundLiveAudioPause()
    fun stopBackgroundLiveAudio() = store.stopBackgroundLiveAudio()
    fun cycleAspectMode() = store.cycleAspectMode()
    fun refreshTrackOptions(slotIndex: Int = 0) = store.refreshTrackOptions(slotIndex)
    fun selectAudioTrack(option: MediaTrackOption) = store.selectAudioTrack(option)
    fun selectSubtitleTrack(option: MediaTrackOption?) = store.selectSubtitleTrack(option)
    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) = store.switchSinglePlayerDecoder(mode)
    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) =
        store.retryCurrentStream(forceSoftwareDecoder, resumePlayback)
    fun tryNextBackupFeed() = store.tryNextBackupFeed()
    fun hasAcknowledgedExternalPlayerWarning(): Boolean = store.hasAcknowledgedExternalPlayerWarning()
    fun acknowledgeExternalPlayerWarning() = store.acknowledgeExternalPlayerWarning()
    fun setSleepTimerMinutes(minutes: Int?) = store.setSleepTimerMinutes(minutes)

    // ==================== CAST DELEGATES ====================

    fun hasAcknowledgedCastWarning(): Boolean = store.hasAcknowledgedCastWarning()
    fun acknowledgeCastWarning() = store.acknowledgeCastWarning()
    fun confirmCastCredentialWarning() = store.confirmCastCredentialWarning()
    fun cancelCastCredentialWarning() = store.cancelCastCredentialWarning()
    fun toggleCastPlayPause() = store.toggleCastPlayPause()
    fun seekCastRelative(deltaMs: Long) = store.seekCastRelative(deltaMs)
    fun seekCastTo(positionMs: Long) = store.seekCastTo(positionMs)
    fun adjustCastVolume(delta: Double) = store.adjustCastVolume(delta)
    fun setCastVolume(volume: Double) = store.setCastVolume(volume)
    fun toggleCastMute() = store.toggleCastMute()
    fun openCastRemotePlayer() = store.openCastRemotePlayer()
    fun playCastTargetLocally() = store.playCastTargetLocally()
    fun disconnectCast() = store.disconnectCast()

    // ==================== MULTI-VIEW ====================

    fun setMultiViewLayout(layout: String) = store.setMultiViewLayout(layout)
    fun autoFillMultiView() = store.autoFillMultiView()
    fun assignMultiViewChannels(requested: List<ChannelEntity>) = store.assignMultiViewChannels(requested)
    fun addGameToMultiView(game: GameEventItem, feedIndex: Int) = store.addGameToMultiView(game, feedIndex)
    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) = store.retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio)
    fun swapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) = store.swapMultiViewTile(tileIndex, newChannel)
    fun focusMultiViewTile(tileIndex: Int) = store.focusMultiViewTile(tileIndex)
    fun setMultiViewSmartScaling(enabled: Boolean) = store.setMultiViewSmartScaling(enabled)
    fun releaseMultiViewPlayers() = store.releaseMultiViewPlayers()
    fun promoteMultiViewTileToFullscreen(tileIndex: Int) = store.promoteMultiViewTileToFullscreen(tileIndex)
    fun returnToMultiView() = store.returnToMultiView()
    fun saveCurrentMultiViewPreset(name: String) = store.saveCurrentMultiViewPreset(name)
    fun loadMultiViewPreset(preset: MultiViewPresetEntity) = store.loadMultiViewPreset(preset)
    fun deleteMultiViewPreset(id: String) = store.deleteMultiViewPreset(id)

    // ==================== SETTINGS, LAN & BACKUP ====================

    fun setUseDeviceLocalTimezone(useLocal: Boolean) = store.setUseDeviceLocalTimezone(useLocal)
    fun setManualTimezoneId(tzId: String) = store.setManualTimezoneId(tzId)
    fun setUse24HourTime(use24h: Boolean) = store.setUse24HourTime(use24h)
    fun setAutoResumeLastChannel(enabled: Boolean) = store.setAutoResumeLastChannel(enabled)
    fun setDefaultUserAgent(ua: String) = store.setDefaultUserAgent(ua)
    fun setMultiViewDecoderCap(cap: Int) = store.setMultiViewDecoderCap(cap)
    fun setBgSyncEnabled(enabled: Boolean) = store.setBgSyncEnabled(enabled)
    fun setBgSyncScope(scope: BackgroundSyncScope) = store.setBgSyncScope(scope)
    fun setSyncOnLaunch(enabled: Boolean) = store.setSyncOnLaunch(enabled)
    fun setSyncOnMetered(enabled: Boolean) = store.setSyncOnMetered(enabled)
    fun setEpgRefreshIntervalHours(hours: Int) = store.setEpgRefreshIntervalHours(hours)
    fun setStartupCatalogCacheEnabled(enabled: Boolean) = store.setStartupCatalogCacheEnabled(enabled)
    fun clearStartupCatalogCache() = store.clearStartupCatalogCache()
    fun setAfrMode(mode: AfrMode) = store.setAfrMode(mode)
    fun setAfrSwitchDelayMs(delayMs: Int) = store.setAfrSwitchDelayMs(delayMs)
    fun setLiveBufferProfile(profile: LiveBufferProfile) = store.setLiveBufferProfile(profile)
    fun setAudioOutputMode(mode: AudioOutputMode) = store.setAudioOutputMode(mode)
    fun setVideoDecoderMode(mode: VideoDecoderMode) = store.setVideoDecoderMode(mode)
    fun setAbrPolicy(policy: AbrPolicy) = store.setAbrPolicy(policy)
    fun setTunneledPlayback(enabled: Boolean) = store.setTunneledPlayback(enabled)
    fun setAudioSyncOffsetMs(offsetMs: Int) = store.setAudioSyncOffsetMs(offsetMs)
    fun setStereoDownmix(enabled: Boolean) = store.setStereoDownmix(enabled)
    fun setBroadcastLoudnessMode(mode: BroadcastLoudnessMode) = store.setBroadcastLoudnessMode(mode)
    fun setAfrScope(scope: AfrScope) = store.setAfrScope(scope)
    fun setAutoPlayNextEpisode(enabled: Boolean) = store.setAutoPlayNextEpisode(enabled)
    fun setPreferredVodAudioLang(langCode: String) = store.setPreferredVodAudioLang(langCode)
    fun setPreferredVodSubtitleLang(langCode: String) = store.setPreferredVodSubtitleLang(langCode)
    fun setPreviewInGuide(enabled: Boolean) = store.setPreviewInGuide(enabled)
    fun setAutoPreviewInGuide(enabled: Boolean) = store.setAutoPreviewInGuide(enabled)
    fun setShowCornerClock(enabled: Boolean) = store.setShowCornerClock(enabled)
    fun setInvertChannelUpDown(enabled: Boolean) = store.setInvertChannelUpDown(enabled)
    fun setThemeMode(mode: AppThemeMode) = store.setThemeMode(mode)
    fun setThemeLightStartMin(minuteOfDay: Int) = store.setThemeLightStartMin(minuteOfDay)
    fun setThemeDarkStartMin(minuteOfDay: Int) = store.setThemeDarkStartMin(minuteOfDay)
    fun setAppLanguage(tag: String) = store.setAppLanguage(tag)
    fun setLiveTimeshiftSeconds(sec: Int) = store.setLiveTimeshiftSeconds(sec)
    fun getLiveBehindOffsetMs(): Long = store.getLiveBehindOffsetMs()
    fun jumpToLiveEdgeSinglePlayer() = store.jumpToLiveEdgeSinglePlayer()
    fun setRemoteKeyBindings(bindings: RemoteKeyBindings) = store.setRemoteKeyBindings(bindings)
    fun resetRemoteKeyBindings() = store.resetRemoteKeyBindings()
    fun setCaptionStyle(style: CaptionStylePrefs) = store.setCaptionStyle(style)
    fun resetCaptionStyle() = store.resetCaptionStyle()
    fun setShowStatsForNerds(show: Boolean) = store.setShowStatsForNerds(show)
    fun toggleStatsForNerds() = store.toggleStatsForNerds()
    fun setTvPipEnabled(enabled: Boolean) = store.setTvPipEnabled(enabled)
    fun setBgAudioEnabled(enabled: Boolean) = store.setBgAudioEnabled(enabled)
    fun setBiometricParentalEnabled(enabled: Boolean) = store.setBiometricParentalEnabled(enabled)
    fun handleBiometricKeyInvalidated() = store.handleBiometricKeyInvalidated()
    fun setStrictHttpsCredentials(enabled: Boolean) = store.setStrictHttpsCredentials(enabled)
    fun setAllowedCountries(codes: Set<String>) = store.setAllowedCountries(codes)
    fun toggleAllowedCountry(code: String) = store.toggleAllowedCountry(code)
    fun setCountryFilterIncludeUntagged(include: Boolean) = store.setCountryFilterIncludeUntagged(include)
    fun setCountryFilterMode(mode: CountryFilterMode) = store.setCountryFilterMode(mode)
    fun setTitleOptimizerEnabled(enabled: Boolean) = store.setTitleOptimizerEnabled(enabled)
    fun setTitleOptimizerStripCountryPrefixes(strip: Boolean) = store.setTitleOptimizerStripCountryPrefixes(strip)
    fun setTitleOptimizerWords(words: List<String>) = store.setTitleOptimizerWords(words)
    fun resetTitleOptimizerWords() = store.resetTitleOptimizerWords()
    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) = store.startLanOnboarding(cloneShareMode, cloneIncludeCredentials)
    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = store.discoverLanCloneTvs()
    suspend fun probeLanCloneFingerprint(host: String, port: Int): String =
        store.probeLanCloneFingerprint(host, port)
    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String = store.pullLanCloneAndImport(host, port, pin, expectedFingerprintPrefix)
    fun stopLanOnboarding() = store.stopLanOnboarding()
    suspend fun exportBackupJson(includeCredentials: Boolean, passphrase: String? = null): String =
        store.exportBackupJson(includeCredentials, passphrase)
    suspend fun importBackupJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = false,
    ): String = store.importBackupJson(rawJson, passphrase, allowPlaintextCredentials)

    // ==================== LIFECYCLE, TOAST, AFR & ON DEMAND ====================

    fun setToastDismissPaused(paused: Boolean) = store.setToastDismissPaused(paused)
    fun showToast(msg: String, action: ToastAction? = null) = store.showToast(msg, action)
    fun invokeToastAction() = store.invokeToastAction()
    fun dismissToast() = store.dismissToast()
    fun completeAfrResyncPauseNow() = store.completeAfrResyncPauseNow()
    fun applyAfrResyncPause(delayMs: Int) = store.applyAfrResyncPause(delayMs)
    fun onForegroundStart() = store.onForegroundStart()
    fun onBackgroundStop(keepLiveAudioAlive: Boolean = false, bgHandoffAttemptId: Long = 0L) =
        store.onBackgroundStop(keepLiveAudioAlive, bgHandoffAttemptId)
    internal fun onBackgroundFgsPromotionFailed(failedAttemptId: Long) =
        store.onBackgroundFgsPromotionFailed(failedAttemptId)
    fun jellyfinServerOrigin(): HttpUrl? = store.jellyfinServerHttpOrigin()
    fun setIptvVodEnabled(enabled: Boolean) = store.setIptvVodEnabled(enabled)
    fun selectOnDemandSource(sourceKey: String) = store.selectOnDemandSource(sourceKey)
    fun ensureOnDemandTabLoaded() = store.ensureOnDemandTabLoaded()
    fun selectIptvVodSource(sourceId: String) = store.selectIptvVodSource(sourceId)
    fun selectIptvVodKind(kind: VodKind) = store.selectIptvVodKind(kind)
    fun refreshActiveOnDemand() = store.refreshActiveOnDemand()
    fun selectIptvVodCategory(categoryId: String, categoryName: String) =
        store.selectIptvVodCategory(categoryId, categoryName)
    fun updateIptvVodSearchQuery(query: String) = store.updateIptvVodSearchQuery(query)
    fun loadMoreIptvVodItems() = store.loadMoreIptvVodItems()
    fun openIptvVodDetail(item: VodCatalogItem) = store.openIptvVodDetail(item)
    fun dismissIptvVodDetail() = store.dismissIptvVodDetail()
    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        nextEpisode: VodEpisodeItem? = null,
        episodeQueue: List<VodEpisodeItem> = emptyList(),
        startOver: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) = store.openIptvVodPlayback(
        item = item,
        episode = episode,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        overrideStartPositionMs = overrideStartPositionMs,
    )
    fun startJellyfinQuickConnect(rawServerUrl: String) = store.startJellyfinQuickConnect(rawServerUrl)
    fun cancelJellyfinQuickConnect() = store.cancelJellyfinQuickConnect()
    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) =
        store.signInJellyfinWithPassword(rawServerUrl, username, password)
    fun setJellyfinMaxBitrateBps(bitrateBps: Int) = store.setJellyfinMaxBitrateBps(bitrateBps)
    fun disconnectJellyfin() = store.disconnectJellyfin()
    fun loadJellyfinHome(forceRefresh: Boolean = false) = store.loadJellyfinHome(forceRefresh)
    fun selectJellyfinView(viewId: String?) = store.selectJellyfinView(viewId)
    fun updateJellyfinSearchQuery(query: String) = store.updateJellyfinSearchQuery(query)
    fun loadMoreJellyfinBrowseItems() = store.loadMoreJellyfinBrowseItems()
    fun retryActiveJellyfinView() = store.retryActiveJellyfinView()
    fun openJellyfinDetail(item: JellyfinItem) = store.openJellyfinDetail(item)
    fun selectJellyfinSeason(seasonId: String) = store.selectJellyfinSeason(seasonId)
    fun dismissJellyfinDetail() = store.dismissJellyfinDetail()
    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) = store.openJellyfinPlayback(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        forceTranscode = forceTranscode,
        overrideStartPositionMs = overrideStartPositionMs,
    )
    fun confirmUpNextNow() = store.confirmUpNextNow()
    fun cancelUpNextCountdown() = store.cancelUpNextCountdown()
    fun playNextEpisode() = store.playNextEpisode()

    override fun onCleared() {
        store.onCleared()
        playbackEngine.detach()
        super.onCleared()
    }

    companion object {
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
