package com.dialbird.app.data.config

import androidx.room.Transactor
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.SyncRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** The payload contains raw credential snapshots and must stay inside the credential vault. */
interface CustomSeedRecoveryStore {
    fun readSeedRecovery(): String?
    fun writeSeedRecovery(value: String?)
}

/**
 * Parses and transactionally applies an optional build-time custom source seed JSON payload.
 * Normal release/Play Store builds never bundle a seed file, so no seeding occurs.
 */
object CustomSeedImporter {
    const val ASSET_FILE_NAME = "dialbird_custom_seed.json"
    const val PREF_SEED_APPLIED_ID = "dialbird_custom_seed_applied"
    const val PREF_SEED_SHA256 = "dialbird_custom_seed_sha256"
    const val PREF_SEED_RECOVERY_PENDING = "dialbird_custom_seed_recovery_pending"
    const val PREF_ONBOARDING_COMPLETED = "onboarding_completed"

    private val seedJson = Json { ignoreUnknownKeys = true }

    @Serializable
    private class Recovery(
        val token: String,
        val seedId: String,
        val digest: String?,
        val snapshots: Map<String, String?>,
        val removedSourceIds: List<String>,
    )

    data class SeedEntry(
        val entity: PlaylistSourceEntity,
        val secrets: SourceSecrets,
    )

    data class CustomSeedPayload(
        val seedId: String,
        val replaceExisting: Boolean,
        val entries: List<SeedEntry>,
    )

