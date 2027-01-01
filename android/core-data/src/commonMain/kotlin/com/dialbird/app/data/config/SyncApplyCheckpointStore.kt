package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.SyncApplyCheckpointEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.HashingSink
import okio.blackholeSink

/**
 * Legacy v1 single-row checkpoint payload retained strictly for backward-compatible
 * recovery of checkpoints written before v3.10.0.
 */
@Serializable
internal data class LegacySyncApplyCheckpointDocument(
    val payload: UserSyncPayload,
    val expectedPrefsRevision: Long = -1L,
    val hasWatchlistUpdate: Boolean = false,
    val hasFollowedUpdate: Boolean = false,
    val baseWatchlistAtValidation: List<VodWatchlistItem>? = null,
    val baseFollowedAtValidation: List<FollowedProgrammeRule>? = null,
    val validProfileIds: List<String>? = null,
    val deletedProfileIds: List<String> = emptyList(),
    val blockedDeleteIds: List<String> = emptyList(),
)

/**
 * Full decoded checkpoint record combining the manifest metadata and the chunked body baselines
 * used for both normal apply and post-crash recovery (`S02`, `S06`).
 */
internal data class DecodedSyncCheckpoint(
    val operationId: String,
    val snapshotTimestampMs: Long?,
    val payload: UserSyncPayload,
    val expectedPrefsRevision: Long,
    val hasWatchlistUpdate: Boolean,
    val hasFollowedUpdate: Boolean,
    val baseWatchlistAtValidation: List<VodWatchlistItem>?,
    val baseFollowedAtValidation: List<FollowedProgrammeRule>?,
    val hasModuleAndUxBaselines: Boolean,
    val baseEnabledModulesAtValidation: EnabledAppModules?,
    val baseUxSettingsAtValidation: SyncedUxSettings?,
    val baseTombstonesAtValidation: UserSyncTombstoneState?,
    val validProfileIds: List<String>?,
    val deletedProfileIds: List<String>,
    val blockedDeleteIds: List<String>,
)

/**
 * Zero-migration chunked checkpoint store inside the existing `sync_apply_checkpoint` table.
 *
 * Stores a small manifest row (`id = "user_sync_apply"`) and splits the serialized body across
 * `user_sync_apply:0..N-1` rows (`<= 128 KiB` chars each), always reading row-by-row via `getById`
 * (never `getAll()`) so large households never hit Android's 2 MB `CursorWindow` limit (`B-H1`).
 * Also persists full validation baselines for `enabledAppModules`, `uxSettings`, and tombstones
 * so crash recovery never clobbers post-crash or skewed-clock edits (`B-H2`).
 */
internal object SyncApplyCheckpointStore {
    const val MANIFEST_VERSION = 2
    const val MAX_CHUNK_CHARS = 128 * 1024

    @Serializable
    private data class CheckpointManifest(
        val version: Int,
        val chunkCount: Int,
        val sha256: String,
        val expectedPrefsRevision: Long = -1L,
        // Decode earlier v2 manifests. The full tombstone baseline drives reconciliation.
        val expectedTombstoneRevision: Long = -1L,
        val hasWatchlistUpdate: Boolean = false,
        val hasFollowedUpdate: Boolean = false,
        val hasModuleAndUxBaselines: Boolean = false,
        val baseEnabledModulesAtValidation: EnabledAppModules? = null,
        val baseUxSettingsAtValidation: SyncedUxSettings? = null,
        val validProfileIds: List<String>? = null,
        val deletedProfileIds: List<String> = emptyList(),
        val blockedDeleteIds: List<String> = emptyList(),
    )

    @Serializable
    private data class CheckpointBody(
        val payload: UserSyncPayload,
        val baseWatchlistAtValidation: List<VodWatchlistItem>? = null,
        val baseFollowedAtValidation: List<FollowedProgrammeRule>? = null,
        val baseTombstonesAtValidation: UserSyncTombstoneState? = null,
    )

    fun chunkId(checkpointId: String, index: Int): String = "$checkpointId:$index"

    /** The compact v2 serializer works on strings. Keep only its input/output and the current
     * row, never an additional UTF-8 image of the full document or a retained list of chunks. */
    internal fun chunkSurrogateSafe(text: String, maxChunkChars: Int = MAX_CHUNK_CHARS): Sequence<String> = sequence {
        require(maxChunkChars >= 2) { "A supplementary character needs two UTF-16 code units" }
        if (text.isEmpty()) yield("")
        var start = 0
        while (start < text.length) {
            var end = start + minOf(maxChunkChars, text.length - start)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            yield(text.substring(start, end))
            start = end
        }
    }

