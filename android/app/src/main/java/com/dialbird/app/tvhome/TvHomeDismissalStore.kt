package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.data.db.PlaybackProgressEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Tracks 90-day Android TV Home / Watch Next user dismissals and verifies TvProvider row state
 * fail-closed before applying exported launcher broadcast mutations.
 */
@SuppressLint("RestrictedApi")
internal object TvHomeDismissalStore {
    const val PREF_WATCH_NEXT_DISMISSED_MAP = "tv_home_watch_next_dismissed_map"
    const val PREF_PREVIEW_DISMISSED_MAP = "tv_home_preview_dismissed_map"
    const val PREF_WATCH_NEXT_ID_MAP = "tv_home_watch_next_id_map"
    const val PREF_PREVIEW_ID_MAP = "tv_home_preview_id_map"
    const val MAX_DISMISSED_ENTRIES = 128
    const val MAX_PROGRAM_ID_MAP_ENTRIES = 128
    const val DISMISSED_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L

    internal data class QueriedProgramRow(
        val providerId: String?,
        val browsable: Int?,
        val packageName: String? = null,
    )

    /**
     * Fail closed (`P0-12`): only record a 90-day dismissal when TvProvider confirms the row exists
     * AND has `browsable == 0`. Missing/deleted rows (`rowInfo == null`) or still-browsable rows
     * (`browsable != 0`) are rejected so external apps cannot sweep integer IDs to poison dismissals.
     */
    internal fun shouldAcceptBrowsableDisabled(rowInfo: QueriedProgramRow?, expectedPackageName: String? = null): Boolean {
        if (rowInfo == null || rowInfo.browsable != 0) return false
        if (!expectedPackageName.isNullOrBlank() && !rowInfo.packageName.isNullOrBlank() &&
            rowInfo.packageName != expectedPackageName
        ) {
            return false
        }
        return true
    }

    /**
     * Fail closed (`P0-12`): `PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT` must verify an actual owned
     * TvProvider row (matching Dialbird's package when reported and carrying a Dialbird provider ID)
     * before clearing user dismissals or invalidating sync caches.
     */
    internal fun resolveVerifiedAddedToWatchNextProviderId(
        watchNextProgramId: Long,
        watchNextRow: QueriedProgramRow?,
        previewProgramId: Long,
        previewRow: QueriedProgramRow?,
        expectedPackageName: String? = null,
    ): String? {
        fun isOwnedRow(row: QueriedProgramRow?): Boolean {
            if (row == null) return false
            if (!expectedPackageName.isNullOrBlank() && !row.packageName.isNullOrBlank() &&
                row.packageName != expectedPackageName
            ) {
                return false
            }
            return !row.providerId.isNullOrBlank()
        }

        val wnOwned = watchNextProgramId > 0L && isOwnedRow(watchNextRow)
        val pvOwned = previewProgramId > 0L && isOwnedRow(previewRow)
        if (watchNextProgramId > 0L && !wnOwned) return null
        if (previewProgramId > 0L && !pvOwned) return null
        if (!wnOwned && !pvOwned) return null

        val wnId = watchNextRow?.providerId?.trim()?.takeIf { it.isNotEmpty() }
        val pvId = previewRow?.providerId?.trim()?.takeIf { it.isNotEmpty() }
        if (wnId != null && pvId != null) {
            val wnNorm = normalizeDismissalKey(wnId).removePrefix("ch:").removePrefix("channel:")
            val pvNorm = normalizeDismissalKey(pvId).removePrefix("ch:").removePrefix("channel:")
            if (wnNorm != pvNorm) return null
        }
        return wnId ?: pvId
    }

    fun normalizeDismissalKey(key: String?): String =
        key?.trim()?.lowercase(Locale.ROOT).orEmpty()

