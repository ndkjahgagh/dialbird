package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.Recording
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.dvr.AutoDvrDelegate
import com.dialbird.app.vm.dvr.AutoDvrRuleExplanation
import com.dialbird.app.vm.dvr.DispatcharrDvrDelegate
import com.dialbird.app.vm.dvr.DvrSharedContext
import com.dialbird.app.vm.dvr.LocalDvrDelegate
import com.dialbird.app.vm.dvr.SmbDvrDelegate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex

/** What the DVR domain needs from the rest of MainViewModel. Never called from construction. */
interface DvrHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    /** StreamUrlResolver.updateActiveConfiguredSecrets(...) over the credential store */
    fun refreshActiveConfiguredSecrets()
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    /** Strictest guide rating of what [channel] broadcasts in [startSec, endSec); blank when the guide has none. */
    suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long): String
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
        profile: UserProfileEntity,
    ): Boolean
    /** The loaded catalogue, including channels that parental rules block. */
    fun catalogIndex(): CatalogIndex
    /** Memoized sparse effective guide-id overrides (VM-1). */
    suspend fun ensureEffectiveGuideIds(state: MainUiState): Map<String, String> = state.effectiveGuideIds
    /** M18: Called after a recording is moved into or restored from per-profile local trash. */
    fun onLocalTrashChanged() = Unit
    /** Records a cross-device UserSync progress tombstone when recording playback progress is deleted. */
    fun recordProgressDeleted(profileId: String, itemKey: String, previousUpdatedAtMs: Long = 0L) = Unit
}

/**
 * DVR domain coordinator delegating to cohesive local, Auto-DVR, SMB/NAS, and Dispatcharr delegates.
 */
