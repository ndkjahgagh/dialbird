package com.dialbird.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.flow.Flow
import okio.IOException

private const val MAX_EPG_CHANNEL_SEARCH_TOKENS = 8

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

    /** A5: Update user-editable metadata without clobbering sync timestamps, counts, or HTTP validators. */
    @Query(
        "UPDATE playlist_sources SET name = :name, priority = :priority, epgOffsetMinutes = :epgOffsetMinutes, " +
            "manualExpiryEpochSec = :manualExpiryEpochSec, maxConnections = :maxConnections WHERE id = :id"
    )
    suspend fun updateSourceMetadata(
        id: String,
        name: String,
        priority: Int,
        epgOffsetMinutes: Int,
        manualExpiryEpochSec: Long?,
        maxConnections: Int,
    ): Int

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

    @Query(
        "UPDATE playlist_sources SET lastSyncReadCount = :readCount, lastSyncChannelCount = :channelCount, " +
            "lineupDigest = :lineupDigest, rawLineupDigest = :rawLineupDigest WHERE id = :id"
    )
    suspend fun saveLineup(
        id: String,
        readCount: Int,
        channelCount: Int,
        lineupDigest: String,
        rawLineupDigest: String = "",
    )

    @Query("UPDATE playlist_sources SET rawLineupDigest = :rawLineupDigest WHERE id = :id")
    suspend fun updateRawLineupDigest(id: String, rawLineupDigest: String)

    @Query("UPDATE playlist_sources SET lineupDigest = '', rawLineupDigest = '' WHERE id = :id")
    suspend fun clearLineupDigest(id: String)

    /** A6: Update only the deduplicated visible channel count without touching metadata or validators. */
    @Query("UPDATE playlist_sources SET lastSyncChannelCount = :channelCount WHERE id = :id")
    suspend fun updateChannelCount(id: String, channelCount: Int)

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

data class StoredPrefixRow(val channelId: String, val visibility: String, val bucket: String)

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
    /** A7: Owning channel ID so customEpgTvgId mappings carry catch-up retention days. */
    val channelId: String = "",
)

data class SourceCountRow(val sourceId: String, val count: Int)

data class ProgramOffsetSampleRow(
    val sourceId: String,
    val tvgIdLower: String,
    val title: String,
    val startEpochSec: Long,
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

data class ChannelRowPage(
    val pageKey: Long,
    @androidx.room.Embedded val channel: ChannelEntity,
)

data class RecordingChannelRow(
    val pageKey: Long,
    val sourcePriority: Int,
    val sortOrder: Int,
    val channelId: String,
    val sourceId: String,
    val canonicalKey: String,
    val title: String,
    val rawGroup: String,
    val bucket: String,
    val tvgName: String,
    val callSign: String,
)

private const val RECORDING_CHANNELS =
    "SELECT c.rowid AS pageKey, s.priority AS sourcePriority, c.sortOrder, " +
        "c.channelId, c.sourceId, c.canonicalKey, c.title, c.rawGroup, c.bucket, c.tvgName, c.callSign " +
        "FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
        "WHERE s.enabled = 1 AND c.rowid > :after "

data class LineupImpactRow(
    val channelId: String,
    val title: String,
    val rawGroup: String,
    val bucket: String,
    val tvgIdLower: String,
    val callSign: String,
)

private const val CHANNEL_COLUMNS =
    "channelId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
        "channelNumber, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, " +
        "fpsTier, heightPx, hasCatchup, catchupType, catchupDays, catchupSource, streamUserAgent, " +
        "streamReferer, normBlob, paddedBlob, sortOrder, drmScheme, drmLicenseRef, tvgShiftMinutes, " +
        "catchupCorrectionMinutes, streamHeadersRef, isAdult, catchupDisabled"

@Dao
interface ChannelDao {
    @Query(
        "SELECT channelId FROM favorite_channels UNION SELECT channelId FROM recent_channels " +
            "UNION SELECT channelId FROM channel_prefs"
    )
    suspend fun savedChannelIds(): List<String>

    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId AND visibility = 'visible'")
    suspend fun countVisibleForSource(sourceId: String): Int

    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId AND visibility = 'standby'")
    suspend fun countStandbyForSource(sourceId: String): Int

    /** A6: Visible channel counts grouped per enabled source in one pass. */
    @Query(
        "SELECT c.sourceId AS sourceId, COUNT(*) AS count FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' GROUP BY c.sourceId"
    )
    suspend fun countVisibleGroupedBySource(): List<SourceCountRow>

    /** A6: Count of visible channels in [sourceId] that have at least one programme from any enabled feed or extra guide. */
    @Query(
        "SELECT COUNT(*) FROM channels c " +
            "LEFT JOIN channel_prefs p ON c.channelId = p.channelId " +
            "WHERE c.sourceId = :sourceId AND c.visibility = 'visible' " +
            "AND COALESCE(NULLIF(LOWER(TRIM(p.customEpgTvgId)), ''), c.tvgIdLower) != '' " +
            "AND EXISTS (" +
            "SELECT 1 FROM epg_programs e " +
            "WHERE e.tvgIdLower = COALESCE(NULLIF(LOWER(TRIM(p.customEpgTvgId)), ''), c.tvgIdLower) " +
            "AND (e.sourceId IN (SELECT id FROM playlist_sources WHERE enabled = 1) " +
            "OR e.sourceId IN (SELECT id FROM extra_epg_sources WHERE enabled = 1))" +
            ")"
    )
    suspend fun countVisibleChannelsWithGuideForSource(sourceId: String): Int

    @Query("DELETE FROM channels_staging WHERE sourceId = :sourceId AND visibility = 'import_fallback'")
    suspend fun discardStagingFallback(sourceId: String): Int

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

    @Query("UPDATE channels_staging SET visibility = 'visible', bucket = rawGroup WHERE sourceId = :sourceId AND visibility IN ('import_fallback', 'hidden_pool')")
    suspend fun restoreStagingFallbackAndHiddenPool(sourceId: String): Int

    @Query("SELECT channelId, streamRef, tvgId, title, rawGroup FROM channels WHERE sourceId = :sourceId")
    suspend fun storedIdentities(sourceId: String): List<StoredStreamIdentity>

    /** Stored rows whose parser order index falls within the matched raw-lineup prefix `[0..maxOrderIdx]`. */
    @Query("SELECT channelId, visibility, bucket FROM channels WHERE sourceId = :sourceId AND :maxOrderIdx < 999999 AND (sortOrder % 1000000) <= :maxOrderIdx")
    suspend fun getStoredPrefixForFastPath(sourceId: String, maxOrderIdx: Int): List<StoredPrefixRow>

    /** True if any stored row saturated `SmartChannelMapper.MAX_SORT_ORDER_INDEX`, disabling raw prefix adoption. */
    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE sourceId = :sourceId AND (sortOrder % 1000000) >= 999999)")
    suspend fun hasSaturatedSortOrder(sourceId: String): Boolean

    /** [StoredStreamIdentity.tvgId] holds the lower-case guide ID, which is private to the channel when it has none. */
    @Query("SELECT channelId, streamRef, tvgIdLower AS tvgId, title, rawGroup FROM channels_staging WHERE sourceId = :stagingSourceId")
    suspend fun stagedIdentities(stagingSourceId: String): List<StoredStreamIdentity>

    @Query("SELECT channelId, streamRef, tvgId, title, rawGroup FROM channels WHERE sourceId = :sourceId AND channelId > :after ORDER BY channelId LIMIT 256")
    suspend fun syncIdentityPage(sourceId: String, after: String): List<StoredStreamIdentity>

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE sourceId = :sourceId AND streamRef NOT LIKE 'gdt-sealed:1:%' AND streamRef NOT LIKE 'gdt-sealed:2:%')")
    suspend fun needsStreamProtection(sourceId: String): Boolean

    @Query("SELECT streamRef FROM channels WHERE sourceId = :sourceId AND (streamRef LIKE 'gdt-sealed:1:%' OR streamRef LIKE 'gdt-sealed:2:%') LIMIT 1")
    suspend fun sampleSealedStreamRef(sourceId: String): String?

    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId")
    suspend fun countForSource(sourceId: String): Int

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
        "c.catchupCorrectionMinutes, c.streamHeadersRef, c.isAdult, c.catchupDisabled " +
        "FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
        "WHERE s.enabled = 1 AND c.rowid > :after ORDER BY c.rowid LIMIT :limit"
    )
    suspend fun readCatalogPage(after: Long, limit: Int): List<CatalogPageRow>


    @Query(
        "SELECT c.channelId, c.sourceId, c.canonicalKey, c.visibility, c.bucket, c.fpsTier, c.heightPx, c.channelNumber, c.title " +
            "FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility IN ('visible', 'standby') AND c.canonicalKey != '' AND c.bucket != 'Live Events' " +
            "ORDER BY s.priority ASC, c.sortOrder ASC"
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

    @Query(RECORDING_CHANNELS + "AND c.tvgIdLower = :tvgIdLower ORDER BY c.rowid LIMIT 256")
    suspend fun recordingTvgPage(tvgIdLower: String, after: Long): List<RecordingChannelRow>

    @Query(RECORDING_CHANNELS + "ORDER BY c.rowid LIMIT 256")
    suspend fun recordingChannelPage(after: Long): List<RecordingChannelRow>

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

    @Query("SELECT channelId FROM channels WHERE channelId IN (:ids)")
    suspend fun installedIdsInBatch(ids: List<String>): List<String>

    /** Indexed pages. Never read stream URLs, headers or artwork into a refresh review. */
    @Query("SELECT c.channelId, c.title, c.rawGroup, c.bucket, c.callSign, " +
        "COALESCE(NULLIF(LOWER(TRIM(p.customEpgTvgId)), ''), c.tvgIdLower) AS tvgIdLower " +
        "FROM channels c LEFT JOIN channel_prefs p ON p.channelId = c.channelId " +
        "WHERE c.sourceId = :sourceId AND c.channelId > :after ORDER BY c.channelId LIMIT 512")
    suspend fun lineupImpactPage(sourceId: String, after: String): List<LineupImpactRow>

    @Query(
        "SELECT COUNT(*) FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible'"
    )
    suspend fun countVisibleChannels(): Int

    @Query("SELECT * FROM channels WHERE sourceId = :sourceId")
    suspend fun getBySource(sourceId: String): List<ChannelEntity>

    @Query("SELECT c.rowid AS pageKey, c.* FROM channels c WHERE c.sourceId = :sourceId AND c.rowid > :after ORDER BY c.rowid ASC LIMIT :limit")
    suspend fun getSourceChannelsPage(sourceId: String, after: Long, limit: Int): List<ChannelRowPage>

    @Query("SELECT c.rowid AS pageKey, c.* FROM channels c WHERE c.sourceId = :sourceId AND c.bucket IN (:buckets) AND c.rowid > :after ORDER BY c.rowid LIMIT 512")
    suspend fun getMarketPage(sourceId: String, buckets: List<String>, after: Long): List<ChannelRowPage>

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
            "CASE WHEN c.tvgIdLower LIKE 'dialbird-name:%' THEN c.tvgId ELSE '' END AS sourceLocalId, c.channelId FROM channels c " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id WHERE s.enabled = 1"
    )
    suspend fun getEnabledGuideAliasRows(): List<ChannelGuideAliasRow>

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
        "INSERT OR REPLACE INTO channels (sourceId, visibility, $CHANNEL_COLUMNS) SELECT :liveSourceId, visibility, $CHANNEL_COLUMNS " +
            "FROM channels_staging WHERE sourceId = :stagingSourceId"
    )
    suspend fun copyStagingChannelsToLive(stagingSourceId: String, liveSourceId: String)

    /** Deduplication across sources sets visible rows to standby later on. They are staged as they were read. */
    @Query(
        "INSERT INTO channels_staging (sourceId, visibility, $CHANNEL_COLUMNS) SELECT :stagingSourceId, " +
            "CASE visibility WHEN 'standby' THEN 'visible' ELSE visibility END, $CHANNEL_COLUMNS " +
            "FROM channels WHERE sourceId = :liveSourceId AND channelId IN (:ids)"
    )
    suspend fun stageStoredChannels(stagingSourceId: String, liveSourceId: String, ids: List<String>)

    @Transaction
    suspend fun commitStagingChannels(stagingSourceId: String, liveSourceId: String) {
        deleteBySource(liveSourceId)
        if (countStagingForSource(stagingSourceId) > 0) {
            copyStagingChannelsToLive(stagingSourceId, liveSourceId)
            deleteStagingBySource(stagingSourceId)
        }
    }

    @Query("UPDATE channels SET visibility = :visibility WHERE channelId IN (:ids)")
    suspend fun updateVisibilityForIdsChunk(visibility: String, ids: List<String>)

    /** A8: Recomputed identity columns only, keeping visibility/custom/bookmark state intact. */
    @Query(
        "UPDATE channels SET callSign = :callSign, network = :network, canonicalKey = :canonicalKey, " +
            "secondaryNetworkKey = :secondaryNetworkKey WHERE channelId = :channelId"
    )
    suspend fun updateChannelIdentity(
        channelId: String,
        callSign: String,
        network: String,
        canonicalKey: String,
        secondaryNetworkKey: String,
    )

    /** A8: Update only non-FTS canonical key columns so SQLite skips channels_fts triggers. */
    @Query("UPDATE channels SET canonicalKey = :canonicalKey, secondaryNetworkKey = :secondaryNetworkKey WHERE channelId = :channelId")
    suspend fun updateChannelKeysOnly(
        channelId: String,
        canonicalKey: String,
        secondaryNetworkKey: String,
    )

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

