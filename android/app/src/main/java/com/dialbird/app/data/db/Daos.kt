package com.dialbird.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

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
    fun saveVerifiedLimit(id: String, allowed: Int, effective: Int)

    @Query("UPDATE playlist_sources SET lastSyncReadCount = :count WHERE id = :id")
    suspend fun saveReadCount(id: String, count: Int)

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

    @Query("UPDATE playlist_sources SET lastSyncError = :error WHERE id = :id")
    suspend fun updateSyncError(id: String, error: String)
}

data class StoredStreamIdentity(val channelId: String, val streamRef: String, val tvgId: String, val title: String, val rawGroup: String)

@Dao
interface ChannelDao {
    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId AND visibility = 'visible'")
    suspend fun countVisibleForSource(sourceId: String): Int

    @Query("DELETE FROM channels WHERE sourceId = :sourceId AND visibility = 'import_fallback'")
    fun discardFallback(sourceId: String)

    @Query("UPDATE channels SET visibility = 'visible', bucket = rawGroup WHERE sourceId = :sourceId")
    fun keepOriginalGroups(sourceId: String): Int
    @Query("SELECT channelId, streamRef, tvgId, title, rawGroup FROM channels WHERE sourceId = :sourceId")
    suspend fun storedIdentities(sourceId: String): List<StoredStreamIdentity>

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE sourceId = :sourceId AND streamRef NOT LIKE 'gdt-sealed:1:%')")
    suspend fun needsStreamProtection(sourceId: String): Boolean
    @Query("SELECT COUNT(*) FROM channels WHERE sourceId = :sourceId")
    suspend fun countForSource(sourceId: String): Int

    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' " +
            "ORDER BY COALESCE(c.channelNumber, 999999) ASC, c.sortOrder ASC, c.title ASC"
    )
    fun observeVisibleChannels(): Flow<List<ChannelEntity>>

    @Query(
        "SELECT c.* FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 ORDER BY s.priority ASC, c.sortOrder ASC"
    )
    suspend fun getAllEnabledChannels(): List<ChannelEntity>

    @Query(
        "SELECT COUNT(*) FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible'"
    )
    suspend fun countVisibleChannels(): Int

    @Query("SELECT * FROM channels WHERE sourceId = :sourceId")
    suspend fun getBySource(sourceId: String): List<ChannelEntity>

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
            "INNER JOIN channels_fts ON c.rowid = channels_fts.docid " +
            "INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.visibility = 'visible' AND channels_fts MATCH :ftsQuery " +
            "ORDER BY COALESCE(c.channelNumber, 999999) ASC, c.title ASC LIMIT :limit"
    )
    suspend fun searchVisibleFts(ftsQuery: String, limit: Int = 250): List<ChannelEntity>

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
        "SELECT DISTINCT c.tvgIdLower FROM channels c INNER JOIN playlist_sources s ON c.sourceId = s.id " +
            "WHERE s.enabled = 1 AND c.tvgIdLower != ''"
    )
    suspend fun getAllActiveTvgIdsLower(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(channels: List<ChannelEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertBatchSync(channels: List<ChannelEntity>)

    @Query("DELETE FROM channels WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM channels WHERE sourceId = :sourceId")
    fun deleteBySourceSync(sourceId: String)

    @Query(
        "UPDATE channels SET channelId = substr(channelId, 8), sourceId = :liveSourceId " +
            "WHERE sourceId = :stagingSourceId AND channelId LIKE '__stg__%'"
    )
    fun promoteStagingChannelsSync(stagingSourceId: String, liveSourceId: String)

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
        deleteBySourceSync(liveSourceId)
        promoteStagingChannelsSync(stagingSourceId, liveSourceId)
        deleteBySourceSync(stagingSourceId)
    }

    @Transaction
    suspend fun updateVisibilityChanges(changes: List<ChannelEntity>) {
        changes.chunked(500).forEach { chunk ->
            insertBatch(chunk)
        }
    }
}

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
    fun getProgramsForTvgsInWindowChunk(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity>

    @Transaction
    fun getProgramsForTvgsInWindow(
        tvgIdsLower: List<String>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        if (tvgIdsLower.isEmpty()) return emptyList()
        val distinct = tvgIdsLower.distinct()
        if (distinct.size <= 900) {
            return getProgramsForTvgsInWindowChunk(distinct, windowStartSec, windowEndSec)
        }
        return distinct.chunked(900).flatMap { chunk ->
            getProgramsForTvgsInWindowChunk(chunk, windowStartSec, windowEndSec)
        }
    }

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(programs: List<EpgProgramEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertBatchSync(programs: List<EpgProgramEntity>)

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId")
    fun deleteBySourceSync(sourceId: String)

    @Query("UPDATE epg_programs SET sourceId = :liveSourceId WHERE sourceId = :stagingSourceId")
    fun promoteStagingProgramsSync(stagingSourceId: String, liveSourceId: String)

    @Transaction
    suspend fun commitStagingPrograms(stagingSourceId: String, liveSourceId: String) {
        deleteBySourceSync(liveSourceId)
        promoteStagingProgramsSync(stagingSourceId, liveSourceId)
    }

    @Query("DELETE FROM epg_programs WHERE endEpochSec < :cutoffSec")
    suspend fun pruneExpired(cutoffSec: Long)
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
    @Query("SELECT * FROM favorite_channels ORDER BY sortOrder ASC, addedEpochSec ASC")
    fun observeAll(): Flow<List<FavoriteChannelEntity>>

    @Query("SELECT channelId FROM favorite_channels ORDER BY sortOrder ASC, addedEpochSec ASC")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM favorite_channels ORDER BY sortOrder ASC, addedEpochSec ASC")
    suspend fun getAll(): List<FavoriteChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(fav: FavoriteChannelEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(favs: List<FavoriteChannelEntity>)

    @Query("DELETE FROM favorite_channels WHERE channelId = :channelId")
    suspend fun deleteById(channelId: String)

    @Query("DELETE FROM favorite_channels WHERE channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans()

    @Query("DELETE FROM favorite_channels")
    suspend fun deleteAll()
}

@Dao
interface RecentChannelDao {
    @Query("DELETE FROM recent_channels WHERE channelId IN (SELECT channelId FROM channels WHERE sourceId = :sourceId)")
    suspend fun deleteForSource(sourceId: String)
    @Query("SELECT * FROM recent_channels ORDER BY lastWatchedEpochSec DESC LIMIT :limit")
    fun observeRecents(limit: Int = 30): Flow<List<RecentChannelEntity>>

    @Query("SELECT * FROM recent_channels ORDER BY lastWatchedEpochSec DESC LIMIT :limit")
    suspend fun getRecents(limit: Int = 30): List<RecentChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(recent: RecentChannelEntity)

    @Query("DELETE FROM recent_channels WHERE channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans()

    @Query("DELETE FROM recent_channels")
    suspend fun clearAll()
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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(pref: ChannelPrefEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(prefs: List<ChannelPrefEntity>)

    @Query("DELETE FROM channel_prefs WHERE channelId NOT IN (SELECT channelId FROM channels)")
    suspend fun deleteOrphans()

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(reminder: ReminderEntity)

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
    @Query("SELECT * FROM playback_progress ORDER BY updatedAtEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 30): Flow<List<PlaybackProgressEntity>>

    @Query("SELECT * FROM playback_progress WHERE itemKey = :itemKey LIMIT 1")
    suspend fun getByKey(itemKey: String): PlaybackProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlaybackProgressEntity)

    @Query("DELETE FROM playback_progress WHERE itemKey = :itemKey")
    suspend fun deleteByKey(itemKey: String)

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

    @Query("SELECT * FROM extra_epg_sources WHERE enabled = 1 ORDER BY name ASC, id ASC")
    suspend fun getEnabled(): List<ExtraEpgSourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ExtraEpgSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ExtraEpgSourceEntity>)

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

    @Query("DELETE FROM auto_dvr_rules WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM auto_dvr_rules")
    suspend fun deleteAll()
}
