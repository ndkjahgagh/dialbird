package com.dialbird.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.dialbird.app.data.UnicodeTextUtils
import kotlinx.coroutines.flow.Flow

object FtsQuerySanitizer {
    private val WHITESPACE_RE = Regex("""\s+""")
    private val NEAR_OP_RE = Regex("""^NEAR(?:/\d+)?$""")

    /**
     * Sanitizes an arbitrary or pre-formatted FTS4 query into a safe `MATCH` expression,
     * stripping FTS4 boolean/column/phrase operators and returning `null` if no searchable
     * alphanumeric tokens remain.
     */
    fun sanitize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val rawParts = trimmed.split(WHITESPACE_RE)
        val hasLowerAlpha = trimmed.any { it.isLetter() && it.isLowerCase() }
        val hasUpperAlpha = trimmed.any { it.isLetter() && it.isUpperCase() }
        val allCapsInput = hasUpperAlpha && !hasLowerAlpha
        val nonOpWordPresent = rawParts.any { part ->
            if (part == "AND" || part == "OR" || part == "NOT" || NEAR_OP_RE.matches(part)) {
                false
            } else {
                UnicodeTextUtils.splitAlnum(part, allowStar = true).any { sub ->
                    val core = sub.replace("*", "")
                    core.isNotEmpty() &&
                        core != "AND" &&
                        core != "OR" &&
                        core != "NOT" &&
                        !NEAR_OP_RE.matches(core)
                }
            }
        }
        // Preserve Caps-Lock user searches like "NOT DEAD YET" or "US OR THEM" as lowercase literals (P1-47),
        // while still stripping standalone FTS4 operators from operator-only inputs and keeping
        // pre-formatted "espn* AND news*" re-sanitization idempotent.
        val preserveCapsOperatorsAsLiterals = allCapsInput && nonOpWordPresent
        val outTerms = ArrayList<String>(rawParts.size)
        for (part in rawParts) {
            if (!preserveCapsOperatorsAsLiterals &&
                (part == "AND" || part == "OR" || part == "NOT" || NEAR_OP_RE.matches(part))
            ) {
                continue
            }
            val subTokens = UnicodeTextUtils.splitAlnum(part, allowStar = true)
            for (sub in subTokens) {
                if (sub.isEmpty()) continue
                val hasTrailingStar = sub.endsWith('*')
                val rawCore = sub.replace("*", "")
                if (rawCore.isEmpty()) continue
                if (!preserveCapsOperatorsAsLiterals &&
                    (rawCore == "AND" || rawCore == "OR" || rawCore == "NOT" || NEAR_OP_RE.matches(rawCore))
                ) {
                    continue
                }
                val core = rawCore.lowercase()
                outTerms.add(if (hasTrailingStar) "$core*" else core)
            }
        }
        if (outTerms.isEmpty()) return null
        // H26: Join with a single space (implicit AND in both standard FTS3/4 and ENHANCED_QUERY_SYNTAX).
        // Android's framework SQLite omits SQLITE_ENABLE_FTS3_PARENTHESIS, where literal "AND" is tokenized as a search word.
        return outTerms.distinct().take(16).joinToString(" ")
    }
}

@Dao
interface PlaylistSourceDao {
    @Query("SELECT * FROM playlist_sources ORDER BY priority ASC, name ASC")
    fun observeAll(): Flow<List<PlaylistSourceEntity>>

    @Query("SELECT * FROM playlist_sources ORDER BY priority ASC, name ASC")
    suspend fun getAll(): List<PlaylistSourceEntity>

    @Query("SELECT * FROM playlist_sources WHERE enabled = 1 ORDER BY priority ASC, name ASC")
    suspend fun getEnabled(): List<PlaylistSourceEntity>

    @Query("SELECT * FROM playlist_sources WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PlaylistSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(source: PlaylistSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(sources: List<PlaylistSourceEntity>)

    @Query("DELETE FROM playlist_sources WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE playlist_sources SET enabled = :enabled WHERE id = :id AND enabled != :enabled")
    suspend fun setEnabled(id: String, enabled: Boolean): Int

    @Query("UPDATE playlist_sources SET providerConnectionLimit = :allowed, maxConnections = :effective WHERE id = :id")
    suspend fun saveVerifiedLimit(id: String, allowed: Int, effective: Int)

    /** Replace a previously inferred limit with the source's current policy. */
    @Query("UPDATE playlist_sources SET providerConnectionLimit = NULL, maxConnections = :effective WHERE id = :id")
    suspend fun clearVerifiedLimit(id: String, effective: Int)

    @Query("UPDATE playlist_sources SET lastSyncReadCount = :count WHERE id = :id")
    suspend fun saveReadCount(id: String, count: Int)

    @Query("UPDATE playlist_sources SET lastSyncReadCount = :readCount, lastSyncChannelCount = :channelCount WHERE id = :id")
    suspend fun saveProvisionalCounts(id: String, readCount: Int, channelCount: Int)

    @Query(
        "UPDATE playlist_sources SET lastSyncEpochSec = :epochSec, lastSyncChannelCount = :channelCount, " +
            "lastSyncEpgCount = :epgCount, lastSyncError = :error, maxConnections = :maxConnections, " +
            "accountExpiryEpochSec = :expiryEpochSec, playlistEtag = :playlistEtag, " +
            "playlistLastModified = :playlistLastModified, epgEtag = :epgEtag, " +
            "epgLastModified = :epgLastModified, serverTimezone = :serverTimezone WHERE id = :id"
    )
    suspend fun updateSyncMeta(
        id: String,
        epochSec: Long,
        channelCount: Int,
        epgCount: Int,
        error: String,
        maxConnections: Int,
        expiryEpochSec: Long?,
        playlistEtag: String = "",
        playlistLastModified: String = "",
        epgEtag: String = "",
        epgLastModified: String = "",
        serverTimezone: String = "",
    )

    /** A guide refresh may finish after a change to the source's connection policy. */
    @Query(
        "UPDATE playlist_sources SET lastSyncEpochSec = :epochSec, lastSyncChannelCount = :channelCount, " +
            "lastSyncEpgCount = :epgCount, lastSyncError = :error, epgEtag = :epgEtag, " +
            "epgLastModified = :epgLastModified WHERE id = :id"
    )
    suspend fun updateGuideMeta(
        id: String,
        epochSec: Long,
        channelCount: Int,
        epgCount: Int,
        error: String,
        epgEtag: String,
        epgLastModified: String,
    )

    @Query("UPDATE playlist_sources SET lastSyncError = :error WHERE id = :id")
    suspend fun updateSyncError(id: String, error: String)
}

data class StoredStreamIdentity(val channelId: String, val streamRef: String, val tvgId: String, val title: String, val rawGroup: String)

data class StoredChannelRefs(val streamRef: String, val catchupSource: String, val drmLicenseRef: String)

data class StagedGroupVisibility(val rawGroup: String, val hasVisible: Boolean)

data class ChannelGuideAliasRow(
    val sourceId: String,
    val tvgIdLower: String,
    val title: String,
    val tvgName: String,
    val catchupDays: Int,
    val rawGroup: String = "",
    val visibility: String = "visible",
    /** Provider's own number for a channel without a guide ID. Meaningful only in that source's feeds. */
    val sourceLocalId: String = "",
)

data class DedupRow(
    val channelId: String,
    val sourceId: String,
    val canonicalKey: String,
    val visibility: String,
    val bucket: String,
    val fpsTier: Int,
    val heightPx: Int,
    val channelNumber: Int?,
    val title: String,
)

data class CatalogPageRow(
    val pageKey: Long,
    val sourcePriority: Int,
    @androidx.room.Embedded val channel: ChannelEntity,
)

@Dao
interface ChannelDao {
    @Query(
        "SELECT channelId FROM favorite_channels UNION SELECT channelId FROM recent_channels " +
            "UNION SELECT channelId FROM channel_prefs"
    )
    suspend fun savedChannelIds(): List<String>

    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId AND visibility = 'visible'")
    suspend fun countVisibleForSource(sourceId: String): Int

    @Query("DELETE FROM channels WHERE sourceId = :sourceId AND visibility = 'import_fallback'")
    suspend fun discardFallback(sourceId: String)

    @Query("DELETE FROM channels_staging WHERE sourceId = :sourceId AND visibility = 'import_fallback'")
    suspend fun discardStagingFallback(sourceId: String)

    @Query(
        "UPDATE channels_staging SET channelId = :installedId, " +
            "tvgIdLower = CASE WHEN tvgIdLower = 'dialbird-name:' || :stagedId " +
            "THEN 'dialbird-name:' || :installedId ELSE tvgIdLower END " +
            "WHERE sourceId = :stagingSourceId AND channelId = :stagedId"
    )
    suspend fun retainStagedM3uId(stagingSourceId: String, stagedId: String, installedId: String): Int

    @Query(
        "SELECT rawGroup, MAX(visibility = 'visible') AS hasVisible FROM channels_staging " +
            "WHERE sourceId = :sourceId GROUP BY rawGroup"
    )
    suspend fun stagedGroupVisibility(sourceId: String): List<StagedGroupVisibility>

    @Query(
        "UPDATE channels_staging SET visibility = 'visible', bucket = rawGroup " +
            "WHERE sourceId = :sourceId AND visibility IN ('import_fallback', 'hidden_pool') AND rawGroup IN (:groups)"
    )
    suspend fun restoreUnmatchedStagingGroups(sourceId: String, groups: List<String>): Int

    @Query("UPDATE channels SET visibility = 'visible', bucket = rawGroup WHERE sourceId = :sourceId")
    suspend fun keepOriginalGroups(sourceId: String): Int

    @Query("UPDATE channels_staging SET visibility = 'visible', bucket = rawGroup WHERE sourceId = :sourceId")
    suspend fun keepStagingOriginalGroups(sourceId: String): Int

    @Query("SELECT channelId, streamRef, tvgId, title, rawGroup FROM channels WHERE sourceId = :sourceId")
    suspend fun storedIdentities(sourceId: String): List<StoredStreamIdentity>

    @Query("SELECT channelId, streamRef, tvgId, title, rawGroup FROM channels WHERE sourceId = :sourceId AND channelId > :after ORDER BY channelId LIMIT 256")
    suspend fun syncIdentityPage(sourceId: String, after: String): List<StoredStreamIdentity>

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE sourceId = :sourceId AND streamRef NOT LIKE 'gdt-sealed:1:%' AND streamRef NOT LIKE 'gdt-sealed:2:%')")
    suspend fun needsStreamProtection(sourceId: String): Boolean

    @Query("SELECT streamRef FROM channels WHERE sourceId = :sourceId AND (streamRef LIKE 'gdt-sealed:1:%' OR streamRef LIKE 'gdt-sealed:2:%') LIMIT 1")
    suspend fun sampleSealedStreamRef(sourceId: String): String?