    fun pruneAndMergeDismissedMap(
        existing: Map<String, Long>,
        keysToAdd: Collection<String> = emptyList(),
        keysToRemove: Collection<String> = emptyList(),
        dismissedAtMs: Long = System.currentTimeMillis(),
        maxEntries: Int = MAX_DISMISSED_ENTRIES,
        maxAgeMs: Long = DISMISSED_RETENTION_MS,
        nowMs: Long = dismissedAtMs,
    ): Map<String, Long> {
        if (maxEntries <= 0) return emptyMap()
        val removeSet = keysToRemove.mapNotNullTo(HashSet()) { k -> normalizeDismissalKey(k).takeIf { it.isNotEmpty() } }
        val merged = LinkedHashMap<String, Long>()
        for ((rawKey, ts) in existing) {
            val k = normalizeDismissalKey(rawKey)
            if (k.isEmpty() || k in removeSet) continue
            if (ts <= 0L) continue
            if (ts != Long.MAX_VALUE && maxAgeMs > 0L && nowMs - ts > maxAgeMs) continue
            val prev = merged[k]
            if (prev == null || ts > prev) {
                merged[k] = ts
            }
        }
        for (rawKey in keysToAdd) {
            val k = normalizeDismissalKey(rawKey)
            if (k.isEmpty() || k in removeSet) continue
            val prev = merged[k]
            if (prev == null || dismissedAtMs >= prev) {
                merged[k] = dismissedAtMs
            }
        }
        if (merged.size <= maxEntries) return merged
        return merged.entries
            .sortedByDescending { it.value }
            .take(maxEntries)
            .associateTo(LinkedHashMap(maxEntries)) { it.key to it.value }
    }