    fun parseSeedJson(rawJson: String): CustomSeedPayload? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        val root = runCatching { seedJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val seedId = (root["seedId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (seedId.isEmpty()) return null
        val replaceExisting = if ("replaceExisting" in root) {
            (root["replaceExisting"] as? JsonPrimitive)?.booleanOrNull ?: return null
        } else true
        val arr = root["sources"] as? JsonArray ?: return null
        val entries = ArrayList<SeedEntry>(arr.size)
        val seenIds = HashSet<String>(arr.size)
        for ((i, el) in arr.withIndex()) {
            val obj = el as? JsonObject ?: continue
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty() || ConfigBackupCodec.isReservedSourceId(id) || !seenIds.add(id)) continue
            val sourceType = SourceType.fromString(
                (obj["sourceType"] as? JsonPrimitive)?.contentOrNull ?: SourceType.M3U_PLAYLIST.name,
            )
            val classificationMode = ClassificationMode.fromString(
                (obj["classificationMode"] as? JsonPrimitive)?.contentOrNull ?: ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            val playlistUrl = (obj["playlistUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val epgUrl = (obj["epgUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val xtreamBaseUrl = (obj["xtreamBaseUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val xtreamBackupBaseUrl = (obj["xtreamBackupBaseUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val fallbackUrls = parseStringArray(obj["xtreamFallbackBaseUrls"] as? JsonArray)
            val portalUrl = (obj["portalUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val dispatcharrUrl = (obj["dispatcharrUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val hdhomerunHost = (obj["hdhomerunHost"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val rawUrls = listOf(playlistUrl, epgUrl, xtreamBaseUrl, xtreamBackupBaseUrl, portalUrl, dispatcharrUrl) + fallbackUrls
            // P2-19 / #112: Reject any seed entry carrying non-HTTP/local/UNC/unsafe URLs.
            if (rawUrls.any { it.isNotEmpty() && !StreamUrlResolver.isSafeHttpUrl(it) }) continue
            if (hdhomerunHost.isNotEmpty() &&
                (LocalPlaylistReference.isLocal(hdhomerunHost) || !StreamUrlResolver.isSafeHostString(hdhomerunHost.substringBefore(':')))
            ) {
                continue
            }
            val rawCustomHeaders = parseStringMap(obj["customHeaders"] as? JsonObject)
            val firstCustomHeader = rawCustomHeaders.entries.firstOrNull()
            val exportHeaderName = (obj["exportHeaderName"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: (obj["customHeaderName"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: firstCustomHeader?.key.orEmpty()
            val exportHeaderValue = (obj["exportHeaderValue"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotEmpty() }
                ?: (obj["customHeaderValue"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                ?: firstCustomHeader?.value.orEmpty()
            val rawSecrets = SourceSecrets(
                playlistUrl = playlistUrl,
                epgUrl = epgUrl,
                xtreamBaseUrl = xtreamBaseUrl,
                xtreamBackupBaseUrl = xtreamBackupBaseUrl,
                xtreamFallbackBaseUrls = fallbackUrls,
                xtreamUsername = (obj["xtreamUsername"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                xtreamPassword = (obj["xtreamPassword"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                portalUrl = portalUrl,
                portalMac = (obj["portalMac"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                portalUser = (obj["portalUser"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                portalPassword = (obj["portalPassword"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                hdhomerunHost = hdhomerunHost,
                dispatcharrUrl = dispatcharrUrl,
                dispatcharrProfile = (obj["dispatcharrProfile"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                dispatcharrApiUsername = (obj["dispatcharrApiUsername"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                dispatcharrApiPassword = (obj["dispatcharrApiPassword"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                dispatcharrApiToken = (obj["dispatcharrApiToken"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                exportHeaderName = exportHeaderName,
                exportHeaderValue = exportHeaderValue,
                allowPrivateLanForLocalPlaylist = (obj["allowPrivateLanForLocalPlaylist"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
            val sanitizedSecrets = StreamUrlResolver.sanitizeSecretsForSourceType(sourceType, rawSecrets)
            val entity = PlaylistSourceEntity(
                id = id,
                name = name,
                sourceType = sourceType.name,
                classificationMode = classificationMode.name,
                priority = ((obj["priority"] as? JsonPrimitive)?.intOrNull ?: ((i + 1) * 10)).coerceIn(0, 999),
                maxConnections = ((obj["maxConnections"] as? JsonPrimitive)?.intOrNull ?: 1).coerceIn(1, 32),
                includeUnmatchedGroups = (obj["includeUnmatchedGroups"] as? JsonPrimitive)?.booleanOrNull ?: false,
                includeSportsReplayVod = (obj["includeSportsReplayVod"] as? JsonPrimitive)?.booleanOrNull ?: false,
                userAgent = (obj["userAgent"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                epgOffsetMinutes = ((obj["epgOffsetMinutes"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(-720, 720),
                enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                lastSyncEpochSec = 0L,
            )
            entries.add(SeedEntry(entity = entity, secrets = sanitizedSecrets))
        }
        // An omitted row in replacement mode would delete that source and its user data.
        if (entries.isEmpty() || (replaceExisting && entries.size != arr.size)) return null
        return CustomSeedPayload(
            seedId = seedId,
            replaceExisting = replaceExisting,
            entries = entries,
        )
    }

    private fun parseStringArray(arr: JsonArray?): List<String> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val out = ArrayList<String>(arr.size)
        for (el in arr) {
            val item = (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (item.isNotEmpty()) out.add(item)
        }
        return out
    }

    private fun parseStringMap(obj: JsonObject?): Map<String, String> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            val key = k.trim()
            val value = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (key.isNotEmpty() && value.isNotEmpty() && StreamUrlResolver.isValidCustomHeaderName(key)) {
                val safeVal = StreamUrlResolver.sanitizeHeaderValue(value)
                if (safeVal.isNotEmpty()) out[key] = safeVal
            }
        }
        return out
    }

    fun applyJsonIfNeeded(
        rawJson: String,
        prefs: PreferencesStore,
        db: DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit = {},
    ): Boolean {
        val payload = parseSeedJson(rawJson) ?: return false
        return applyPayload(
            payload = payload,
            prefs = prefs,
            db = db,
            secretStore = secretStore,
            clearStartupCache = clearStartupCache,
        )
    }

    suspend fun applyJsonIfNeededSuspend(
        rawJson: String,
        prefs: PreferencesStore,
        db: DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit = {},
    ): Boolean {
        val payload = parseSeedJson(rawJson) ?: return false
        return applyPayloadSuspend(
            payload = payload,
            prefs = prefs,
            db = db,
            secretStore = secretStore,
            clearStartupCache = clearStartupCache,
        )
    }

    fun applyPayload(
        payload: CustomSeedPayload,
        prefs: PreferencesStore,
        db: DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit = {},
    ): Boolean = runBlocking(Dispatchers.Default) {
        applyPayloadSuspend(
            payload = payload,
            prefs = prefs,
            db = db,
            secretStore = secretStore,
            clearStartupCache = clearStartupCache,
        )
    }

    suspend fun applyPayloadSuspend(
        payload: CustomSeedPayload,
        prefs: PreferencesStore,
        db: DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit = {},
        digest: String? = null,
    ): Boolean = SyncRepository.globalSyncMutex.withLock {
        withContext(NonCancellable) {
            finishRecovery(prefs, { db }, secretStore, clearStartupCache)
        }
        if (prefs.getString(PREF_SEED_APPLIED_ID) == payload.seedId &&
            (digest == null || prefs.getString(PREF_SEED_SHA256) == digest)
        ) return@withLock false

        val vault = secretStore as? CustomSeedRecoveryStore
            ?: error("The credential vault cannot recover an interrupted seed import")
        val entriesById = payload.entries.associateBy { it.entity.id }
        // In merge mode inspect only affected IDs. Other rows and credentials are untouched.
        val existingSources = db.playlistSourceDao().getAll()
            .filter { payload.replaceExisting || it.id in entriesById }
        val existingById = existingSources.associateBy { it.id }
        val unchangedEndpoints = mutableSetOf<String>()
        val updates = payload.entries.associate { entry ->
            val id = entry.entity.id
            val old = existingById[id]?.takeIf { it.sourceType == entry.entity.sourceType }
                ?.let { secretStore.getSecrets(id) }
            // Preserve the stream cipher key alongside catalog rows that were encrypted with it.
            // Learned discovery, quota and validation data are not seed credentials.
            val merged = if (old == null) entry.secrets else entry.secrets.copy(
                streamStorageKey = old.streamStorageKey,
                discoveredEpgUrls = old.discoveredEpgUrls,
                sharedConnectionAccount = old.sharedConnectionAccount,
                configuredMaxConnections = old.configuredMaxConnections,
                epgCacheScope = old.epgCacheScope,
            )
            if (old != null && old == merged) unchangedEndpoints.add(id)
            id to if (id in unchangedEndpoints) merged else entry.secrets
        }
        val snapshots = secretStore.rawSecretSnapshot(updates.keys)
        check(snapshots.keys == updates.keys) { "Could not snapshot source credentials for seed recovery" }
        val recovery = Recovery(
            token = PlatformCrypto.randomBytes(16).joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            },
            seedId = payload.seedId,
            digest = digest,
            snapshots = snapshots,
            removedSourceIds = existingSources.map { it.id }.filter { it !in updates },
        )
        withContext(NonCancellable) {
            vault.writeSeedRecovery(seedJson.encodeToString(recovery))
            try {
                check(prefs.edit(commit = true) { putBoolean(PREF_SEED_RECOVERY_PENDING, true) }) {
                    "Could not record pending seed recovery"
                }
            } catch (t: Throwable) {
                runCatching { vault.writeSeedRecovery(null) }.onFailure { t.addSuppressed(it) }
                throw t
            }
            try {
                secretStore.setSecretsBatch(updates)
                db.useWriterConnection<Unit> { connection ->
                    connection.withTransaction<Unit>(Transactor.SQLiteTransactionType.IMMEDIATE) {
                        // Keep the marker in the same SQLite transaction as source promotion.
                        connection.usePrepared(
                            "CREATE TABLE IF NOT EXISTS dialbird_seed_commit (slot INTEGER PRIMARY KEY, token TEXT NOT NULL)",
                        ) { it.step() }
                        for (old in existingSources) {
                            val keptEntry = entriesById[old.id]
                            if (keptEntry == null) {
                                // Source removed by new seed: clean up user-owned references and catalog rows.
                                db.favoriteDao().deleteForSource(old.id)
                                db.recentChannelDao().deleteForSource(old.id)
                                db.channelPrefDao().deleteForSource(old.id)
                                db.reminderDao().deleteForSource(old.id)
                                db.playbackProgressDao().deleteForSource(old.id)
                                db.channelDao().deleteBySource(old.id)
                                db.channelDao().deleteBySource("${old.id}__staging")
                                db.channelDao().deleteStagingBySource("${old.id}__staging")
                                if (db.extraEpgSourceDao().getById(old.id) == null) {
                                    db.epgProgramDao().deleteBySource(old.id)
                                }
                                db.epgProgramDao().deleteBySource("${old.id}__staging")
                                db.epgProgramDao().deleteBySource("${old.id}__staging_feed")
                                db.epgProgramDao().deleteStagingBySource("${old.id}__staging")
                                db.epgProgramDao().deleteStagingBySource("${old.id}__staging_feed")
                                db.sportsReplayDao().deleteBySource(old.id)
                                db.playlistSourceDao().deleteById(old.id)
                            } else {
                                // M50: Kept source IDs preserve favorites, recents, channel prefs, reminders, and progress.
                                // Drop cached catalog/EPG/replays only when the source type or endpoint secrets changed.
                                if (old.id !in unchangedEndpoints) {
                                    db.channelDao().deleteBySource(old.id)
                                    db.channelDao().deleteBySource("${old.id}__staging")
                                    db.channelDao().deleteStagingBySource("${old.id}__staging")
                                    if (db.extraEpgSourceDao().getById(old.id) == null) {
                                        db.epgProgramDao().deleteBySource(old.id)
                                    }
                                    db.epgProgramDao().deleteBySource("${old.id}__staging")
                                    db.epgProgramDao().deleteBySource("${old.id}__staging_feed")
                                    db.epgProgramDao().deleteStagingBySource("${old.id}__staging")
                                    db.epgProgramDao().deleteStagingBySource("${old.id}__staging_feed")
                                    db.sportsReplayDao().deleteBySource(old.id)
                                }
                            }
                        }
                        for (entry in payload.entries) {
                            val old = existingById[entry.entity.id]
                            val incoming = if (old == null) entry.entity else entry.entity.copy(
                                includedGroupsJson = old.includedGroupsJson,
                                manualExpiryEpochSec = old.manualExpiryEpochSec,
                            )
                            val entityToUpsert = if (old != null && old.id in unchangedEndpoints) {
                                incoming.copy(
                                    lastSyncEpochSec = old.lastSyncEpochSec,
                                    lastSyncChannelCount = old.lastSyncChannelCount,
                                    lastSyncReadCount = old.lastSyncReadCount,
                                    lastSyncEpgCount = old.lastSyncEpgCount,
                                    lastSyncError = old.lastSyncError,
                                    accountExpiryEpochSec = old.accountExpiryEpochSec,
                                    providerConnectionLimit = old.providerConnectionLimit,
                                    serverTimezone = old.serverTimezone,
                                    playlistEtag = old.playlistEtag,
                                    playlistLastModified = old.playlistLastModified,
                                    epgEtag = old.epgEtag,
                                    epgLastModified = old.epgLastModified,
                                )
                            } else {
                                incoming
                            }
                            db.playlistSourceDao().upsert(entityToUpsert)
                        }
                        connection.usePrepared(
                            "INSERT OR REPLACE INTO dialbird_seed_commit (slot, token) VALUES (1, ?)",
                        ) { statement ->
                            statement.bindText(1, recovery.token)
                            statement.step()
                        }
                    }
                }
            } catch (failure: Throwable) {
                // Room rolls its rows back on failure. Consult the commit marker before
                // addressing the vault so recovery is also correct after a process restart.
                runCatching { finishRecovery(prefs, { db }, secretStore, clearStartupCache) }
                    .onFailure { failure.addSuppressed(it) }
                throw failure
            }
            finishRecovery(prefs, { db }, secretStore, clearStartupCache)
            true
        }
    }

    suspend fun recoverPendingImport(
        prefs: PreferencesStore,
        dbProvider: () -> DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit = {},
    ) = SyncRepository.globalSyncMutex.withLock {
        withContext(NonCancellable) {
            finishRecovery(prefs, dbProvider, secretStore, clearStartupCache)
        }
    }

    private suspend fun finishRecovery(
        prefs: PreferencesStore,
        dbProvider: () -> DialbirdDatabase,
        secretStore: SourceSecretProvider,
        clearStartupCache: () -> Unit,
    ) {
        if (!prefs.getBoolean(PREF_SEED_RECOVERY_PENDING)) return
        val vault = secretStore as? CustomSeedRecoveryStore
            ?: error("The credential vault cannot recover an interrupted seed import")
        val serialized = vault.readSeedRecovery()
        if (serialized != null) {
            // P1-47: Guard recovery JSON decoding so a corrupt vault payload clears safely instead of boot-looping.
            val recovery = runCatching { seedJson.decodeFromString<Recovery>(serialized) }.getOrNull()
            if (recovery == null) {
                vault.writeSeedRecovery(null)
            } else {
                val db = dbProvider()
                val committed = db.useReaderConnection { connection ->
                    val hasMarker = connection.usePrepared(
                        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'dialbird_seed_commit'",
                    ) { it.step() }
                    hasMarker && connection.usePrepared("SELECT token FROM dialbird_seed_commit WHERE slot = 1") {
                        it.step() && it.getText(0) == recovery.token
                    }
                }
                if (committed) {
                    recovery.removedSourceIds.forEach(secretStore::deleteSecrets)
                    clearStartupCache()
                    runCatching { DialbirdDatabase.runWalMaintenance(db, truncate = true) }
                    check(prefs.edit(commit = true) {
                        putBoolean(PREF_ONBOARDING_COMPLETED, true)
                        putString(PREF_SEED_APPLIED_ID, recovery.seedId)
                        putString(PREF_SEED_SHA256, recovery.digest)
                    }) { "Could not record the applied custom seed revision" }
                } else {
                    secretStore.restoreRawSecretSnapshot(recovery.snapshots)
                }
                vault.writeSeedRecovery(null)
            }
        }
        check(prefs.edit(commit = true) { remove(PREF_SEED_RECOVERY_PENDING) }) {
            "Could not clear the pending seed recovery flag"
        }
    }
}