    private class BodyDigest {
        private val sink = HashingSink.sha256(blackholeSink())
        private val bytes = Buffer()
        fun add(chunk: String) {
            bytes.writeUtf8(chunk)
            sink.write(bytes, bytes.size)
        }
        fun finish(): String = sink.hash.hex()
    }

    suspend fun writeCheckpoint(
        db: DialbirdDatabase,
        checkpointId: String,
        operationId: String,
        snapshotTimestampMs: Long,
        updatedAtEpochMs: Long,
        json: Json,
        payload: UserSyncPayload,
        expectedPrefsRevision: Long,
        hasWatchlistUpdate: Boolean,
        hasFollowedUpdate: Boolean,
        baseWatchlistAtValidation: List<VodWatchlistItem>,
        baseFollowedAtValidation: List<FollowedProgrammeRule>,
        baseEnabledModulesAtValidation: EnabledAppModules?,
        baseUxSettingsAtValidation: SyncedUxSettings?,
        baseTombstonesAtValidation: UserSyncTombstoneState,
        validProfileIds: List<String>,
        deletedProfileIds: List<String>,
        blockedDeleteIds: List<String>,
    ) {
        val dao = db.syncApplyCheckpointDao()
        val bodyJson = json.encodeToString(
            CheckpointBody(
                payload = payload,
                baseWatchlistAtValidation = baseWatchlistAtValidation,
                baseFollowedAtValidation = baseFollowedAtValidation,
                baseTombstonesAtValidation = baseTombstonesAtValidation,
            ),
        )
        val digest = BodyDigest()
        var count = 0

        // Remember any stale tail rows so a shorter replacement removes them.
        val previousManifest = dao.getById(checkpointId)?.let { prev ->
            runCatching { json.decodeFromString<CheckpointManifest>(prev.payloadJson) }.getOrNull()
                ?.takeIf { it.version == MANIFEST_VERSION && it.chunkCount >= 0 }
        }
        for (chunk in chunkSurrogateSafe(bodyJson)) {
            digest.add(chunk)
            val idx = count++
            dao.upsert(
                SyncApplyCheckpointEntity(
                    id = chunkId(checkpointId, idx),
                    operationId = operationId,
                    phase = SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED,
                    snapshotTimestampMs = snapshotTimestampMs,
                    payloadJson = chunk,
                    updatedAtEpochMs = updatedAtEpochMs,
                ),
            )
        }

        if (previousManifest != null) {
            for (idx in count until previousManifest.chunkCount) {
                dao.deleteById(chunkId(checkpointId, idx))
            }
        }
        val manifest = CheckpointManifest(
            version = MANIFEST_VERSION,
            chunkCount = count,
            sha256 = digest.finish(),
            expectedPrefsRevision = expectedPrefsRevision,
            hasWatchlistUpdate = hasWatchlistUpdate,
            hasFollowedUpdate = hasFollowedUpdate,
            hasModuleAndUxBaselines = true,
            baseEnabledModulesAtValidation = baseEnabledModulesAtValidation,
            baseUxSettingsAtValidation = baseUxSettingsAtValidation,
            validProfileIds = validProfileIds,
            deletedProfileIds = deletedProfileIds,
            blockedDeleteIds = blockedDeleteIds,
        )
        dao.upsert(
            SyncApplyCheckpointEntity(
                id = checkpointId,
                operationId = operationId,
                phase = SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED,
                snapshotTimestampMs = snapshotTimestampMs,
                payloadJson = json.encodeToString(manifest),
                updatedAtEpochMs = updatedAtEpochMs,
            ),
        )
    }

