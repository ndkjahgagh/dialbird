package com.dialbird.app.vm.dvr

import com.dialbird.app.PendingForceRemoveRecording
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.DvrScheduleFailure
import com.dialbird.app.vm.core.VmAtomicBoolean
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A recovered schedule retains its original timeline when only future capture is cancelled.
 * Detaching an inaccessible external prefix from a split recording changes the timeline,
 * so its old resume positions must still be cleared. Null suppresses sync tombstones.
 */
internal suspend fun DialbirdDatabase.removeObsoleteRecordingProgress(item: Recording): List<PlaybackProgressEntity>? =
    runInWriteTransaction {
        if (item.status == Recording.SCHEDULED && recordingDao().find(item.id)?.status == Recording.PARTIAL) {
            return@runInWriteTransaction null
        }
        val key = PlaybackProgressEntity.buildKey("recording", item.id)
        val dao = playbackProgressDao()
        val previous = dao.getAllAcrossProfiles().filter { it.itemKey == key }
        dao.deleteByKeyAllProfiles(key)
        previous
    }

/** Local DVR scheduling, removal, trash, padding/SAF prefs, and shared NAS library sync. */
internal class LocalDvrDelegate(
    private val ctx: DvrSharedContext,
) {
    private val nasSyncing = VmAtomicBoolean(false)
    private val folderChoice = VmAtomicLong(0L)
    private val trashLock = Mutex()
    private val trashRevision = MutableStateFlow(0L)

    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int,
        postPaddingMin: Int,
        onScheduled: (Recording) -> Unit,
    ): String? {
        val state = ctx.ui.value
        if (!state.enabledModules.effectiveDvr) {
            return ctx.str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
        }
        if (ControllerAccessPolicy.isMutationBlocked(state)) {
            return ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        }
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val rawChannel = ctx.host.resolveAuthoritativeChannel(channel)
        val customGroup = state.channelPrefs[rawChannel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
        if (!ctx.channelAllowedForState(rawChannel, state, effRules) ||
            !ctx.channelAllowedForState(channel, state, effRules) ||
            (effRules.restricted && !ParentalGate.allowsVodCategory(title, effRules))
        ) {
            return ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL)
        }
        if (SourceType.playsOnlyInApp(rawChannel.sourceId)) {
            return ctx.str(VmStringKey.ERR_RECORDING_JELLYFIN_LIVE)
        }
        val startSec = startMs / 1000L
        // An unreadable guide must not leave the recording open to restricted profiles.
        val contentRating = runSuspendCatching {
            ctx.host.strictestBroadcastRating(rawChannel, startSec, maxOf(endMs / 1000L, startSec + 1L))
        }.getOrDefault(ParentalGate.ADULT_RATING)
        val item = Recording(
            channelId = rawChannel.channelId,
            sourceId = rawChannel.sourceId,
            channelTitle = channel.title,
            groupKey = customGroup ?: rawChannel.bucket,
            feedKey = rawChannel.canonicalKey,
            title = title.ifBlank { channel.title },
            startMs = startMs,
            endMs = endMs,
            contentRating = contentRating,
        )
        return try {
            val scheduled = ctx.platform.scheduleRecording(
                item = item,
                prePaddingMinutes = prePaddingMin,
                postPaddingMinutes = postPaddingMin,
            )
            ctx.showToast(
                ctx.str(if (scheduled.startMs > ctx.nowMs()) VmStringKey.ERR_RECORDING_SCHEDULED else VmStringKey.ERR_RECORDING_STARTED),
            )
            onScheduled(scheduled)
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is DvrScheduleFailure) {
                ctx.localizedScheduleFailure(e)
            } else if (e is IllegalArgumentException || e is IllegalStateException) {
                PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(e.message.orEmpty())
                    .ifBlank { ctx.str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED) }
            } else {
                ctx.str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
            }
        }
    }

    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        prePaddingMin: Int,
        postPaddingMin: Int,
        existingRecordings: List<Recording>? = null,
    ): Boolean {
        val state = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (!ControllerAccessPolicy.allowsDvrMutation(state) || effRules.restricted) return false
        val rawChannel = ctx.host.resolveAuthoritativeChannel(channel)
        if (!ctx.channelAllowedForState(rawChannel, state, effRules) ||
            !ctx.channelAllowedForState(channel, state, effRules)
        ) {
            return false
        }
        val startMs = startEpochSec * 1000L
        val endMs = maxOf(endEpochSec, startEpochSec + 60L) * 1000L
        val dbExisting = existingRecordings ?: withContext(ctx.ioDispatcher) {
            runSuspendCatching { ctx.db.recordingDao().getAllIncludingDismissed() }.getOrDefault(emptyList())
        }
        val existing = (dbExisting + state.recordings).distinctBy { it.id }
        val duplicate = existing.any { rec ->
            rec.channelId == rawChannel.channelId && AutoDvrRuleEvaluator.blocksFollowRecording(rec, title, startMs, endMs)
        }
        if (duplicate) return false
        val err = addRecording(
            channel = rawChannel,
            title = title,
            startMs = startMs,
            endMs = endMs,
            prePaddingMin = prePaddingMin,
            postPaddingMin = postPaddingMin,
            onScheduled = {},
        )
        return err == null
    }

    fun setDvrSafTreeUri(uri: String?) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val choice = folderChoice.incrementAndGet()
        if (uri.isNullOrBlank()) {
            ctx.platform.clearSafTreeUri()
            ctx.ui.update { it.copy(dvrSafTreeUri = null, dvrSafFolderLabel = null) }
            ctx.showToast(ctx.str(VmStringKey.ERR_DVR_STORAGE_RESET))
            return
        }
        val cleanUri = uri.trim()
        if (!ctx.platform.isValidContentTreeUri(cleanUri)) {
            ctx.showToast(ctx.str(VmStringKey.ERR_DVR_FOLDER_INVALID))
            return
        }
        ctx.launchDvr(ctx.ioDispatcher) {
            val writable = ctx.platform.isSafTreeWritable(cleanUri) ||
                (ctx.platform.persistSafTreeUri(cleanUri) && ctx.platform.isSafTreeWritable(cleanUri))
            // The owner thread serializes the commit with reset and new selections.
            val committed = withContext(ctx.mainImmediate) {
                if (choice != folderChoice.get() || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    false
                } else if (!writable) {
                    ctx.showToast(ctx.str(VmStringKey.ERR_DVR_FOLDER_NOT_WRITABLE))
                    false
                } else {
                    ctx.platform.saveSafTreeUri(cleanUri)
                    ctx.ui.update { it.copy(dvrSafTreeUri = cleanUri, dvrSafFolderLabel = null) }
                    true
                }
            }
            if (!committed) return@launchDvr
            val label = ctx.platform.describeConfiguredTree()
            withContext(ctx.mainImmediate) {
                if (choice != folderChoice.get() || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@withContext
                ctx.ui.update { it.copy(dvrSafFolderLabel = label) }
                ctx.showToast(ctx.str(VmStringKey.ERR_DVR_FOLDER_SET, label ?: ctx.str(VmStringKey.ERR_DVR_EXTERNAL_STORAGE_LABEL)))
            }
        }
    }

    fun setDvrPadding(preMin: Int, postMin: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val pre = DvrPaddingPolicy.clampPre(preMin)
        val post = DvrPaddingPolicy.clampPost(postMin)
        ctx.platform.putDvrPadding(pre, post)
        ctx.ui.update { it.copy(dvrPrePaddingMin = pre, dvrPostPaddingMin = post) }
    }

    fun setCommercialSkipMode(mode: CommercialSkipMode) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        ctx.platform.putCommercialSkipMode(mode)
        ctx.ui.update { it.copy(commercialSkipMode = mode) }
    }

    fun setCommercialJumpSeconds(sec: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val clamped = CommercialSkipPolicy.clampJumpSec(sec)
        ctx.platform.putCommercialJumpSec(clamped)
        ctx.ui.update { it.copy(commercialJumpSec = clamped) }
    }

    fun syncSharedNasDvrLibrary(silent: Boolean) {
        if (!nasSyncing.compareAndSet(false, true)) return
        ctx.launchDvr(ctx.ioDispatcher, silent = silent) {
            try {
                val smbCfg = runCatching { ctx.secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                if (!smbCfg.isConfigured) {
                    if (!silent) ctx.showToast(ctx.str(VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED))
                    return@launchDvr
                }
                ctx.ui.update { it.copy(isSyncingNasLibrary = true) }
                val targetId = SmbRecordingStorage.computeTargetId(smbCfg)
                val canonicalSubdir = SmbRecordingStorage.sanitizeSubdir(smbCfg.subdir).orEmpty()
                val pendingRemovals = ctx.platform.readPendingNasManifestRemovals()
                val excludedRemovalIds = HashSet<String>()
                if (targetId != null && pendingRemovals.isNotEmpty()) {
                    for (entry in pendingRemovals) {
                        if (entry.targetId != targetId) continue
                        excludedRemovalIds.add(entry.recordingId)
                        val removed = runCatching {
                            SmbSharedDvrIndex.removeRecording(smbCfg, entry.recordingId, subdirOverride = entry.subdir)
                        }.getOrDefault(false)
                        if (removed) {
                            ctx.platform.clearPendingNasManifestRemoval(entry)
                        }
                    }
                }
                val index = SmbSharedDvrIndex.readIndex(smbCfg)
                if (index == null) {
                    if (!silent) ctx.showToast(ctx.str(VmStringKey.RECORDINGS_NAS_SYNC_EMPTY))
                    return@launchDvr
                }
                val local = ctx.db.recordingDao().getAll()
                val localById = local.associateBy { it.id }
                val deletingLocalIds = local.filter { it.status == Recording.DELETING }.mapTo(HashSet()) { it.id }
                val effectiveIndex = index.copy(
                    entries = index.entries.filterNot {
                        it.id in excludedRemovalIds ||
                            it.id in deletingLocalIds ||
                            ctx.platform.isRecordingDeleting(it.id)
                    },
                )
                val upserts = SmbSharedDvrIndex.planRemoteUpserts(
                    localRecordings = local,
                    index = effectiveIndex,
                    subdir = smbCfg.subdir,
                    smbTargetId = targetId,
                    isDeletingFn = { id ->
                        id in excludedRemovalIds || id in deletingLocalIds || ctx.platform.isRecordingDeleting(id)
                    },
                )
                val indexIds = effectiveIndex.entries.map { it.id }.toSet()
                val indexById = effectiveIndex.entries.associateBy { it.id }
                var mergedCount = 0
                val staleDeletedProgress = ArrayList<PlaybackProgressEntity>()
                ctx.db.runInWriteTransaction {
                    for (rec in upserts) {
                        if (ctx.platform.isRecordingDeleting(rec.id)) continue
                        if (ctx.db.recordingDao().find(rec.id)?.status == Recording.DELETING) continue
                        ctx.db.recordingDao().upsert(rec)
                        mergedCount++
                    }
                    if (targetId != null) {
                        for (owned in local) {
                            val ownedRel = owned.smbRelativePath
                            if (owned.smbTargetId.isNullOrBlank() && !ownedRel.isNullOrBlank()) {
                                val entry = indexById[owned.id] ?: continue
                                val expectedRel = if (canonicalSubdir.isEmpty()) entry.fileName else "$canonicalSubdir\\${entry.fileName}"
                                val ownedClean = SmbRecordingStorage.sanitizeRelativeFilePath(ownedRel)
                                if (ownedClean != null && ownedClean.equals(expectedRel, ignoreCase = true)) {
                                    ctx.db.recordingDao().bindCorroboratedSmbTargetId(owned.id, targetId)
                                }
                            }
                        }
                        for (stale in local) {
                            if (stale.sourceId != Recording.NAS_SHARED_SOURCE_ID) continue
                            if (stale.smbTargetId != targetId) continue
                            if (stale.status == Recording.DELETING || ctx.platform.isRecordingDeleting(stale.id)) continue
                            val staleSubdir = stale.smbRelativePath
                                ?.let(SmbRecordingStorage::sanitizeRelativeFilePath)
                                ?.substringBeforeLast('\\', "")
                                ?: continue
                            if (!staleSubdir.equals(canonicalSubdir, ignoreCase = true)) continue
                            if (stale.id !in indexIds) {
                                if (ctx.db.recordingDao().deleteSharedIndexCacheRow(stale.id) > 0) {
                                    val key = PlaybackProgressEntity.buildKey("recording", stale.id)
                                    val progressDao = ctx.db.playbackProgressDao()
                                    staleDeletedProgress.addAll(
                                        progressDao.getAllAcrossProfiles().filter { it.itemKey == key },
                                    )
                                    progressDao.deleteByKeyAllProfiles(key)
                                }
                            }
                        }
                    }
                }
                for (row in staleDeletedProgress) {
                    ctx.host.recordProgressDeleted(row.profileId, row.itemKey, row.updatedAtEpochMs)
                }
                if (targetId != null) {
                    // M35: Reconcile owned NAS-only recordings that disappeared from the shared index
                    // (e.g. deleted by a peer device). Probe SMB directly and delete ONLY on NotFound,
                    // never on Unreachable or when local split parts exist.
                    val missingOwnedIds = ArrayList<String>()
                    for (owned in local) {
                        if (owned.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
                        if (owned.smbTargetId != targetId) continue
                        if (owned.status != Recording.COMPLETE && owned.status != Recording.PARTIAL) continue
                        if (ctx.platform.isRecordingDeleting(owned.id)) continue
                        if (ctx.platform.isRecordingServiceRunning(owned.id)) continue
                        if (owned.id in indexIds) continue
                        val ownedRel = owned.smbRelativePath
                            ?.let(SmbRecordingStorage::sanitizeRelativeFilePath)
                            ?: continue
                        val ownedSubdir = ownedRel.substringBeforeLast('\\', "")
                        if (!ownedSubdir.equals(canonicalSubdir, ignoreCase = true)) continue
                        if (ctx.platform.hasLocalMediaParts(owned)) continue
                        val probe = runCatching { SmbRecordingStorage.recordingSizeResult(smbCfg, ownedRel) }.getOrNull()
                        if (probe is SmbSizeResult.NotFound) {
                            missingOwnedIds.add(owned.id)
                        }
                    }
                    if (missingOwnedIds.isNotEmpty()) {
                        val missingDeletedProgress = ArrayList<PlaybackProgressEntity>()
                        ctx.db.runInWriteTransaction {
                            for (missingId in missingOwnedIds) {
                                if (ctx.platform.isRecordingDeleting(missingId)) continue
                                if (ctx.platform.isRecordingServiceRunning(missingId)) continue
                                if (ctx.db.recordingDao().deleteIdle(missingId) > 0) {
                                    val key = PlaybackProgressEntity.buildKey("recording", missingId)
                                    val progressDao = ctx.db.playbackProgressDao()
                                    missingDeletedProgress.addAll(
                                        progressDao.getAllAcrossProfiles().filter { it.itemKey == key },
                                    )
                                    progressDao.deleteByKeyAllProfiles(key)
                                }
                            }
                        }
                        for (row in missingDeletedProgress) {
                            ctx.host.recordProgressDeleted(row.profileId, row.itemKey, row.updatedAtEpochMs)
                        }
                    }
                }
                for (entry in effectiveIndex.entries) {
                    if (entry.status != Recording.ACTIVE) continue
                    val owned = localById[entry.id] ?: continue
                    if (owned.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
                    if (owned.status == Recording.DELETING || ctx.platform.isRecordingDeleting(owned.id)) continue
                    if (ctx.platform.isRecordingServiceRunning(owned.id)) continue
                    if (targetId != null && !owned.smbTargetId.isNullOrBlank() && owned.smbTargetId != targetId) continue
                    if (owned.status == Recording.COMPLETE || owned.status == Recording.PARTIAL) {
                        val hasLocalSplit = ctx.platform.hasLocalMediaParts(owned)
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
                    ctx.showToast(
                        if (mergedCount == 0) ctx.str(VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE)
                        else ctx.quantity(VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL, mergedCount),
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!silent) ctx.showToast(ctx.str(VmStringKey.RECORDINGS_NAS_SYNC_FAILED))
            } finally {
                nasSyncing.set(false)
                ctx.ui.update { it.copy(isSyncingNasLibrary = false) }
            }
        }
    }

    fun resolveRecordingPlaybackUris(item: Recording): List<String> {
        if (!canAccessRecording(item)) return emptyList()
        return ctx.platform.resolvePlaybackUris(item)
    }

    fun canChasePlayRecording(item: Recording): Boolean =
        canAccessRecording(item) && ctx.platform.isChasePlayReady(item)

    fun canAccessRecording(item: Recording): Boolean {
        val state = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val raw = ctx.host.catalogIndex().ifEmpty(state.allEnabledChannels)
        val needSharedNasLookup = effRules.restricted &&
            item.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
            item.channelId !in raw.byId
        if (!ParentalGate.allowsRecording(
                recording = item,
                channelsById = raw.byId,
                rules = effRules,
                channelPrefs = state.channelPrefs,
                channelsByFeedKey = if (needSharedNasLookup && item.feedKey.isNotBlank()) raw.byFeedKey else null,
                channelsByNormTitle = if (needSharedNasLookup) raw.byNormTitle else null,
            )
        ) {
            return false
        }
        val ch = raw.byId[item.channelId]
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

    fun trashKey(profileId: String): String = "dvr_local_trash_v1_$profileId"

    fun trashedIds(prefs: PreferencesStore, profileId: String): Set<String> =
        prefs.getStringSet(trashKey(profileId))

    fun isTrashEligible(item: Recording): Boolean =
        item.id.isNotBlank() && item.sourceId.isNotBlank() && item.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
            (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL) &&
            !item.isExternalStorage && !item.isSmbStored && item.smbTargetId.isNullOrBlank() &&
            item.originDevice.isNullOrBlank()

    fun observeLocalTrash(prefs: PreferencesStore, profileId: String): Flow<Set<String>> =
        combine(ctx.db.recordingDao().observe(), trashRevision) { rows, _ ->
            trashLock.withLock {
                if (ctx.ui.value.activeProfile.id != profileId) return@withLock emptySet<String>()
                val key = trashKey(profileId)
                val stored = prefs.getStringSet(key)
                val eligible = rows.filter { it.id in stored && isTrashEligible(it) }.mapTo(mutableSetOf()) { it.id }
                if (eligible.size != stored.size) {
                    val retained = stored.filterTo(mutableSetOf()) { id ->
                        id in eligible || ctx.db.recordingDao().find(id)?.let {
                            it.status == Recording.DELETING || isTrashEligible(it)
                        } == true
                    }
                    if (retained != stored) prefs.edit(commit = true) { putStringSet(key, retained) }
                }
                eligible.toSet()
            }
        }.distinctUntilChanged().flowOn(ctx.ioDispatcher)

    suspend fun setLocalTrashed(
        prefs: PreferencesStore,
        profileId: String,
        item: Recording,
        trashed: Boolean,
    ): Boolean = withContext(ctx.ioDispatcher) {
        fun allowed(): Boolean {
            val state = ctx.ui.value
            return state.activeProfile.id == profileId && !state.isProfileSelectionRequired &&
                state.enabledModules.effectiveDvr && !state.isMutationRestricted &&
                !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
                isTrashEligible(item) && item in state.recordings && canAccessRecording(item)
        }
        runSuspendCatching {
            trashLock.withLock {
                if (!allowed() || ctx.db.recordingDao().find(item.id) != item ||
                    ctx.platform.isRecordingDeleting(item.id) || ctx.platform.isRecordingServiceRunning(item.id) ||
                    (trashed && !ctx.platform.hasLocalMediaParts(item)) || !allowed()
                ) return@withLock false
                val key = trashKey(profileId)
                val previous = prefs.getStringSet(key)
                val next = if (trashed) previous + item.id else previous - item.id
                if (previous == next) return@withLock true
                val saved = prefs.edit(commit = true) {
                    if (next.isEmpty()) remove(key) else putStringSet(key, next)
                }
                if (saved) {
                    trashRevision.value++
                    withContext(ctx.mainImmediate) {
                        ctx.ui.update { cur ->
                            if (cur.activeProfile.id == profileId) cur.copy(trashedRecordingIds = next) else cur
                        }
                        ctx.host.onLocalTrashChanged()
                    }
                }
                saved
            }
        }.getOrDefault(false)
    }

    fun stopRecording(item: Recording) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        if (canAccessRecording(item)) {
            ctx.platform.stopRecordingService(item.id)
        }
    }

    private suspend fun deleteRecordingProgressAllProfiles(item: Recording) {
        val deletedRows = ctx.db.removeObsoleteRecordingProgress(item) ?: return
        val itemKey = PlaybackProgressEntity.buildKey("recording", item.id)
        val activeProfileId = ctx.ui.value.activeProfile.id
        var recordedActive = false
        for (row in deletedRows) {
            if (row.profileId == activeProfileId) recordedActive = true
            ctx.host.recordProgressDeleted(row.profileId, row.itemKey, row.updatedAtEpochMs)
        }
        if (!recordedActive && activeProfileId.isNotBlank()) {
            ctx.host.recordProgressDeleted(activeProfileId, itemKey, 0L)
        }
    }

    fun removeRecording(item: Recording) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        if (!canAccessRecording(item)) return
        ctx.launchDvr {
            when (val res = ctx.platform.removeRecording(item, forceRemoveRowOnly = false)) {
                is RecordingRemoveResult.Removed -> {
                    withContext(ctx.ioDispatcher) {
                        deleteRecordingProgressAllProfiles(item)
                    }
                }
                is RecordingRemoveResult.BlockedActive -> {
                    ctx.showToast(ctx.str(VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE))
                }
                is RecordingRemoveResult.NasTargetMismatch -> {
                    ctx.ui.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = "SMB",
                                nasTargetMismatch = true,
                            ),
                        )
                    }
                }
                is RecordingRemoveResult.StorageDeleteFailed -> {
                    ctx.ui.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = res.storage,
                                nasTargetMismatch = false,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun confirmForceRemoveRecordingFromList() {
        val pending = ctx.ui.value.pendingForceRemoveRecording ?: return
        ctx.ui.update { it.copy(pendingForceRemoveRecording = null) }
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) || !canAccessRecording(pending.recording)) return
        ctx.launchDvr {
            val res = ctx.platform.removeRecording(pending.recording, forceRemoveRowOnly = true)
            if (res is RecordingRemoveResult.Removed) {
                withContext(ctx.ioDispatcher) {
                    deleteRecordingProgressAllProfiles(pending.recording)
                }
            } else if (res is RecordingRemoveResult.BlockedActive) {
                ctx.showToast(ctx.str(VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE))
            }
        }
    }

    fun dismissForceRemoveRecording() {
        if (ctx.ui.value.pendingForceRemoveRecording != null) {
            ctx.ui.update { it.copy(pendingForceRemoveRecording = null) }
        }
    }
}