    @Query("SELECT streamRef, catchupSource, drmLicenseRef FROM channels WHERE sourceId = :sourceId")
    suspend fun storedChannelRefs(sourceId: String): List<StoredChannelRefs>

    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId")
    suspend fun countForSource(sourceId: String): Int

    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' " +
            "ORDER BY COALESCE(c.channelNumber, 999999) ASC, c.sortOrder ASC, c.title ASC"
    )
    fun observeVisibleChannels(): Flow<List<ChannelEntity>>

    @Query("SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id WHERE s.enabled = 1 ORDER BY s.priority ASC, c.sortOrder ASC")
    suspend fun getAllEnabledChannels(): List<ChannelEntity>

    // Stream references are required synchronously by playback. Elide the duplicate search
    // string when its exact padded form is already present, retaining custom search data.
    @Query(
        "SELECT " +
        "c.rowid AS pageKey, s.priority AS sourcePriority, c.channelId, c.sourceId, " +
        "c.streamRef, c.tvgId, c.tvgIdLower, c.tvgName, " +
        "c.title, c.rawGroup, c.bucket, c.visibility, " +
        "c.channelNumber, c.logoUrl, c.callSign, c.network, " +
        "c.canonicalKey, c.secondaryNetworkKey, c.fpsTier, c.heightPx, " +
        "c.hasCatchup, c.catchupType, c.catchupDays, c.catchupSource, " +
        "c.streamUserAgent, c.streamReferer, CASE WHEN c.paddedBlob = ' ' || c.normBlob || ' ' THEN '' ELSE c.normBlob END AS normBlob, c.paddedBlob, " +
        "c.sortOrder, c.drmScheme, c.drmLicenseRef, c.tvgShiftMinutes, " +
        "c.catchupCorrectionMinutes, c.streamHeadersRef, c.isAdult " +
        "FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
        "WHERE s.enabled = 1 AND c.rowid > :after ORDER BY c.rowid LIMIT :limit"
    )
    suspend fun readCatalogPage(after: Long, limit: Int): List<CatalogPageRow>


    @Query(
        "SELECT c.channelId, c.sourceId, c.canonicalKey, c.visibility, c.bucket, c.fpsTier, c.heightPx, c.channelNumber, c.title " +
            "FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 ORDER BY s.priority ASC, c.sortOrder ASC"
    )
    suspend fun getDedupRowsForEnabledSources(): List<DedupRow>

    // Opt #2: indexed SQL lookup for DVR channel matching and backup failover candidates (avoids 50k-row full scan).
    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.canonicalKey = :canonicalKey " +
            "ORDER BY s.priority ASC, c.sortOrder ASC LIMIT 1"
    )
    suspend fun getFirstEnabledByCanonicalKey(canonicalKey: String): ChannelEntity?

    // Keep the booked provider first across page boundaries, with a unique final sort key.
    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.canonicalKey = :canonicalKey " +
            "ORDER BY CASE WHEN c.sourceId = :preferredSourceId THEN 0 ELSE 1 END, " +
            "s.priority, c.sortOrder, c.channelId LIMIT :pageSize OFFSET :offset"
    )
    suspend fun getRecordingFeedCandidates(
        canonicalKey: String, preferredSourceId: String, pageSize: Int, offset: Int,
    ): List<ChannelEntity>

    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.tvgIdLower = :tvgIdLower " +
            "ORDER BY s.priority ASC, c.sortOrder ASC LIMIT 1"
    )
    suspend fun getFirstEnabledByTvgIdLower(tvgIdLower: String): ChannelEntity?

    @Query(
        "SELECT c.channelId FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.canonicalKey = :canonicalKey AND c.sourceId != :excludeSourceId " +
            "ORDER BY s.priority ASC, c.sortOrder ASC LIMIT :limit"
    )
    suspend fun getBackupCandidateIdsByCanonicalKey(
        canonicalKey: String,
        excludeSourceId: String,
        limit: Int = 16,
    ): List<String>

    @Query("SELECT channelId FROM channels WHERE sourceId = :sourceId")
    suspend fun getChannelIdsForSource(sourceId: String): List<String>

    @Query(
        "SELECT COUNT(*) FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible'"
    )
    suspend fun countVisibleChannels(): Int

    @Query("SELECT * FROM channels WHERE sourceId = :sourceId")
    suspend fun getBySource(sourceId: String): List<ChannelEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE sourceId = :sourceId AND rawGroup COLLATE NOCASE IN ('', 'Uncategorized', '(No group)', '__dialbird_ungrouped__'))")
    suspend fun hasUngroupedChannels(sourceId: String): Boolean

    @Query("SELECT * FROM channels WHERE channelId = :channelId LIMIT 1")
    suspend fun getById(channelId: String): ChannelEntity?

    @Query("SELECT * FROM channels WHERE channelId IN (:ids)")
    suspend fun getByIdsChunk(ids: List<String>): List<ChannelEntity>

    @Transaction
    suspend fun getByIds(ids: List<String>): List<ChannelEntity> {
        if (ids.isEmpty()) return emptyList()
        val distinct = ids.distinct()
        if (distinct.size <= 900) return getByIdsChunk(distinct)
        return distinct.chunked(900).flatMap { getByIdsChunk(it) }
    }

    @Query(
        "SELECT c.* FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' " +
            "AND c.rowid IN (SELECT docid FROM channels_fts WHERE channels_fts MATCH :ftsQuery) " +
            "ORDER BY COALESCE(c.channelNumber, 999999) ASC, c.title ASC LIMIT :limit"
    )
    suspend fun searchVisibleFtsRaw(ftsQuery: String, limit: Int = 250): List<ChannelEntity>

    suspend fun searchVisibleFts(ftsQuery: String, limit: Int = 250): List<ChannelEntity> {
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        return searchVisibleFtsRaw(safe, limit)
    }

    @Query(
        "SELECT c.channelId FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' " +
            "AND c.rowid IN (SELECT docid FROM channels_fts WHERE channels_fts MATCH :ftsQuery) " +
            "ORDER BY s.priority ASC, COALESCE(c.channelNumber, 999999) ASC, c.title ASC LIMIT :limit"
    )
    suspend fun searchVisibleFtsIdsRaw(ftsQuery: String, limit: Int = 100_000): List<String>

    suspend fun searchVisibleFtsIds(ftsQuery: String, limit: Int = 100_000): List<String> {
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        return searchVisibleFtsIdsRaw(safe, limit)
    }

    @Query(
        "SELECT c.rowid AS rowId, c.channelId FROM channels_fts " +
            "JOIN channels c ON c.rowid = channels_fts.docid " +
            "JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE channels_fts MATCH :ftsQuery AND channels_fts.docid > :afterRowId " +
            "AND s.enabled = 1 AND c.visibility = 'visible' " +
            "ORDER BY channels_fts.docid LIMIT :pageSize"
    )
    suspend fun searchVisibleFtsIdPage(ftsQuery: String, afterRowId: Long, pageSize: Int): List<ChannelSearchId>

    @Transaction
    suspend fun searchAllVisibleFtsIds(
        ftsQuery: String,
        eligibleIds: Set<String>,
        pageSize: Int = 4096,
    ): Set<String> {
        val safeQuery = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptySet()
        if (eligibleIds.isEmpty()) return emptySet()
        val size = pageSize.coerceIn(1, 4096)
        val matches = HashSet<String>()
        var after = Long.MIN_VALUE
        while (true) {
            val page = searchVisibleFtsIdPage(safeQuery, after, size)
            for (row in page) {
                if (row.channelId in eligibleIds) matches.add(row.channelId)
            }
            if (page.size < size) return matches
            after = page.last().rowId
        }
    }

    @Query(
        "SELECT c.* FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "LEFT JOIN channel_prefs p ON c.channelId = p.channelId " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' AND (" +
            "c.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "c.rawGroup LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "c.bucket LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "c.callSign LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "c.network LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "COALESCE(p.customTitle, '') LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "COALESCE(p.customGroup, '') LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") " +
            "ORDER BY COALESCE(c.channelNumber, 999999) ASC, c.title ASC LIMIT :limit"
    )
    suspend fun searchChannelsLike(query: String, limit: Int = 200): List<ChannelEntity>

    @Query(
        "SELECT c.sourceId, c.tvgIdLower, c.title, c.tvgName, CASE WHEN c.hasCatchup AND c.catchupDays <= 0 THEN 14 ELSE c.catchupDays END AS catchupDays, c.rawGroup, c.visibility, " +
            "CASE WHEN c.tvgIdLower LIKE 'dialbird-name:%' THEN c.tvgId ELSE '' END AS sourceLocalId FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id WHERE s.enabled = 1"
    )
    suspend fun getEnabledGuideAliasRows(): List<ChannelGuideAliasRow>

    @Query(
        "SELECT DISTINCT c.tvgIdLower FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.tvgIdLower != ''"
    )
    suspend fun getAllActiveTvgIdsLower(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(channels: List<ChannelEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStagingBatch(channels: List<ChannelStagingEntity>)

    @Query("DELETE FROM channels WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM channels_staging WHERE sourceId = :sourceId")
    suspend fun deleteStagingBySource(sourceId: String)

    @Query("SELECT COUNT(*) FROM channels_staging WHERE sourceId = :sourceId")
    suspend fun countStagingForSource(sourceId: String): Int

    @Query(
        "INSERT OR REPLACE INTO channels (" +
            "channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
            "visibility, channelNumber, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, " +
            "fpsTier, heightPx, hasCatchup, catchupType, catchupDays, catchupSource, streamUserAgent, " +
            "streamReferer, normBlob, paddedBlob, sortOrder, drmScheme, drmLicenseRef, tvgShiftMinutes, " +
            "catchupCorrectionMinutes, streamHeadersRef, isAdult" +
            ") SELECT " +
            "channelId, :liveSourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
            "visibility, channelNumber, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, " +
            "fpsTier, heightPx, hasCatchup, catchupType, catchupDays, catchupSource, streamUserAgent, " +
            "streamReferer, normBlob, paddedBlob, sortOrder, drmScheme, drmLicenseRef, tvgShiftMinutes, " +
            "catchupCorrectionMinutes, streamHeadersRef, isAdult " +
            "FROM channels_staging WHERE sourceId = :stagingSourceId"
    )
    suspend fun copyStagingChannelsToLive(stagingSourceId: String, liveSourceId: String)

    @Query(
        "UPDATE channels SET channelId = substr(channelId, 8), sourceId = :liveSourceId " +
            "WHERE sourceId = :stagingSourceId AND channelId LIKE '\\_\\_stg\\_\\_%' ESCAPE '\\'"
    )
    suspend fun promoteStagingChannels(stagingSourceId: String, liveSourceId: String)

    @Query("DELETE FROM channels")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAllChannels(channels: List<ChannelEntity>) {
        deleteAll()
        channels.chunked(500).forEach { chunk ->
            insertBatch(chunk)
        }
    }

    @Transaction
    suspend fun replaceSourceChannels(sourceId: String, channels: List<ChannelEntity>) {
        deleteBySource(sourceId)
        channels.chunked(500).forEach { chunk ->
            insertBatch(chunk)
        }
    }

    @Transaction
    suspend fun commitStagingChannels(stagingSourceId: String, liveSourceId: String) {
        deleteBySource(liveSourceId)
        if (countStagingForSource(stagingSourceId) > 0) {
            copyStagingChannelsToLive(stagingSourceId, liveSourceId)
            deleteStagingBySource(stagingSourceId)
        }
        // Backward compatibility for callers/tests that stage directly into `channels` with `__stg__` prefix.
        promoteStagingChannels(stagingSourceId, liveSourceId)
        deleteBySource(stagingSourceId)
    }

    @Query("UPDATE channels SET visibility = :visibility WHERE channelId = :channelId")
    suspend fun updateVisibilityById(channelId: String, visibility: String)

    @Query("UPDATE channels SET visibility = :visibility WHERE channelId IN (:ids)")
    suspend fun updateVisibilityForIdsChunk(visibility: String, ids: List<String>)

    @Transaction
    suspend fun updateVisibilityChanges(changes: List<ChannelEntity>) {
        if (changes.isEmpty()) return
        updateVisibilityPairs(changes.map { it.channelId to it.visibility })
    }

    @Transaction
    suspend fun updateVisibilityPairs(changes: List<Pair<String, String>>) {
        if (changes.isEmpty()) return
        val grouped = HashMap<String, MutableList<String>>()
        for ((id, vis) in changes) {
            grouped.getOrPut(vis) { ArrayList() }.add(id)
        }
        for ((vis, ids) in grouped) {
            val distinct = ids.distinct()
            if (distinct.size <= 900) {
                updateVisibilityForIdsChunk(vis, distinct)
            } else {
                distinct.chunked(900).forEach { updateVisibilityForIdsChunk(vis, it) }
            }
        }
    }

    @Query(
        "UPDATE channels SET bucket = :bucket, visibility = :visibility, callSign = :callSign, " +
            "sortOrder = :sortOrder, canonicalKey = :canonicalKey, secondaryNetworkKey = :secondaryNetworkKey " +
            "WHERE channelId = :channelId"
    )
    suspend fun updateReclassifiedById(
        channelId: String,
        bucket: String,
        visibility: String,
        callSign: String,
        sortOrder: Int,
        canonicalKey: String,
        secondaryNetworkKey: String,
    )

    @Transaction
    suspend fun updateReclassifiedChannels(changes: List<ChannelEntity>) {
        for (ch in changes) {
            updateReclassifiedById(
                channelId = ch.channelId,
                bucket = ch.bucket,
                visibility = ch.visibility,
                callSign = ch.callSign,
                sortOrder = ch.sortOrder,
                canonicalKey = ch.canonicalKey,
                secondaryNetworkKey = ch.secondaryNetworkKey,
            )
        }
    }
}

data class ChannelSearchId(val rowId: Long, val channelId: String)

data class StagedFeedBounds(val feedKey: Long, val minStart: Long, val maxEnd: Long)

@Dao
interface EpgProgramDao {
    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "ORDER BY COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC"
    )
    suspend fun getAllProgramsInWindow(
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower = :tvgIdLower " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "ORDER BY COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC"
    )
    suspend fun getProgramsForTvgInWindow(
        tvgIdLower: String,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    @Query(
        "SELECT * FROM epg_programs " +
            "WHERE sourceId = :sourceId AND tvgIdLower = :tvgIdLower " +
            "AND endEpochSec > :windowStartSec AND startEpochSec < :windowEndSec " +
            "ORDER BY startEpochSec ASC"
    )
    suspend fun getProgramsForSourceChannelInWindow(
        sourceId: String,
        tvgIdLower: String,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "ORDER BY COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC"
    )
    suspend fun getProgramsForTvgsInWindowChunk(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    suspend fun getProgramsForTvgsInWindow(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty()) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return getProgramsForTvgsInWindowChunk(distinct, windowStartSec, windowEndSec)
        }
        return getProgramsForTvgsInWindowMultiChunk(distinct, windowStartSec, windowEndSec)
    }

    @Transaction
    suspend fun getProgramsForTvgsInWindowMultiChunk(
        distinctTvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return distinctTvgIdsLower.chunked(900)
            .flatMap { chunk -> getProgramsForTvgsInWindowChunk(chunk, windowStartSec, windowEndSec) }
            .sortedWith(
                compareBy<EpgProgramEntity>(
                    { priorityBySourceId[it.sourceId] ?: EXTRA_EPG_FALLBACK_PRIORITY },
                    { it.startEpochSec },
                    { it.id },
                ),
            )
    }

    @Query(
        "SELECT e.id, e.sourceId, e.tvgIdLower, e.startEpochSec, e.endEpochSec, e.title, e.subtitle, " +
            "'' AS description, e.category, e.isLive, e.isNew, '' AS iconUrl, '' AS normBlob, " +
            "e.isSpecificMatchup, e.feedKey, e.catchupId, " +
            "e.contentRating, e.isPreviouslyShown, e.isPremiere, '' AS originalAirDate " +
            "FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "ORDER BY COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC"
    )
    suspend fun getSlimProgramsForTvgsInWindowChunk(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    suspend fun getSlimProgramsForTvgsInWindow(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty()) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return getSlimProgramsForTvgsInWindowChunk(distinct, windowStartSec, windowEndSec)
        }
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return distinct.chunked(900)
            .flatMap { chunk -> getSlimProgramsForTvgsInWindowChunk(chunk, windowStartSec, windowEndSec) }
            .sortedWith(
                compareBy<EpgProgramEntity>(
                    { priorityBySourceId[it.sourceId] ?: EXTRA_EPG_FALLBACK_PRIORITY },
                    { it.startEpochSec },
                    { it.id },
                ),
            )
    }

    @Query(
        "SELECT e.id, e.sourceId, e.tvgIdLower, e.startEpochSec, e.endEpochSec, e.title, e.subtitle, " +
            "'' AS description, e.category, e.isLive, e.isNew, '' AS iconUrl, e.normBlob, " +
            "e.isSpecificMatchup, e.feedKey, e.catchupId, " +
            "e.contentRating, e.isPreviouslyShown, e.isPremiere, '' AS originalAirDate " +
            "FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "ORDER BY COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC"
    )
    suspend fun getSportsMatchProgramsForTvgsInWindowChunk(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    suspend fun getSportsMatchProgramsForTvgsInWindow(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty()) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return getSportsMatchProgramsForTvgsInWindowChunk(distinct, windowStartSec, windowEndSec)
        }
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return distinct.chunked(900)
            .flatMap { chunk -> getSportsMatchProgramsForTvgsInWindowChunk(chunk, windowStartSec, windowEndSec) }
            .sortedWith(
                compareBy<EpgProgramEntity>(
                    { priorityBySourceId[it.sourceId] ?: EXTRA_EPG_FALLBACK_PRIORITY },
                    { it.startEpochSec },
                    { it.id },
                ),
            )
    }

    @Query(
        "SELECT e.tvgIdLower AS tvgIdLower, e.sourceId AS sourceId FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :minEndSec " +
            "GROUP BY e.tvgIdLower, e.sourceId"
    )
    suspend fun getAvailableTvgSourcePairsChunk(
        tvgIdsLower: List<String>,
        minEndSec: Long,
    ): List<TvgSourcePair>

    @Transaction
    suspend fun getAvailableTvgSourcePairs(
        tvgIdsLower: List<String>,
        minEndSec: Long,
    ): List<TvgSourcePair> {
        if (tvgIdsLower.isEmpty()) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) return getAvailableTvgSourcePairsChunk(distinct, minEndSec)
        return distinct.chunked(900).flatMap { chunk ->
            getAvailableTvgSourcePairsChunk(chunk, minEndSec)
        }
    }

    @Query(
        "SELECT e.tvgIdLower AS tvgIdLower, e.sourceId AS sourceId, MAX(e.endEpochSec) AS lastEndEpochSec " +
            "FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :minEndSec " +
            "GROUP BY e.tvgIdLower, e.sourceId"
    )
    suspend fun getTvgSourceSupplyChunk(
        tvgIdsLower: List<String>,
        minEndSec: Long,
    ): List<TvgSourceSupply>

    @Transaction
    suspend fun getTvgSourceSupply(
        tvgIdsLower: Collection<String>,
        minEndSec: Long,
    ): List<TvgSourceSupply> =
        tvgIdsLower.distinct().chunked(900).flatMap { chunk -> getTvgSourceSupplyChunk(chunk, minEndSec) }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.endEpochSec > :nowSec AND LOWER(e.title) LIKE :likePattern ESCAPE '\\' " +
            "ORDER BY e.startEpochSec ASC LIMIT :limit"
    )
    suspend fun searchUpcomingByTitle(
        likePattern: String,
        nowSec: Long,
        limit: Int = 120,
    ): List<EpgProgramEntity>

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.endEpochSec >= :minEndSec " +
            "AND e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH :ftsQuery) " +
            "ORDER BY e.startEpochSec ASC LIMIT :limit"
    )
    suspend fun searchUpcomingProgramsFtsRaw(
        ftsQuery: String,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity>

    suspend fun searchUpcomingProgramsFts(
        ftsQuery: String,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity> {
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        return searchUpcomingProgramsFtsRaw(safe, minEndSec, limit)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.endEpochSec >= :minEndSec " +
            "AND e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH :ftsQuery) " +
            "ORDER BY e.startEpochSec DESC LIMIT :limit"
    )
    suspend fun searchProgramsWithCatchupFtsRaw(
        ftsQuery: String,
        minEndSec: Long,
        limit: Int = 150,
    ): List<EpgProgramEntity>

    suspend fun searchProgramsWithCatchupFts(
        ftsQuery: String,
        minEndSec: Long,
        limit: Int = 150,
    ): List<EpgProgramEntity> {
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        return searchProgramsWithCatchupFtsRaw(safe, minEndSec, limit)
    }

    @Query(
        "SELECT e.* FROM epg_programs_fts " +
            "JOIN epg_programs e ON e.id = epg_programs_fts.docid " +
            "WHERE epg_programs_fts MATCH :ftsQuery AND epg_programs_fts.docid > :afterId " +
            "AND e.sourceId = :sourceId AND e.tvgIdLower IN (:tvgIdsLower) AND e.endEpochSec >= :minEndSec " +
            "ORDER BY epg_programs_fts.docid LIMIT :pageSize"
    )
    suspend fun searchWinningProgramsFtsPageRaw(
        ftsQuery: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        minEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity>

    suspend fun searchWinningProgramsFtsPage(
        ftsQuery: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        minEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty() || pageSize <= 0) return emptyList()
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return searchWinningProgramsFtsPageRaw(safe, sourceId, distinct, minEndSec, afterId, pageSize)
        }
        return distinct.chunked(900)
            .flatMap { chunk ->
                searchWinningProgramsFtsPageRaw(safe, sourceId, chunk, minEndSec, afterId, pageSize)
            }
            .sortedBy { it.id }
            .take(pageSize)
    }

    @Query(
        "SELECT e.* FROM epg_programs_fts " +
            "JOIN epg_programs e ON e.id = epg_programs_fts.docid " +
            "WHERE epg_programs_fts MATCH :ftsQuery AND epg_programs_fts.docid > :afterId " +
            "AND e.sourceId = :sourceId AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec <= :windowEndSec " +
            "ORDER BY epg_programs_fts.docid LIMIT :pageSize"
    )
    suspend fun searchWinningProgramsFtsPageInWindowRaw(
        ftsQuery: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity>

    suspend fun searchWinningProgramsFtsPageInWindow(
        ftsQuery: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty() || pageSize <= 0) return emptyList()
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return searchWinningProgramsFtsPageInWindowRaw(
                safe, sourceId, distinct, windowStartSec, windowEndSec, afterId, pageSize,
            )
        }
        return distinct.chunked(900)
            .flatMap { chunk ->
                searchWinningProgramsFtsPageInWindowRaw(
                    safe, sourceId, chunk, windowStartSec, windowEndSec, afterId, pageSize,
                )
            }
            .sortedBy { it.id }
            .take(pageSize)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "WHERE e.sourceId = :sourceId AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec >= :minEndSec AND e.id > :afterId AND (" +
            "e.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.subtitle LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.description LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") ORDER BY e.id LIMIT :pageSize"
    )
    suspend fun searchWinningProgramsLikePageRaw(
        query: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        minEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity>

    suspend fun searchWinningProgramsLikePage(
        query: String,
        sourceId: String,
        tvgIdsLower: List<String>,
        minEndSec: Long,
        afterId: Long,
        pageSize: Int,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty() || pageSize <= 0) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return searchWinningProgramsLikePageRaw(query, sourceId, distinct, minEndSec, afterId, pageSize)
        }
        return distinct.chunked(900)
            .flatMap { chunk ->
                searchWinningProgramsLikePageRaw(query, sourceId, chunk, minEndSec, afterId, pageSize)
            }
            .sortedBy { it.id }
            .take(pageSize)
    }

    @Query("SELECT * FROM playlist_sources")
    suspend fun getPlaylistSourcesForRanking(): List<PlaylistSourceEntity>

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec >= :minEndSec " +
            "AND e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH :ftsQuery) " +
            "ORDER BY " +
            "CASE WHEN e.startEpochSec <= :nowEpochSec AND e.endEpochSec > :nowEpochSec THEN 0 " +
            "WHEN e.startEpochSec > :nowEpochSec THEN 1 ELSE 2 END ASC, " +
            "CASE WHEN e.startEpochSec > :nowEpochSec THEN e.startEpochSec ELSE 0 END ASC, " +
            "CASE WHEN e.endEpochSec <= :nowEpochSec THEN e.startEpochSec ELSE 0 END DESC, " +
            "COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC " +
            "LIMIT :limit"
    )
    suspend fun searchVisibleProgramsRankedFtsRaw(
        ftsQuery: String,
        tvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity>

    suspend fun searchVisibleProgramsRankedFts(
        ftsQuery: String,
        tvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity> {
        val safeLimit = limit.coerceAtLeast(0)
        if (tvgIdsLower.isEmpty() || safeLimit == 0) return emptyList()
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return searchVisibleProgramsRankedFtsRaw(safe, distinct, nowEpochSec, minEndSec, safeLimit)
        }
        return searchVisibleProgramsRankedFtsMultiChunk(safe, distinct, nowEpochSec, minEndSec, safeLimit)
    }

    @Transaction
    suspend fun searchVisibleProgramsRankedFtsMultiChunk(
        safeFtsQuery: String,
        distinctTvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int,
    ): List<EpgProgramEntity> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return emptyList()
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return distinctTvgIdsLower.chunked(900)
            .flatMap { chunk ->
                searchVisibleProgramsRankedFtsRaw(safeFtsQuery, chunk, nowEpochSec, minEndSec, safeLimit)
            }
            .sortedWith(visibleEpgProgramRankComparator(nowEpochSec, priorityBySourceId))
            .take(safeLimit)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec >= :minEndSec AND (" +
            "e.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.subtitle LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.description LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") " +
            "ORDER BY " +
            "CASE WHEN e.startEpochSec <= :nowEpochSec AND e.endEpochSec > :nowEpochSec THEN 0 " +
            "WHEN e.startEpochSec > :nowEpochSec THEN 1 ELSE 2 END ASC, " +
            "CASE WHEN e.startEpochSec > :nowEpochSec THEN e.startEpochSec ELSE 0 END ASC, " +
            "CASE WHEN e.endEpochSec <= :nowEpochSec THEN e.startEpochSec ELSE 0 END DESC, " +
            "COALESCE(s.priority, 100000) ASC, e.startEpochSec ASC " +
            "LIMIT :limit"
    )
    suspend fun searchVisibleProgramsRankedLikeRaw(
        query: String,
        tvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity>

    suspend fun searchVisibleProgramsRankedLike(
        query: String,
        tvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity> {
        val safeLimit = limit.coerceAtLeast(0)
        if (tvgIdsLower.isEmpty() || safeLimit == 0) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return searchVisibleProgramsRankedLikeRaw(query, distinct, nowEpochSec, minEndSec, safeLimit)
        }
        return searchVisibleProgramsRankedLikeMultiChunk(query, distinct, nowEpochSec, minEndSec, safeLimit)
    }

    @Transaction
    suspend fun searchVisibleProgramsRankedLikeMultiChunk(
        query: String,
        distinctTvgIdsLower: List<String>,
        nowEpochSec: Long,
        minEndSec: Long,
        limit: Int,
    ): List<EpgProgramEntity> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return emptyList()
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return distinctTvgIdsLower.chunked(900)
            .flatMap { chunk ->
                searchVisibleProgramsRankedLikeRaw(query, chunk, nowEpochSec, minEndSec, safeLimit)
            }
            .sortedWith(visibleEpgProgramRankComparator(nowEpochSec, priorityBySourceId))
            .take(safeLimit)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.endEpochSec >= :minEndSec AND (" +
            "e.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.subtitle LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.description LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") " +
            "ORDER BY e.startEpochSec ASC LIMIT :limit"
    )
    suspend fun searchUpcomingPrograms(
        query: String,
        minEndSec: Long,
        limit: Int = 200,
    ): List<EpgProgramEntity>

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "AND e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH :ftsQuery) " +
            "AND (e.startEpochSec > :afterStartSec OR (e.startEpochSec = :afterStartSec AND e.id > :afterId)) " +
            "ORDER BY e.startEpochSec, e.id LIMIT :limit"
    )
    suspend fun searchProgramsForAutoDvrFtsRaw(
        ftsQuery: String,
        windowStartSec: Long,
        windowEndSec: Long,
        limit: Int = 250,
        afterStartSec: Long = Long.MIN_VALUE,
        afterId: Long = Long.MIN_VALUE,
    ): List<EpgProgramEntity>

    suspend fun searchProgramsForAutoDvrFts(
        ftsQuery: String,
        windowStartSec: Long,
        windowEndSec: Long,
        limit: Int = 250,
        afterStartSec: Long = Long.MIN_VALUE,
        afterId: Long = Long.MIN_VALUE,
    ): List<EpgProgramEntity> {
        val safe = FtsQuerySanitizer.sanitize(ftsQuery) ?: return emptyList()
        return searchProgramsForAutoDvrFtsRaw(safe, windowStartSec, windowEndSec, limit, afterStartSec, afterId)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec " +
            "AND (e.startEpochSec > :afterStartSec OR (e.startEpochSec = :afterStartSec AND e.id > :afterId)) " +
            "AND (e.title GLOB :pattern OR e.subtitle GLOB :pattern OR e.description GLOB :pattern) " +
            "ORDER BY e.startEpochSec, e.id LIMIT :limit"
    )
    suspend fun searchProgramsForAutoDvrGlob(
        pattern: String,
        windowStartSec: Long,
        windowEndSec: Long,
        limit: Int,
        afterStartSec: Long,
        afterId: Long,
    ): List<EpgProgramEntity>

    suspend fun searchProgramsForAutoDvrLike(
        query: String,
        windowStartSec: Long,
        windowEndSec: Long,
        limit: Int = 250,
        afterStartSec: Long = Long.MIN_VALUE,
        afterId: Long = Long.MIN_VALUE,
    ): List<EpgProgramEntity> {
        // SQLite LIKE only folds ASCII. Use literal GLOB character classes for mixed-case
        // Unicode keywords, and escape every pattern operator supplied by the user.
        val pattern = buildString {
            append('*')
            for (c in query) {
                val upper = c.uppercaseChar()
                val lower = c.lowercaseChar()
                when {
                    c == '*' || c == '?' || c == '[' -> append('[').append(c).append(']')
                    upper != lower -> append('[').append(c).append(upper).append(lower).append(']')
                    else -> append(c)
                }
            }
            append('*')
        }
        return searchProgramsForAutoDvrGlob(pattern, windowStartSec, windowEndSec, limit, afterStartSec, afterId)
    }

    @Query(
        "SELECT e.* FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.endEpochSec >= :minEndSec AND (" +
            "e.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.subtitle LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.description LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") " +
            "ORDER BY e.startEpochSec DESC LIMIT :limit"
    )
    suspend fun searchProgramsWithCatchup(
        query: String,
        minEndSec: Long,
        limit: Int = 150,
    ): List<EpgProgramEntity>

    /** Descriptive alias for [searchProgramsWithCatchup] (searches past and upcoming programs, not filtered by `hasCatchup`). */
    suspend fun searchPastAndUpcomingPrograms(
        query: String,
        minEndSec: Long,
        limit: Int = 150,
    ): List<EpgProgramEntity> = searchProgramsWithCatchup(query, minEndSec, limit)

    @Query(
        "SELECT e.tvgIdLower AS tvgId, COALESCE(MIN(e.title), '') AS sampleTitle FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower != '' AND (" +
            ":query = '' OR " +
            "e.tvgIdLower LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' OR " +
            "e.title LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\'" +
            ") " +
            "GROUP BY e.tvgIdLower ORDER BY e.tvgIdLower ASC LIMIT :limit"
    )
    suspend fun searchDistinctEpgChannels(
        query: String,
        limit: Int = 80,
    ): List<EpgChannelOption>

    @Query("SELECT COUNT(*) FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun countForSource(sourceId: String): Int

    @Query("SELECT MAX(MIN(endEpochSec, startEpochSec + 86400)) FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun maxEndEpochSecForSource(sourceId: String): Long?

    @Query("SELECT COUNT(*) FROM epg_programs_staging WHERE sourceId = :sourceId")
    suspend fun countStagingForSource(sourceId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(programs: List<EpgProgramEntity>)

    @Query(
        "SELECT * FROM epg_programs " +
            "WHERE sourceId = :sourceId AND tvgIdLower = :tvgIdLower " +
            "AND endEpochSec > :windowStart AND startEpochSec < :windowEnd"
    )
    suspend fun getOverlappingForChannel(
        sourceId: String,
        tvgIdLower: String,
        windowStart: Long,
        windowEnd: Long,
    ): List<EpgProgramEntity>

    // M31: Guard short-EPG fallback inserts against overlapping XMLTV or prior short-EPG rows.
    @Transaction
    suspend fun insertNonOverlappingBatch(programs: List<EpgProgramEntity>) {
        if (programs.isEmpty()) return
        val toInsert = ArrayList<EpgProgramEntity>(programs.size)
        for ((key, group) in programs.groupBy { it.sourceId to it.tvgIdLower }) {
            val minStart = group.minOf { it.startEpochSec }
            val maxEnd = group.maxOf { it.endEpochSec }
            val existing = getOverlappingForChannel(key.first, key.second, minStart, maxEnd)
            for (cand in group) {
                val overlaps = existing.any { it.startEpochSec < cand.endEpochSec && it.endEpochSec > cand.startEpochSec } ||
                    toInsert.any {
                        it.sourceId == cand.sourceId &&
                            it.tvgIdLower == cand.tvgIdLower &&
                            it.startEpochSec < cand.endEpochSec &&
                            it.endEpochSec > cand.startEpochSec
                    }
                if (!overlaps) toInsert.add(cand)
            }
        }
        if (toInsert.isNotEmpty()) insertBatch(toInsert)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStagingBatch(programs: List<EpgProgramStagingEntity>)

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM epg_programs_staging WHERE sourceId = :sourceId")
    suspend fun deleteStagingBySource(sourceId: String)

    @Query("UPDATE epg_programs SET sourceId = :liveSourceId WHERE sourceId = :stagingSourceId")
    suspend fun promoteStagingPrograms(stagingSourceId: String, liveSourceId: String)

    @Query("UPDATE epg_programs_staging SET sourceId = :targetStagingId WHERE sourceId = :feedStagingId")
    suspend fun promoteStagingFeed(feedStagingId: String, targetStagingId: String)

    @Query(
        "INSERT INTO epg_programs (" +
            "sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
            "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId, " +
            "contentRating, isPreviouslyShown, isPremiere, originalAirDate" +
            ") SELECT " +
            ":liveSourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
            "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId, " +
            "contentRating, isPreviouslyShown, isPremiere, originalAirDate " +
            "FROM epg_programs_staging WHERE sourceId = :stagingSourceId"
    )
    suspend fun copyStagingProgramsToLive(stagingSourceId: String, liveSourceId: String)

    // The first configured successful feed owns a competing slot. A later feed can fill its gaps.
    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :feedStagingId AND EXISTS (
            SELECT 1 FROM epg_programs AS earlier INDEXED BY index_epg_programs_tvgIdLower_startEpochSec_endEpochSec
            WHERE earlier.sourceId = :stagingId AND earlier.tvgIdLower = epg_programs.tvgIdLower
              AND earlier.startEpochSec < epg_programs.endEpochSec AND earlier.endEpochSec > epg_programs.startEpochSec
        )
    """)
    suspend fun removeLowerPriorityListings(feedStagingId: String, stagingId: String)

    @Query("""
        DELETE FROM epg_programs_staging WHERE sourceId = :feedStagingId AND EXISTS (
            SELECT 1 FROM epg_programs_staging AS earlier INDEXED BY index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec
            WHERE earlier.sourceId = :stagingId AND earlier.tvgIdLower = epg_programs_staging.tvgIdLower
              AND earlier.startEpochSec < epg_programs_staging.endEpochSec AND earlier.endEpochSec > epg_programs_staging.startEpochSec
        )
    """)
    suspend fun removeLowerPriorityStagedListings(feedStagingId: String, stagingId: String)

    // Actual half-open intervals, never MIN(start)..MAX(end). Preserve holes and other feeds.
    // Pre-v12 rows have no provenance. On a partial refresh an overlapping programme
    // may belong to a missing feed, so replace only an exact legacy listing.
    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :liveSourceId AND (
            endEpochSec <= :winStart OR startEpochSec >= :winEnd OR
            (feedKey != 0 AND feedKey NOT IN (:configuredKeys)) OR EXISTS (
                SELECT 1 FROM epg_programs AS fresh INDEXED BY index_epg_programs_tvgIdLower_startEpochSec_endEpochSec
                WHERE fresh.sourceId = :stagingSourceId AND fresh.tvgIdLower = epg_programs.tvgIdLower
                  AND (
                      (epg_programs.feedKey != 0 AND fresh.feedKey = epg_programs.feedKey) OR
                      (epg_programs.feedKey = 0 AND (:partialRefresh = 0 OR (
                          fresh.startEpochSec = epg_programs.startEpochSec AND
                          fresh.endEpochSec = epg_programs.endEpochSec AND
                          fresh.title = epg_programs.title
                      )))
                  )
                  AND fresh.startEpochSec < epg_programs.endEpochSec AND fresh.endEpochSec > epg_programs.startEpochSec
            )
        )
    """)
    suspend fun removeSupersededPrograms(
        liveSourceId: String,
        stagingSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        partialRefresh: Boolean,
    )

    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :liveSourceId AND (
            endEpochSec <= :winStart OR startEpochSec >= :winEnd OR
            (feedKey != 0 AND feedKey NOT IN (:configuredKeys)) OR EXISTS (
                SELECT 1 FROM epg_programs_staging AS fresh INDEXED BY index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec
                WHERE fresh.sourceId = :stagingSourceId AND fresh.tvgIdLower = epg_programs.tvgIdLower
                  AND (
                      (epg_programs.feedKey != 0 AND fresh.feedKey = epg_programs.feedKey) OR
                      (epg_programs.feedKey = 0 AND (:partialRefresh = 0 OR (
                          fresh.startEpochSec = epg_programs.startEpochSec AND
                          fresh.endEpochSec = epg_programs.endEpochSec AND
                          fresh.title = epg_programs.title
                      )))
                  )
                  AND fresh.startEpochSec < epg_programs.endEpochSec AND fresh.endEpochSec > epg_programs.startEpochSec
            )
        )
    """)
    suspend fun removeSupersededProgramsFromStaging(
        liveSourceId: String,
        stagingSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        partialRefresh: Boolean,
    )

    @Query(
        "SELECT feedKey, MIN(startEpochSec) AS minStart, MAX(endEpochSec) AS maxEnd " +
            "FROM epg_programs " +
            "WHERE sourceId = :stagingSourceId AND feedKey IN (:refreshedBodyKeys) " +
            "GROUP BY feedKey"
    )
    suspend fun getStagedFeedBounds(
        stagingSourceId: String,
        refreshedBodyKeys: List<Long>,
    ): List<StagedFeedBounds>

    @Query(
        "SELECT feedKey, MIN(startEpochSec) AS minStart, MAX(endEpochSec) AS maxEnd " +
            "FROM epg_programs_staging " +
            "WHERE sourceId = :stagingSourceId AND feedKey IN (:refreshedBodyKeys) " +
            "GROUP BY feedKey"
    )
    suspend fun getStagedFeedBoundsFromStaging(
        stagingSourceId: String,
        refreshedBodyKeys: List<Long>,
    ): List<StagedFeedBounds>

    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :liveSourceId AND (
            endEpochSec <= :winStart OR startEpochSec >= :winEnd OR
            (feedKey != 0 AND feedKey NOT IN (:configuredKeys)) OR
            (:deleteAllLegacy = 1 AND feedKey = 0)
        )
    """)
    suspend fun removeExpiredUnconfiguredAndLegacyLivePrograms(
        liveSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        deleteAllLegacy: Boolean,
    )

    @Query("""
        DELETE FROM epg_programs
        WHERE sourceId = :liveSourceId
          AND feedKey = :feedKey
          AND startEpochSec < :maxEnd
          AND endEpochSec > :minStart
    """)
    suspend fun removeLiveProgramsInFeedHorizon(
        liveSourceId: String,
        feedKey: Long,
        minStart: Long,
        maxEnd: Long,
    )

    suspend fun removeExpiredUnconfiguredAndRefreshedLivePrograms(
        liveSourceId: String,
        stagingSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        refreshedBodyKeys: List<Long>,
        deleteAllLegacy: Boolean,
        fromDedicatedStaging: Boolean = false,
    ) {
        removeExpiredUnconfiguredAndLegacyLivePrograms(
            liveSourceId = liveSourceId,
            winStart = winStart,
            winEnd = winEnd,
            configuredKeys = configuredKeys,
            deleteAllLegacy = deleteAllLegacy,
        )
        if (refreshedBodyKeys.isNotEmpty()) {
            val boundsList = if (fromDedicatedStaging) {
                getStagedFeedBoundsFromStaging(stagingSourceId, refreshedBodyKeys)
            } else {
                getStagedFeedBounds(stagingSourceId, refreshedBodyKeys)
            }
            for (bounds in boundsList) {
                removeLiveProgramsInFeedHorizon(
                    liveSourceId = liveSourceId,
                    feedKey = bounds.feedKey,
                    minStart = bounds.minStart,
                    maxEnd = bounds.maxEnd,
                )
            }
        }
    }

    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :stagingSourceId AND feedKey = :feedKey AND EXISTS (
            SELECT 1 FROM epg_programs AS liveHigher INDEXED BY index_epg_programs_tvgIdLower_startEpochSec_endEpochSec
            WHERE liveHigher.sourceId = :liveSourceId
              AND liveHigher.feedKey IN (:higherPriorityKeys)
              AND liveHigher.tvgIdLower = epg_programs.tvgIdLower
              AND liveHigher.startEpochSec < epg_programs.endEpochSec
              AND liveHigher.endEpochSec > epg_programs.startEpochSec
        )
    """)
    suspend fun pruneLowerPriorityStagedAgainstLive(
        stagingSourceId: String,
        feedKey: Long,
        liveSourceId: String,
        higherPriorityKeys: List<Long>,
    )

    @Query("""
        DELETE FROM epg_programs_staging WHERE sourceId = :stagingSourceId AND feedKey = :feedKey AND EXISTS (
            SELECT 1 FROM epg_programs AS liveHigher INDEXED BY index_epg_programs_tvgIdLower_startEpochSec_endEpochSec
            WHERE liveHigher.sourceId = :liveSourceId
              AND liveHigher.feedKey IN (:higherPriorityKeys)
              AND liveHigher.tvgIdLower = epg_programs_staging.tvgIdLower
              AND liveHigher.startEpochSec < epg_programs_staging.endEpochSec
              AND liveHigher.endEpochSec > epg_programs_staging.startEpochSec
        )
    """)
    suspend fun pruneLowerPriorityStagedTableAgainstLive(
        stagingSourceId: String,
        feedKey: Long,
        liveSourceId: String,
        higherPriorityKeys: List<Long>,
    )

    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :liveSourceId
          AND feedKey IN (:lowerPriorityKeys)
          AND EXISTS (
            SELECT 1 FROM epg_programs AS stagedHigher INDEXED BY index_epg_programs_tvgIdLower_startEpochSec_endEpochSec
            WHERE stagedHigher.sourceId = :stagingSourceId
              AND stagedHigher.feedKey = :feedKey
              AND stagedHigher.tvgIdLower = epg_programs.tvgIdLower
              AND stagedHigher.startEpochSec < epg_programs.endEpochSec
              AND stagedHigher.endEpochSec > epg_programs.startEpochSec
        )
    """)
    suspend fun removeLowerPriorityLiveSupersededByStaged(
        liveSourceId: String,
        lowerPriorityKeys: List<Long>,
        stagingSourceId: String,
        feedKey: Long,
    )

    @Query("""
        DELETE FROM epg_programs WHERE sourceId = :liveSourceId
          AND feedKey IN (:lowerPriorityKeys)
          AND EXISTS (
            SELECT 1 FROM epg_programs_staging AS stagedHigher INDEXED BY index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec
            WHERE stagedHigher.sourceId = :stagingSourceId
              AND stagedHigher.feedKey = :feedKey
              AND stagedHigher.tvgIdLower = epg_programs.tvgIdLower
              AND stagedHigher.startEpochSec < epg_programs.endEpochSec
              AND stagedHigher.endEpochSec > epg_programs.startEpochSec
        )
    """)
    suspend fun removeLowerPriorityLiveSupersededByStagedTable(
        liveSourceId: String,
        lowerPriorityKeys: List<Long>,
        stagingSourceId: String,
        feedKey: Long,
    )

    @Query("""
        SELECT * FROM epg_programs WHERE sourceId = :sourceId AND feedKey = :feedKey
          AND tvgIdLower = :tvgId AND startEpochSec = :start AND endEpochSec = :end LIMIT 1
    """)
    suspend fun findArchiveProgram(sourceId: String, feedKey: Long, tvgId: String, start: Long, end: Long): EpgProgramEntity?

    @Transaction
    suspend fun commitStagingPrograms(stagingSourceId: String, liveSourceId: String) {
        deleteBySource(liveSourceId)
        if (countStagingForSource(stagingSourceId) > 0) {
            copyStagingProgramsToLive(stagingSourceId, liveSourceId)
            deleteStagingBySource(stagingSourceId)
        }
        // Backward compatibility for callers/tests that stage directly into `epg_programs`.
        promoteStagingPrograms(stagingSourceId, liveSourceId)
    }

    @Transaction
    suspend fun commitStagingProgramsPreservingUnrefreshed(
        stagingSourceId: String,
        liveSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        partialRefresh: Boolean,
        refreshedBodyKeys: List<Long> = emptyList(),
    ): Int {
        require(configuredKeys.isNotEmpty())
        val useDedicatedStaging = countStagingForSource(stagingSourceId) > 0
        val validRefreshed = refreshedBodyKeys.filter { it in configuredKeys }.distinct()
        if (validRefreshed.isNotEmpty()) {
            // Priority-aware multi-feed reconciliation (P1-39):
            // 1) Purge expired rows, dropped feeds, and stale rows from every feed that returned a fresh body
            //    (eliminating cancelled-show ghosts while keeping 304/failed feeds intact).
            removeExpiredUnconfiguredAndRefreshedLivePrograms(
                liveSourceId = liveSourceId,
                stagingSourceId = stagingSourceId,
                winStart = winStart,
                winEnd = winEnd,
                configuredKeys = configuredKeys,
                refreshedBodyKeys = validRefreshed,
                deleteAllLegacy = !partialRefresh,
                fromDedicatedStaging = useDedicatedStaging,
            )
            // 2) Resolve cross-feed overlaps in configured priority order (index 0 = highest priority).
            for (feedKey in validRefreshed) {
                val idx = configuredKeys.indexOf(feedKey)
                if (idx < 0) continue
                val higherKeys = if (idx > 0) configuredKeys.subList(0, idx) else emptyList()
                if (higherKeys.isNotEmpty()) {
                    if (useDedicatedStaging) {
                        pruneLowerPriorityStagedTableAgainstLive(
                            stagingSourceId = stagingSourceId,
                            feedKey = feedKey,
                            liveSourceId = liveSourceId,
                            higherPriorityKeys = higherKeys,
                        )
                    } else {
                        pruneLowerPriorityStagedAgainstLive(
                            stagingSourceId = stagingSourceId,
                            feedKey = feedKey,
                            liveSourceId = liveSourceId,
                            higherPriorityKeys = higherKeys,
                        )
                    }
                }
                val lowerAndLegacyKeys = buildList {
                    if (idx + 1 < configuredKeys.size) addAll(configuredKeys.subList(idx + 1, configuredKeys.size))
                    add(0L)
                }
                if (useDedicatedStaging) {
                    removeLowerPriorityLiveSupersededByStagedTable(
                        liveSourceId = liveSourceId,
                        lowerPriorityKeys = lowerAndLegacyKeys,
                        stagingSourceId = stagingSourceId,
                        feedKey = feedKey,
                    )
                } else {
                    removeLowerPriorityLiveSupersededByStaged(
                        liveSourceId = liveSourceId,
                        lowerPriorityKeys = lowerAndLegacyKeys,
                        stagingSourceId = stagingSourceId,
                        feedKey = feedKey,
                    )
                }
            }
        } else {
            if (useDedicatedStaging) {
                removeSupersededProgramsFromStaging(liveSourceId, stagingSourceId, winStart, winEnd, configuredKeys, partialRefresh)
            } else {
                removeSupersededPrograms(liveSourceId, stagingSourceId, winStart, winEnd, configuredKeys, partialRefresh)
            }
        }
        if (useDedicatedStaging) {
            copyStagingProgramsToLive(stagingSourceId, liveSourceId)
            deleteStagingBySource(stagingSourceId)
        } else {
            promoteStagingPrograms(stagingSourceId, liveSourceId)
        }
        return countForSource(liveSourceId)
    }

    @Query("DELETE FROM epg_programs WHERE endEpochSec < :cutoffSec")
    suspend fun pruneExpired(cutoffSec: Long)

    @Query(
        "DELETE FROM epg_programs WHERE id IN (" +
            "SELECT id FROM epg_programs WHERE endEpochSec < :cutoffSec LIMIT :batchSize" +
            ")"
    )
    suspend fun pruneExpiredChunk(cutoffSec: Long, batchSize: Int = 2000): Int
}

