package com.dialbird.app.vm

import com.dialbird.app.DialbirdStore
import com.dialbird.app.PendingForceRemoveRecording
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.WebSmbSubmission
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
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicBoolean
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.math.abs

/** What the DVR domain needs from the rest of MainViewModel. Never called from construction. */
interface DvrHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    /** StreamUrlResolver.updateActiveConfiguredSecrets(...) over the credential store */
    fun refreshActiveConfiguredSecrets()
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>): Boolean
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
    private val nasSyncing = VmAtomicBoolean(false)
    private val dispatcharrSyncing = VmAtomicBoolean(false)
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val db: DialbirdDatabase get() = dbProvider()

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
    ): String? {
        val state = ui.value
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        val customGroup = state.channelPrefs[rawChannel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
        if (!host.allowsChannelWithPrefs(rawChannel, state.parent, state.channelPrefs) ||
            !host.allowsChannelWithPrefs(channel, state.parent, state.channelPrefs)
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
            null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is IllegalArgumentException || e is IllegalStateException) e.message else str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
        }
    }

    fun setDvrSafTreeUri(uri: String?) {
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
        scope.launch(ioDispatcher) {
            val writable = platform.isSafTreeWritable(cleanUri) ||
                platform.persistSafTreeUri(cleanUri)
            if (!writable) {
                showToast(str(VmStringKey.ERR_DVR_FOLDER_NOT_WRITABLE))
                return@launch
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
        val pre = DvrPaddingPolicy.clampPre(preMin)
        val post = DvrPaddingPolicy.clampPost(postMin)
        platform.putDvrPadding(pre, post)
        ui.update { it.copy(dvrPrePaddingMin = pre, dvrPostPaddingMin = post) }
    }

    fun setCommercialSkipMode(mode: CommercialSkipMode) {
        platform.putCommercialSkipMode(mode)
        ui.update { it.copy(commercialSkipMode = mode) }
    }

    fun setCommercialJumpSeconds(sec: Int) {
        val clamped = CommercialSkipPolicy.clampJumpSec(sec)
        platform.putCommercialJumpSec(clamped)
        ui.update { it.copy(commercialJumpSec = clamped) }
    }

    fun syncSharedNasDvrLibrary(silent: Boolean = false) {
        if (!nasSyncing.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            try {
                val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                if (!smbCfg.isConfigured) {
                    if (!silent) showToast(str(VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED))
                    return@launch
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
                    return@launch
                }
                val effectiveIndex = if (excludedRemovalIds.isEmpty()) {
                    index
                } else {
                    index.copy(entries = index.entries.filterNot { it.id in excludedRemovalIds })
                }
                val local = db.recordingDao().getAll()
                val localById = local.associateBy { it.id }
                val upserts = SmbSharedDvrIndex.planRemoteUpserts(
                    localRecordings = local,
                    index = effectiveIndex,
                    subdir = smbCfg.subdir,
                    smbTargetId = targetId,
                )
                val indexIds = effectiveIndex.entries.map { it.id }.toSet()
                val indexById = effectiveIndex.entries.associateBy { it.id }
                db.runInWriteTransaction {
                    for (rec in upserts) {
                        if (platform.isRecordingDeleting(rec.id)) continue
                        if (db.recordingDao().find(rec.id)?.status == Recording.DELETING) continue
                        db.recordingDao().upsert(rec)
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
                for (entry in index.entries) {
                    if (entry.status != Recording.ACTIVE) continue
                    val owned = localById[entry.id] ?: continue
                    if (owned.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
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
                        if (upserts.isEmpty()) str(VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE)
                        else quantity(VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL, upserts.size)
                    )
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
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

    fun canAccessRecording(item: Recording): Boolean {
        val state = ui.value
        val byId = host.rawEnabledChannelsById().ifEmpty {
            host.enabledChannelsById().ifEmpty { state.allEnabledChannels.associateBy { it.channelId } }
        }
        val useRawSecondary = host.rawEnabledChannelsById().isNotEmpty() && byId === host.rawEnabledChannelsById()
        return com.dialbird.app.data.config.ParentalGate.allowsRecording(
            recording = item,
            channelsById = byId,
            rules = state.parent,
            channelPrefs = state.channelPrefs,
            channelsByFeedKey = if (useRawSecondary) host.rawChannelsByFeedKey() else null,
            channelsByNormTitle = if (useRawSecondary) host.rawChannelsByNormTitle() else null,
        )
    }

    fun stopRecording(item: Recording) {
        if (canAccessRecording(item)) {
            platform.stopRecordingService(item.id)
        }
    }

    fun removeRecording(item: Recording) {
        if (!canAccessRecording(item)) return
        scope.launch {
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
        if (!canAccessRecording(pending.recording)) return
        scope.launch {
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
        if (ui.value.parent.restricted) {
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
        scope.launch(ioDispatcher) {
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
                return@launch
            }
            evaluateAutoDvrRules()
        }
    }

    fun addMyTeamsAutoDvrRules() {
        if (ui.value.parent.restricted) {
            host.openSettings()
            return
        }
        scope.launch(ioDispatcher) {
            val enabledTeams = db.myTeamDao().getEnabled()
            if (enabledTeams.isEmpty()) return@launch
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
                return@launch
            }
            evaluateAutoDvrRules()
        }
    }

    fun toggleAutoDvrRule(id: String, enabled: Boolean) {
        if (ui.value.parent.restricted) {
            host.openSettings()
            return
        }
        if (id.isBlank()) return
        scope.launch(ioDispatcher) {
            db.autoDvrRuleDao().setEnabled(id, enabled)
            if (enabled) {
                evaluateAutoDvrRules()
            }
        }
    }

    fun deleteAutoDvrRule(id: String) {
        if (ui.value.parent.restricted) {
            host.openSettings()
            return
        }
        if (id.isBlank()) return
        scope.launch(ioDispatcher) {
            db.autoDvrRuleDao().deleteById(id)
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = scope.launch(ioDispatcher) {
            val rules = db.autoDvrRuleDao().getEnabled()
            if (rules.isEmpty()) return@launch
            val state = ui.value
            val nowSec = nowMs() / 1000L
            val channels = state.allEnabledChannels.ifEmpty { db.channelDao().getAllEnabledChannels() }
            if (channels.isEmpty()) return@launch

            val allSourcesById = state.sources.associateBy { it.id }
            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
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
                    com.dialbird.app.data.config.ParentalGate.allowsChannel(
                        channel = ch,
                        rules = state.parent,
                        customGroup = chPrefs[ch.channelId]?.customGroup,
                    )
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
        if (ui.value.parent.restricted) {
            this.host.openSettings()
            return
        }
        val cleanHost = host.trim()
        val rawShare = share.trim()
        val rawSubdir = subdir.trim()
        val cleanUser = username.trim()
        val cleanDomain = domain.trim()
        scope.launch(ioDispatcher) {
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
                return@launch
            }
            val cleanShare = if (rawShare.isEmpty()) "" else {
                SmbRecordingStorage.sanitizeShareName(rawShare) ?: run {
                    withContext(mainImmediate) {
                        ui.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE)))
                        }
                    }
                    return@launch
                }
            }
            val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(rawSubdir) ?: run {
                withContext(mainImmediate) {
                    ui.update {
                        it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR)))
                    }
                }
                return@launch
            }
            val effectiveEnabled = enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()
            val saveResult = runCatching {
                configMutex.withLock {
                    check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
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
        if (ui.value.parent.restricted) {
            this.host.openSettings()
            return
        }
        smbTestJob?.cancel()
        ui.update { it.copy(smbDvr = it.smbDvr.copy(testing = true, testResultMessage = null, testResultOk = null)) }
        smbTestJob = scope.launch(ioDispatcher) {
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
                val cleanShare = SmbRecordingStorage.sanitizeShareName(candidate.share).orEmpty()
                val cleanSub = SmbRecordingStorage.sanitizeSubdir(candidate.subdir).orEmpty().replace('\\', '/')
                val displayPath = if (cleanSub.isNotEmpty()) "/$cleanShare/$cleanSub" else "/$cleanShare"
                str(if (result.encrypted) VmStringKey.SMB_CONNECTED_ENCRYPTED else VmStringKey.SMB_CONNECTED_LAN, displayPath)
            } else {
                str(localizeSmbErrorKey(result.errorCode))
            }
            withContext(mainImmediate) {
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

    fun clearSmbDvrConfig() {
        if (ui.value.parent.restricted) {
            host.openSettings()
            return
        }
        smbTestJob?.cancel()
        scope.launch(ioDispatcher) {
            runCatching { secretStore.clearSmbDvrConfig() }
            host.refreshActiveConfiguredSecrets()
            withContext(mainImmediate) {
                ui.update { it.copy(smbDvr = SmbDvrUiState()) }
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
            check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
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

    private suspend fun persistRefreshedDispatcharrToken(sourceId: String, newToken: String) {
        val provider = sourceSecretProvider ?: return
        val existing = runCatching { provider.getSecrets(sourceId) }.getOrNull() ?: return
        if (existing.dispatcharrApiToken == newToken) return
        runCatching {
            provider.setSecrets(sourceId, existing.copy(dispatcharrApiToken = newToken))
            host.refreshActiveConfiguredSecrets()
        }
    }

    fun hasDispatcharrDvrConfigured(sourceId: String): Boolean {
        val provider = sourceSecretProvider ?: return false
        val src = ui.value.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return false
        if (SourceType.fromString(src.sourceType) != SourceType.DISPATCHARR) return false
        val secrets = runCatching { provider.getSecrets(sourceId) }.getOrNull() ?: return false
        return DispatcharrDvrClient.hasDvrCredentials(secrets)
    }

    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean {
        if (!hasDispatcharrDvrConfigured(channel.sourceId)) return false
        val priv = ui.value.dispatcharrDvrPrivilegesBySource[channel.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
        return priv != DispatcharrDvrPrivilege.NONE && priv != DispatcharrDvrPrivilege.VIEW
    }

    fun refreshDispatcharrDvr(silent: Boolean = true) {
        val provider = sourceSecretProvider ?: return
        if (!dispatcharrSyncing.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            try {
                ui.update { it.copy(isSyncingDispatcharrDvr = true) }
                val sources = ui.value.sources.filter {
                    it.enabled && SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR
                }
                val privMap = LinkedHashMap<String, DispatcharrDvrPrivilege>()
                val recs = ArrayList<DispatcharrServerRecording>()
                var firstError: String? = null
                for (src in sources) {
                    val secrets = runCatching { provider.getSecrets(src.id) }.getOrNull() ?: continue
                    val cfg = DispatcharrConfig.fromSecrets(secrets) ?: continue
                    if (!DispatcharrDvrClient.hasDvrCredentials(secrets)) continue
                    val cap = try {
                        dispatcharrDvrClient.authenticateAndCheckCapability(cfg, secrets, ui.value.defaultUserAgent) { newTok ->
                            persistRefreshedDispatcharrToken(src.id, newTok)
                        }
                    } catch (exc: Exception) {
                        if (exc is kotlinx.coroutines.CancellationException) throw exc
                        if (firstError == null) firstError = str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                        privMap[src.id] = DispatcharrDvrPrivilege.UNKNOWN
                        null
                    } ?: continue
                    privMap[src.id] = cap.privilege
                    if (cap.privilege == DispatcharrDvrPrivilege.VIEW || cap.privilege == DispatcharrDvrPrivilege.MANAGE) {
                        val latestSecrets = runCatching { provider.getSecrets(src.id) }.getOrDefault(secrets)
                        runCatching {
                            dispatcharrDvrClient.listRecordings(
                                cfg = cfg,
                                secrets = latestSecrets,
                                sourceId = src.id,
                                sourceName = src.name,
                                userAgent = ui.value.defaultUserAgent,
                            ) { newTok -> persistRefreshedDispatcharrToken(src.id, newTok) }
                        }.onSuccess { recs.addAll(it) }.onFailure { exc ->
                            if (exc is kotlinx.coroutines.CancellationException) throw exc
                            if (firstError == null) firstError = str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                        }
                    }
                }
                val sorted = recs.sortedByDescending { it.startEpochSec }
                withContext(mainImmediate) {
                    ui.update {
                        it.copy(
                            dispatcharrDvrPrivilegesBySource = privMap,
                            dispatcharrRecordings = sorted,
                            isSyncingDispatcharrDvr = false,
                        )
                    }
                    if (!silent && firstError != null) showToast(firstError!!)
                }
            } finally {
                dispatcharrSyncing.set(false)
                withContext(mainImmediate) {
                    if (ui.value.isSyncingDispatcharrDvr) {
                        ui.update { it.copy(isSyncingDispatcharrDvr = false) }
                    }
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
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        if (!host.allowsChannelWithPrefs(rawChannel, state.parent, state.channelPrefs) ||
            !host.allowsChannelWithPrefs(channel, state.parent, state.channelPrefs)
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
                    persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok)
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
                val serverChannels = dispatcharrDvrClient.fetchServerChannels(cfg, latestSecrets, state.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok)
                }
                val serverChannelId = DispatcharrChannelMatcher.resolveServerChannelId(rawChannel, serverChannels)
                    ?: return@withContext str(VmStringKey.DISPATCHARR_DVR_ERR_CHANNEL_MATCH)
                val paddedStartSec = ((startMs - (prePaddingMin.coerceAtLeast(0) * 60_000L)).coerceAtLeast(nowMs() - 10_000L)) / 1000L
                val paddedEndSec = ((endMs + (postPaddingMin.coerceAtLeast(0) * 60_000L)).coerceAtLeast(startMs + 60_000L)) / 1000L
                val afterSecrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrDefault(latestSecrets)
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
                ) { newTok -> persistRefreshedDispatcharrToken(rawChannel.sourceId, newTok) }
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
        val provider = sourceSecretProvider ?: return
        scope.launch(ioDispatcher) {
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launch
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launch
            runCatching {
                dispatcharrDvrClient.stopRecording(cfg, secrets, rec.id, ui.value.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rec.sourceId, newTok)
                }
            }.onSuccess {
                refreshDispatcharrDvr(silent = true)
                showToast(str(VmStringKey.DISPATCHARR_DVR_STOPPED_TOAST))
            }.onFailure { exc ->
                if (exc is kotlinx.coroutines.CancellationException) throw exc
                showToast(str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) {
        val provider = sourceSecretProvider ?: return
        scope.launch(ioDispatcher) {
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launch
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launch
            runCatching {
                dispatcharrDvrClient.deleteRecording(cfg, secrets, rec.id, ui.value.defaultUserAgent) { newTok ->
                    persistRefreshedDispatcharrToken(rec.sourceId, newTok)
                }
            }.onSuccess {
                refreshDispatcharrDvr(silent = true)
                showToast(str(VmStringKey.DISPATCHARR_DVR_DELETED_TOAST))
            }.onFailure { exc ->
                if (exc is kotlinx.coroutines.CancellationException) throw exc
                showToast(str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<String, Map<String, String>, String>? {
        val provider = sourceSecretProvider ?: return null
        return withContext(ioDispatcher) {
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@withContext null
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@withContext null
            var effectiveSecrets = secrets
            if (effectiveSecrets.dispatcharrApiToken.isBlank() &&
                DispatcharrDvrClient.hasDvrCredentials(effectiveSecrets)
            ) {
                runCatching {
                    dispatcharrDvrClient.authenticateAndCheckCapability(cfg, effectiveSecrets, ui.value.defaultUserAgent) { newTok ->
                        persistRefreshedDispatcharrToken(rec.sourceId, newTok)
                    }
                }
                effectiveSecrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrDefault(effectiveSecrets)
            }
            val headers = DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(cfg, rec.fileUrl, effectiveSecrets)
            val url = rec.fileUrl.trim().takeIf { it.toParsedHttpUrlOrNull() != null } ?: return@withContext null
            Triple(url, headers, cfg.baseUrl)
        }
    }
}
