package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorBackupUndo
import com.dialbird.app.data.config.EditorCatalogPayload
import com.dialbird.app.data.config.EditorChannelItem
import com.dialbird.app.data.config.EditorExtraEpgItem
import com.dialbird.app.data.config.EditorGroupItem
import com.dialbird.app.data.config.EditorProbeTarget
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the LAN Web Playlist Editor handler bridge (`P0-03`, `P1-20`):
 * - Serializes batch channel edits under `channelPrefMutex` and accumulates duplicate `channelId`
 *   patches in-memory before writing so later patches for the same channel never clobber earlier ones.
 * - Serializes batch group edits under `groupPrefMutex`.
 * - Enforces defense-in-depth `isMutationRestricted` checks across every mutating endpoint including
 *   `triggerEpgSync`.
 */
internal class LanEditorCoordinator(
    private val store: DialbirdStore,
) {
    private class BackupChange(
        val profileId: String,
        val channelId: String,
        val previous: List<String>,
        val expected: List<String>,
    ) {
        val receipt = EditorBackupUndo(
            PlatformCrypto.generateUuid(), previous.firstOrNull().orEmpty(), expected.firstOrNull().orEmpty(),
        )
    }

    // One history per paired editor session, guarded by channelPrefMutex. The browser receives
    // only the primary IDs and a one-use receipt. Secondary slots never come from a request.
    fun buildHandler(): LanPlaylistEditorHandler = buildHandler(LinkedHashMap())

    private fun buildHandler(history: LinkedHashMap<String, BackupChange>): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
        isParentalRestricted = { store.uiStateHolder.value.isMutationRestricted },
        loadCatalogSnapshot = {
            withContext(store.ioDispatcher) {
                val activeProfileId = store.uiStateHolder.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
                val sourcesById = store.db.playlistSourceDao().getAll().associateBy { it.id }
                val rawChannels = store.db.channelDao().getAllEnabledChannels()
                val chPrefsById = store.db.channelPrefDao().getAll().associateBy { it.channelId }
                val groupPrefsByKey = store.db.groupPrefDao().getAll().associateBy { it.groupKey }
                val favIds = store.db.favoriteDao().getAllIds(activeProfileId).toHashSet()
                val verifiedMap = store.uiStateHolder.value.verifiedStreamStats
                val extraHosts = store.sync.buildExtraEpgDisplayHosts()
                val extraEpgs = store.db.extraEpgSourceDao().getAll().map { e ->
                    EditorExtraEpgItem(
                        id = e.id,
                        name = e.name,
                        displayHost = extraHosts[e.id].orEmpty(),
                        enabled = e.enabled,
                        programCount = e.programCount,
                        lastError = e.lastError.orEmpty(),
                    )
                }
                val editorChannels = rawChannels.map { ch ->
                    val cp = chPrefsById[ch.channelId]
                    val badge = verifiedMap[ch.channelId]
                        ?.takeIf { it.titleHash == ch.title.hashCode() }
                        ?.let(store.storePlatform::formatVerifiedBadge)
                        .orEmpty()
                    EditorChannelItem(
                        channelId = ch.channelId,
                        sourceId = ch.sourceId,
                        sourceName = sourcesById[ch.sourceId]?.name ?: ch.sourceId,
                        title = ch.title,
                        rawGroup = ch.rawGroup,
                        bucket = ch.bucket,
                        tvgId = ch.tvgId,
                        canonicalKey = ch.canonicalKey,
                        hidden = cp?.hidden == true,
                        favorite = ch.channelId in favIds,
                        customTitle = cp?.customTitle.orEmpty(),
                        customGroup = cp?.customGroup.orEmpty(),
                        customTvgId = cp?.customEpgTvgId.orEmpty(),
                        backupChannelId = cp?.effectiveBackupChannelIds()?.firstOrNull().orEmpty(),
                        heightPx = ch.heightPx,
                        fpsTier = ch.fpsTier,
                        verifiedBadge = badge,
                    )
                }
                val groupCounts = HashMap<String, Int>()
                for (ch in editorChannels) {
                    val gk = ch.customGroup.ifBlank { ch.bucket.ifBlank { ch.rawGroup } }
                    if (gk.isNotBlank()) groupCounts[gk] = (groupCounts[gk] ?: 0) + 1
                }
                val bucketIndexByKey = store.uiStateHolder.value.buckets.withIndex().associate { it.value to it.index }
                val allGroupKeys = groupCounts.keys.sorted()
                val editorGroups = allGroupKeys.map { gk ->
                    val gp = groupPrefsByKey[gk]
                    EditorGroupItem(
                        groupKey = gk,
                        channelCount = groupCounts[gk] ?: 0,
                        hidden = gp?.hidden == true,
                        // M100: Match CatalogSortPolicy.defaultOrder so unordered groups stay after explicitly ordered ones.
                        sortOrder = gp?.sortOrder ?: (Int.MAX_VALUE / 2),
                    )
                }.sortedWith(
                    compareBy<EditorGroupItem>(
                        { it.sortOrder },
                        { bucketIndexByKey[it.groupKey] ?: Int.MAX_VALUE },
                        { it.groupKey },
                    ),
                )
                EditorCatalogPayload(channels = editorChannels, groups = editorGroups, extraEpgs = extraEpgs)
            }
        },
        applyChannelEdits = { patches ->
            withContext(store.ioDispatcher) {
                check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                val activeProfileId = store.uiStateHolder.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
                var epgTouched = false
                var backupChange: BackupChange? = null
                require(patches.size == 1 || patches.none { it.backupUndo != null }) { "Undo one channel at a time" }
                val updatedPrefChannelIds = LinkedHashSet<String>(patches.size)
                val addedFavIds = LinkedHashSet<String>()
                val removedFavIds = LinkedHashSet<String>()
                store.channelPrefMutex.withLock {
                    store.db.runInWriteTransaction {
                        check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                        require(store.uiStateHolder.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID } == activeProfileId) {
                            "Profile changed. Reload the catalog."
                        }
                        val prefDao = store.db.channelPrefDao()
                        val favDao = store.db.favoriteDao()
                        // P44: Batch-prefetch existing channel prefs in 900-ID chunks instead of N per-row getById queries.
                        val prefetchedPrefs = HashMap<String, ChannelPrefEntity>(patches.size)
                        val distinctPatchIds = patches.mapTo(LinkedHashSet(patches.size)) { it.channelId }.toList()
                        for (idChunk in distinctPatchIds.chunked(900)) {
                            for (row in prefDao.getByIds(idChunk)) {
                                prefetchedPrefs[row.channelId] = row
                            }
                        }
                        val accumulatedPrefs = LinkedHashMap<String, ChannelPrefEntity>(patches.size)
                        val curFavIds = favDao.getAllIds(activeProfileId).toHashSet()
                        var favOrderNext = (favDao.getAll(activeProfileId).maxOfOrNull { it.sortOrder } ?: -1) + 1
                        for (p in patches) {
                            val existing = accumulatedPrefs[p.channelId]
                                ?: prefetchedPrefs[p.channelId]
                                ?: ChannelPrefEntity(channelId = p.channelId)
                            val updatedTvg = p.customTvgId?.trim()?.take(160) ?: existing.customEpgTvgId
                            if (updatedTvg != existing.customEpgTvgId) epgTouched = true
                            val undo = p.backupUndo
                            val withBackup = if (undo != null) {
                                val change = history[undo.token]
                                require(
                                    change != null && change.receipt == undo && change.profileId == activeProfileId &&
                                        change.channelId == p.channelId && p.backupChannelId == undo.previous &&
                                        existing.effectiveBackupChannelIds() == change.expected,
                                ) { "Backup selection changed. Reload the catalog." }
                                existing.withBackupChain(change.previous)
                            } else {
                                p.backupChannelId?.let { existing.withPrimaryBackup(it.trim().take(128)) } ?: existing
                            }
                            if (patches.size == 1 && p.backupChannelId != null && undo == null) {
                                backupChange = BackupChange(
                                    activeProfileId, p.channelId,
                                    existing.effectiveBackupChannelIds(), withBackup.effectiveBackupChannelIds(),
                                )
                            }
                            accumulatedPrefs[p.channelId] = withBackup.copy(
                                hidden = p.hidden ?: existing.hidden,
                                customTitle = p.customTitle?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)?.takeIf { it.isNotEmpty() }
                                    ?: if (p.customTitle != null) null else existing.customTitle,
                                customGroup = p.customGroup?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)?.takeIf { it.isNotEmpty() }
                                    ?: if (p.customGroup != null) null else existing.customGroup,
                                customEpgTvgId = updatedTvg,
                            )
                            updatedPrefChannelIds.add(p.channelId)
                            if (p.favorite == true && p.channelId !in curFavIds) {
                                curFavIds.add(p.channelId)
                                favDao.upsert(
                                    FavoriteChannelEntity(
                                        channelId = p.channelId,
                                        addedEpochSec = store.storePlatform.currentTimeMs() / 1000L,
                                        sortOrder = favOrderNext++,
                                        profileId = activeProfileId,
                                    ),
                                )
                                removedFavIds.remove(p.channelId)
                                addedFavIds.add(p.channelId)
                            } else if (p.favorite == false && p.channelId in curFavIds) {
                                curFavIds.remove(p.channelId)
                                favDao.deleteById(p.channelId, activeProfileId)
                                addedFavIds.remove(p.channelId)
                                removedFavIds.add(p.channelId)
                            }
                        }
                        if (accumulatedPrefs.isNotEmpty()) {
                            prefDao.upsertAll(accumulatedPrefs.values.toList())
                        }
                    }
                    // Publish or consume a receipt only after the Room transaction committed.
                    patches.singleOrNull()?.backupUndo?.let { history.remove(it.token) }
                    backupChange?.let { change ->
                        history[change.receipt.token] = change
                        if (history.size > 25) history.remove(history.keys.first())
                    }
                }
                if (updatedPrefChannelIds.isNotEmpty()) store.userSync.recordChannelPrefsUpdated(updatedPrefChannelIds)
                if (addedFavIds.isNotEmpty() || removedFavIds.isNotEmpty()) {
                    store.userSync.recordFavoriteChanges(activeProfileId, addedFavIds, removedFavIds)
                }
                val curSp = store.uiStateHolder.value.singlePlayer
                if (curSp.isSinglePlayerOpen && curSp.isLiveStream) {
                    val patchForActive = patches.lastOrNull {
                        it.channelId == curSp.activeChannelId && it.customTitle != null
                    }
                    val rawPatchTitle = patchForActive?.customTitle
                    if (rawPatchTitle != null) {
                        val trimmedTitle = rawPatchTitle.trim().take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)
                        val resolvedTitle = if (trimmedTitle.isNotEmpty()) {
                            trimmedTitle
                        } else {
                            val st = store.uiStateHolder.value
                            val rawCh = store.catalogProjection.rawEnabledChannelsById[curSp.activeChannelId]
                                ?: st.allEnabledChannels.firstOrNull { it.channelId == curSp.activeChannelId }
                                ?: store.db.channelDao().getById(curSp.activeChannelId)
                            if (rawCh != null && st.titleOptimizerEnabled && !SmartChannelMapper.isDispatcharrRow(rawCh)) {
                                TitleOptimizer.cleanSingle(
                                    rawTitle = rawCh.title,
                                    config = TitleOptimizerConfig(
                                        enabled = true,
                                        stripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
                                        words = st.titleOptimizerWords,
                                    ),
                                )
                            } else {
                                rawCh?.title.orEmpty()
                            }
                        }
                        if (resolvedTitle.isNotEmpty()) {
                            store.uiStateHolder.update { cur ->
                                if (cur.singlePlayer.isSinglePlayerOpen &&
                                    cur.singlePlayer.isLiveStream &&
                                    cur.singlePlayer.activeChannelId == curSp.activeChannelId
                                ) {
                                    cur.copy(singlePlayer = cur.singlePlayer.copy(title = resolvedTitle))
                                } else cur
                            }
                        }
                    }
                }
                if (epgTouched) {
                    withContext(store.mainImmediate) { store.epgGuide.rebuildEpgAndSportsIndex() }
                }
                EditorApplyResult(
                    updated = patches.size,
                    message = store.str(VmStringKey.COMMON_DONE),
                    backupUndo = backupChange?.receipt,
                )
            }
        },
        applyGroupEdits = { patches ->
            withContext(store.ioDispatcher) {
                check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                var updatedGroupKeys: List<String> = emptyList()
                val deletedGroupKeys = linkedSetOf<String>()
                val movedIds = linkedSetOf<String>()
                store.channelPrefMutex.withLock {
                    store.groupPrefMutex.withLock {
                        store.db.runInWriteTransaction {
                            check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                            val dao = store.db.groupPrefDao()
                            val prefDao = store.db.channelPrefDao()
                            val accumulated = LinkedHashMap<String, GroupPrefEntity>()
                            val existingByKey = dao.getAll().associateBy { it.groupKey }
                            val hasRenames = patches.any { p ->
                                val k = p.groupKey.trim().take(120)
                                val dest = p.renameTo?.trim()
                                k.isNotEmpty() && dest != null && dest != k
                            }
                            val channels = if (hasRenames) store.db.channelDao().getAllEnabledChannels() else emptyList()
                            val mutablePrefs = if (hasRenames) {
                                prefDao.getAll().associateByTo(HashMap()) { it.channelId }
                            } else {
                                HashMap()
                            }
                            val accumulatedChannelPrefs = LinkedHashMap<String, ChannelPrefEntity>()
                            fun group(ch: com.dialbird.app.data.db.ChannelEntity): String =
                                mutablePrefs[ch.channelId]?.customGroup?.takeIf { it.isNotBlank() }
                                    ?: ch.bucket.ifBlank { ch.rawGroup }
                            for (p in patches) {
                                val key = p.groupKey.trim().take(120)
                                if (key.isEmpty()) continue
                                val cur = accumulated[key] ?: existingByKey[key].takeIf { key !in deletedGroupKeys }
                                val destination = p.renameTo?.trim()
                                if (destination != null && destination != key) {
                                    require(destination.length in 1..ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)
                                    val destinationHasChannels = channels.any { group(it) == destination }
                                    val moved = channels.filter { group(it) == key }.map { ch ->
                                        (mutablePrefs[ch.channelId] ?: ChannelPrefEntity(channelId = ch.channelId))
                                            .copy(customGroup = destination)
                                    }
                                    require(moved.isNotEmpty())
                                    for (entry in moved) {
                                        mutablePrefs[entry.channelId] = entry
                                        accumulatedChannelPrefs[entry.channelId] = entry
                                        movedIds.add(entry.channelId)
                                    }
                                    accumulated.remove(key)
                                    if (key in existingByKey) {
                                        deletedGroupKeys.add(key)
                                    }
                                    // Existing groups keep their ordering and visibility. For a new
                                    // destination, move both settings in the same Room transaction.
                                    if (!destinationHasChannels) {
                                        deletedGroupKeys.remove(destination)
                                        accumulated[destination] = GroupPrefEntity(
                                            groupKey = destination,
                                            hidden = p.hidden ?: cur?.hidden ?: false,
                                            sortOrder = p.sortOrder ?: cur?.sortOrder ?: (Int.MAX_VALUE / 2),
                                        )
                                    }
                                    continue
                                }
                                deletedGroupKeys.remove(key)
                                accumulated[key] = GroupPrefEntity(
                                    groupKey = key,
                                    hidden = p.hidden ?: cur?.hidden ?: false,
                                    sortOrder = p.sortOrder ?: cur?.sortOrder ?: (Int.MAX_VALUE / 2),
                                )
                            }
                            if (accumulatedChannelPrefs.isNotEmpty()) {
                                prefDao.upsertAll(accumulatedChannelPrefs.values.toList())
                            }
                            if (deletedGroupKeys.isNotEmpty()) {
                                dao.deleteByKeys(deletedGroupKeys.toList())
                            }
                            if (accumulated.isNotEmpty()) {
                                val list = accumulated.values.toList()
                                dao.upsertAll(list)
                                updatedGroupKeys = list.map { it.groupKey }
                            }
                        }
                        if (movedIds.isNotEmpty()) store.userSync.recordChannelPrefsUpdated(movedIds)
                        if (deletedGroupKeys.isNotEmpty()) store.userSync.recordGroupPrefsDeleted(deletedGroupKeys)
                        if (updatedGroupKeys.isNotEmpty()) store.userSync.recordGroupPrefsUpdated(updatedGroupKeys)
                    }
                }
                EditorApplyResult(ok = true, updated = patches.size, message = store.str(VmStringKey.COMMON_DONE))
            }
        },
        addExtraEpg = { name, url ->
            withContext(store.ioDispatcher) {
                check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                val cleanUrl = url.trim()
                require(StreamUrlResolver.isSafeHttpUrl(cleanUrl)) { store.str(VmStringKey.ERR_EPG_URL_INVALID) }
                val cleanName = name.trim().take(64).ifBlank {
                    cleanUrl.toParsedHttpUrlOrNull()?.host ?: store.str(VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME)
                }
                val entity = ExtraEpgSourceEntity(
                    id = "xepg_${PlatformCrypto.generateUuid().take(8)}",
                    name = cleanName,
                    epgUrl = "",
                    enabled = true,
                )
                store.configMutex.withLock {
                    check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    require(store.db.extraEpgSourceDao().getAll().size < ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                        store.str(VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES)
                    }
                    store.secretStore.setExtraEpgUrl(entity.id, cleanUrl)
                    store.db.extraEpgSourceDao().upsert(entity)
                }
                store.refreshActiveConfiguredSecretsInternal()
                val hosts = store.sync.buildExtraEpgDisplayHosts()
                withContext(store.mainImmediate) { store.uiStateHolder.update { it.copy(extraEpgDisplayHosts = hosts) } }
                val syncErr = store.sync.syncExtraEpgSourcesLocked(listOf(entity))
                withContext(store.mainImmediate) { store.epgGuide.rebuildEpgAndSportsIndex() }
                syncErr?.let { store.str(VmStringKey.ERR_EXTRA_EPG_WARNING, it) }
                    ?: store.str(VmStringKey.ERR_EXTRA_EPG_ADDED, cleanName)
            }
        },
        toggleExtraEpg = { id ->
            if (store.uiStateHolder.value.isMutationRestricted) {
                throw IllegalStateException(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            store.sync.toggleExtraEpgSourceAndAwait(id)
        },
        removeExtraEpg = { id ->
            if (store.uiStateHolder.value.isMutationRestricted) {
                throw IllegalStateException(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            store.sync.deleteExtraEpgSourceAndAwait(id)
        },
        triggerEpgSync = { store.sync.syncEpgForEditor() },
        resolveProbeTargets = { channelIds ->
            withContext(store.ioDispatcher) {
                val state = store.uiStateHolder.value
                if (state.isMutationRestricted) return@withContext emptyMap()
                val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
                val sourcesById = store.db.playlistSourceDao().getAll().associateBy { it.id }
                val secretsMap = runSuspendCatching { store.secretStore.allSecrets() }.getOrDefault(emptyMap())
                val out = HashMap<String, EditorProbeTarget>(channelIds.size)
                for (id in channelIds) {
                    val ch = store.catalogProjection.rawEnabledChannelsById[id] ?: store.db.channelDao().getById(id) ?: continue
                    if (!store.parentalSession.allowsChannelWithPrefs(ch, effRules, state.channelPrefs, state.activeProfile)) continue
                    val src = sourcesById[ch.sourceId]
                    val secrets = secretsMap[ch.sourceId] ?: SourceSecrets(streamStorageKey = ch.sourceId)
                    val resolved = runCatching {
                        StreamUrlResolver.resolveLivePlayback(ch, src, secrets, state.defaultUserAgent).materialize()
                    }.getOrNull() ?: continue
                    if (resolved.url.isNotBlank()) {
                        out[id] = EditorProbeTarget(
                            channelId = id,
                            url = resolved.url,
                            headers = resolved.headers + ("User-Agent" to resolved.userAgent),
                            allowPrivateLan = resolved.allowPrivateLan,
                        )
                    }
                }
                out
            }
        },
    )
}