class DvrController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    host: DvrHost,
    platform: DvrPlatform,
    secretStore: SmbDvrSecretStore,
    dbProvider: () -> DialbirdDatabase,
    configMutex: Mutex,
    toasts: ToastController,
    strings: Strings,
    ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    nowMs: () -> Long = { vmCurrentTimeMs() },
    sourceSecretProvider: SourceSecretProvider? = null,
    dispatcharrDvrClient: DispatcharrDvrClient = DispatcharrDvrClient(),
) : DomainController(parent) {
    private val shared = DvrSharedContext(
        scope = scope,
        ui = ui,
        host = host,
        platform = platform,
        secretStore = secretStore,
        dbProvider = dbProvider,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = nowMs,
        sourceSecretProvider = sourceSecretProvider,
        dispatcharrDvrClient = dispatcharrDvrClient,
    )
    private val local = LocalDvrDelegate(shared)
    private val autoDvr = AutoDvrDelegate(shared)
    private val smb = SmbDvrDelegate(shared)
    private val dispatcharr = DispatcharrDvrDelegate(shared)

    /** D01: Unresolved / checking / ambiguous Dispatcharr recording intents surviving timeouts and restarts. */
    val pendingDispatcharrBookings: StateFlow<List<DispatcharrPendingBookingEntity>>
        get() = dispatcharr.pendingBookings

    /** D02 / D07: Latest structured Auto-DVR skip, retime, and conflict explanations. */
    val autoDvrRuleExplanations: StateFlow<List<AutoDvrRuleExplanation>>
        get() = autoDvr.ruleExplanations

    fun visibleDispatcharrRecordings(state: MainUiState): List<DispatcharrServerRecording> =
        dispatcharr.visibleDispatcharrRecordings(state)

    fun evictDispatcharrLogins(baseUrl: String) = dispatcharr.evictCachedLogins(baseUrl)

    override fun onCleared() {
        super.onCleared()
        autoDvr.cancelEvaluation()
        smb.cancelTest()
        dispatcharr.shutdownAndClear()
        scope.cancel()
    }

    /** Module gating: cancel pending DVR jobs and clear Dispatcharr runtime state without killing [scope]. */
    fun shutdownForModuleDisabled() {
        autoDvr.cancelEvaluation()
        smb.cancelTest()
        dispatcharr.shutdownAndClear()
    }

    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
        onScheduled: (Recording) -> Unit = {},
    ): String? = local.addRecording(
        channel = channel,
        title = title,
        startMs = startMs,
        endMs = endMs,
        prePaddingMin = prePaddingMin,
        postPaddingMin = postPaddingMin,
        onScheduled = onScheduled,
    )

    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
    ): Boolean = local.scheduleFollowedProgrammeRecording(
        channel = channel,
        title = title,
        startEpochSec = startEpochSec,
        endEpochSec = endEpochSec,
        prePaddingMin = prePaddingMin,
        postPaddingMin = postPaddingMin,
    )

    internal suspend fun scheduleFollowedProgrammeRecordingWithExisting(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        existingRecordings: List<Recording>?,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
    ): Boolean = local.scheduleFollowedProgrammeRecording(
        channel = channel,
        title = title,
        startEpochSec = startEpochSec,
        endEpochSec = endEpochSec,
        prePaddingMin = prePaddingMin,
        postPaddingMin = postPaddingMin,
        existingRecordings = existingRecordings,
    )

    fun setDvrSafTreeUri(uri: String?) = local.setDvrSafTreeUri(uri)

    fun setDvrPadding(preMin: Int, postMin: Int) = local.setDvrPadding(preMin, postMin)

    fun setCommercialSkipMode(mode: CommercialSkipMode) = local.setCommercialSkipMode(mode)

    fun setCommercialJumpSeconds(sec: Int) = local.setCommercialJumpSeconds(sec)

    fun syncSharedNasDvrLibrary(silent: Boolean = false) = local.syncSharedNasDvrLibrary(silent)

    fun resolveRecordingPlaybackUris(item: Recording): List<String> = local.resolveRecordingPlaybackUris(item)

    fun canChasePlayRecording(item: Recording): Boolean = local.canChasePlayRecording(item)

    fun canAccessRecording(item: Recording): Boolean = local.canAccessRecording(item)

    fun isTrashEligible(item: Recording): Boolean = local.isTrashEligible(item)

    fun observeLocalTrash(prefs: PreferencesStore, profileId: String): Flow<Set<String>> =
        local.observeLocalTrash(prefs, profileId)

    fun trashedIds(prefs: PreferencesStore, profileId: String): Set<String> =
        local.trashedIds(prefs, profileId)

    suspend fun setLocalTrashed(
        prefs: PreferencesStore,
        profileId: String,
        item: Recording,
        trashed: Boolean,
    ): Boolean = local.setLocalTrashed(prefs, profileId, item, trashed)

    fun stopRecording(item: Recording) = local.stopRecording(item)

    fun removeRecording(item: Recording) = local.removeRecording(item)

    fun confirmForceRemoveRecordingFromList() = local.confirmForceRemoveRecordingFromList()

    fun dismissForceRemoveRecording() = local.dismissForceRemoveRecording()

    // ==================== AUTO-DVR RULES & SMB/NAS DVR ====================

    fun smbConfigToUiState(
        cfg: SmbDvrConfig,
        testing: Boolean = false,
        testResultMessage: String? = null,
        testResultOk: Boolean? = null,
    ): SmbDvrUiState = smb.smbConfigToUiState(cfg, testing, testResultMessage, testResultOk)

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) = autoDvr.addAutoDvrRule(label, ruleType, matchQuery, channelId, prePad, postPad)

    fun updateAutoDvrRule(
        id: String,
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) = autoDvr.updateAutoDvrRule(id, label, ruleType, matchQuery, channelId, prePad, postPad)

    fun saveRecurringRule(
        id: String?,
        label: String,
        channelId: String,
        recurrenceRules: List<String>,
        startMinutes: Int,
        durationMinutes: Int,
        prePad: Int,
        postPad: Int,
    ) = autoDvr.saveRecurringRule(id, label, channelId, recurrenceRules, startMinutes, durationMinutes, prePad, postPad)

    fun addMyTeamsAutoDvrRules() = autoDvr.addMyTeamsAutoDvrRules()

    fun toggleAutoDvrRule(id: String, enabled: Boolean) = autoDvr.toggleAutoDvrRule(id, enabled)

    fun deleteAutoDvrRule(id: String) = autoDvr.deleteAutoDvrRule(id)

    fun evaluateAutoDvrRules() = autoDvr.evaluateAutoDvrRules()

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
    ) = smb.saveSmbDvrConfig(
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
        host: String = ui.value.smbDvr.host,
        share: String = ui.value.smbDvr.share,
        subdir: String = ui.value.smbDvr.subdir,
        username: String = ui.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = ui.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = ui.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) = smb.testSmbDvrConnection(
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        keepExistingPassword = keepExistingPassword,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )

    internal fun localizeSmbErrorKey(code: String?): VmStringKey = smb.localizeSmbErrorKey(code)

    fun clearSmbDvrConfig(onCleared: (Boolean) -> Unit = {}) = smb.clearSmbDvrConfig(onCleared)

    suspend fun configureSmbFromLan(sub: WebSmbSubmission): String = smb.configureSmbFromLan(sub)

    // ==================== DISPATCHARR SERVER DVR ====================

    fun invalidateDispatcharrCredentialCache(sourceId: String? = null) =
        dispatcharr.invalidateDispatcharrCredentialCache(sourceId)

    fun hasDispatcharrDvrConfigured(sourceId: String): Boolean =
        dispatcharr.hasDispatcharrDvrConfigured(sourceId)

    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean =
        dispatcharr.canRecordOnDispatcharr(channel)

    fun canAccessDispatcharrRecording(
        rec: DispatcharrServerRecording,
        state: MainUiState = ui.value,
    ): Boolean = dispatcharr.canAccessDispatcharrRecording(rec, state)

    fun refreshDispatcharrDvr(silent: Boolean = true) = dispatcharr.refreshDispatcharrDvr(silent)

    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
    ): String? = dispatcharr.scheduleDispatcharrRecording(
        channel = channel,
        title = title,
        startMs = startMs,
        endMs = endMs,
        prePaddingMin = prePaddingMin,
        postPaddingMin = postPaddingMin,
    )

    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) = dispatcharr.stopDispatcharrRecording(rec)

    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) = dispatcharr.deleteDispatcharrRecording(rec)

    fun observeDispatcharrProgress(profileId: String) = dispatcharr.observeDispatcharrProgress(profileId)

    fun dispatcharrProgressId(rec: DispatcharrServerRecording): String? = dispatcharr.dispatcharrProgressId(rec)

    fun visibleDispatcharrProgressId(rec: DispatcharrServerRecording, profileId: String): String? =
        dispatcharr.visibleDispatcharrProgressId(rec, profileId)

    fun isDispatcharrPlaybackCurrent(session: DispatcharrPlayback): Boolean =
        dispatcharr.isDispatcharrPlaybackCurrent(session)

    suspend fun openDispatcharrPlayback(
        rec: DispatcharrServerRecording,
        profileId: String,
        restart: Boolean,
    ): DispatcharrPlayback? = dispatcharr.openDispatcharrPlayback(rec, profileId, restart)

    fun saveDispatcharrProgress(
        session: DispatcharrPlayback,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
        restart: Boolean = false,
    ) = dispatcharr.saveDispatcharrProgress(session, positionMs, durationMs, ended, restart)

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<String, Map<String, String>, String>? = dispatcharr.resolveDispatcharrRecordingPlayback(rec)

    suspend fun reconcilePendingDispatcharrBookings(sourceId: String? = null) =
        dispatcharr.reconcilePendingBookings(sourceId)

    suspend fun dismissPendingDispatcharrBooking(requestId: String) =
        dispatcharr.dismissPendingBooking(requestId)

    suspend fun retryPendingDispatcharrBooking(requestId: String): String? =
        dispatcharr.retryPendingBooking(requestId)

    companion object {
        /** Preference key holding locally trashed recording IDs for [profileId]. */
        fun localTrashPrefKey(profileId: String): String = "dvr_local_trash_v1_$profileId"
    }
}
