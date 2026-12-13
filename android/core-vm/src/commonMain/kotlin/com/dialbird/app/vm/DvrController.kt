package com.dialbird.app.vm

import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.PendingForceRemoveRecording
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.ingest.DispatcharrChannelMatcher
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrHttpException
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.DvrScheduleFailure
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicBoolean
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs

/** What the DVR domain needs from the rest of MainViewModel. Never called from construction. */
interface DvrHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    /** StreamUrlResolver.updateActiveConfiguredSecrets(...) over the credential store */
    fun refreshActiveConfiguredSecrets()
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>, profile: UserProfileEntity): Boolean
    /** The VM's @Volatile catalogue indexes, returned as the same instances (identity is compared). */
    fun rawEnabledChannelsById(): Map<String, ChannelEntity>
    fun enabledChannelsById(): Map<String, ChannelEntity>
    fun rawChannelsByFeedKey(): Map<String, List<ChannelEntity>>
    fun rawChannelsByNormTitle(): Map<String, List<ChannelEntity>>
}

/**
 * Recordings (add/stop/remove + force-remove confirmation), DVR padding, commercial-skip prefs,
 * the SAF tree, SMB DVR config save/test/clear, the shared NAS library sync and auto-DVR rule
 * CRUD/evaluation. Moved verbatim from MainViewModel; dispatchers and the clock are injectable
 * with production defaults equal to what the VM used. [dbProvider] is only invoked by the code
 * paths that touch Room, so JVM tests can exercise the rest without a database.
 */