/** Changes whenever a guide row of the source is added or removed: row ids are never reused. */
data class GuideStamp(val rowCount: Int, val lastId: Long)

data class StagedFeedBounds(val feedKey: Long, val minStart: Long, val maxEnd: Long)

data class GuideSlot(val id: Long, val feedKey: Long, val startEpochSec: Long, val endEpochSec: Long)

/** Minimal projection for pre-commit EPG breadth & station-hour coverage checks (T01). */
data class EpgProgramCoverageRow(
    val tvgIdLower: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
)

/** Minimal projection for schedule-depth, single-block, and inferred-end diagnostics (Live Dispatcharr). */
data class EpgProgramDepthRow(
    val tvgIdLower: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val isEndTimeInferred: Boolean,
)

/** Live rows of one feed that its new body repeats: one bit for each row ID, and the time they span. */
class UnchangedRows {
    private val blocks = HashMap<Long, LongArray>()
    var count = 0
        private set
    var minStart = Long.MAX_VALUE
        private set
    var maxEnd = Long.MIN_VALUE
        private set

    private fun word(id: Long) = (id shr 6).toInt() and 63

    operator fun contains(id: Long): Boolean = blocks[id shr 12]?.let { it[word(id)] and (1L shl id.toInt()) != 0L } == true

    fun add(id: Long, start: Long, end: Long) {
        if (id !in this) count++
        val block = blocks.getOrPut(id shr 12) { LongArray(64) }
        block[word(id)] = block[word(id)] or (1L shl id.toInt())
        minStart = minOf(minStart, start)
        maxEnd = maxOf(maxEnd, end)
    }
}