    fun pruneProgramIdMap(
        existing: Map<String, String>,
        updates: Map<String, String> = emptyMap(),
        maxEntries: Int = MAX_PROGRAM_ID_MAP_ENTRIES,
    ): Map<String, String> {
        if (maxEntries <= 0) return emptyMap()
        val merged = LinkedHashMap<String, String>()
        for ((k, v) in existing) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) merged[ck] = cv
        }
        for ((k, v) in updates) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) {
                merged.remove(ck)
                merged[ck] = cv
            }
        }
        if (merged.size <= maxEntries) return merged
        val dropCount = merged.size - maxEntries
        val iter = merged.entries.iterator()
        repeat(dropCount) {
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        return merged
    }

    fun isWatchNextItemDismissed(
        item: PlaybackProgressEntity,
        targetIdentity: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean {
        if (dismissedAtByKey.isEmpty()) return false
        val keyNorm = normalizeDismissalKey(item.itemKey)
        val targetNorm = normalizeDismissalKey(targetIdentity)
        val dismissedAt = maxOf(
            dismissedAtByKey[keyNorm] ?: Long.MIN_VALUE,
            dismissedAtByKey[targetNorm] ?: Long.MIN_VALUE,
        )
        if (dismissedAt == Long.MIN_VALUE) return false
        return item.updatedAtEpochMs <= dismissedAt
    }

    fun isPlexItemDismissed(
        ratingKey: String,
        serverMachineId: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean {
        if (dismissedAtByKey.isEmpty()) return false
        val cleanKey = normalizeDismissalKey(ratingKey)
        if (cleanKey.isEmpty()) return false
        if (cleanKey in dismissedAtByKey) return true
        val cleanServer = normalizeDismissalKey(serverMachineId)
        if (cleanServer.isNotEmpty() && "${TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX}$cleanServer:$cleanKey" in dismissedAtByKey) {
            return true
        }
        val suffix = ":$cleanKey"
        return if (cleanServer.isEmpty()) {
            dismissedAtByKey.keys.any { it.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX) && it.endsWith(suffix) }
        } else {
            false
        }
    }

    fun matchingDismissalKeysForPlaybackId(
        playedId: String,
        existingKeys: Set<String>,
    ): Set<String> {
        val normId = normalizeDismissalKey(playedId)
        if (normId.isEmpty() || existingKeys.isEmpty()) return emptySet()
        val exactCandidates = setOf(
            normId,
            "channel:$normId",
            "replay:$normId",
            "recording:$normId",
            "dvr:$normId",
            "catchup:$normId",
            "live:$normId",
            "vod:$normId",
            "offline_vod:$normId",
            "ch:$normId",
            "game:$normId",
        )
        val catchupPrefix = "catchup:$normId:"
        val plexSuffix = ":$normId"
        return existingKeys.filterTo(HashSet()) { k ->
            k in exactCandidates ||
                k.startsWith(catchupPrefix) ||
                (k.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX) && k.endsWith(plexSuffix))
        }
    }

    fun readDismissedMap(context: Context, prefKey: String): Map<String, Long> {
        val raw = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        val parsed = runCatching {
            TvHomeChannelPublisher.tvHomeJson.decodeFromString<Map<String, Long>>(raw)
        }.getOrDefault(emptyMap())
        return pruneAndMergeDismissedMap(parsed)
    }

    fun writeDismissedMap(context: Context, prefKey: String, map: Map<String, Long>) {
        val prefs = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
        if (map.isEmpty()) {
            prefs.edit { remove(prefKey) }
        } else {
            val encoded = TvHomeChannelPublisher.tvHomeJson.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.serializer<String>(),
                    kotlinx.serialization.serializer<Long>(),
                ),
                map,
            )
            prefs.edit { putString(prefKey, encoded) }
        }
    }

    fun readProgramIdMap(context: Context, prefKey: String): Map<String, String> {
        val raw = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        return runCatching {
            TvHomeChannelPublisher.tvHomeJson.decodeFromString<Map<String, String>>(raw)
        }.getOrDefault(emptyMap())
    }

    fun recordProgramIdMappings(context: Context, prefKey: String, updates: Map<String, String>) {
        if (updates.isEmpty()) return
        val existing = readProgramIdMap(context, prefKey)
        val pruned = pruneProgramIdMap(existing, updates)
        if (pruned == existing) return
        val prefs = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = TvHomeChannelPublisher.tvHomeJson.encodeToString(
            kotlinx.serialization.builtins.MapSerializer(
                kotlinx.serialization.serializer<String>(),
                kotlinx.serialization.serializer<String>(),
            ),
            pruned,
        )
        prefs.edit { putString(prefKey, encoded) }
    }

    private fun queryProgramRowInfo(
        resolver: ContentResolver,
        programUri: Uri,
        isWatchNext: Boolean,
    ): QueriedProgramRow? = runCatching {
        val idCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID
        }
        val intentCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_INTENT_URI
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_INTENT_URI
        }
        val browsableCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_BROWSABLE
        }
        val pkgCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_PACKAGE_NAME
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_PACKAGE_NAME
        }
        resolver.query(programUri, arrayOf(idCol, intentCol, browsableCol, pkgCol), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@runCatching null
            val browsable = if (cursor.isNull(2)) null else cursor.getInt(2)
            val pkg = if (cursor.columnCount > 3 && !cursor.isNull(3)) cursor.getString(3)?.trim() else null
            val providerId = if (cursor.isNull(0)) "" else cursor.getString(0).orEmpty().trim()
            val resolvedId = if (providerId.isNotEmpty()) {
                providerId
            } else {
                val intentUriStr = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty().trim()
                if (intentUriStr.isNotEmpty()) {
                    TvDeepLinkParser.resolveProviderIdFromIntentUri(intentUriStr.toUri())
                } else {
                    null
                }
            }
            QueriedProgramRow(providerId = resolvedId, browsable = browsable, packageName = pkg)
        }
    }.getOrNull()

    suspend fun handleWatchNextBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        if (programId <= 0L) return@withContext
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
        TvHomeChannelPublisher.syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val programUri = TvContractCompat.buildWatchNextProgramUri(programId)
                val rowInfo = queryProgramRowInfo(resolver, programUri, isWatchNext = true)
                if (!shouldAcceptBrowsableDisabled(rowInfo, appContext.packageName)) {
                    return@runCatching
                }
                val providerId = rowInfo?.providerId
                    ?: readProgramIdMap(appContext, PREF_WATCH_NEXT_ID_MAP)[programId.toString()]
                if (!providerId.isNullOrBlank()) {
                    val existing = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                    val updated = pruneAndMergeDismissedMap(
                        existing = existing,
                        keysToAdd = listOf(providerId),
                        dismissedAtMs = nowMs,
                    )
                    writeDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP, updated)
                }
                TvHomeChannelPublisher.safeProviderDelete(resolver, programUri)
                TvWatchNextPublisher.invalidateWatchNextHashes()
            }
        }
    }

    suspend fun handlePreviewProgramBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        if (programId <= 0L) return@withContext
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
        TvHomeChannelPublisher.syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val programUri = TvContractCompat.buildPreviewProgramUri(programId)
                val rowInfo = queryProgramRowInfo(resolver, programUri, isWatchNext = false)
                if (!shouldAcceptBrowsableDisabled(rowInfo, appContext.packageName)) {
                    return@runCatching
                }
                val providerId = rowInfo?.providerId
                    ?: readProgramIdMap(appContext, PREF_PREVIEW_ID_MAP)[programId.toString()]
                if (!providerId.isNullOrBlank()) {
                    val existing = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                    val updated = pruneAndMergeDismissedMap(
                        existing = existing,
                        keysToAdd = listOf(providerId),
                        dismissedAtMs = nowMs,
                    )
                    writeDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP, updated)
                }
                TvHomeChannelPublisher.safeProviderDelete(resolver, programUri)
                TvPreviewChannelPublisher.invalidateHomeHash()
            }
        }
    }

    suspend fun handlePreviewProgramAddedToWatchNext(
        context: Context,
        previewProgramId: Long,
        watchNextProgramId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
        TvHomeChannelPublisher.syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val watchNextRow = if (watchNextProgramId > 0L) {
                    queryProgramRowInfo(
                        resolver,
                        TvContractCompat.buildWatchNextProgramUri(watchNextProgramId),
                        isWatchNext = true,
                    )
                } else {
                    null
                }
                val previewRow = if (previewProgramId > 0L) {
                    queryProgramRowInfo(
                        resolver,
                        TvContractCompat.buildPreviewProgramUri(previewProgramId),
                        isWatchNext = false,
                    )
                } else {
                    null
                }
                val resolvedId = resolveVerifiedAddedToWatchNextProviderId(
                    watchNextProgramId = watchNextProgramId,
                    watchNextRow = watchNextRow,
                    previewProgramId = previewProgramId,
                    previewRow = previewRow,
                    expectedPackageName = appContext.packageName,
                ) ?: return@runCatching
                if (watchNextProgramId > 0L) {
                    recordProgramIdMappings(
                        appContext,
                        PREF_WATCH_NEXT_ID_MAP,
                        mapOf(watchNextProgramId.toString() to resolvedId),
                    )
                }
                val normId = normalizeDismissalKey(resolvedId)
                val channelId = if (normId.startsWith("ch:")) normId.removePrefix("ch:") else normId
                val wnDismissed = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                val wnMatches = matchingDismissalKeysForPlaybackId(channelId, wnDismissed.keys) + normId
                if (wnMatches.any { it in wnDismissed }) {
                    writeDismissedMap(
                        appContext,
                        PREF_WATCH_NEXT_DISMISSED_MAP,
                        pruneAndMergeDismissedMap(wnDismissed, keysToRemove = wnMatches, nowMs = nowMs),
                    )
                    TvWatchNextPublisher.invalidateWatchNextHashes()
                }
                val pvDismissed = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                val pvMatches = matchingDismissalKeysForPlaybackId(channelId, pvDismissed.keys) + normId
                if (pvMatches.any { it in pvDismissed }) {
                    writeDismissedMap(
                        appContext,
                        PREF_PREVIEW_DISMISSED_MAP,
                        pruneAndMergeDismissedMap(pvDismissed, keysToRemove = pvMatches, nowMs = nowMs),
                    )
                    TvPreviewChannelPublisher.invalidateHomeHash()
                }
            }
        }
    }

    fun unDismissItemOnPlayback(context: Context, playedId: String) {
        if (playedId.isBlank()) return
        val appContext = context.applicationContext ?: context
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return
        TvHomeChannelPublisher.publisherScope.launch {
            TvHomeChannelPublisher.syncMutex.withLock {
                runCatching {
                    val wnDismissed = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                    val wnMatches = matchingDismissalKeysForPlaybackId(playedId, wnDismissed.keys)
                    if (wnMatches.isNotEmpty()) {
                        writeDismissedMap(
                            appContext,
                            PREF_WATCH_NEXT_DISMISSED_MAP,
                            pruneAndMergeDismissedMap(wnDismissed, keysToRemove = wnMatches),
                        )
                        TvWatchNextPublisher.invalidateWatchNextHashes()
                    }
                    val pvDismissed = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                    val pvMatches = matchingDismissalKeysForPlaybackId(playedId, pvDismissed.keys)
                    if (pvMatches.isNotEmpty()) {
                        writeDismissedMap(
                            appContext,
                            PREF_PREVIEW_DISMISSED_MAP,
                            pruneAndMergeDismissedMap(pvDismissed, keysToRemove = pvMatches),
                        )
                        TvPreviewChannelPublisher.invalidateHomeHash()
                    }
                }
            }
        }
    }
}