class DvrController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: DvrHost,
    private val platform: DvrPlatform,
    private val secretStore: SmbDvrSecretStore,
    private val dbProvider: () -> DialbirdDatabase,
    private val configMutex: Mutex,
    private val toasts: ToastController,
    private val strings: Strings,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    private val sourceSecretProvider: SourceSecretProvider? = null,
    private val dispatcharrDvrClient: DispatcharrDvrClient = DispatcharrDvrClient(),
) : DomainController(parent) {
    private var autoDvrEvalJob: Job? = null
    private var smbTestJob: Job? = null
    private val smbTestGen = VmAtomicLong(0L)
    private val nasSyncing = VmAtomicBoolean(false)
    @Volatile private var rawDispatcharrRecordings: List<DispatcharrServerRecording> = emptyList()

    fun visibleDispatcharrRecordings(state: MainUiState): List<DispatcharrServerRecording> =
        rawDispatcharrRecordings.filter { canAccessDispatcharrRecording(it, state) }

    private val dispatcharrRefreshGate = DispatcharrRefreshGate()
    private val dispatcharrConfiguredCache = SynchronizedVmMap<String, Boolean>()
    private val recordingScopes = SynchronizedVmMap<String, String>()
    private val bookmarkLock = Mutex()
    private val trashLock = Mutex()
    private val trashRevision = MutableStateFlow(0L)
    @Volatile private var currentPlayback: Pair<String, Any>? = null
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val db: DialbirdDatabase get() = dbProvider()

    /** D-45: platform schedulers throw typed failures; show the user's language instead of the English log text. */
    private fun localizedScheduleFailure(failure: DvrScheduleFailure): String = when (failure.reason) {
        DvrScheduleErrorReason.WINDOW_ENDED -> str(VmStringKey.RECORDINGS_ERR_WINDOW_ENDED)
        DvrScheduleErrorReason.SOURCE_DISABLED -> str(VmStringKey.RECORDINGS_ERR_ENABLE_SOURCE)
        DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN -> str(VmStringKey.RECORDINGS_ERR_DUPLICATE_TIME)
        DvrScheduleErrorReason.CONNECTION_OVERLAP -> str(VmStringKey.RECORDINGS_ERR_CONNECTION_OVERLAP)
        DvrScheduleErrorReason.DEVICE_LIMIT -> str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, failure.limit)
        DvrScheduleErrorReason.MODULE_DISABLED,
        DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
        -> str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
    }

    private fun reportDvrError(throwable: Throwable, showUserToast: Boolean = true) {
        if (throwable is DvrScheduleFailure) {
            if (showUserToast) showToast(localizedScheduleFailure(throwable))
            return
        }
        val raw = throwable.message?.trim()?.takeIf { it.isNotEmpty() }
        val scrubbed = raw?.let { PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(it) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(160)
        val detail = scrubbed ?: throwable::class.simpleName ?: str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
        if (showUserToast) {
            showToast(detail)
        }
    }

    private val dvrExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        reportDvrError(throwable, showUserToast = true)
    }

    private fun launchDvr(
        context: CoroutineContext = EmptyCoroutineContext,
        silent: Boolean = false,
        block: suspend CoroutineScope.() -> Unit,
    ): Job = scope.launch(dvrExceptionHandler + context) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            reportDvrError(e, showUserToast = !silent)
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = null
        smbTestJob?.cancel()
        smbTestJob = null
        scope.cancel()
    }

    /** Module gating: cancel pending Auto-DVR evaluation without killing [scope]. */
    fun shutdownForModuleDisabled() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = null
    }

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    private fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)

    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
        onScheduled: (Recording) -> Unit = {},
    ): String? {
        val state = ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        val customGroup = state.channelPrefs[rawChannel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
        if (!channelAllowedForState(rawChannel, state, effRules) ||
            !channelAllowedForState(channel, state, effRules)
        ) {
            return str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL)
        }
        val item = Recording(
            channelId = rawChannel.channelId,
            sourceId = rawChannel.sourceId,
            channelTitle = channel.title,
            groupKey = customGroup ?: rawChannel.bucket,
            feedKey = rawChannel.canonicalKey,
            title = title.ifBlank { channel.title },
            startMs = startMs,
            endMs = endMs,
        )
        return try {
            val scheduled = platform.scheduleRecording(
                item = item,
                prePaddingMinutes = prePaddingMin,
                postPaddingMinutes = postPaddingMin,
            )
            showToast(str(if (scheduled.startMs > nowMs()) VmStringKey.ERR_RECORDING_SCHEDULED else VmStringKey.ERR_RECORDING_STARTED))
            onScheduled(scheduled)
            null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is DvrScheduleFailure) {
                localizedScheduleFailure(e)
            } else if (e is IllegalArgumentException || e is IllegalStateException) {
                PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(e.message.orEmpty())
                    .ifBlank { str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED) }
            } else {
                str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
            }
        }
    }

    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
    ): Boolean {
        val state = ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (!state.enabledModules.effectiveDvr || effRules.restricted) return false
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        if (!channelAllowedForState(rawChannel, state, effRules) ||
            !channelAllowedForState(channel, state, effRules)
        ) {
            return false
        }
        val startMs = startEpochSec * 1000L
        val endMs = maxOf(endEpochSec, startEpochSec + 60L) * 1000L
        val dbExisting = runSuspendCatching { db.recordingDao().getAll() }.getOrDefault(emptyList())
        val existing = (dbExisting + state.recordings).distinctBy { it.id }
        val duplicate = existing.any { rec ->
            rec.channelId == rawChannel.channelId &&
                (rec.status == Recording.SCHEDULED ||
                    rec.status == Recording.ACTIVE ||
                    rec.status == Recording.COMPLETE ||
                    rec.status == Recording.PARTIAL) &&
                abs(rec.startMs - startMs) <= 15L * 60_000L
        }
        if (duplicate) return false
        val err = addRecording(
            channel = rawChannel,
            title = title,
            startMs = startMs,
            endMs = endMs,
            prePaddingMin = prePaddingMin,
            postPaddingMin = postPaddingMin,
        )
        return err == null
    }

    fun setDvrSafTreeUri(uri: String?) {
        if (ui.value.isMutationRestricted) return
        if (uri.isNullOrBlank()) {
            platform.clearSafTreeUri()
            ui.update { it.copy(dvrSafTreeUri = null, dvrSafFolderLabel = null) }
            showToast(str(VmStringKey.ERR_DVR_STORAGE_RESET))
            return
        }
        val cleanUri = uri.trim()
        if (!platform.isValidContentTreeUri(cleanUri)) {
            showToast(str(VmStringKey.ERR_DVR_FOLDER_INVALID))
            return
        }
        launchDvr(ioDispatcher) {
            val writable = platform.isSafTreeWritable(cleanUri) ||
                platform.persistSafTreeUri(cleanUri)
            if (!writable) {
                showToast(str(VmStringKey.ERR_DVR_FOLDER_NOT_WRITABLE))
                return@launchDvr
            }
            platform.saveSafTreeUri(cleanUri)
            val label = platform.describeConfiguredTree()
            withContext(mainImmediate) {
                ui.update { it.copy(dvrSafTreeUri = cleanUri, dvrSafFolderLabel = label) }
            }
            showToast(str(VmStringKey.ERR_DVR_FOLDER_SET, label ?: str(VmStringKey.ERR_DVR_EXTERNAL_STORAGE_LABEL)))
        }
    }

    fun setDvrPadding(preMin: Int, postMin: Int) {
        if (ui.value.isMutationRestricted) return
        val pre = DvrPaddingPolicy.clampPre(preMin)
        val post = DvrPaddingPolicy.clampPost(postMin)
        platform.putDvrPadding(pre, post)
        ui.update { it.copy(dvrPrePaddingMin = pre, dvrPostPaddingMin = post) }
    }

    fun setCommercialSkipMode(mode: CommercialSkipMode) {
        if (ui.value.isMutationRestricted) return
        platform.putCommercialSkipMode(mode)
        ui.update { it.copy(commercialSkipMode = mode) }
    }

    fun setCommercialJumpSeconds(sec: Int) {
        if (ui.value.isMutationRestricted) return
        val clamped = CommercialSkipPolicy.clampJumpSec(sec)
        platform.putCommercialJumpSec(clamped)
        ui.update { it.copy(commercialJumpSec = clamped) }
    }

    fun syncSharedNasDvrLibrary(silent: Boolean = false) {
        if (!nasSyncing.compareAndSet(false, true)) return
        launchDvr(ioDispatcher, silent = silent) {
            try {
                val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                if (!smbCfg.isConfigured) {
                    if (!silent) showToast(str(VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED))
                    return@launchDvr
                }
                ui.update { it.copy(isSyncingNasLibrary = true) }
                val targetId = SmbRecordingStorage.computeTargetId(smbCfg)
                val canonicalSubdir = SmbRecordingStorage.sanitizeSubdir(smbCfg.subdir).orEmpty()
                // Retry any durable pending NAS manifest removals BEFORE reading the NAS index so
                // just-removed items cannot be resurrected from a pre-removal snapshot.
                val pendingRemovals = platform.readPendingNasManifestRemovals()
                val excludedRemovalIds = HashSet<String>()
                if (targetId != null && pendingRemovals.isNotEmpty()) {
                    for (entry in pendingRemovals) {
                        if (entry.targetId != targetId) continue
                        excludedRemovalIds.add(entry.recordingId)
                        val removed = runCatching {
                            SmbSharedDvrIndex.removeRecording(smbCfg, entry.recordingId, subdirOverride = entry.subdir)
                        }.getOrDefault(false)
                        if (removed) {
                            platform.clearPendingNasManifestRemoval(entry)
                        }
                    }
                }
                val index = SmbSharedDvrIndex.readIndex(smbCfg)
                if (index == null) {
                    if (!silent) showToast(str(VmStringKey.RECORDINGS_NAS_SYNC_EMPTY))
                    return@launchDvr
                }
                val local = db.recordingDao().getAll()
                val localById = local.associateBy { it.id }
                val deletingLocalIds = local.filter { it.status == Recording.DELETING }.mapTo(HashSet()) { it.id }
                val effectiveIndex = index.copy(
                    entries = index.entries.filterNot {
                        it.id in excludedRemovalIds ||
                            it.id in deletingLocalIds ||
                            platform.isRecordingDeleting(it.id)
                    },
                )
                val upserts = SmbSharedDvrIndex.planRemoteUpserts(
                    localRecordings = local,
                    index = effectiveIndex,
                    subdir = smbCfg.subdir,
                    smbTargetId = targetId,
                    isDeletingFn = { id ->
                        id in excludedRemovalIds || id in deletingLocalIds || platform.isRecordingDeleting(id)
                    },
                )
                val indexIds = effectiveIndex.entries.map { it.id }.toSet()
                val indexById = effectiveIndex.entries.associateBy { it.id }
                var mergedCount = 0
                db.runInWriteTransaction {
                    for (rec in upserts) {
                        if (platform.isRecordingDeleting(rec.id)) continue
                        if (db.recordingDao().find(rec.id)?.status == Recording.DELETING) continue
                        db.recordingDao().upsert(rec)
                        mergedCount++
                    }
                    if (targetId != null) {
                        // Safely bind legacy smbTargetId == null rows ONLY when corroborated by exact UUID + path in this index.
                        for (owned in local) {
                            val ownedRel = owned.smbRelativePath
                            if (owned.smbTargetId.isNullOrBlank() && !ownedRel.isNullOrBlank()) {
                                val entry = indexById[owned.id] ?: continue
                                val expectedRel = if (canonicalSubdir.isEmpty()) entry.fileName else "$canonicalSubdir\\${entry.fileName}"
                                val ownedClean = SmbRecordingStorage.sanitizeRelativeFilePath(ownedRel)
                                if (ownedClean != null && ownedClean.equals(expectedRel, ignoreCase = true)) {
                                    db.recordingDao().bindCorroboratedSmbTargetId(owned.id, targetId)
                                }
                            }
                        }
                        // Prune stale peer rows ONLY within the active known targetId AND canonical index directory.
                        for (stale in local) {
                            if (stale.sourceId != Recording.NAS_SHARED_SOURCE_ID) continue
                            if (stale.smbTargetId != targetId) continue
                            if (stale.status == Recording.DELETING || platform.isRecordingDeleting(stale.id)) continue
                            val staleSubdir = stale.smbRelativePath
                                ?.let(SmbRecordingStorage::sanitizeRelativeFilePath)
                                ?.substringBeforeLast('\\', "")
                                ?: continue
                            if (!staleSubdir.equals(canonicalSubdir, ignoreCase = true)) continue
                            if (stale.id !in indexIds) {
                                if (db.recordingDao().deleteSharedIndexCacheRow(stale.id) > 0) {
                                    db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", stale.id))
                                }
                            }
                        }
                    }
                }
                // Self-heal stale ACTIVE NAS manifest entries owned by this device after a prior publish failure.
                for (entry in effectiveIndex.entries) {
                    if (entry.status != Recording.ACTIVE) continue
                    val owned = localById[entry.id] ?: continue
                    if (owned.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
                    if (owned.status == Recording.DELETING || platform.isRecordingDeleting(owned.id)) continue
                    if (platform.isRecordingServiceRunning(owned.id)) continue
                    if (targetId != null && !owned.smbTargetId.isNullOrBlank() && owned.smbTargetId != targetId) continue
                    if (owned.status == Recording.COMPLETE || owned.status == Recording.PARTIAL) {
                        val hasLocalSplit = platform.hasLocalMediaParts(owned)
                        if (!hasLocalSplit && !owned.smbRelativePath.isNullOrBlank()) {
                            runCatching { SmbSharedDvrIndex.publishRecording(smbCfg, owned) }
                        } else {
                            runCatching { SmbSharedDvrIndex.removeRecording(smbCfg, owned.id) }
                        }
                    } else if (owned.status == Recording.FAILED || owned.status == Recording.SKIPPED) {
                        runCatching { SmbSharedDvrIndex.removeRecording(smbCfg, owned.id) }
                    }
                }
                if (!silent) {
                    showToast(
                        if (mergedCount == 0) str(VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE)
                        else quantity(VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL, mergedCount)
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!silent) showToast(str(VmStringKey.RECORDINGS_NAS_SYNC_FAILED))
            } finally {
                nasSyncing.set(false)
                ui.update { it.copy(isSyncingNasLibrary = false) }
            }
        }
    }

    fun resolveRecordingPlaybackUris(item: Recording): List<String> {
        if (!canAccessRecording(item)) return emptyList()
        return platform.resolvePlaybackUris(item)
    }

    fun canChasePlayRecording(item: Recording): Boolean =
        canAccessRecording(item) && platform.isChasePlayReady(item)

    private fun channelAllowedForState(
        channel: ChannelEntity,
        state: MainUiState,
        effRules: ParentRules = ParentalGate.effectiveRules(state.parent, state.activeProfile),
    ): Boolean {
        val customGroup = state.channelPrefs[channel.channelId]?.customGroup
        if (!ParentalGate.allowsChannel(channel, effRules, customGroup)) return false
        if (!host.allowsChannelWithPrefs(channel, effRules, state.channelPrefs, state.activeProfile)) return false
        val srcType = state.sources.firstOrNull { it.id == channel.sourceId }?.sourceType
        return ProfileController.allowsChannel(channel, state.activeProfile, customGroup, srcType)
    }

    fun canAccessRecording(item: Recording): Boolean {
        val state = ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val byId = host.rawEnabledChannelsById().ifEmpty {
            host.enabledChannelsById().ifEmpty { state.allEnabledChannels.associateBy { it.channelId } }
        }
        val useRawSecondary = host.rawEnabledChannelsById().isNotEmpty() && byId === host.rawEnabledChannelsById()
        if (!ParentalGate.allowsRecording(
                recording = item,
                channelsById = byId,
                rules = effRules,
                channelPrefs = state.channelPrefs,
                channelsByFeedKey = if (useRawSecondary) host.rawChannelsByFeedKey() else null,
                channelsByNormTitle = if (useRawSecondary) host.rawChannelsByNormTitle() else null,
            )
        ) {
            return false
        }
        val ch = byId[item.channelId]
        if (ch != null) {
            val customGroup = state.channelPrefs[ch.channelId]?.customGroup
            val srcType = state.sources.firstOrNull { it.id == ch.sourceId }?.sourceType
            if (!ProfileController.allowsChannel(ch, state.activeProfile, customGroup, srcType)) {
                return false
            }
        } else {
            val hasProfileCountryFilter = ProfileController.parseCountryFilter(state.activeProfile.countryFilterJson)?.isActive == true
            if (hasProfileCountryFilter) return false
            val hasProfileGroupFilter = !state.activeProfile.allowedGroupsJson.isNullOrBlank()
            if (hasProfileGroupFilter && (item.sourceId != Recording.NAS_SHARED_SOURCE_ID ||
                    !ProfileController.allowsVodCategory(item.groupKey, state.activeProfile))
            ) {
                return false
            }
        }
        return true
    }

    // A local profile's Trash is a view over the existing rows. No recording status,
    // scheduling slot, watch progress or media location changes when an item is hidden.
    private fun trashKey(profileId: String) = "dvr_local_trash_v1_$profileId"

    fun isTrashEligible(item: Recording): Boolean =
        item.id.isNotBlank() && item.sourceId.isNotBlank() && item.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
            (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL) &&
            !item.isExternalStorage && !item.isSmbStored && item.smbTargetId.isNullOrBlank() &&
            item.originDevice.isNullOrBlank()

    fun observeLocalTrash(prefs: PreferencesStore, profileId: String): Flow<Set<String>> =
        combine(db.recordingDao().observe(), trashRevision) { rows, _ ->
            trashLock.withLock {
                if (ui.value.activeProfile.id != profileId) return@withLock emptySet<String>()
                val key = trashKey(profileId)
                val stored = prefs.getStringSet(key)
                // Only prune against the complete local catalog. A filtered view can omit
                // restricted rows, and a temporary DELETING claim can still be rolled back.
                val eligible = rows.filter { it.id in stored && isTrashEligible(it) }.mapTo(mutableSetOf()) { it.id }
                if (eligible.size != stored.size) {
                    val retained = stored.filterTo(mutableSetOf()) { id ->
                        id in eligible || db.recordingDao().find(id)?.let {
                            it.status == Recording.DELETING || isTrashEligible(it)
                        } == true
                    }
                    if (retained != stored) prefs.edit(commit = true) { putStringSet(key, retained) }
                }
                eligible.toSet()
            }
        }.distinctUntilChanged().flowOn(ioDispatcher)

    suspend fun setLocalTrashed(
        prefs: PreferencesStore,
        profileId: String,
        item: Recording,
        trashed: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        fun allowed(): Boolean {
            val state = ui.value
            return state.activeProfile.id == profileId && !state.isProfileSelectionRequired &&
                state.enabledModules.effectiveDvr && !state.isMutationRestricted &&
                !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
                isTrashEligible(item) && item in state.recordings && canAccessRecording(item)
        }
        runSuspendCatching {
            trashLock.withLock {
                if (!allowed() || db.recordingDao().find(item.id) != item ||
                    platform.isRecordingDeleting(item.id) || platform.isRecordingServiceRunning(item.id) ||
                    (trashed && !platform.hasLocalMediaParts(item)) || !allowed()
                ) return@withLock false
                val key = trashKey(profileId)
                val previous = prefs.getStringSet(key)
                val next = if (trashed) previous + item.id else previous - item.id
                if (previous == next) return@withLock true
                val saved = prefs.edit(commit = true) {
                    if (next.isEmpty()) remove(key) else putStringSet(key, next)
                }
                if (saved) trashRevision.value++
                saved
            }
        }.getOrDefault(false)
    }

    fun stopRecording(item: Recording) {
        if (ui.value.isMutationRestricted) return
        if (canAccessRecording(item)) {
            platform.stopRecordingService(item.id)
        }
    }

    fun removeRecording(item: Recording) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        if (!canAccessRecording(item)) return
        launchDvr {
            when (val res = platform.removeRecording(item, forceRemoveRowOnly = false)) {
                is com.dialbird.app.recording.RecordingRemoveResult.Removed -> {
                    withContext(ioDispatcher) {
                        db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", item.id))
                    }
                }
                is com.dialbird.app.recording.RecordingRemoveResult.BlockedActive -> {
                    showToast(str(VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE))
                }
                is com.dialbird.app.recording.RecordingRemoveResult.NasTargetMismatch -> {
                    ui.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = "SMB",
                                nasTargetMismatch = true,
                            )
                        )
                    }
                }
                is com.dialbird.app.recording.RecordingRemoveResult.StorageDeleteFailed -> {
                    ui.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = res.storage,
                                nasTargetMismatch = false,
                            )
                        )
                    }
                }
            }
        }
    }

    fun confirmForceRemoveRecordingFromList() {
        val pending = ui.value.pendingForceRemoveRecording ?: return
        ui.update { it.copy(pendingForceRemoveRecording = null) }
        if (ui.value.isMutationRestricted || !canAccessRecording(pending.recording)) return
        launchDvr {
            val res = platform.removeRecording(pending.recording, forceRemoveRowOnly = true)
            if (res is com.dialbird.app.recording.RecordingRemoveResult.Removed) {
                withContext(ioDispatcher) {
                    db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", pending.recording.id))
                }
            } else if (res is com.dialbird.app.recording.RecordingRemoveResult.BlockedActive) {
                showToast(str(VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE))
            }
        }
    }

    fun dismissForceRemoveRecording() {
        if (ui.value.pendingForceRemoveRecording != null) {
            ui.update { it.copy(pendingForceRemoveRecording = null) }
        }
    }
    // ==================== AUTO-DVR RULES & SMB/NAS DVR ====================

    fun smbConfigToUiState(
        cfg: SmbDvrConfig,
        testing: Boolean = false,
        testResultMessage: String? = null,
        testResultOk: Boolean? = null,
    ): SmbDvrUiState = SmbDvrUiState(
        enabled = cfg.enabled,
        host = cfg.host,
        share = cfg.share,
        subdir = cfg.subdir,
        username = cfg.username,
        hasPassword = cfg.password.isNotEmpty(),
        testing = testing,
        testResultMessage = testResultMessage,
        testResultOk = testResultOk,
        domain = cfg.domain,
        allowUnencryptedSmb2Fallback = cfg.allowUnencryptedSmb2Fallback,
    )

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        if (ui.value.autoDvrRules.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            showToast(str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
            return
        }
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val rule = AutoDvrRuleEntity(
            id = "autodvr_${PlatformCrypto.generateUuid().take(8)}",
            label = cleanLabel,
            ruleType = normalizedType,
            matchQuery = cleanQuery,
            channelId = cleanChannelId,
            prePaddingMinutes = DvrPaddingPolicy.clampPre(prePad),
            postPaddingMinutes = DvrPaddingPolicy.clampPost(postPad),
            enabled = true,
            createdAtEpochMs = nowMs(),
        )
        launchDvr(ioDispatcher) {
            val inserted = configMutex.withLock {
                db.runInWriteTransaction {
                    val existing = db.autoDvrRuleDao().getAll()
                    if (existing.none { it.id == rule.id } && existing.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                        false
                    } else {
                        db.autoDvrRuleDao().upsert(rule)
                        true
                    }
                }
            }
            if (!inserted) {
                showToast(str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun addMyTeamsAutoDvrRules() {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        launchDvr(ioDispatcher) {
            val enabledTeams = db.myTeamDao().getEnabled()
            if (enabledTeams.isEmpty()) {
                // No followed teams (or no team list at all when the sports bundle is unavailable): say why
                // nothing happened instead of returning silently.
                showToast(str(VmStringKey.DVR_MY_TEAMS_NONE_ENABLED))
                return@launchDvr
            }
            val reachedCap = configMutex.withLock {
                db.runInWriteTransaction {
                    val existingRules = db.autoDvrRuleDao().getAll()
                    val remainingCapacity = (ConfigBackupCodec.MAX_AUTO_DVR_RULES - existingRules.size).coerceAtLeast(0)
                    if (remainingCapacity == 0) return@runInWriteTransaction true
                    val existingTeamQueries = existingRules
                        .filter { AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.TEAM }
                        .map { it.matchQuery.trim().lowercase() }
                        .toHashSet()
                    val nowMs = nowMs()
                    val toInsert = enabledTeams.mapNotNull { team ->
                        val display = team.displayName.trim()
                        val short = team.shortName.trim()
                        val keyLow = team.teamKey.trim().lowercase()
                        if (display.isEmpty()) return@mapNotNull null
                        val alreadyExists = display.lowercase() in existingTeamQueries ||
                            (short.isNotEmpty() && short.lowercase() in existingTeamQueries) ||
                            keyLow in existingTeamQueries
                        if (alreadyExists) return@mapNotNull null
                        existingTeamQueries.add(display.lowercase())
                        AutoDvrRuleEntity(
                            id = "autodvr_team_${team.teamKey}",
                            label = display.take(80),
                            ruleType = AutoDvrRuleTypes.TEAM,
                            matchQuery = display,
                            channelId = null,
                            prePaddingMinutes = 2,
                            postPaddingMinutes = 30,
                            enabled = true,
                            createdAtEpochMs = nowMs,
                        )
                    }.take(remainingCapacity)
                    if (toInsert.isNotEmpty()) {
                        db.autoDvrRuleDao().upsertAll(toInsert)
                    }
                    false
                }
            }
            if (reachedCap) {
                showToast(str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun toggleAutoDvrRule(id: String, enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        if (id.isBlank()) return
        launchDvr(ioDispatcher) {
            db.autoDvrRuleDao().setEnabled(id, enabled)
            if (enabled) {
                evaluateAutoDvrRules()
            }
        }
    }

    fun deleteAutoDvrRule(id: String) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        if (id.isBlank()) return
        launchDvr(ioDispatcher) {
            db.autoDvrRuleDao().deleteById(id)
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = launchDvr(ioDispatcher, silent = true) {
            val rules = db.autoDvrRuleDao().getEnabled()
            if (rules.isEmpty()) return@launchDvr
            val state = ui.value
            val nowSec = nowMs() / 1000L
            val channels = state.allEnabledChannels.ifEmpty { db.channelDao().getAllEnabledChannels() }
            if (channels.isEmpty()) return@launchDvr

            val allSourcesById = state.sources.associateBy { it.id }
            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = (chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
                (channels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val windowEndSec = nowSec + 7L * 86_400L

            val teamAliases = HashMap<String, List<String>>()
            for (team in db.myTeamDao().getAll()) {
                val aliases = runCatching { prefJson.decodeFromString<List<String>>(team.aliasesJson) }
                    .getOrDefault(emptyList())
                val allNames = (listOf(team.displayName, team.shortName) + aliases)
                    .map { it.trim() }
                    .filter { it.length >= 2 }
                    .distinct()
                if (allNames.isNotEmpty()) {
                    teamAliases[team.displayName.trim().lowercase()] = allNames
                    if (team.shortName.isNotBlank()) {
                        teamAliases[team.shortName.trim().lowercase()] = allNames
                    }
                    teamAliases[team.teamKey.trim().lowercase()] = allNames
                }
            }
            val (shiftedPrograms, winningSourceByChannelId) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                db = db,
                rules = rules,
                channels = channels,
                channelPrefs = chPrefs,
                allSourcesById = allSourcesById,
                enabledSourcesById = sourcesById,
                teamAliasesByQuery = teamAliases,
                windowStartSec = nowSec - padSec,
                windowEndSec = windowEndSec + padSec,
            )

            val existingRecordings = db.recordingDao().getAll()
            val matchedGames = buildList {
                addAll(state.games)
                addAll(state.providerEvents)
                for (team in state.myTeams) {
                    team.liveGame?.let(::add)
                    team.nextGame?.let(::add)
                    addAll(team.upcoming14d)
                }
            }.distinctBy { it.gameId }

            AutoDvrRuleEvaluator.evaluateAndSchedule(
                rules = rules,
                upcomingPrograms = shiftedPrograms,
                channels = channels,
                existingRecordings = existingRecordings,
                nowSec = nowSec,
                maxPerRule = 5,
                matchedGames = matchedGames,
                channelPrefs = chPrefs,
                parentAllows = { ch ->
                    val latest = ui.value
                    channelAllowedForState(ch, latest)
                },
                teamAliasesByQuery = teamAliases,
                winningSourceByChannelId = winningSourceByChannelId,
                scheduleWithTrimsFn = platform::scheduleAutoDvrRecording,
            )
        }
    }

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
    ) {
        if (ui.value.isMutationRestricted) {
            this.host.openSettings()
            return
        }
        val cleanHost = host.trim()
        val rawShare = share.trim()
        val rawSubdir = subdir.trim()
        val cleanUser = username.trim()
        val cleanDomain = domain.trim()
        launchDvr(ioDispatcher) {
            if (cleanHost.isNotEmpty() && !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
                withContext(mainImmediate) {
                    ui.update {
                        it.copy(
                            smbDvr = it.smbDvr.copy(
                                testing = false,
                                testResultOk = false,
                                testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN),
                            )
                        )
                    }
                }
                return@launchDvr
            }
            val cleanShare = if (rawShare.isEmpty()) "" else {
                SmbRecordingStorage.sanitizeShareName(rawShare) ?: run {
                    withContext(mainImmediate) {
                        ui.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE)))
                        }
                    }
                    return@launchDvr
                }
            }
            val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(rawSubdir) ?: run {
                withContext(mainImmediate) {
                    ui.update {
                        it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR)))
                    }
                }
                return@launchDvr
            }
            val effectiveEnabled = enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()
            val saveResult = runSuspendCatching {
                configMutex.withLock {
                    check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    val effectivePassword = if (keepExistingPassword && password.isEmpty()) {
                        val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                        DialbirdStore.resolveSmbPasswordSafely(
                            existing = existing,
                            cleanHost = cleanHost,
                            cleanShare = cleanShare,
                            cleanUser = cleanUser,
                            cleanDomain = cleanDomain,
                            allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                            incomingPassword = password,
                        )
                    } else {
                        password
                    }
                    val cfg = SmbDvrConfig(
                        enabled = effectiveEnabled,
                        host = cleanHost,
                        share = cleanShare,
                        subdir = cleanSubdir.ifEmpty { "Dialbird" },
                        username = cleanUser,
                        password = effectivePassword,
                        domain = cleanDomain,
                        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                    )
                    secretStore.setSmbDvrConfig(cfg)
                    this@DvrController.host.refreshActiveConfiguredSecrets()
                    cfg
                }
            }
            saveResult
                .onSuccess { nextCfg ->
                    withContext(mainImmediate) {
                        ui.update {
                            it.copy(smbDvr = smbConfigToUiState(nextCfg, testing = false, testResultMessage = null, testResultOk = null))
                        }
                    }
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    withContext(mainImmediate) {
                        ui.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_SAVE_FAILED)))
                        }
                    }
                }
        }
    }

    fun testSmbDvrConnection(
        host: String = ui.value.smbDvr.host,
        share: String = ui.value.smbDvr.share,
        subdir: String = ui.value.smbDvr.subdir,
        username: String = ui.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = ui.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = ui.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) {
        if (ui.value.isMutationRestricted) {
            this.host.openSettings()
            return
        }
        smbTestJob?.cancel()
        val myTestGen = smbTestGen.incrementAndGet()
        ui.update { it.copy(smbDvr = it.smbDvr.copy(testing = true, testResultMessage = null, testResultOk = null)) }
        smbTestJob = launchDvr(ioDispatcher) {
            try {
                val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                val cleanHost = host.trim()
                val cleanShare = SmbRecordingStorage.sanitizeShareName(share.trim()).orEmpty()
                val cleanUser = username.trim()
                val cleanDomain = domain.trim()
                val effectivePass = if (keepExistingPassword && password.isEmpty()) {
                    DialbirdStore.resolveSmbPasswordSafely(
                        existing = existing,
                        cleanHost = cleanHost,
                        cleanShare = cleanShare,
                        cleanUser = cleanUser,
                        cleanDomain = cleanDomain,
                        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                        incomingPassword = password,
                    )
                } else {
                    password
                }
                val candidate = SmbDvrConfig(
                    enabled = true,
                    host = cleanHost,
                    share = share.trim(),
                    subdir = subdir.trim(),
                    username = cleanUser,
                    password = effectivePass,
                    domain = cleanDomain,
                    allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                )
                val result = platform.testSmbConnection(candidate)
                val localizedDetail = if (result.ok) {
                    val sanitizedShare = SmbRecordingStorage.sanitizeShareName(candidate.share).orEmpty()
                    val cleanSub = SmbRecordingStorage.sanitizeSubdir(candidate.subdir).orEmpty().replace('\\', '/')
                    val displayPath = if (cleanSub.isNotEmpty()) "/$sanitizedShare/$cleanSub" else "/$sanitizedShare"
                    str(if (result.encrypted) VmStringKey.SMB_CONNECTED_ENCRYPTED else VmStringKey.SMB_CONNECTED_LAN, displayPath)
                } else {
                    str(localizeSmbErrorKey(result.errorCode))
                }
                if (smbTestGen.get() == myTestGen) {
                    withContext(mainImmediate) {
                        if (smbTestGen.get() == myTestGen) {
                            ui.update {
                                it.copy(
                                    smbDvr = it.smbDvr.copy(
                                        testing = false,
                                        testResultOk = result.ok,
                                        testResultMessage = localizedDetail,
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                if (smbTestGen.get() == myTestGen) {
                    withContext(mainImmediate) {
                        if (smbTestGen.get() == myTestGen) {
                            ui.update {
                                it.copy(
                                    smbDvr = it.smbDvr.copy(
                                        testing = false,
                                        testResultOk = false,
                                        testResultMessage = str(VmStringKey.SMB_ERR_GENERIC),
                                    )
                                )
                            }
                        }
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + mainImmediate) {
                    if (smbTestGen.get() == myTestGen && ui.value.smbDvr.testing) {
                        ui.update { it.copy(smbDvr = it.smbDvr.copy(testing = false)) }
                    }
                }
            }
        }
    }

    internal fun localizeSmbErrorKey(code: String?): VmStringKey = when (code) {
        "NON_LAN_HOST" -> VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN
        "INVALID_SHARE" -> VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE
        "INVALID_SUBDIR" -> VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR
        "AUTH_FAILED" -> VmStringKey.SMB_ERR_AUTH_FAILED
        "ACCESS_DENIED" -> VmStringKey.SMB_ERR_ACCESS_DENIED
        "SHARE_NOT_FOUND" -> VmStringKey.SMB_ERR_SHARE_NOT_FOUND
        "HOST_UNRESOLVED" -> VmStringKey.SMB_ERR_HOST_UNRESOLVED
        "TIMEOUT" -> VmStringKey.SMB_ERR_TIMEOUT
        "UNREACHABLE" -> VmStringKey.SMB_ERR_UNREACHABLE
        "ENCRYPTION_REQUIRED" -> VmStringKey.SMB_ERR_ENCRYPTION_REQUIRED
        else -> VmStringKey.SMB_ERR_GENERIC
    }

    fun clearSmbDvrConfig(onCleared: (Boolean) -> Unit = {}) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            onCleared(false)
            return
        }
        smbTestJob?.cancel()
        launchDvr(ioDispatcher) {
            val cleared = withContext(NonCancellable) {
                runCatching { secretStore.clearSmbDvrConfig() }
                    .onFailure {
                        host.refreshActiveConfiguredSecrets()
                        withContext(mainImmediate) {
                            showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                            onCleared(false)
                        }
                    }
                    .isSuccess
            }
            if (!cleared) return@launchDvr
            host.refreshActiveConfiguredSecrets()
            withContext(mainImmediate) {
                ui.update { it.copy(smbDvr = SmbDvrUiState()) }
                onCleared(true)
            }
        }
    }
    suspend fun configureSmbFromLan(sub: WebSmbSubmission): String {
        val cleanHost = sub.host.trim()
        val cleanShare = com.dialbird.app.recording.SmbRecordingStorage.sanitizeShareName(sub.share.trim()).orEmpty()
        val cleanSubdir = com.dialbird.app.recording.SmbRecordingStorage.sanitizeSubdir(sub.subdir).orEmpty().ifEmpty { "Dialbird" }
        require(cleanHost.isEmpty() || com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            str(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN)
        }
        val nextCfg = configMutex.withLock {
            check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
            val existingPass = if (sub.password.isEmpty()) {
                val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                DialbirdStore.resolveSmbPasswordSafely(
                    existing = existing,
                    cleanHost = cleanHost,
                    cleanShare = cleanShare,
                    cleanUser = sub.username.trim(),
                    cleanDomain = sub.domain.trim(),
                    allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
                    incomingPassword = sub.password,
                )
            } else {
                sub.password
            }
            val cfg = SmbDvrConfig(
                enabled = sub.enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty(),
                host = cleanHost,
                share = cleanShare,
                subdir = cleanSubdir,
                username = sub.username.trim(),
                password = existingPass,
                domain = sub.domain.trim(),
                allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
            )
            secretStore.setSmbDvrConfig(cfg)
            host.refreshActiveConfiguredSecrets()
            cfg
        }
        withContext(mainImmediate) {
            ui.update { it.copy(smbDvr = smbConfigToUiState(nextCfg, testing = false, testResultMessage = null, testResultOk = null)) }
        }
        return str(VmStringKey.SETTINGS_SMB_SAVED_TOAST)
    }

    // ==================== DISPATCHARR SERVER DVR ====================

    private fun sameDispatcharrIdentity(a: SourceSecrets, b: SourceSecrets): Boolean =
        a.dispatcharrUrl.trim() == b.dispatcharrUrl.trim() &&
            a.dispatcharrProfile.trim() == b.dispatcharrProfile.trim() &&
            a.dispatcharrApiUsername.trim() == b.dispatcharrApiUsername.trim() &&
            a.dispatcharrApiPassword == b.dispatcharrApiPassword

    private suspend fun persistRefreshedDispatcharrToken(
        sourceId: String,
        newToken: String,
        expectedSecrets: SourceSecrets,
    ) {
        val provider = sourceSecretProvider ?: return
        configMutex.withLock {
            val existing = try {
                provider.getSecrets(sourceId)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            } ?: return@withLock
            if (!sameDispatcharrIdentity(expectedSecrets, existing) ||
                expectedSecrets.dispatcharrApiToken != existing.dispatcharrApiToken
            ) {
                return@withLock
            }
            if (existing.dispatcharrApiToken == newToken) return@withLock
            try {
                provider.setSecrets(sourceId, existing.copy(dispatcharrApiToken = newToken))
                host.refreshActiveConfiguredSecrets()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
            }
        }
    }

    fun invalidateDispatcharrCredentialCache(sourceId: String? = null) {
        // Refreshing a login JWT also invalidates credential caches. Keep the same account's bookmarks.
        for ((key, oldScope) in recordingScopes.snapshot()) {
            if (sourceId != null && key != sourceId) continue
            val current = runCatching { sourceSecretProvider?.getSecrets(key) }.getOrNull()
            if (current == null || !DispatcharrDvrClient.hasDvrCredentials(current) ||
                oldScope != DispatcharrProgress.scope(key, current)
            ) recordingScopes.remove(key, oldScope)
        }
        if (sourceId == null) {
            dispatcharrConfiguredCache.clear()
        } else {
            dispatcharrConfiguredCache.remove(sourceId)
        }
    }

    fun hasDispatcharrDvrConfigured(sourceId: String): Boolean {
        val provider = sourceSecretProvider ?: return false
        val src = ui.value.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return false
        if (SourceType.fromString(src.sourceType) != SourceType.DISPATCHARR) return false
        dispatcharrConfiguredCache[sourceId]?.let { return it }
        val configured = runCatching { provider.getSecrets(sourceId) }.getOrNull()?.let {
            DispatcharrDvrClient.hasDvrCredentials(it)
        } ?: return false
        dispatcharrConfiguredCache[sourceId] = configured
        return configured
    }

    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean {
        if (!hasDispatcharrDvrConfigured(channel.sourceId)) return false
        val priv = ui.value.dispatcharrDvrPrivilegesBySource[channel.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
        return priv != DispatcharrDvrPrivilege.NONE && priv != DispatcharrDvrPrivilege.VIEW
    }

    fun canAccessDispatcharrRecording(
        rec: DispatcharrServerRecording,
        state: MainUiState = ui.value,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val hasProfileFilters = !state.activeProfile.allowedGroupsJson.isNullOrBlank() ||
            !state.activeProfile.countryFilterJson.isNullOrBlank()
        if (!effRules.restricted && !hasProfileFilters) return true
        val rawById = host.rawEnabledChannelsById().ifEmpty {
            host.enabledChannelsById().ifEmpty { state.allEnabledChannels.associateBy { it.channelId } }
        }
        val normName = ParentalGate.normalizeTitleForMatch(rec.channelName)
        if (normName.isEmpty()) return false
        val byNormTitle = host.rawChannelsByNormTitle()
        val pool = byNormTitle[normName] ?: rawById.values.filter {
            ParentalGate.normalizeTitleForMatch(it.title) == normName
        }
        val matches = pool.filter { it.sourceId == rec.sourceId }
        if (matches.isEmpty()) return false
        return matches.all { ch ->
            channelAllowedForState(ch, state, effRules)
        }
    }

    fun refreshDispatcharrDvr(silent: Boolean = true) {
        if (sourceSecretProvider == null || !dispatcharrRefreshGate.startOrQueue(silent)) return
        launchDispatcharrRefresh(silent)
    }

    private fun launchDispatcharrRefresh(silent: Boolean) {
        val provider = sourceSecretProvider ?: return
        launchDvr(ioDispatcher, silent = silent) {
            try {
                ui.update { it.copy(isSyncingDispatcharrDvr = true) }
                val sources = ui.value.sources.filter {
                    it.enabled && SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR
                }
                val privMap = LinkedHashMap<String, DispatcharrDvrPrivilege>()
                val recs = ArrayList<DispatcharrServerRecording>()
                var firstError: String? = null
                for (src in sources) {
                    val secrets = runCatching { provider.getSecrets(src.id) }.getOrNull()
                    if (secrets == null) {
                        dispatcharrConfiguredCache.remove(src.id)
                        continue
                    }
                    val hasCreds = DispatcharrDvrClient.hasDvrCredentials(secrets)
                    dispatcharrConfiguredCache[src.id] = hasCreds
                    val cfg = DispatcharrConfig.fromSecrets(secrets) ?: continue
                    if (!hasCreds) continue
                    var requestSecrets: SourceSecrets = secrets
                    suspend fun onTokenRefreshed(newToken: String) {
                        persistRefreshedDispatcharrToken(src.id, newToken, expectedSecrets = requestSecrets)
                        requestSecrets = requestSecrets.copy(dispatcharrApiToken = newToken)
                    }
                    val cap = try {
                        dispatcharrDvrClient.authenticateAndCheckCapability(cfg, secrets, ui.value.defaultUserAgent, ::onTokenRefreshed)
                    } catch (exc: Exception) {
                        if (exc is CancellationException) throw exc
                        if (firstError == null) firstError = str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                        privMap[src.id] = DispatcharrDvrPrivilege.UNKNOWN
                        null
                    } ?: continue
                    val currentSecrets = runCatching { provider.getSecrets(src.id) }.getOrNull() ?: continue
                    if (!sameDispatcharrIdentity(requestSecrets, currentSecrets) ||
                        requestSecrets.dispatcharrApiToken != currentSecrets.dispatcharrApiToken
                    ) continue
                    privMap[src.id] = cap.privilege
                    if (cap.privilege == DispatcharrDvrPrivilege.VIEW || cap.privilege == DispatcharrDvrPrivilege.MANAGE) {
                        runSuspendCatching {
                            dispatcharrDvrClient.listRecordings(
                                cfg = cfg,
                                secrets = requestSecrets,
                                sourceId = src.id,
                                sourceName = src.name,
                                userAgent = ui.value.defaultUserAgent,
                                onTokenRefreshed = ::onTokenRefreshed,
                            )
                        }.onSuccess { rows ->
                            val latest = runCatching { provider.getSecrets(src.id) }.getOrNull()
                            if (latest != null && sameDispatcharrIdentity(requestSecrets, latest) &&
                                requestSecrets.dispatcharrApiToken == latest.dispatcharrApiToken
                            ) {
                                recs.addAll(rows)
                                recordingScopes[src.id] = DispatcharrProgress.scope(src.id, latest)
                            } else {
                                privMap.remove(src.id)
                            }
                        }.onFailure { exc ->
                            if (exc is CancellationException) throw exc
                            if (firstError == null) firstError = str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                        }
                    }
                }
                val sorted = recs.sortedByDescending { it.startEpochSec }
                withContext(mainImmediate) {
                    rawDispatcharrRecordings = sorted
                    ui.update { cur ->
                        val filtered = sorted.filter { canAccessDispatcharrRecording(it, cur) }
                        cur.copy(
                            dispatcharrDvrPrivilegesBySource = privMap,
                            dispatcharrRecordings = filtered,
                            isSyncingDispatcharrDvr = false,
                        )
                    }
                    if (!silent && firstError != null) showToast(firstError!!)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                if (!silent) showToast(str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE))
            } finally {
                try {
                    withContext(kotlinx.coroutines.NonCancellable + mainImmediate) {
                        if (ui.value.isSyncingDispatcharrDvr) {
                            ui.update { it.copy(isSyncingDispatcharrDvr = false) }
                        }
                    }
                } finally {
                    // A schedule, stop or delete may have finished after this read began.
                    dispatcharrRefreshGate.finish()?.let(::launchDispatcharrRefresh)
                }
            }
        }
    }

    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = ui.value.dvrPrePaddingMin,
        postPaddingMin: Int = ui.value.dvrPostPaddingMin,
    ): String? {
        val state = ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        if (!channelAllowedForState(rawChannel, state, effRules) ||
            !channelAllowedForState(channel, state, effRules)
        ) {
            return str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL)
        }
        val provider = sourceSecretProvider ?: return str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        val secrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrNull()
            ?: return str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        if (!DispatcharrDvrClient.hasDvrCredentials(secrets)) {
            return str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        }
        val srcName = state.sources.firstOrNull { it.id == rawChannel.sourceId }?.name.orEmpty()
        return withContext(ioDispatcher) {
            try {
                val cap = dispatcharrDvrClient.authenticateAndCheckCapability(cfg, secrets, state.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok, expectedSecrets = secrets)
                }
                withContext(mainImmediate) {
                    ui.update {
                        it.copy(dispatcharrDvrPrivilegesBySource = it.dispatcharrDvrPrivilegesBySource + (rawChannel.sourceId to cap.privilege))
                    }
                }
                if (cap.privilege != DispatcharrDvrPrivilege.MANAGE) {
                    return@withContext str(VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION)
                }
                val latestSecrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrDefault(secrets)
                if (!sameDispatcharrIdentity(secrets, latestSecrets)) {
                    return@withContext str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                }
                val serverChannels = dispatcharrDvrClient.fetchServerChannels(cfg, latestSecrets, state.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok, expectedSecrets = latestSecrets)
                }
                val serverChannelId = DispatcharrChannelMatcher.resolveServerChannelId(rawChannel, serverChannels)
                    ?: return@withContext str(VmStringKey.DISPATCHARR_DVR_ERR_CHANNEL_MATCH)
                val paddedStartMs = (startMs - (prePaddingMin.coerceAtLeast(0) * 60_000L)).coerceAtLeast(nowMs() - 10_000L)
                val paddedEndMs = (endMs + (postPaddingMin.coerceAtLeast(0) * 60_000L)).coerceAtLeast(paddedStartMs + 60_000L)
                val paddedStartSec = paddedStartMs / 1000L
                val paddedEndSec = paddedEndMs / 1000L
                val afterSecrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrDefault(latestSecrets)
                if (!sameDispatcharrIdentity(secrets, afterSecrets) || !channelAllowedForState(rawChannel, ui.value)) {
                    return@withContext str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                }
                dispatcharrDvrClient.scheduleRecording(
                    cfg = cfg,
                    secrets = afterSecrets,
                    channelId = serverChannelId,
                    title = title.ifBlank { channel.title },
                    startEpochSec = paddedStartSec,
                    endEpochSec = paddedEndSec,
                    sourceId = rawChannel.sourceId,
                    sourceName = srcName,
                    userAgent = state.defaultUserAgent,
                ) { newTok -> persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok, expectedSecrets = afterSecrets) }
                refreshDispatcharrDvr(silent = true)
                showToast(str(VmStringKey.DISPATCHARR_DVR_SCHEDULED_TOAST))
                null
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: DispatcharrHttpException) {
                when (e.code) {
                    401 -> str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH)
                    403 -> str(VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION)
                    else -> str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                }
            } catch (_: Exception) {
                str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
            }
        }
    }

    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) {
        if (ui.value.isMutationRestricted || !canAccessDispatcharrRecording(rec)) {
            host.openSettings()
            return
        }
        val provider = sourceSecretProvider ?: return
        launchDvr(ioDispatcher) {
            if (ui.value.isMutationRestricted || !canAccessDispatcharrRecording(rec)) return@launchDvr
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launchDvr
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launchDvr
            runSuspendCatching {
                dispatcharrDvrClient.stopRecording(cfg, secrets, rec.id, ui.value.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rec.sourceId, newTok, expectedSecrets = secrets)
                }
            }.onSuccess {
                refreshDispatcharrDvr(silent = true)
                showToast(str(VmStringKey.DISPATCHARR_DVR_STOPPED_TOAST))
            }.onFailure {
                showToast(str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) {
        if (ui.value.isMutationRestricted || !canAccessDispatcharrRecording(rec)) {
            host.openSettings()
            return
        }
        val provider = sourceSecretProvider ?: return
        val owner = ui.value.activeProfile.id
        val expected = dispatcharrProgressId(rec) ?: return
        launchDvr(ioDispatcher) {
            if (ui.value.activeProfile.id != owner || ui.value.isMutationRestricted ||
                !canAccessDispatcharrRecording(rec) || rec !in ui.value.dispatcharrRecordings) return@launchDvr
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launchDvr
            if (DispatcharrProgress.id(DispatcharrProgress.scope(rec.sourceId, secrets), rec) != expected) return@launchDvr
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launchDvr
            runSuspendCatching {
                dispatcharrDvrClient.deleteRecording(cfg, secrets, rec.id, ui.value.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rec.sourceId, newTok, expectedSecrets = secrets)
                }
            }.onSuccess {
                bookmarkLock.withLock {
                    if (currentPlayback?.first == expected) currentPlayback = null
                    runSuspendCatching {
                        db.playbackProgressDao().deleteDispatcharrRecording(
                            PlaybackProgressEntity.buildKey(DispatcharrProgress.TYPE, expected),
                        )
                    }
                }
                refreshDispatcharrDvr(silent = true)
                showToast(str(VmStringKey.DISPATCHARR_DVR_DELETED_TOAST))
            }.onFailure {
                showToast(str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    fun observeDispatcharrProgress(profileId: String) = db.playbackProgressDao().observeDispatcharr(profileId)

    fun dispatcharrProgressId(rec: DispatcharrServerRecording): String? =
        recordingScopes[rec.sourceId]?.let { DispatcharrProgress.id(it, rec) }

    fun visibleDispatcharrProgressId(rec: DispatcharrServerRecording, profileId: String): String? =
        dispatcharrProgressId(rec)?.takeIf { stillAllowed(rec, profileId, it) }

    private fun stillAllowed(rec: DispatcharrServerRecording, profileId: String, id: String): Boolean {
        val state = ui.value
        val privilege = state.dispatcharrDvrPrivilegesBySource[rec.sourceId]
        return state.activeProfile.id == profileId && !state.isProfileSelectionRequired &&
            !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
            (privilege == DispatcharrDvrPrivilege.MANAGE || privilege == DispatcharrDvrPrivilege.VIEW) &&
            state.sources.any { it.id == rec.sourceId && it.enabled && it.sourceType == SourceType.DISPATCHARR.name } &&
            state.dispatcharrRecordings.any { it.sourceId == rec.sourceId && it.id == rec.id &&
                it.channelId == rec.channelId && it.startEpochSec == rec.startEpochSec && DispatcharrProgress.canPlay(it) } &&
            dispatcharrProgressId(rec) == id && canAccessDispatcharrRecording(rec, state) &&
            ParentalGate.allowsVodCategory(rec.title, state.effectiveParentRules)
    }

    fun isDispatcharrPlaybackCurrent(session: DispatcharrPlayback): Boolean =
        currentPlayback?.second === session.identity && stillAllowed(session.recording, session.profileId, session.progressId)

    suspend fun openDispatcharrPlayback(
        rec: DispatcharrServerRecording, profileId: String, restart: Boolean,
    ): DispatcharrPlayback? = withContext(ioDispatcher) {
        val provider = sourceSecretProvider ?: return@withContext null
        val id = dispatcharrProgressId(rec) ?: return@withContext null
        if (!stillAllowed(rec, profileId, id)) return@withContext null
        val request = Any()
        bookmarkLock.withLock { currentPlayback = id to request }
        val session = runSuspendCatching {
            var secrets = provider.getSecrets(rec.sourceId)
            if (DispatcharrProgress.id(DispatcharrProgress.scope(rec.sourceId, secrets), rec) != id) return@runSuspendCatching null
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@runSuspendCatching null
            suspend fun refresh(token: String) {
                persistRefreshedDispatcharrToken(rec.sourceId, token, secrets)
                secrets = secrets.copy(dispatcharrApiToken = token)
            }
            val agent = ui.value.defaultUserAgent
            val cap = dispatcharrDvrClient.authenticateAndCheckCapability(cfg, secrets, agent, ::refresh)
            if (!cap.authenticated || (cap.privilege != DispatcharrDvrPrivilege.VIEW &&
                    cap.privilege != DispatcharrDvrPrivilege.MANAGE)) return@runSuspendCatching null
            val fresh = dispatcharrDvrClient.fetchRecordingForPlayback(cfg, secrets, rec, agent, ::refresh)
                ?: return@runSuspendCatching null
            if (!DispatcharrProgress.canPlay(fresh) || !stillAllowed(fresh, profileId, id)) return@runSuspendCatching null
            val media = resolveDispatcharrRecordingPlayback(fresh) ?: return@runSuspendCatching null
            bookmarkLock.withLock {
                val row = db.playbackProgressDao().getByKey(
                    PlaybackProgressEntity.buildKey(DispatcharrProgress.TYPE, id), profileId,
                )
                val latest = provider.getSecrets(rec.sourceId)
                if (currentPlayback?.second !== request || !sameDispatcharrIdentity(secrets, latest) ||
                    latest.dispatcharrApiToken != secrets.dispatcharrApiToken ||
                    !stillAllowed(fresh, profileId, id)) return@withLock null
                val available = DispatcharrProgress.available(fresh, row?.durationMs ?: 0L, nowMs())
                val start = if (restart) 0L else DispatcharrProgress.resume(
                    row?.copy(durationMs = available), profileId, id, ui.value.rewindOnResumeSec,
                )
                DispatcharrPlayback(fresh, media, profileId, id, start, restart).also { currentPlayback = id to it.identity }
            }
        }.getOrNull()
        if (session == null && currentPlayback?.second === request) showToast(str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
        session
    }

    fun saveDispatcharrProgress(
        session: DispatcharrPlayback, positionMs: Long, durationMs: Long, ended: Boolean, restart: Boolean = false,
    ) {
        if (!isDispatcharrPlaybackCurrent(session) || (restart && !session.restart)) return
        // Queue pause, end and close in call order, including writes issued by onDispose.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            bookmarkLock.withLock {
                withContext(ioDispatcher) {
                    if (!isDispatcharrPlaybackCurrent(session)) return@withContext
                    val rec = session.recording
                    val now = nowMs()
                    val duration = DispatcharrProgress.available(rec, durationMs, now)
                    val row = DispatcharrProgress.row(session.progressId, session.profileId, positionMs, duration, now)
                    if (restart || (rec.errorMessage.isBlank() && DispatcharrProgress.finished(rec.status, ended, positionMs, duration))) {
                        db.playbackProgressDao().deleteByKey(row.itemKey, row.profileId)
                    } else if (row.positionMs > 0) {
                        db.playbackProgressDao().upsert(row)
                    }
                }
            }
        }
    }

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<String, Map<String, String>, String>? {
        val profile = ui.value.activeProfile
        fun canPlay(): Boolean {
            val state = ui.value
            return state.activeProfile == profile &&
                !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
                ParentalGate.allowsVodCategory(rec.title, state.effectiveParentRules) &&
                canAccessDispatcharrRecording(rec, state)
        }
        if (!canPlay()) return null
        val provider = sourceSecretProvider ?: return null
        return withContext(ioDispatcher) {
            if (!canPlay()) return@withContext null
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@withContext null
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@withContext null
            var effectiveSecrets = secrets
            if (effectiveSecrets.dispatcharrApiToken.isBlank() &&
                DispatcharrDvrClient.hasDvrCredentials(effectiveSecrets)
            ) {
                runSuspendCatching {
                    dispatcharrDvrClient.authenticateAndCheckCapability(cfg, effectiveSecrets, ui.value.defaultUserAgent) { newTok ->
                        persistRefreshedDispatcharrToken(rec.sourceId, newTok, expectedSecrets = secrets)
                    }
                }
                val refreshed = runCatching { provider.getSecrets(rec.sourceId) }.getOrDefault(effectiveSecrets)
                if (!sameDispatcharrIdentity(secrets, refreshed)) return@withContext null
                effectiveSecrets = refreshed
            }
            val headers = DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(cfg, rec.fileUrl, effectiveSecrets)
            val url = rec.fileUrl.trim().takeIf { it.toParsedHttpUrlOrNull() != null } ?: return@withContext null
            if (canPlay()) Triple(url, headers, cfg.baseUrl) else null
        }
    }
}