@Dao
interface EpgProgramDao {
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
    ): List<EpgProgramEntity> = readWindowChunks(tvgIdsLower) { getProgramsForTvgsInWindowChunk(it, windowStartSec, windowEndSec) }

    suspend fun readWindowChunks(
        tvgIdsLower: List<String>,
        load: suspend (List<String>) -> List<EpgProgramEntity>,
    ): List<EpgProgramEntity> {
        val chunks = tvgIdsLower.distinct().chunked(900)
        return if (chunks.size <= 1) chunks.flatMap { load(it) } else mergeWindowChunks(chunks, load)
    }

    @Transaction
    suspend fun mergeWindowChunks(
        chunks: List<List<String>>,
        load: suspend (List<String>) -> List<EpgProgramEntity>,
    ): List<EpgProgramEntity> {
        val priorityBySourceId = getPlaylistSourcesForRanking().associate { it.id to it.priority }
        return chunks.flatMap { load(it) }.sortedWith(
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
            "e.contentRating, e.isPreviouslyShown, e.isPremiere, '' AS originalAirDate, e.isEndTimeInferred " +
            "FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN (:tvgIdsLower) " +
            "AND e.endEpochSec > :windowStartSec AND e.startEpochSec < :windowEndSec"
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
        return distinct.chunked(900).flatMap { getSlimProgramsForTvgsInWindowChunk(it, windowStartSec, windowEndSec) }
    }

    @Query(
        "SELECT e.id, e.sourceId, e.tvgIdLower, e.startEpochSec, e.endEpochSec, e.title, e.subtitle, " +
            "e.description, e.category, e.isLive, e.isNew, '' AS iconUrl, e.normBlob, " +
            "e.isSpecificMatchup, e.feedKey, e.catchupId, " +
            "e.contentRating, e.isPreviouslyShown, e.isPremiere, '' AS originalAirDate, e.isEndTimeInferred " +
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
    ): List<EpgProgramEntity> = readWindowChunks(tvgIdsLower) { ids ->
        getSportsMatchProgramsForTvgsInWindowChunk(ids, windowStartSec, windowEndSec).map { p ->
            p.copy(
                description = "",
                normBlob = p.normBlob.ifEmpty { SmartChannelMapper.normalizeSearchBlob("${p.title} ${p.subtitle} ${p.description}") },
            )
        }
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

    @Query("SELECT * FROM playlist_sources")
    suspend fun getPlaylistSourcesForRanking(): List<PlaylistSourceEntity>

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
    suspend fun searchEpgSubstring(
        query: String,
        limit: Int = 80,
    ): List<EpgChannelOption>

    @Query(
        "SELECT e.tvgIdLower AS tvgId, COALESCE(MIN(e.title), '') AS sampleTitle FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower != '' AND " +
            "e.tvgIdLower LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\\', '\\\\'), '%', '\\%'), '_', '\\_') || '%' ESCAPE '\\' " +
            "GROUP BY e.tvgIdLower ORDER BY e.tvgIdLower ASC LIMIT :limit"
    )
    suspend fun searchEpgTvgIdSubstring(
        query: String,
        limit: Int = 80,
    ): List<EpgChannelOption>

    @Query(
        "SELECT e.tvgIdLower AS tvgId, COALESCE(MIN(e.title), '') AS sampleTitle FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower != '' AND e.tvgIdLower = :query " +
            "GROUP BY e.tvgIdLower"
    )
    suspend fun exactEpgChannel(query: String): List<EpgChannelOption>

    @Query(
        "SELECT e.tvgIdLower AS tvgId, COALESCE(MIN(e.title), '') AS sampleTitle FROM epg_programs e " +
            "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
            "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
            "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower != '' AND e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH :expression) " +
            "GROUP BY e.tvgIdLower ORDER BY e.tvgIdLower LIMIT :limit"
    )
    suspend fun searchEpgTitleTokens(expression: String, limit: Int): List<EpgChannelOption>

    suspend fun searchDistinctEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> {
        val boundedLimit = limit.coerceAtLeast(0)
        if (boundedLimit == 0) return emptyList()
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) {
            return searchEpgSubstring("", boundedLimit)
        }
        val merged = LinkedHashMap<String, EpgChannelOption>(minOf(boundedLimit, 32))
        fun addAllBounded(items: List<EpgChannelOption>) {
            for (item in items) {
                if (merged.size >= boundedLimit) return
                if (item.tvgId !in merged) merged[item.tvgId] = item
            }
        }
        addAllBounded(exactEpgChannel(normalized))
        if (merged.size < boundedLimit) {
            addAllBounded(searchEpgTvgIdSubstring(normalized, boundedLimit))
        }
        // Use Kotlin/Native-safe UnicodeTextUtils.splitAlnum (avoids \p{L}\p{N} Regex crash on Native and per-call regex allocation).
        val tokens = UnicodeTextUtils.splitAlnum(normalized).distinct().take(MAX_EPG_CHANNEL_SEARCH_TOKENS)
        if (tokens.isNotEmpty() && merged.size < boundedLimit) {
            val expression = tokens.joinToString(" ") { "title:$it*" }
            addAllBounded(searchEpgTitleTokens(expression, boundedLimit))
        }
        if (merged.isEmpty() || (tokens.isEmpty() && merged.size < boundedLimit)) {
            addAllBounded(searchEpgSubstring(normalized, boundedLimit))
        }
        return merged.values.toList()
    }

    @Query("SELECT COUNT(*) FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun countForSource(sourceId: String): Int

    @Query("SELECT MAX(MIN(endEpochSec, startEpochSec + 86400)) FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun maxEndEpochSecForSource(sourceId: String): Long?

    @Query("SELECT COUNT(*) FROM epg_programs_staging WHERE sourceId = :sourceId")
    suspend fun countStagingForSource(sourceId: String): Int

    /** T01 pre-commit coverage queries for live and staged EPG feeds. */
    @Query("SELECT COUNT(*) FROM epg_programs WHERE sourceId = :sourceId AND feedKey = :feedKey")
    suspend fun countLiveProgramsForFeed(sourceId: String, feedKey: Long): Int

    @Query(
        "SELECT COUNT(DISTINCT tvgIdLower) FROM epg_programs " +
            "WHERE sourceId = :sourceId AND feedKey = :feedKey AND endEpochSec > :windowStartSec AND startEpochSec < :windowEndSec"
    )
    suspend fun countDistinctLiveChannelsForFeed(
        sourceId: String,
        feedKey: Long,
        windowStartSec: Long = 0L,
        windowEndSec: Long = Long.MAX_VALUE,
    ): Int

    @Query(
        "SELECT tvgIdLower, startEpochSec, endEpochSec FROM epg_programs " +
            "WHERE sourceId = :sourceId AND feedKey = :feedKey AND endEpochSec > :windowStartSec AND startEpochSec < :windowEndSec"
    )
    suspend fun listLiveWindowForFeed(
        sourceId: String,
        feedKey: Long,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramCoverageRow>

    @Query(
        "SELECT tvgIdLower, startEpochSec, endEpochSec FROM epg_programs " +
            "WHERE sourceId = :sourceId AND endEpochSec > :windowStartSec AND startEpochSec < :windowEndSec"
    )
    suspend fun listLiveWindowForSource(
        sourceId: String,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramCoverageRow>

    @Query(
        "SELECT tvgIdLower, startEpochSec, endEpochSec, isEndTimeInferred FROM epg_programs " +
            "WHERE sourceId = :sourceId AND endEpochSec > :windowStartSec AND startEpochSec < :windowEndSec"
    )
    suspend fun listLiveDepthRowsForSource(
        sourceId: String,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramDepthRow>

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

    @Query("SELECT COUNT(*) AS rowCount, COALESCE(MAX(id), 0) AS lastId FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun guideStamp(sourceId: String): GuideStamp

    /** Staged rows, and the live rows from [minStart] on or expired, leaving out feeds in [untouchedFeedKeys]. */
    @Query("""
        SELECT (SELECT COUNT(*) FROM epg_programs_staging WHERE sourceId = :stagingSourceId) + COUNT(*)
        FROM epg_programs WHERE sourceId = :liveSourceId AND feedKey NOT IN (:untouchedFeedKeys)
          AND (endEpochSec <= :winStart OR endEpochSec > MIN(:minStart, COALESCE(
              (SELECT MIN(startEpochSec) FROM epg_programs_staging WHERE sourceId = :stagingSourceId), :minStart)))
    """)
    suspend fun countRowsInCommit(
        stagingSourceId: String,
        liveSourceId: String,
        minStart: Long,
        winStart: Long,
        untouchedFeedKeys: List<Long>,
    ): Int

    @Query("""
        SELECT id, feedKey, startEpochSec, endEpochSec FROM epg_programs
        WHERE sourceId = :sourceId AND (feedKey, startEpochSec, endEpochSec, id) > (:feedKey, :start, :end, :id)
        ORDER BY feedKey, startEpochSec, endEpochSec, id LIMIT 5000
    """)
    suspend fun guideSlotsAfter(sourceId: String, feedKey: Long, start: Long, end: Long, id: Long): List<GuideSlot>

    @Query("DELETE FROM epg_programs WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    /** Removes the live rows that are not [unchanged] and that [replaced] accepts. */
    private suspend fun removeReplaced(
        liveSourceId: String,
        unchanged: Map<Long, UnchangedRows>,
        replaced: (GuideSlot) -> Boolean,
    ) {
        var last: GuideSlot? = GuideSlot(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE)
        var found = 0
        while (last != null) {
            val page = guideSlotsAfter(liveSourceId, last.feedKey, last.startEpochSec, last.endEpochSec, last.id)
            val (kept, others) = page.partition { unchanged[it.feedKey]?.contains(it.id) == true }
            found += kept.size
            others.filter(replaced).map { it.id }.chunked(900).forEach { deleteByIds(it) }
            last = page.lastOrNull()
        }
        if (found != unchanged.values.sumOf { it.count }) throw IOException("The guide changed during its refresh")
    }

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM epg_programs_staging WHERE sourceId = :sourceId")
    suspend fun deleteStagingBySource(sourceId: String)

    @Query("UPDATE epg_programs_staging SET sourceId = :targetStagingId WHERE sourceId = :feedStagingId")
    suspend fun promoteStagingFeed(feedStagingId: String, targetStagingId: String)

    @Query(
        "INSERT INTO epg_programs (" +
            "sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
            "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId, " +
            "contentRating, isPreviouslyShown, isPremiere, originalAirDate, isEndTimeInferred" +
            ") SELECT " +
            ":liveSourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
            "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId, " +
            "contentRating, isPreviouslyShown, isPremiere, originalAirDate, isEndTimeInferred " +
            "FROM epg_programs_staging WHERE sourceId = :stagingSourceId"
    )
    suspend fun copyStagingProgramsToLive(stagingSourceId: String, liveSourceId: String)

    // The first configured successful feed owns a competing slot. A later feed can fill its gaps.
    @Query("""
        DELETE FROM epg_programs_staging WHERE sourceId = :feedStagingId AND EXISTS (
            SELECT 1 FROM epg_programs_staging AS earlier INDEXED BY index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec
            WHERE earlier.sourceId = :stagingId AND earlier.tvgIdLower = epg_programs_staging.tvgIdLower
              AND earlier.startEpochSec < epg_programs_staging.endEpochSec AND earlier.endEpochSec > epg_programs_staging.startEpochSec
        )
    """)
    suspend fun removeLowerPriorityStagedListings(feedStagingId: String, stagingId: String)

    @Query(
        "SELECT feedKey, MIN(startEpochSec) AS minStart, MAX(endEpochSec) AS maxEnd " +
            "FROM epg_programs_staging " +
            "WHERE sourceId = :stagingSourceId AND feedKey IN (:refreshedBodyKeys) " +
            "GROUP BY feedKey"
    )
    suspend fun getStagedFeedBounds(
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
        DELETE FROM epg_programs_staging WHERE sourceId = :stagingSourceId AND feedKey = :feedKey AND (EXISTS (
            SELECT 1 FROM epg_programs AS liveHigher INDEXED BY index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId
            WHERE liveHigher.sourceId = :liveSourceId
              AND liveHigher.feedKey IN (:higherPriorityKeys)
              AND liveHigher.tvgIdLower = epg_programs_staging.tvgIdLower
              AND liveHigher.startEpochSec < epg_programs_staging.endEpochSec
              AND liveHigher.endEpochSec > epg_programs_staging.startEpochSec
        ) OR EXISTS (
            SELECT 1 FROM epg_programs_staging AS higher INDEXED BY index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec
            WHERE higher.sourceId = :stagingSourceId
              AND higher.feedKey IN (:higherPriorityKeys)
              AND higher.tvgIdLower = epg_programs_staging.tvgIdLower
              AND higher.startEpochSec < epg_programs_staging.endEpochSec
              AND higher.endEpochSec > epg_programs_staging.startEpochSec
        ))
    """)
    suspend fun pruneLowerPriorityStaged(
        stagingSourceId: String,
        feedKey: Long,
        liveSourceId: String,
        higherPriorityKeys: List<Long>,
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
    suspend fun removeLowerPriorityLiveSupersededByStaged(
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

    /** The staged and [unchanged] rows become the whole guide of [liveSourceId]. */
    @Transaction
    suspend fun commitStagingPrograms(
        stagingSourceId: String,
        liveSourceId: String,
        unchanged: Map<Long, UnchangedRows> = emptyMap(),
    ) {
        if (unchanged.values.none { it.count > 0 }) {
            deleteBySource(liveSourceId)
        } else {
            removeReplaced(liveSourceId, unchanged) { true }
        }
        copyStagingProgramsToLive(stagingSourceId, liveSourceId)
        deleteStagingBySource(stagingSourceId)
    }

    /** [refreshedBodyKeys] lists the feeds that returned a new body. Rows of every other configured feed are kept. */
    @Transaction
    suspend fun commitStagingProgramsPreservingUnrefreshed(
        stagingSourceId: String,
        liveSourceId: String,
        winStart: Long,
        winEnd: Long,
        configuredKeys: List<Long>,
        partialRefresh: Boolean,
        refreshedBodyKeys: List<Long>,
        unchanged: Map<Long, UnchangedRows> = emptyMap(),
    ): Int {
        require(configuredKeys.isNotEmpty())
        // Inside the span a new body covers, it replaces that feed's rows, so cancelled programmes disappear.
        val spans = getStagedFeedBounds(stagingSourceId, refreshedBodyKeys).associateBy { it.feedKey }
        removeReplaced(liveSourceId, unchanged) { row ->
            val staged = spans[row.feedKey]
            val same = unchanged[row.feedKey]
            row.startEpochSec < maxOf(staged?.maxEnd ?: Long.MIN_VALUE, same?.maxEnd ?: Long.MIN_VALUE) &&
                row.endEpochSec > minOf(staged?.minStart ?: Long.MAX_VALUE, same?.minStart ?: Long.MAX_VALUE)
        }
        removeExpiredUnconfiguredAndLegacyLivePrograms(
            liveSourceId = liveSourceId,
            winStart = winStart,
            winEnd = winEnd,
            configuredKeys = configuredKeys,
            deleteAllLegacy = !partialRefresh,
        )
        // Resolve overlaps between feeds in configured order, highest priority first, so that a row which loses its
        // own slot is gone before the feeds below it are compared.
        for ((idx, feedKey) in configuredKeys.withIndex()) {
            if (feedKey !in refreshedBodyKeys) continue
            if (idx > 0) {
                pruneLowerPriorityStaged(stagingSourceId, feedKey, liveSourceId, configuredKeys.subList(0, idx))
            }
            val lowerKeys = if (partialRefresh) configuredKeys.drop(idx + 1) + 0L else configuredKeys.drop(idx + 1)
            if (lowerKeys.isNotEmpty()) {
                removeLowerPriorityLiveSupersededByStaged(
                    liveSourceId, lowerKeys, stagingSourceId, feedKey,
                )
            }
        }
        copyStagingProgramsToLive(stagingSourceId, liveSourceId)
        deleteStagingBySource(stagingSourceId)
        return countForSource(liveSourceId)
    }

    @Query(
        "DELETE FROM epg_programs WHERE id IN (" +
            "SELECT id FROM epg_programs WHERE endEpochSec < :cutoffSec LIMIT :batchSize" +
            ")"
    )
    suspend fun pruneExpiredChunk(cutoffSec: Long, batchSize: Int = 2000): Int

    /** A3: Distinct guide IDs with programmes ending at or after [minEndSec] from enabled sources only. */
    @Query(
        "SELECT DISTINCT tvgIdLower FROM epg_programs WHERE endEpochSec >= :minEndSec " +
            "AND (sourceId IN (SELECT id FROM playlist_sources WHERE enabled = 1) " +
            "OR sourceId IN (SELECT id FROM extra_epg_sources WHERE enabled = 1))"
    )
    suspend fun getActiveDistinctTvgIds(minEndSec: Long): List<String>

    /** A7: Distinct guide IDs that still have programmes ending before [defaultCutoffSec]. */
    @Query("SELECT DISTINCT tvgIdLower FROM epg_programs WHERE endEpochSec < :defaultCutoffSec")
    suspend fun getDistinctTvgIdsOlderThan(defaultCutoffSec: Long): List<String>

    @Query("DELETE FROM epg_programs WHERE endEpochSec < :cutoffSec AND tvgIdLower IN (:tvgIds)")
    suspend fun deleteExpiredForTvgIds(cutoffSec: Long, tvgIds: List<String>): Int

    /** A9: Sample up to [limit] programme rows within `[fromSec, toSec]` for cross-provider offset comparison. */
    @Query(
        "SELECT sourceId, tvgIdLower, title, startEpochSec FROM epg_programs " +
            "WHERE sourceId IN (:sourceIds) AND startEpochSec BETWEEN :fromSec AND :toSec " +
            "ORDER BY tvgIdLower ASC, startEpochSec ASC LIMIT :limit"
    )
    suspend fun getSampledProgramStartsForSources(
        sourceIds: List<String>,
        fromSec: Long,
        toSec: Long,
        limit: Int = 12_000,
    ): List<ProgramOffsetSampleRow>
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

    @Query("DELETE FROM group_prefs WHERE groupKey IN (:keys)")
    suspend fun deleteByKeysBatch(keys: List<String>)

    @Transaction
    suspend fun deleteByKeys(keys: List<String>) {
        if (keys.isEmpty()) return
        keys.distinct().chunked(450).forEach { deleteByKeysBatch(it) }
    }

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

    @Query("SELECT * FROM reminders")
    suspend fun getAll(): List<ReminderEntity>

    @Query("UPDATE reminders SET fired = 1 WHERE reminderId = :reminderId")
    suspend fun markFired(reminderId: String)

    /** Guarded reminder acknowledgement: only fires when trigger time matches the notification's scheduled event (D06). */
    @Query(
        "UPDATE reminders SET fired = 1 " +
            "WHERE reminderId = :reminderId AND triggerEpochSec = :expectedTriggerEpochSec AND fired = 0"
    )
    suspend fun markFiredIfTriggerMatches(reminderId: String, expectedTriggerEpochSec: Long): Int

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
}

// IPTV VOD stores its category in channelId. Only the owner tag or an
// exact download can identify an M3U item. Never guess from a category.
private const val SOURCE_PROGRESS =
    "(itemType NOT IN ('iptv_vod','vod') AND channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)) OR " +
    "(itemType IN ('replay', 'vod') AND itemId IN (SELECT replayId FROM sports_replays WHERE sourceId = :sourceId)) OR " +
    "(itemType IN ('iptv_vod','vod') AND substr(itemId, 1, instr(itemId, ':') - 1) IN " +
    "('xc_vod','xc_ser','xc_ep','st_vod','st_ep') AND " +
    "instr(substr(itemId, instr(itemId, ':') + 1), :sourceId || ':') = 1) OR " +
    "(itemType IN ('iptv_vod','vod') AND (itemId GLOB 'm3u_vod_*' OR itemId GLOB 'm3u_ep_*') AND " +
    "(substr(itemId, -17) = ':' || :ownerTag OR " +
    "(instr(itemId, ':') = 0 AND itemId IN (SELECT itemId FROM vod_downloads WHERE sourceId = :sourceId))))"

@Dao
interface PlaybackProgressDao {
    // Server DVR bookmarks are device-local and only surfaced after checking recording access.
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

    /** Indexed cross-profile lookup for one item key (D03 / Section 9 perf). */
    @Query("SELECT * FROM playback_progress WHERE itemKey = :itemKey ORDER BY updatedAtEpochMs DESC")
    suspend fun getByKeyAllProfiles(itemKey: String): List<PlaybackProgressEntity>

    /** Indexed batched cross-profile lookup chunked safely by callers or [getByKeysAllProfiles] (D03 / Section 9 perf). */
    @Query("SELECT * FROM playback_progress WHERE itemKey IN (:itemKeys) ORDER BY updatedAtEpochMs DESC")
    suspend fun getByKeysAllProfilesBatch(itemKeys: List<String>): List<PlaybackProgressEntity>

    @Transaction
    suspend fun getByKeysAllProfiles(itemKeys: List<String>): List<PlaybackProgressEntity> {
        if (itemKeys.isEmpty()) return emptyList()
        val distinct = itemKeys.distinct()
        if (distinct.size <= 450) return getByKeysAllProfilesBatch(distinct)
        return distinct.chunked(450).flatMap { getByKeysAllProfilesBatch(it) }
    }

    /** Batched cross-profile deletion for confirmed removed recordings/items (D03 / Section 9 perf). */
    @Query("DELETE FROM playback_progress WHERE itemKey IN (:itemKeys)")
    suspend fun deleteByKeysAllProfilesBatch(itemKeys: List<String>): Int

    @Transaction
    suspend fun deleteByKeysAllProfiles(itemKeys: List<String>): Int {
        if (itemKeys.isEmpty()) return 0
        val distinct = itemKeys.distinct()
        if (distinct.size <= 450) return deleteByKeysAllProfilesBatch(distinct)
        return distinct.chunked(450).sumOf { deleteByKeysAllProfilesBatch(it) }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlaybackProgressEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<PlaybackProgressEntity>)

    /** Catch-up saved before ratings were stored, or while the guide had none. */
    @Query("SELECT * FROM playback_progress WHERE itemType = 'catchup' AND contentRating = ''")
    fun observeUnratedCatchup(): Flow<List<PlaybackProgressEntity>>

    /** Leaves the position and its timestamp alone, so the row keeps its place and still loses to newer edits. */
    @Query("UPDATE playback_progress SET contentRating = :contentRating WHERE itemKey = :itemKey AND contentRating = ''")
    suspend fun fillContentRating(itemKey: String, contentRating: String)

    @Query("SELECT * FROM playback_progress WHERE channelId IS NOT NULL")
    suspend fun getAllWithChannelId(): List<PlaybackProgressEntity>

    @Query("DELETE FROM playback_progress WHERE profileId = :profileId AND itemKey = :itemKey")
    suspend fun deleteByKey(itemKey: String, profileId: String = UserProfileEntity.DEFAULT_ID)

    @Query("DELETE FROM playback_progress WHERE itemKey = :itemKey")
    suspend fun deleteByKeyAllProfiles(itemKey: String)

    @Query("DELETE FROM playback_progress WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)

    @Query("SELECT * FROM playback_progress WHERE " + SOURCE_PROGRESS)
    suspend fun progressForOwner(sourceId: String, ownerTag: String): List<PlaybackProgressEntity>

    suspend fun progressForSource(sourceId: String): List<PlaybackProgressEntity> =
        progressForOwner(sourceId, SmartChannelMapper.sha256Hex16(sourceId, "m3u-progress"))

    @Query("DELETE FROM playback_progress WHERE " + SOURCE_PROGRESS)
    suspend fun deleteForOwner(sourceId: String, ownerTag: String)

    suspend fun deleteForSource(sourceId: String) =
        deleteForOwner(sourceId, SmartChannelMapper.sha256Hex16(sourceId, "m3u-progress"))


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
}

@Dao
interface AutoDvrRuleDao {
    @Query("SELECT * FROM auto_dvr_rules WHERE id = :id AND enabled = 1")
    suspend fun getEnabledById(id: String): AutoDvrRuleEntity?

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
}

@Dao
interface UserProfileDao {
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

    @Query("SELECT * FROM vod_downloads WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC")
    suspend fun getForProfile(profileId: String = UserProfileEntity.DEFAULT_ID): List<VodDownloadEntity>

    @Query(
        "SELECT * FROM vod_downloads WHERE profileId = :profileId AND sourceId = 'plex' " +
            "AND itemKind = 'plex_episode' AND status = 'COMPLETED' AND plexServerMachineId = :server " +
            "AND (:series IS NULL OR seriesId = :series) AND (:user IS NULL OR plexUserUuid = :user)"
    )
    suspend fun completedPlexEpisodes(profileId: String, server: String, series: String?, user: String?): List<VodDownloadEntity>

    @Query("SELECT * FROM vod_downloads ORDER BY updatedAtEpochMs DESC")
    suspend fun getAll(): List<VodDownloadEntity>

    @Query("SELECT * FROM vod_downloads WHERE downloadId = :downloadId LIMIT 1")
    suspend fun getById(downloadId: String): VodDownloadEntity?

    @Query("SELECT * FROM vod_downloads WHERE downloadId = :downloadId COLLATE NOCASE LIMIT 1")
    suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity?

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
}

@Dao
interface PlexOfflineProgressOutboxDao {
    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE syncedAtEpochMs IS NULL AND lastError != 'abandoned' AND syncState IN ('PENDING', 'TIMELINE_SENT') " +
            "ORDER BY updatedAtEpochMs ASC LIMIT :limit"
    )
    suspend fun getPending(limit: Int = 200): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT plexUserUuid FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "AND syncState IN ('PENDING', 'TIMELINE_SENT') " +
            "GROUP BY plexUserUuid ORDER BY MIN(updatedAtEpochMs), plexUserUuid"
    )
    suspend fun getPendingOwners(serverMachineId: String): List<String>

    // Limit distinct targets, keeping revisions across profiles together for reconciliation.
    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :plexUserUuid AND syncedAtEpochMs IS NULL " +
            "AND lastError != 'abandoned' AND syncState IN ('PENDING', 'TIMELINE_SENT') " +
            "AND ratingKey IN (SELECT ratingKey FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :plexUserUuid AND syncedAtEpochMs IS NULL " +
            "AND lastError != 'abandoned' AND syncState IN ('PENDING', 'TIMELINE_SENT') " +
            "AND TRIM(ratingKey) != '' GROUP BY ratingKey ORDER BY MIN(updatedAtEpochMs), ratingKey LIMIT :limit) " +
            "ORDER BY updatedAtEpochMs, ratingKey, profileId"
    )
    suspend fun getPendingOwnerBatch(
        serverMachineId: String,
        plexUserUuid: String,
        limit: Int,
    ): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL " +
            "AND syncState IN ('PENDING', 'TIMELINE_SENT') " +
            "ORDER BY updatedAtEpochMs ASC LIMIT :limit"
    )
    suspend fun listPendingForServer(
        serverMachineId: String,
        limit: Int = 200,
    ): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL " +
            "AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT') " +
            "ORDER BY updatedAtEpochMs ASC"
    )
    suspend fun listActionableForServer(serverMachineId: String): List<PlexOfflineProgressOutboxEntity>

    /** Active-profile, verified-server scoped actionable rows across Plex and Jellyfin (S04). */
    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND serverMachineId IN (:serverMachineIds) AND syncedAtEpochMs IS NULL " +
            "AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT') " +
            "ORDER BY updatedAtEpochMs DESC"
    )
    suspend fun listActionableForProfileAndServers(
        profileId: String,
        serverMachineIds: List<String>,
    ): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE syncedAtEpochMs IS NULL AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT') " +
            "ORDER BY updatedAtEpochMs DESC"
    )
    suspend fun listAllActionable(): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE syncedAtEpochMs IS NULL AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT') " +
            "ORDER BY updatedAtEpochMs DESC"
    )
    fun observeAllActionable(): Flow<List<PlexOfflineProgressOutboxEntity>>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE syncedAtEpochMs IS NULL AND syncState = 'CONFLICT' ORDER BY updatedAtEpochMs DESC"
    )
    suspend fun listConflicts(): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL AND syncState = 'CONFLICT' " +
            "ORDER BY updatedAtEpochMs DESC"
    )
    suspend fun listConflictsForServer(serverMachineId: String): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND syncedAtEpochMs IS NULL AND syncState = 'BLOCKED' " +
            "ORDER BY updatedAtEpochMs DESC"
    )
    suspend fun listBlockedForServer(serverMachineId: String): List<PlexOfflineProgressOutboxEntity>

    @Query(
        "SELECT COUNT(*) FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND (:homeUserId = '' OR plexUserUuid = '' OR plexUserUuid = :homeUserId) " +
            "AND syncedAtEpochMs IS NULL AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT')"
    )
    suspend fun countUnresolvedForItem(
        serverMachineId: String,
        homeUserId: String,
        profileId: String,
        ratingKey: String,
    ): Int

    @Query(
        "SELECT EXISTS(SELECT 1 FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND (:plexUserUuid = '' OR plexUserUuid = '' OR plexUserUuid = :plexUserUuid) " +
            "AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' " +
            "AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT'))"
    )
    suspend fun hasPendingForDownload(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
    ): Boolean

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
        "DELETE FROM plex_offline_progress_outbox " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey"
    )
    suspend fun deleteByKey(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
    ): Int

    @Query(
        "SELECT * FROM plex_offline_progress_outbox " +
            "WHERE serverMachineId = :serverMachineId AND plexUserUuid = :homeUserId COLLATE NOCASE " +
            "AND syncedAtEpochMs IS NULL AND syncState IN ('PENDING', 'TIMELINE_SENT', 'BLOCKED', 'CONFLICT') " +
            "ORDER BY updatedAtEpochMs ASC"
    )
    suspend fun listPendingByServerAndUser(
        serverMachineId: String,
        homeUserId: String,
    ): List<PlexOfflineProgressOutboxEntity>

    /**
     * Collision-safe scope migration (P03) moving unresolved outbox rows for a verified server+user
     * from a legacy URL-derived scope to a canonical server-ID scope.
     *
     * Refuses to adopt unpinned legacy rows unless [allowUnpinnedLegacy] is explicitly true,
     * and never overwrites a newer destination row (even when the destination is already SYNCED).
     */
    @Transaction
    suspend fun migrateServerScope(
        oldServerMachineId: String,
        newServerMachineId: String,
        providerServerId: String,
        homeUserId: String,
        allowUnpinnedLegacy: Boolean = false,
    ): Int {
        val cleanOld = oldServerMachineId.trim()
        val cleanNew = newServerMachineId.trim()
        if (cleanOld.isEmpty() || cleanNew.isEmpty() || cleanOld == cleanNew) {
            return 0
        }
        val cleanProviderId = providerServerId.trim()
        val rows = listPendingByServerAndUser(cleanOld, homeUserId.trim())
        if (rows.isEmpty()) return 0
        var migrated = 0
        for (row in rows) {
            val rowProvider = row.providerServerId.trim()
            if (rowProvider.isEmpty() && !allowUnpinnedLegacy) continue
            if (rowProvider.isNotEmpty() && cleanProviderId.isNotEmpty() &&
                !rowProvider.equals(cleanProviderId, ignoreCase = true)
            ) {
                continue
            }
            val target = getByKey(
                profileId = row.profileId,
                plexUserUuid = row.plexUserUuid,
                serverMachineId = cleanNew,
                ratingKey = row.ratingKey,
            )
            val sameTsWatchedUpgrade = target != null &&
                row.updatedAtEpochMs == target.updatedAtEpochMs &&
                row.markedWatched && !target.markedWatched
            if (target == null || row.updatedAtEpochMs > target.updatedAtEpochMs || sameTsWatchedUpgrade) {
                upsert(
                    row.copy(
                        serverMachineId = cleanNew,
                        providerServerId = cleanProviderId.ifBlank { rowProvider },
                        queueRevision = maxOf(row.queueRevision, target?.queueRevision ?: 0L) + 1L,
                    ),
                )
                migrated++
            }
            deleteByKey(
                profileId = row.profileId,
                plexUserUuid = row.plexUserUuid,
                serverMachineId = row.serverMachineId,
                ratingKey = row.ratingKey,
            )
        }
        return migrated
    }

    @Query(
        "UPDATE plex_offline_progress_outbox SET lastError = 'abandoned', syncState = 'ABANDONED', " +
            "queueRevision = queueRevision + 1 WHERE profileId = :profileId " +
            "AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs = :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision " +
            "AND syncedAtEpochMs IS NULL"
    )
    suspend fun abandonIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
    ): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlexOfflineProgressOutboxEntity)

    /** Returns the revision it stored. */
    @Transaction
    suspend fun queueNewProgress(entity: PlexOfflineProgressOutboxEntity): Long {
        val prior = getByKey(entity.profileId, entity.plexUserUuid, entity.serverMachineId, entity.ratingKey)
        val next = maxOf(entity.updatedAtEpochMs, (prior?.updatedAtEpochMs ?: 0L) + 1L)
        upsertIfNewer(entity.copy(updatedAtEpochMs = next))
        return next
    }

    /** Newer progress reached the server, so positions up to that revision are obsolete. Watched marks still have to be sent. */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncedAtEpochMs = :syncedAtEpochMs, syncState = 'SYNCED', " +
            "failedOperation = '', lastHttpStatus = 0, lastError = '' " +
            "WHERE plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :upToEpochMs AND syncedAtEpochMs IS NULL AND markedWatched = 0"
    )
    suspend fun retireProgress(
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        upToEpochMs: Long,
        syncedAtEpochMs: Long,
    )

    /** B5 / PC-5: Retire active waiting outbox rows (clearing stale watched flags) superseded by an explicit watched/unwatched toggle. */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncedAtEpochMs = :syncedAtEpochMs, syncState = 'SYNCED', " +
            "markedWatched = 0, failedOperation = '', lastHttpStatus = 0, lastError = '' " +
            "WHERE (plexUserUuid = :plexUserUuid OR (:includeLegacyBlankOwner = 1 AND plexUserUuid = '')) " +
            "AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :upToEpochMs AND syncedAtEpochMs IS NULL AND lastError != 'abandoned' AND syncState != 'ABANDONED'"
    )
    suspend fun retireAllForItem(
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        upToEpochMs: Long,
        syncedAtEpochMs: Long,
        includeLegacyBlankOwner: Boolean = false,
    )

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
        // A later position can start a rewatch. Only combine events from the same revision.
        val keepWatched = entity.markedWatched || (existing != null && existing.updatedAtEpochMs == entity.updatedAtEpochMs &&
            existing.syncedAtEpochMs == null && existing.lastError != "abandoned" && existing.syncState != PlexOfflineProgressOutboxEntity.SYNC_STATE_ABANDONED && existing.markedWatched)
        val isStrictlyNewer = existing != null && entity.updatedAtEpochMs > existing.updatedAtEpochMs
        val keepRetries = if (existing != null && existing.syncedAtEpochMs == null && !isStrictlyNewer) existing.retryCount else 0
        val nextQueueRevision = maxOf(entity.queueRevision, (existing?.queueRevision ?: 0L) + 1L)
        upsert(
            entity.copy(
                markedWatched = keepWatched,
                retryCount = keepRetries,
                queueRevision = nextQueueRevision,
            ),
        )
        return true
    }

    @Query(
        "UPDATE plex_offline_progress_outbox SET syncedAtEpochMs = :syncedAtEpochMs, syncState = 'SYNCED', " +
            "failedOperation = '', lastHttpStatus = 0, lastError = '', queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision"
    )
    suspend fun markSyncedIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        syncedAtEpochMs: Long,
    ): Int

    /** Commits step 1 of a 2-step progress+scrobble replay so a subsequent scrobble failure retries only watched marking (S03). */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncState = 'TIMELINE_SENT', timelineSyncedAtEpochMs = :timelineSyncedAtEpochMs, " +
            "failedOperation = '', lastHttpStatus = 0, lastError = '', queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision AND syncedAtEpochMs IS NULL"
    )
    suspend fun markTimelineSyncedIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        timelineSyncedAtEpochMs: Long,
    ): Int

    /** Records a retryable operation failure without falsely retiring the row (S03). */
    @Query(
        "UPDATE plex_offline_progress_outbox SET " +
            "retryCount = retryCount + CASE WHEN :incrementRetry = 1 THEN 1 ELSE 0 END, " +
            "failedOperation = :failedOperation, lastHttpStatus = :lastHttpStatus, lastError = :lastError, " +
            "queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision AND syncedAtEpochMs IS NULL"
    )
    suspend fun markRetryableFailureIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        failedOperation: String,
        lastHttpStatus: Int,
        lastError: String,
        incrementRetry: Boolean = true,
    ): Int

    /** Moves an exhausted/rejected write into BLOCKED state so it remains visible and retryable rather than silently synced (S03). */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncState = 'BLOCKED', " +
            "failedOperation = :failedOperation, lastHttpStatus = :lastHttpStatus, lastError = :lastError, " +
            "queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision AND syncedAtEpochMs IS NULL"
    )
    suspend fun markBlockedIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        failedOperation: String,
        lastHttpStatus: Int,
        lastError: String,
    ): Int

    /** Persists an ambiguous or diverged remote conflict for explicit user choice (S04). */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncState = 'CONFLICT', " +
            "conflictRemoteWatched = :remoteWatched, conflictRemotePositionMs = :remotePositionMs, " +
            "conflictRemoteLastPlayedMs = :remoteLastPlayedMs, lastError = :errorMsg, " +
            "queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND updatedAtEpochMs <= :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision AND syncedAtEpochMs IS NULL"
    )
    suspend fun markConflictIfRevisionMatches(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        remoteWatched: Boolean,
        remotePositionMs: Long,
        remoteLastPlayedMs: Long,
        errorMsg: String,
    ): Int

    /**
     * Resolves a CONFLICT row in favor of the local position by re-baselining against the observed server snapshot (S04).
     * Guards against stale UI cards by requiring exact [expectedUpdatedAtEpochMs] and [expectedQueueRevision].
     */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncState = 'PENDING', retryCount = 0, " +
            "failedOperation = '', lastHttpStatus = 0, lastError = '', updatedAtEpochMs = :nowMs, " +
            "lastAttemptEpochMs = :nowMs, queueRevision = queueRevision + 1, " +
            "baselineKnown = 1, baselineWatched = conflictRemoteWatched, " +
            "baselinePositionMs = conflictRemotePositionMs, baselineLastPlayedMs = conflictRemoteLastPlayedMs, " +
            "conflictRemoteWatched = 0, conflictRemotePositionMs = 0, conflictRemoteLastPlayedMs = 0 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND syncState = 'CONFLICT' AND syncedAtEpochMs IS NULL " +
            "AND updatedAtEpochMs = :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision"
    )
    suspend fun resolveConflictUseLocal(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        nowMs: Long,
    ): Int

    /**
     * Resolves a CONFLICT row in favor of the server state (S04).
     * Guards against stale UI cards by requiring exact [expectedUpdatedAtEpochMs] and [expectedQueueRevision].
     */
    @Query(
        "UPDATE plex_offline_progress_outbox SET syncState = 'SYNCED', syncedAtEpochMs = :syncedAtMs, " +
            "lastAttemptEpochMs = :syncedAtMs, queueRevision = queueRevision + 1, " +
            "markedWatched = 0, failedOperation = '', lastHttpStatus = 0, lastError = 'resolved_server' " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND syncState = 'CONFLICT' AND syncedAtEpochMs IS NULL " +
            "AND updatedAtEpochMs = :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision"
    )
    suspend fun resolveConflictUseServer(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        syncedAtMs: Long,
    ): Int

    /**
     * Re-queues a BLOCKED row for an explicit manual retry without mutating user-event [updatedAtEpochMs] (S03).
     * Records attempt time in [lastAttemptEpochMs] and bumps [queueRevision].
     */
    @Query(
        "UPDATE plex_offline_progress_outbox SET " +
            "syncState = CASE WHEN timelineSyncedAtEpochMs > 0 THEN 'TIMELINE_SENT' ELSE 'PENDING' END, " +
            "retryCount = 0, failedOperation = '', lastHttpStatus = 0, lastError = '', " +
            "lastAttemptEpochMs = MAX(lastAttemptEpochMs, :nowMs), queueRevision = queueRevision + 1 " +
            "WHERE profileId = :profileId AND plexUserUuid = :plexUserUuid AND serverMachineId = :serverMachineId AND ratingKey = :ratingKey " +
            "AND syncState = 'BLOCKED' AND syncedAtEpochMs IS NULL " +
            "AND updatedAtEpochMs = :expectedUpdatedAtEpochMs AND queueRevision = :expectedQueueRevision"
    )
    suspend fun retryBlockedRow(
        profileId: String,
        plexUserUuid: String,
        serverMachineId: String,
        ratingKey: String,
        expectedUpdatedAtEpochMs: Long,
        expectedQueueRevision: Long,
        nowMs: Long,
    ): Int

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

    @Query("DELETE FROM plex_offline_progress_outbox WHERE syncedAtEpochMs IS NOT NULL AND syncedAtEpochMs < :cutoffEpochMs")
    suspend fun pruneSyncedOlderThan(cutoffEpochMs: Long)

    @Query("DELETE FROM plex_offline_progress_outbox WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: String)
}

@Dao
interface SyncApplyCheckpointDao {
    @Query("SELECT * FROM sync_apply_checkpoint WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): SyncApplyCheckpointEntity?

    @Query("SELECT * FROM sync_apply_checkpoint ORDER BY updatedAtEpochMs ASC")
    suspend fun getAll(): List<SyncApplyCheckpointEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncApplyCheckpointEntity)

    @Query("DELETE FROM sync_apply_checkpoint WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM sync_apply_checkpoint")
    suspend fun deleteAll()
}

@Dao
interface DispatcharrPendingBookingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DispatcharrPendingBookingEntity)

    @Query("SELECT * FROM dispatcharr_pending_bookings WHERE requestId = :requestId LIMIT 1")
    suspend fun getByRequestId(requestId: String): DispatcharrPendingBookingEntity?

    @Query(
        "SELECT * FROM dispatcharr_pending_bookings " +
            "WHERE status IN ('SUBMITTING', 'CHECKING', 'AMBIGUOUS', 'QUARANTINED') ORDER BY submittedAtEpochMs ASC"
    )
    suspend fun getAllPending(): List<DispatcharrPendingBookingEntity>

    @Query(
        "SELECT * FROM dispatcharr_pending_bookings " +
            "WHERE status IN ('SUBMITTING', 'CHECKING', 'AMBIGUOUS', 'QUARANTINED') ORDER BY submittedAtEpochMs ASC"
    )
    fun observePending(): Flow<List<DispatcharrPendingBookingEntity>>

    @Query(
        "UPDATE dispatcharr_pending_bookings SET status = 'QUARANTINED', lastError = :reason " +
            "WHERE sourceId = :sourceId AND status IN ('SUBMITTING', 'CHECKING', 'AMBIGUOUS') " +
            "AND (destinationBindingKey = '' OR destinationBindingKey != :expectedBindingKey)"
    )
    suspend fun quarantineMismatchedForSource(
        sourceId: String,
        expectedBindingKey: String,
        reason: String,
    ): Int

    @Query("SELECT * FROM dispatcharr_pending_bookings WHERE sourceId = :sourceId ORDER BY submittedAtEpochMs DESC")
    suspend fun getForSource(sourceId: String): List<DispatcharrPendingBookingEntity>

    @Query(
        "UPDATE dispatcharr_pending_bookings SET status = :status, matchedRecordingId = :matchedRecordingId, " +
            "lastError = :lastError WHERE requestId = :requestId"
    )
    suspend fun updateStatus(
        requestId: String,
        status: String,
        matchedRecordingId: Int? = null,
        lastError: String = "",
    ): Int

    @Query("DELETE FROM dispatcharr_pending_bookings WHERE requestId = :requestId")
    suspend fun deleteByRequestId(requestId: String)

    @Query("DELETE FROM dispatcharr_pending_bookings WHERE submittedAtEpochMs < :cutoffEpochMs")
    suspend fun deleteOlderThan(cutoffEpochMs: Long): Int
}

@Dao
interface LocalMediaDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoot(root: LocalMediaRootEntity)

    @Query("SELECT * FROM local_media_roots ORDER BY displayName ASC, createdAtEpochMs ASC")
    suspend fun getAllRoots(): List<LocalMediaRootEntity>

    @Query("SELECT * FROM local_media_roots ORDER BY displayName ASC, createdAtEpochMs ASC")
    fun observeAllRoots(): Flow<List<LocalMediaRootEntity>>

    @Query("SELECT * FROM local_media_roots WHERE rootId = :rootId LIMIT 1")
    suspend fun getRootById(rootId: String): LocalMediaRootEntity?

    @Query(
        "UPDATE local_media_roots SET permissionStatus = :permissionStatus, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE rootId = :rootId"
    )
    suspend fun updateRootPermissionStatus(
        rootId: String,
        permissionStatus: String,
        updatedAtEpochMs: Long,
    ): Int

    @Query("DELETE FROM local_media_roots WHERE rootId = :rootId")
    suspend fun deleteRootById(rootId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAssets(assets: List<LocalMediaAssetEntity>)

    @Query("SELECT * FROM local_media_assets WHERE rootId = :rootId ORDER BY relativePath ASC")
    suspend fun getAssetsForRoot(rootId: String): List<LocalMediaAssetEntity>

    @Query("SELECT * FROM local_media_assets WHERE assetId = :assetId LIMIT 1")
    suspend fun getAssetById(assetId: String): LocalMediaAssetEntity?

    @Query(
        "UPDATE local_media_assets SET availabilityStatus = :availabilityStatus, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE rootId = :rootId"
    )
    suspend fun updateAssetAvailabilityForRoot(
        rootId: String,
        availabilityStatus: String,
        updatedAtEpochMs: Long,
    ): Int

    @Query("DELETE FROM local_media_assets WHERE assetId IN (:assetIds)")
    suspend fun deleteAssetsByIdsBatch(assetIds: List<String>)

    @Transaction
    suspend fun deleteAssetsByIds(assetIds: List<String>) {
        if (assetIds.isEmpty()) return
        assetIds.distinct().chunked(450).forEach { deleteAssetsByIdsBatch(it) }
    }

    @Query("DELETE FROM local_media_assets WHERE rootId = :rootId")
    suspend fun deleteAssetsForRoot(rootId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEditions(editions: List<LocalMediaEditionEntity>)

    @Query("SELECT * FROM local_media_editions ORDER BY title ASC, cutLabel ASC")
    suspend fun getAllEditions(): List<LocalMediaEditionEntity>

    @Query("SELECT * FROM local_media_editions ORDER BY title ASC, cutLabel ASC")
    fun observeAllEditions(): Flow<List<LocalMediaEditionEntity>>

    @Query("SELECT * FROM local_media_editions WHERE rootId = :rootId ORDER BY title ASC, cutLabel ASC")
    suspend fun getEditionsForRoot(rootId: String): List<LocalMediaEditionEntity>

    @Query("SELECT * FROM local_media_editions WHERE editionId = :editionId LIMIT 1")
    suspend fun getEditionById(editionId: String): LocalMediaEditionEntity?

    @Query(
        "UPDATE local_media_editions SET availabilityStatus = :availabilityStatus, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE rootId = :rootId"
    )
    suspend fun updateEditionAvailabilityForRoot(
        rootId: String,
        availabilityStatus: String,
        updatedAtEpochMs: Long,
    ): Int

    @Query("DELETE FROM local_media_editions WHERE rootId = :rootId")
    suspend fun deleteEditionsForRoot(rootId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<LocalMediaTrackEntity>)

    @Query("SELECT * FROM local_media_tracks WHERE editionId = :editionId ORDER BY kind ASC, language ASC, label ASC")
    suspend fun getTracksForEdition(editionId: String): List<LocalMediaTrackEntity>

    @Query("DELETE FROM local_media_tracks WHERE editionId = :editionId")
    suspend fun deleteTracksForEdition(editionId: String)

    @Query("DELETE FROM local_media_tracks WHERE editionId IN (SELECT editionId FROM local_media_editions WHERE rootId = :rootId)")
    suspend fun deleteTracksForRoot(rootId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProgress(progress: LocalMediaProgressEntity)

    @Query("SELECT * FROM local_media_progress WHERE profileId = :profileId AND editionId = :editionId LIMIT 1")
    suspend fun getProgress(profileId: String, editionId: String): LocalMediaProgressEntity?

    @Query("SELECT * FROM local_media_progress WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC")
    suspend fun getAllProgressForProfile(profileId: String): List<LocalMediaProgressEntity>

    @Query("SELECT * FROM local_media_progress WHERE profileId = :profileId ORDER BY updatedAtEpochMs DESC")
    fun observeProgressForProfile(profileId: String): Flow<List<LocalMediaProgressEntity>>

    @Query("DELETE FROM local_media_progress WHERE editionId = :editionId")
    suspend fun deleteProgressForEdition(editionId: String)

    @Query("DELETE FROM local_media_progress WHERE profileId = :profileId")
    suspend fun deleteProgressForProfile(profileId: String)
}

@Dao
interface WorkCopyGroupingDao {
    @Query("SELECT * FROM work_copy_grouping_overrides ORDER BY updatedAtEpochMs DESC")
    suspend fun getAll(): List<WorkCopyGroupingOverrideEntity>

    @Query("SELECT * FROM work_copy_grouping_overrides ORDER BY updatedAtEpochMs DESC")
    fun observeAll(): Flow<List<WorkCopyGroupingOverrideEntity>>

    @Query("SELECT * FROM work_copy_grouping_overrides WHERE copyKey = :copyKey LIMIT 1")
    suspend fun getByCopyKey(copyKey: String): WorkCopyGroupingOverrideEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WorkCopyGroupingOverrideEntity)

    @Query("DELETE FROM work_copy_grouping_overrides WHERE copyKey = :copyKey")
    suspend fun deleteByCopyKey(copyKey: String)

    @Query("DELETE FROM work_copy_grouping_overrides")
    suspend fun deleteAll()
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
