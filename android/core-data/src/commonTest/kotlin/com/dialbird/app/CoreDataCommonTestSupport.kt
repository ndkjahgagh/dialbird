package com.dialbird.app

import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Shared multiplatform lock-free [VodDownloadDao] fake matching real Room semantics:
 * live [MutableStateFlow]-backed [observeForProfile] and `ORDER BY updatedAtEpochMs DESC`.
 */
internal class SharedFakeVodDownloadDao : VodDownloadDao {
    private val rows = MutableStateFlow<Map<String, VodDownloadEntity>>(emptyMap())

    override fun observeForProfile(profileId: String): Flow<List<VodDownloadEntity>> =
        rows.map { map ->
            map.values
                .filter { it.profileId == profileId }
                .sortedByDescending { it.updatedAtEpochMs }
        }

    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        rows.value.values
            .filter { it.profileId == profileId }
            .sortedByDescending { it.updatedAtEpochMs }

    override suspend fun completedPlexEpisodes(
        profileId: String,
        server: String,
        series: String?,
        user: String?,
    ): List<VodDownloadEntity> = getForProfile(profileId).filter {
        it.sourceId == "plex" && it.itemKind == "plex_episode" && it.status == VodDownloadEntity.STATUS_COMPLETED &&
            it.plexServerMachineId == server && (series == null || it.seriesId == series) &&
            (user == null || it.plexUserUuid == user)
    }

    override suspend fun getAll(): List<VodDownloadEntity> =
        rows.value.values.sortedByDescending { it.updatedAtEpochMs }

    override suspend fun getById(downloadId: String): VodDownloadEntity? =
        rows.value[downloadId]

    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        rows.value.values
            .filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId }
            .sortedByDescending { it.updatedAtEpochMs }

    override suspend fun upsert(entity: VodDownloadEntity) {
        rows.update { it + (entity.downloadId to entity) }
    }

    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        rows.update { current ->
            val cur = current[downloadId] ?: return@update current
            current + (
                downloadId to cur.copy(
                    bytesDownloaded = bytesDownloaded,
                    totalBytes = totalBytes,
                    status = status,
                    errorDetail = errorDetail,
                    updatedAtEpochMs = updatedAtEpochMs,
                )
                )
        }
    }

    override suspend fun deleteById(downloadId: String) {
        rows.update { it - downloadId }
    }

    override suspend fun deleteForProfile(profileId: String) {
        rows.update { current -> current.filterValues { it.profileId != profileId } }
    }
}

/** Shared multiplatform lock-free in-memory [VodMetadataCacheDao] fake. */
internal class SharedFakeVodMetadataCacheDao : VodMetadataCacheDao {
    private val rows = MutableStateFlow<Map<String, VodMetadataCacheEntity>>(emptyMap())

    override suspend fun getByKey(cacheKey: String): VodMetadataCacheEntity? = rows.value[cacheKey]

    override suspend fun upsert(entity: VodMetadataCacheEntity) {
        rows.update { it + (entity.cacheKey to entity) }
    }

    override suspend fun pruneOlderThan(cutoffSec: Long) {
        rows.update { current -> current.filterValues { it.fetchedAtEpochSec >= cutoffSec } }
    }
}