@Dao
interface SportsReplayDao {
    @Query(
        "SELECT r.* FROM sports_replays r INNER JOIN playlist_sources s ON r.sourceId = s.id " +
            "WHERE s.enabled = 1 AND s.includeSportsReplayVod = 1 ORDER BY r.addedEpochSec DESC, r.title ASC"
    )
    fun observeAll(): Flow<List<SportsReplayEntity>>

    @Query(
        "SELECT COUNT(*) FROM sports_replays r INNER JOIN playlist_sources s ON r.sourceId = s.id " +
            "WHERE s.enabled = 1 AND s.includeSportsReplayVod = 1"
    )
    suspend fun countEnabledReplays(): Int

    @Query("SELECT COUNT(*) FROM sports_replays WHERE sourceId = :sourceId")
    suspend fun countReplaysForSource(sourceId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM sports_replays WHERE sourceId = :sourceId AND streamRef NOT LIKE 'gdt-sealed:1:%' AND streamRef NOT LIKE 'gdt-sealed:2:%')")
    suspend fun needsStreamProtection(sourceId: String): Boolean

    @Query("SELECT streamRef FROM sports_replays WHERE sourceId = :sourceId AND (streamRef LIKE 'gdt-sealed:1:%' OR streamRef LIKE 'gdt-sealed:2:%') LIMIT 1")
    suspend fun sampleSealedStreamRef(sourceId: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(items: List<SportsReplayEntity>)

    @Query("DELETE FROM sports_replays WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Transaction
    suspend fun replaceSourceReplays(sourceId: String, items: List<SportsReplayEntity>) {
        deleteBySource(sourceId)
        items.chunked(500).forEach { chunk ->
            insertBatch(chunk)
        }
    }
}

@Dao
interface FavoriteDao {
    @Query("DELETE FROM favorite_channels WHERE channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)")
    suspend fun deleteForSource(sourceId: String)

    @Query("SELECT * FROM favorite_channels WHERE profileId = :profileId ORDER BY sortOrder ASC, addedEpochSec ASC")
    fun observeAll(profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<FavoriteChannelEntity>>

    @Query("SELECT channelId FROM favorite_channels WHERE profileId = :profileId ORDER BY sortOrder ASC, addedEpochSec ASC")
    suspend fun getAllIds(profileId: String = UserProfileEntity.DEFAULT_ID): List<String>

    @Query("SELECT DISTINCT channelId FROM favorite_channels")
    suspend fun getAllIdsAcrossProfiles(): List<String>

    @Query("SELECT * FROM favorite_channels WHERE profileId = :profileId ORDER BY sortOrder ASC, addedEpochSec ASC")
    suspend fun getAll(profileId: String = UserProfileEntity.DEFAULT_ID): List<FavoriteChannelEntity>

    @Query("SELECT * FROM favorite_channels ORDER BY profileId ASC, sortOrder ASC, addedEpochSec ASC")
    suspend fun getAllAcrossProfiles(): List<FavoriteChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(fav: FavoriteChannelEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(favs: List<FavoriteChannelEntity>)

    @Query("DELETE FROM favorite_channels WHERE profileId = :profileId AND channelId = :channelId")
    suspend fun deleteById(channelId: String, profileId: String = UserProfileEntity.DEFAULT_ID)

    @Query("DELETE FROM favorite_channels WHERE profileId = :profileId AND channelId IN (:ids)")
    suspend fun deleteByIdsBatch(ids: List<String>, profileId: String = UserProfileEntity.DEFAULT_ID)

    @Transaction
    suspend fun deleteByIds(ids: List<String>, profileId: String = UserProfileEntity.DEFAULT_ID) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(450).forEach { deleteByIdsBatch(it, profileId) }
    }

    @Query("DELETE FROM favorite_channels WHERE channelId IN (:ids)")
    suspend fun deleteByIdsAllProfilesBatch(ids: List<String>)

    @Transaction
    suspend fun deleteByIdsAllProfiles(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(450).forEach { deleteByIdsAllProfilesBatch(it) }
    }

    @Query("DELETE FROM favorite_channels WHERE channelId IN (:ids) AND channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans(ids: List<String>)

    @Query("DELETE FROM favorite_channels WHERE profileId = :profileId")
    suspend fun deleteAll(profileId: String = UserProfileEntity.DEFAULT_ID)

    @Query("DELETE FROM favorite_channels")
    suspend fun deleteAllProfiles()
}

@Dao
interface RecentChannelDao {
    @Query("DELETE FROM recent_channels WHERE channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)")
    suspend fun deleteForSource(sourceId: String)

    @Query("SELECT * FROM recent_channels WHERE profileId = :profileId ORDER BY lastWatchedEpochSec DESC LIMIT :limit")
    fun observeRecents(limit: Int = 30, profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<RecentChannelEntity>>

    @Query("SELECT * FROM recent_channels WHERE profileId = :profileId ORDER BY lastWatchedEpochSec DESC LIMIT :limit")
    suspend fun getRecents(limit: Int = 30, profileId: String = UserProfileEntity.DEFAULT_ID): List<RecentChannelEntity>

    @Query("SELECT * FROM recent_channels ORDER BY lastWatchedEpochSec DESC LIMIT :limit")
    suspend fun getAllAcrossProfiles(limit: Int = 1000): List<RecentChannelEntity>

    @Query("SELECT * FROM recent_channels WHERE channelId IN (:channelIds)")
    suspend fun getByChannelIdsBatch(channelIds: List<String>): List<RecentChannelEntity>

    @Transaction
    suspend fun getByChannelIdsAllProfiles(channelIds: List<String>): List<RecentChannelEntity> {
        if (channelIds.isEmpty()) return emptyList()
        return channelIds.distinct().chunked(450).flatMap { getByChannelIdsBatch(it) }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(recent: RecentChannelEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(recents: List<RecentChannelEntity>)

    @Query("DELETE FROM recent_channels WHERE profileId = :profileId AND channelId IN (:ids)")
    suspend fun deleteByIdsBatch(ids: List<String>, profileId: String = UserProfileEntity.DEFAULT_ID)

    @Transaction
    suspend fun deleteByIds(ids: List<String>, profileId: String = UserProfileEntity.DEFAULT_ID) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(450).forEach { deleteByIdsBatch(it, profileId) }
    }

    @Query("DELETE FROM recent_channels WHERE channelId IN (:ids)")
    suspend fun deleteByIdsAllProfilesBatch(ids: List<String>)

    @Transaction
    suspend fun deleteByIdsAllProfiles(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(450).forEach { deleteByIdsAllProfilesBatch(it) }
    }

    @Query("DELETE FROM recent_channels WHERE channelId IN (:ids) AND channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans(ids: List<String>)

    @Query("DELETE FROM recent_channels WHERE profileId = :profileId")
    suspend fun clearAll(profileId: String = UserProfileEntity.DEFAULT_ID)

    @Query("DELETE FROM recent_channels")
    suspend fun clearAllProfiles()
}

@Dao
interface GroupPrefDao {
    @Query("SELECT * FROM group_prefs ORDER BY sortOrder ASC, groupKey ASC")
    fun observeAll(): Flow<List<GroupPrefEntity>>

    @Query("SELECT * FROM group_prefs ORDER BY sortOrder ASC, groupKey ASC")
    suspend fun getAll(): List<GroupPrefEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(pref: GroupPrefEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(prefs: List<GroupPrefEntity>)

    @Query("DELETE FROM group_prefs")
    suspend fun deleteAll()
}

@Dao
interface ChannelPrefDao {
    @Query("DELETE FROM channel_prefs WHERE channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)")
    suspend fun deleteForSource(sourceId: String)

    @Query("SELECT * FROM channel_prefs")
    fun observeAll(): Flow<List<ChannelPrefEntity>>

    @Query("SELECT * FROM channel_prefs")
    suspend fun getAll(): List<ChannelPrefEntity>

    @Query("SELECT * FROM channel_prefs WHERE channelId = :channelId LIMIT 1")
    suspend fun getById(channelId: String): ChannelPrefEntity?

    @Query("SELECT * FROM channel_prefs WHERE channelId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<ChannelPrefEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(pref: ChannelPrefEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(prefs: List<ChannelPrefEntity>)

    @Query("DELETE FROM channel_prefs WHERE channelId IN (:channelIds)")
    suspend fun deleteByIdsBatch(channelIds: List<String>)

    @Transaction
    suspend fun deleteByIds(channelIds: List<String>) {
        if (channelIds.isEmpty()) return
        channelIds.distinct().chunked(450).forEach { deleteByIdsBatch(it) }
    }

    suspend fun deleteByIdsChunked(ids: List<String>) = deleteByIds(ids)

    @Query("DELETE FROM channel_prefs WHERE channelId IN (:ids) AND channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans(ids: List<String>)

    @Query("DELETE FROM channel_prefs")
    suspend fun deleteAll()
}

@Dao
interface ReminderDao {
    @Query("DELETE FROM reminders WHERE channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)")
    suspend fun deleteForSource(sourceId: String)

    @Query("SELECT * FROM reminders WHERE fired = 0 ORDER BY triggerEpochSec ASC")
    fun observePending(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE fired = 0 ORDER BY triggerEpochSec ASC")
    suspend fun getPending(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE reminderId = :reminderId LIMIT 1")
    suspend fun getById(reminderId: String): ReminderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(reminder: ReminderEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(reminders: List<ReminderEntity>)

    @Query("SELECT * FROM reminders")
    suspend fun getAll(): List<ReminderEntity>

    @Query("UPDATE reminders SET fired = 1 WHERE reminderId = :reminderId")
    suspend fun markFired(reminderId: String)

    @Query("DELETE FROM reminders WHERE reminderId = :reminderId")
    suspend fun deleteById(reminderId: String)

    @Query("DELETE FROM reminders WHERE triggerEpochSec < :cutoffSec")
    suspend fun pruneExpired(cutoffSec: Long)
}

@Dao
interface MyTeamDao {
    @Query("SELECT * FROM my_teams ORDER BY sortOrder ASC, displayName ASC")
    fun observeAll(): Flow<List<MyTeamEntity>>

    @Query("SELECT * FROM my_teams WHERE enabled = 1 ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getEnabled(): List<MyTeamEntity>

    @Query("SELECT * FROM my_teams ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getAll(): List<MyTeamEntity>

    @Query("SELECT teamKey FROM my_teams")
    suspend fun getAllKeys(): List<String>

    @Query("SELECT COUNT(*) FROM my_teams")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(team: MyTeamEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(teams: List<MyTeamEntity>)

    @Query("UPDATE my_teams SET enabled = :enabled WHERE teamKey = :teamKey")
    suspend fun setEnabled(teamKey: String, enabled: Boolean)

    @Query("DELETE FROM my_teams WHERE teamKey = :teamKey")
    suspend fun deleteByKey(teamKey: String)

    @Query("DELETE FROM my_teams")
    suspend fun deleteAll()
}

@Dao
interface PlaybackProgressDao {
    // Server DVR bookmarks are device-local and only surfaced after checking recording access.
    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND itemType != 'dispatcharr_dvr' ORDER BY updatedAtEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 30, profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<PlaybackProgressEntity>>

    // M81: Observe all progress rows for a profile (bounded by 30-day startup prune) for resume lookups beyond the 30-row CW rail.
    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND itemType != 'dispatcharr_dvr' ORDER BY updatedAtEpochMs DESC")
    fun observeAll(profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<PlaybackProgressEntity>>

    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND itemType != 'dispatcharr_dvr' ORDER BY updatedAtEpochMs DESC")
    suspend fun getAll(profileId: String = UserProfileEntity.DEFAULT_ID): List<PlaybackProgressEntity>

    @Query("SELECT * FROM playback_progress WHERE itemType != 'dispatcharr_dvr' ORDER BY updatedAtEpochMs DESC")
    suspend fun getAllAcrossProfiles(): List<PlaybackProgressEntity>

    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND itemType = 'dispatcharr_dvr'")
    fun observeDispatcharr(profileId: String): Flow<List<PlaybackProgressEntity>>

    @Query("DELETE FROM playback_progress WHERE itemType = 'dispatcharr_dvr' AND itemKey = :key")
    suspend fun deleteDispatcharrRecording(key: String)

    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND itemKey = :itemKey LIMIT 1")
    suspend fun getByKey(itemKey: String, profileId: String = UserProfileEntity.DEFAULT_ID): PlaybackProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlaybackProgressEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<PlaybackProgressEntity>)

    @Query("SELECT * FROM playback_progress WHERE channelId IS NOT NULL")
    suspend fun getAllWithChannelId(): List<PlaybackProgressEntity>

    @Query("DELETE FROM playback_progress WHERE profileId = :profileId AND itemKey = :itemKey")
    suspend fun deleteByKey(itemKey: String, profileId: String = UserProfileEntity.DEFAULT_ID)

    @Query("DELETE FROM playback_progress WHERE itemKey = :itemKey")
    suspend fun deleteByKeyAllProfiles(itemKey: String)

    @Query("DELETE FROM playback_progress WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)

    @Query(
        "SELECT * FROM playback_progress WHERE " +
            "(channelId IS NOT NULL AND channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)) OR " +
            "(itemType IN ('replay', 'vod') AND itemId IN (SELECT replayId FROM sports_replays WHERE sourceId = :sourceId)) OR " +
            "(itemType IN ('iptv_vod','vod') AND substr(itemId, 1, instr(itemId, ':') - 1) IN " +
            "('xc_vod','xc_ser','xc_ep','st_vod','st_ep') AND " +
            "instr(substr(itemId, instr(itemId, ':') + 1), :sourceId || ':') = 1)"
    )
    suspend fun progressForSource(sourceId: String): List<PlaybackProgressEntity>

    @Query(
        "DELETE FROM playback_progress WHERE " +
            "(channelId IS NOT NULL AND channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)) OR " +
            "(itemType IN ('replay', 'vod') AND itemId IN (SELECT replayId FROM sports_replays WHERE sourceId = :sourceId)) OR " +
            "(itemType IN ('iptv_vod','vod') AND substr(itemId, 1, instr(itemId, ':') - 1) IN " +
            "('xc_vod','xc_ser','xc_ep','st_vod','st_ep') AND " +
            "instr(substr(itemId, instr(itemId, ':') + 1), :sourceId || ':') = 1)"
    )
    suspend fun deleteForSource(sourceId: String)

    @Query("DELETE FROM playback_progress WHERE updatedAtEpochMs < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long)
}

@Dao
interface MultiViewPresetDao {
    @Query("SELECT * FROM multiview_presets ORDER BY createdAtEpochMs DESC, name ASC")
    fun observeAll(): Flow<List<MultiViewPresetEntity>>

    @Query("SELECT * FROM multiview_presets ORDER BY createdAtEpochMs DESC, name ASC")
    suspend fun getAll(): List<MultiViewPresetEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MultiViewPresetEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<MultiViewPresetEntity>)

    @Query("DELETE FROM multiview_presets WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM multiview_presets")
    suspend fun deleteAll()
}

@Dao
interface ExtraEpgSourceDao {
    @Query("SELECT * FROM extra_epg_sources ORDER BY name ASC, id ASC")
    fun observeAll(): Flow<List<ExtraEpgSourceEntity>>

    @Query("SELECT * FROM extra_epg_sources ORDER BY name ASC, id ASC")
    suspend fun getAll(): List<ExtraEpgSourceEntity>

    @Query("SELECT * FROM extra_epg_sources WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ExtraEpgSourceEntity?

    @Query("SELECT * FROM extra_epg_sources WHERE enabled = 1 ORDER BY name ASC, id ASC")
    suspend fun getEnabled(): List<ExtraEpgSourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ExtraEpgSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ExtraEpgSourceEntity>)

    @Query(
        "UPDATE extra_epg_sources SET etag = :etag, lastSyncEpochSec = :lastSyncEpochSec, " +
            "programCount = :programCount, lastError = :lastError WHERE id = :id"
    )
    suspend fun updateSyncMeta(
        id: String,
        etag: String?,
        lastSyncEpochSec: Long,
        programCount: Int,
        lastError: String?,
    ): Int

    @Query("UPDATE extra_epg_sources SET epgUrl = '' WHERE id = :id AND epgUrl != ''")
    suspend fun clearLegacyUrl(id: String): Int

    @Query("UPDATE extra_epg_sources SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean): Int

    @Query("DELETE FROM extra_epg_sources WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM extra_epg_sources")
    suspend fun deleteAll()
}

@Dao
interface AutoDvrRuleDao {
    @Query("SELECT * FROM auto_dvr_rules ORDER BY createdAtEpochMs DESC, label ASC")
    fun observeAll(): Flow<List<AutoDvrRuleEntity>>

    @Query("SELECT * FROM auto_dvr_rules ORDER BY createdAtEpochMs DESC, label ASC")
    suspend fun getAll(): List<AutoDvrRuleEntity>

    @Query("SELECT * FROM auto_dvr_rules WHERE enabled = 1 ORDER BY createdAtEpochMs DESC, label ASC")
    suspend fun getEnabled(): List<AutoDvrRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AutoDvrRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<AutoDvrRuleEntity>)

    @Query("UPDATE auto_dvr_rules SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query(
        "UPDATE auto_dvr_rules SET label = :label, ruleType = :ruleType, matchQuery = :matchQuery, " +
            "channelId = CASE WHEN :ruleType = 'RECURRING' THEN COALESCE(:channelId, channelId) ELSE :channelId END, " +
            "prePaddingMinutes = :prePaddingMinutes, postPaddingMinutes = :postPaddingMinutes, " +
            "newOnly = COALESCE(:newOnly, newOnly), recurrenceRule = COALESCE(:recurrenceRule, recurrenceRule), " +
            "recurrenceStartMinutes = COALESCE(:recurrenceStartMinutes, recurrenceStartMinutes), " +
            "recurrenceDurationMinutes = COALESCE(:recurrenceDurationMinutes, recurrenceDurationMinutes) " +
            "WHERE id = :id"
    )
    suspend fun updateRule(
        id: String,
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String?,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        newOnly: Boolean? = null,
        recurrenceRule: String? = null,
        recurrenceStartMinutes: Int? = null,
        recurrenceDurationMinutes: Int? = null,
    ): Int

    @Query("DELETE FROM auto_dvr_rules WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM auto_dvr_rules")
    suspend fun deleteAll()
}

@Dao
interface UserProfileDao {
    @Query("SELECT * FROM user_profiles ORDER BY createdAtEpochMs ASC, name ASC")
    fun observeAll(): Flow<List<UserProfileEntity>>

    @Query("SELECT * FROM user_profiles ORDER BY createdAtEpochMs ASC, name ASC")
    suspend fun getAll(): List<UserProfileEntity>

    @Query("SELECT * FROM user_profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): UserProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: UserProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(profiles: List<UserProfileEntity>)

    @Query("DELETE FROM user_profiles WHERE id = :id AND id != 'default'")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM user_profiles")
    suspend fun count(): Int
}

@Dao
interface VodDownloadDao {
    @Query("SELECT * FROM vod_downloads WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC")
    fun observeForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<VodDownloadEntity>>

    @Query("SELECT * FROM vod_downloads ORDER BY updatedAtEpochMs DESC")
    fun observeAll(): Flow<List<VodDownloadEntity>>

    @Query("SELECT * FROM vod_downloads WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC")
    suspend fun getForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): List<VodDownloadEntity>

    @Query("SELECT * FROM vod_downloads ORDER BY updatedAtEpochMs DESC")
    suspend fun getAll(): List<VodDownloadEntity>

    @Query("SELECT * FROM vod_downloads WHERE downloadId = :downloadId LIMIT 1")
    suspend fun getById(downloadId: String): VodDownloadEntity?

    @Query("SELECT * FROM vod_downloads WHERE downloadId = :downloadId COLLATE NOCASE LIMIT 1")
    suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity?

    @Query("SELECT * FROM vod_downloads WHERE profileId = :profileId AND itemKind = :itemKind AND itemId = :itemId ORDER BY updatedAtEpochMs DESC LIMIT 1")
    suspend fun findByItem(
        itemKind: String,
        itemId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
    ): VodDownloadEntity?

    @Query("SELECT * FROM vod_downloads WHERE profileId = :profileId AND itemKind = :itemKind AND itemId = :itemId ORDER BY updatedAtEpochMs DESC")
    suspend fun findAllByItem(
        itemKind: String,
        itemId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
    ): List<VodDownloadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: VodDownloadEntity)

    @Query(
        "UPDATE vod_downloads SET bytesDownloaded = :bytesDownloaded, totalBytes = :totalBytes, " +
            "status = :status, errorDetail = :errorDetail, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE downloadId = :downloadId"
    )
    suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String = "",
        updatedAtEpochMs: Long,
    )

    @Query("DELETE FROM vod_downloads WHERE downloadId = :downloadId")
    suspend fun deleteById(downloadId: String)

    @Query("DELETE FROM vod_downloads WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)
}

@Dao
interface VodMetadataCacheDao {
    @Query("SELECT * FROM vod_metadata_cache WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun getByKey(cacheKey: String): VodMetadataCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: VodMetadataCacheEntity)

    @Query("DELETE FROM vod_metadata_cache WHERE fetchedAtEpochSec < :cutoffSec")
    suspend fun pruneOlderThan(cutoffSec: Long)

    @Query("DELETE FROM vod_metadata_cache")
    suspend fun deleteAll()
}

@Dao
interface PlexOfflineProgressOutboxDao {
    @Query("SELECT * FROM plex_offline_progress_outbox WHERE profileId = :profileId AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' ORDER BY updatedAtEpochMs ASC")
    fun observePendingForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<PlexOfflineProgressOutboxEntity>>

    @Query("SELECT * FROM plex_offline_progress_outbox WHERE syncedAtEpochMs IS NULL AND lastError != 'abandoned' ORDER BY updatedAtEpochMs ASC LIMIT :limit")
    suspend fun getPending(limit: Int = 200): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :plexUserUuid AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "ORDER BY updatedAtEpochMs ASC"
    )
    suspend fun getPendingForServer(serverMachineId: String, plexUserUuid: String): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT plexUserUuid FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "GROUP BY plexUserUuid ORDER BY MIN(updatedAtEpochMs), plexUserUuid"
    )
    suspend fun getPendingOwners(serverMachineId: String): List<String>

    // Limit distinct targets, keeping revisions across profiles together for reconciliation.
    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :plexUserUuid AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "AND ratingKey IN (SELECT ratingKey FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :plexUserUuid AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "AND TRIM(ratingKey) != '' GROUP BY ratingKey ORDER BY MIN(updatedAtEpochMs), ratingKey LIMIT :limit) " +
            "ORDER BY updatedAtEpochMs, ratingKey, profileId"
    )
    suspend fun getPendingOwnerBatch(
        serverMachineId: String,
        plexUserUuid: String,
        limit: Int,
    ): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND (:plexUserUuid = '' OR plexUserUuid = '' OR plexUserUuid = :plexUserUuid) AND syncedAtEpochMs IS NULL AND lastError != 'abandoned')"
    )
    suspend fun hasPendingForDownload(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
    ): Boolean

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "ORDER BY updatedAtEpochMs ASC, ratingKey ASC LIMIT :limit"
    )
    suspend fun getPendingForServerMachine(
        serverMachineId: String,
        limit: Int = 200,
    ): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey LIMIT 1"
    )
    suspend fun getByKey(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
    ): PlexOfflineProgressOutboxEntity?

    @Query(
        "UPDATE plex_offline_progress_outbox SET lastError = 'abandoned' WHERE profileId = :profileId " +
            "AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs = :expectedUpdatedAtEpochMs AND syncedAtEpochMs IS NULL"
    )
    suspend fun abandonIfRevisionMatches(
        profileId: String, plexUserUuid: String, serverMachineId: String, ratingKey: String, expectedUpdatedAtEpochMs: Long,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlexOfflineProgressOutboxEntity)

    @Transaction
    suspend fun queueNewProgress(entity: PlexOfflineProgressOutboxEntity): Boolean {
        val prior = getByKey(entity.profileId, entity.plexUserUuid, entity.serverMachineId, entity.ratingKey)
        val next = maxOf(entity.updatedAtEpochMs, (prior?.updatedAtEpochMs ?: 0L) + 1L)
        return upsertIfNewer(entity.copy(updatedAtEpochMs = next))
    }

    @Transaction
    suspend fun upsertIfNewer(entity: PlexOfflineProgressOutboxEntity): Boolean {
        val existing = getByKey(
            profileId = entity.profileId,
            plexUserUuid = entity.plexUserUuid,
            serverMachineId = entity.serverMachineId,
            ratingKey = entity.ratingKey,
        )
        if (existing != null) {
            if (existing.updatedAtEpochMs > entity.updatedAtEpochMs) {
                return false
            }
            if (existing.updatedAtEpochMs == entity.updatedAtEpochMs && existing.syncedAtEpochMs != null) {
                if (!entity.markedWatched || existing.markedWatched) {
                    return false
                }
            }
        }
        val keepWatched = entity.markedWatched || (existing != null && existing.syncedAtEpochMs == null && existing.lastError != "abandoned" && existing.markedWatched)
        val isStrictlyNewer = existing != null && entity.updatedAtEpochMs > existing.updatedAtEpochMs
        val keepRetries = if (existing != null && existing.syncedAtEpochMs == null && !isStrictlyNewer) existing.retryCount else 0
        upsert(
            entity.copy(
                markedWatched = keepWatched,
                retryCount = keepRetries,
            ),
        )
        return true
    }

    @Query(
        "UPDATE plex_offline_progress_outbox SET syncedAtEpochMs = :syncedAtEpochMs, lastError = '' " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey"
    )
    suspend fun markSynced(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        syncedAtEpochMs: Long,
    )

    @Query(
        "UPDATE plex_offline_progress_outbox SET syncedAtEpochMs = :syncedAtEpochMs, lastError = '' " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs"
    )
    suspend fun markSyncedIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        syncedAtEpochMs: Long,
    ): Int

    @Query(
        "UPDATE plex_offline_progress_outbox SET retryCount = retryCount + 1, lastError = :lastError " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey"
    )
    suspend fun recordAttemptFailure(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        lastError: String,
    )

    @Query(
        "UPDATE plex_offline_progress_outbox SET retryCount = retryCount + 1, lastError = :lastError " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs"
    )
    suspend fun recordAttemptFailureIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        lastError: String,
    ): Int

    @Query(
        "SELECT EXISTS(SELECT 1 FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey AND syncedAtEpochMs IS NOT NULL)"
    )
    suspend fun isSynced(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
    ): Boolean

    @Query("DELETE FROM plex_offline_progress_outbox WHERE syncedAtEpochMs IS NOT NULL AND syncedAtEpochMs < :cutoffEpochMs")
    suspend fun pruneSyncedOlderThan(cutoffEpochMs: Long)

    @Query("DELETE FROM plex_offline_progress_outbox WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)
}

@Dao
interface PlexDownloadRuleDao {
    @Query("SELECT * FROM plex_download_rules WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC, seriesTitle ASC")
    fun observeForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): Flow<List<PlexDownloadRuleEntity>>

    @Query("SELECT * FROM plex_download_rules WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC, seriesTitle ASC")
    suspend fun getForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): List<PlexDownloadRuleEntity>

    @Query("SELECT * FROM plex_download_rules WHERE enabled = 1 ORDER BY updatedAtEpochMs DESC")
    suspend fun getEnabled(): List<PlexDownloadRuleEntity>

    @Query(
        "SELECT * FROM plex_download_rules WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND seriesRatingKey = :seriesRatingKey LIMIT 1"
    )
    suspend fun getByKey(
        profileId: String,
        serverMachineId: String,
        seriesRatingKey: String,
    ): PlexDownloadRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: PlexDownloadRuleEntity)

    @Query(
        "UPDATE plex_download_rules SET enabled = :enabled, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND seriesRatingKey = :seriesRatingKey"
    )
    suspend fun setEnabled(
        profileId: String,
        serverMachineId: String,
        seriesRatingKey: String,
        enabled: Boolean,
        updatedAtEpochMs: Long,
    )

    @Query(
        "DELETE FROM plex_download_rules WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND seriesRatingKey = :seriesRatingKey"
    )
    suspend fun deleteByKey(
        profileId: String,
        serverMachineId: String,
        seriesRatingKey: String,
    )

    @Query("DELETE FROM plex_download_rules WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)
}

private const val EXTRA_EPG_FALLBACK_PRIORITY = 100_000

internal fun visibleEpgProgramRankComparator(
    nowEpochSec: Long,
    priorityBySourceId: Map<String, Int>,
): Comparator<EpgProgramEntity> = Comparator { a, b ->
    fun rankTier(p: EpgProgramEntity): Int = when {
        p.startEpochSec <= nowEpochSec && p.endEpochSec > nowEpochSec -> 0
        p.startEpochSec > nowEpochSec -> 1
        else -> 2
    }
    val tierCmp = rankTier(a).compareTo(rankTier(b))
    if (tierCmp != 0) return@Comparator tierCmp

    val aUpcoming = if (a.startEpochSec > nowEpochSec) a.startEpochSec else 0L
    val bUpcoming = if (b.startEpochSec > nowEpochSec) b.startEpochSec else 0L
    val upcomingCmp = aUpcoming.compareTo(bUpcoming)
    if (upcomingCmp != 0) return@Comparator upcomingCmp

    val aPast = if (a.endEpochSec <= nowEpochSec) a.startEpochSec else 0L
    val bPast = if (b.endEpochSec <= nowEpochSec) b.startEpochSec else 0L
    val pastCmp = bPast.compareTo(aPast)
    if (pastCmp != 0) return@Comparator pastCmp

    val aPriority = priorityBySourceId[a.sourceId] ?: EXTRA_EPG_FALLBACK_PRIORITY
    val bPriority = priorityBySourceId[b.sourceId] ?: EXTRA_EPG_FALLBACK_PRIORITY
    val prioCmp = aPriority.compareTo(bPriority)
    if (prioCmp != 0) return@Comparator prioCmp

    val startCmp = a.startEpochSec.compareTo(b.startEpochSec)
    if (startCmp != 0) return@Comparator startCmp

    a.id.compareTo(b.id)
}