    suspend fun readCheckpoint(
        db: DialbirdDatabase,
        checkpointId: String,
        json: Json,
    ): DecodedSyncCheckpoint? {
        val dao = db.syncApplyCheckpointDao()
        val manifestRow = dao.getById(checkpointId) ?: return null
        if (manifestRow.phase != SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED) {
            return null
        }
        val snapMs = manifestRow.snapshotTimestampMs.takeIf { it > 0L }

        val manifest = runCatching { json.decodeFromString<CheckpointManifest>(manifestRow.payloadJson) }.getOrNull()
            ?.takeIf { it.version == MANIFEST_VERSION && it.chunkCount > 0 && it.sha256.isNotBlank() }
        if (manifest != null) {
            val digest = BodyDigest()
            val builder = StringBuilder()
            for (idx in 0 until manifest.chunkCount) {
                val part = dao.getById(chunkId(checkpointId, idx)) ?: return null
                if (part.operationId != manifestRow.operationId || part.phase != manifestRow.phase ||
                    part.payloadJson.length > MAX_CHUNK_CHARS
                ) return null
                digest.add(part.payloadJson)
                builder.append(part.payloadJson)
            }
            if (!digest.finish().equals(manifest.sha256, ignoreCase = true)) return null
            val body = runCatching { json.decodeFromString<CheckpointBody>(builder.toString()) }.getOrNull() ?: return null
            return DecodedSyncCheckpoint(
                operationId = manifestRow.operationId,
                snapshotTimestampMs = snapMs,
                payload = body.payload,
                expectedPrefsRevision = manifest.expectedPrefsRevision,
                hasWatchlistUpdate = manifest.hasWatchlistUpdate,
                hasFollowedUpdate = manifest.hasFollowedUpdate,
                baseWatchlistAtValidation = body.baseWatchlistAtValidation,
                baseFollowedAtValidation = body.baseFollowedAtValidation,
                hasModuleAndUxBaselines = manifest.hasModuleAndUxBaselines,
                baseEnabledModulesAtValidation = manifest.baseEnabledModulesAtValidation,
                baseUxSettingsAtValidation = manifest.baseUxSettingsAtValidation,
                baseTombstonesAtValidation = body.baseTombstonesAtValidation,
                validProfileIds = manifest.validProfileIds,
                deletedProfileIds = manifest.deletedProfileIds,
                blockedDeleteIds = manifest.blockedDeleteIds,
            )
        }

        // Legacy v1 single-row checkpoint fallback.
        val legacyDoc = runCatching {
            json.decodeFromString<LegacySyncApplyCheckpointDocument>(manifestRow.payloadJson)
        }.getOrNull()
        if (legacyDoc != null) {
            return DecodedSyncCheckpoint(
                operationId = manifestRow.operationId,
                snapshotTimestampMs = snapMs,
                payload = legacyDoc.payload,
                expectedPrefsRevision = legacyDoc.expectedPrefsRevision,
                hasWatchlistUpdate = legacyDoc.hasWatchlistUpdate,
                hasFollowedUpdate = legacyDoc.hasFollowedUpdate,
                baseWatchlistAtValidation = legacyDoc.baseWatchlistAtValidation,
                baseFollowedAtValidation = legacyDoc.baseFollowedAtValidation,
                hasModuleAndUxBaselines = false,
                baseEnabledModulesAtValidation = null,
                baseUxSettingsAtValidation = null,
                baseTombstonesAtValidation = null,
                validProfileIds = legacyDoc.validProfileIds,
                deletedProfileIds = legacyDoc.deletedProfileIds,
                blockedDeleteIds = legacyDoc.blockedDeleteIds,
            )
        }

        val rawPayload = runCatching { json.decodeFromString<UserSyncPayload>(manifestRow.payloadJson) }.getOrNull()
            ?: return null
        return DecodedSyncCheckpoint(
            operationId = manifestRow.operationId,
            snapshotTimestampMs = snapMs,
            payload = rawPayload,
            expectedPrefsRevision = -1L,
            hasWatchlistUpdate = rawPayload.vodWatchlist.isNotEmpty(),
            hasFollowedUpdate = rawPayload.followedProgrammes.isNotEmpty(),
            baseWatchlistAtValidation = null,
            baseFollowedAtValidation = null,
            hasModuleAndUxBaselines = false,
            baseEnabledModulesAtValidation = null,
            baseUxSettingsAtValidation = null,
            baseTombstonesAtValidation = null,
            validProfileIds = null,
            deletedProfileIds = emptyList(),
            blockedDeleteIds = emptyList(),
        )
    }

    suspend fun deleteCheckpoint(db: DialbirdDatabase, checkpointId: String, json: Json) {
        val dao = db.syncApplyCheckpointDao()
        val manifest = dao.getById(checkpointId)?.let { row ->
            runCatching { json.decodeFromString<CheckpointManifest>(row.payloadJson) }.getOrNull()
                ?.takeIf { it.version == MANIFEST_VERSION && it.chunkCount > 0 }
        }
        if (manifest != null) {
            for (idx in 0 until manifest.chunkCount) {
                dao.deleteById(chunkId(checkpointId, idx))
            }
            dao.deleteById(checkpointId)
        } else {
            dao.deleteAll()
        }
    }
}
