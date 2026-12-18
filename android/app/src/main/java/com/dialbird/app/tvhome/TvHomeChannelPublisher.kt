package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale

/**
 * Facade publishing Dialbird's Android TV Home Preview Channel and Watch Next shelf.
 * Delegates cohesive responsibilities to [TvDeepLinkParser], [TvPosterCache],
 * [TvHomeDismissalStore], [TvPreviewChannelPublisher], and [TvWatchNextPublisher].
 */
@SuppressLint("RestrictedApi")
object TvHomeChannelPublisher {
    const val DEEP_LINK_SCHEME = TvDeepLinkParser.DEEP_LINK_SCHEME
    const val HOST_CHANNEL = TvDeepLinkParser.HOST_CHANNEL
    const val HOST_REPLAY = TvDeepLinkParser.HOST_REPLAY
    const val HOST_RECORDING = TvDeepLinkParser.HOST_RECORDING
    const val HOST_CATCHUP = TvDeepLinkParser.HOST_CATCHUP
    const val HOST_HOME = TvDeepLinkParser.HOST_HOME
    const val HOST_PLEX = TvDeepLinkParser.HOST_PLEX
    const val HOST_OFFLINE_VOD = TvDeepLinkParser.HOST_OFFLINE_VOD

    internal const val PREFS_NAME = "dialbird_prefs"
    internal const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
    internal const val HOME_CHANNEL_PROVIDER_ID = "dialbird_live_home"
    internal const val PLEX_WATCH_NEXT_PREFIX = "plex:"
    internal const val MAX_DISMISSED_ENTRIES = TvHomeDismissalStore.MAX_DISMISSED_ENTRIES
    internal const val MAX_PROGRAM_ID_MAP_ENTRIES = TvHomeDismissalStore.MAX_PROGRAM_ID_MAP_ENTRIES
    internal const val DISMISSED_RETENTION_MS = TvHomeDismissalStore.DISMISSED_RETENTION_MS

    internal val tvHomeJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    internal val syncMutex = Mutex()
    internal val publisherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var tvHomeSupportedCache: Boolean? = null

    sealed interface DeepLinkTarget {
        data class Channel(val channelId: String) : DeepLinkTarget
        data class Replay(val replayId: String) : DeepLinkTarget
        data class Recording(val recordingId: String) : DeepLinkTarget
        data class Catchup(val channelId: String, val startEpochSec: Long) : DeepLinkTarget
        data class Plex(val serverMachineId: String, val ratingKey: String) : DeepLinkTarget
        data class OfflineVod(val downloadId: String) : DeepLinkTarget
        data object Home : DeepLinkTarget
    }

    // ==================== DEEP LINKS ====================

    fun channelDeepLink(channelId: String): Uri = TvDeepLinkParser.channelDeepLink(channelId)
    fun replayDeepLink(replayId: String): Uri = TvDeepLinkParser.replayDeepLink(replayId)
    fun recordingDeepLink(recordingId: String): Uri = TvDeepLinkParser.recordingDeepLink(recordingId)
    fun catchupDeepLink(channelId: String, startEpochSec: Long): Uri =
        TvDeepLinkParser.catchupDeepLink(channelId, startEpochSec)
    fun homeDeepLink(): Uri = TvDeepLinkParser.homeDeepLink()
    fun plexDeepLink(serverMachineId: String, ratingKey: String): Uri =
        TvDeepLinkParser.plexDeepLink(serverMachineId, ratingKey)
    fun offlineVodDeepLink(downloadId: String): Uri = TvDeepLinkParser.offlineVodDeepLink(downloadId)
    fun parseDeepLink(uri: Uri?): DeepLinkTarget? = TvDeepLinkParser.parseDeepLink(uri)

    internal fun parseDeepLinkParts(
        scheme: String?,
        authority: String?,
        pathSegments: List<String>,
    ): DeepLinkTarget? = TvDeepLinkParser.parseDeepLinkParts(scheme, authority, pathSegments)

    internal fun resolveProviderIdFromIntentUri(uri: Uri?): String? =
        TvDeepLinkParser.resolveProviderIdFromIntentUri(uri)

    internal fun resolveProviderIdFromDeepLinkTarget(target: DeepLinkTarget): String? =
        TvDeepLinkParser.resolveProviderIdFromDeepLinkTarget(target)

    // ==================== CAPABILITY & CACHE ====================

    fun invalidateCache() {
        TvPreviewChannelPublisher.invalidateAll()
        TvWatchNextPublisher.invalidateWatchNextHashes()
    }

    fun isTvHomeSupported(context: Context): Boolean {
        tvHomeSupportedCache?.let { return it }
        val supported = runCatching {
            context.applicationContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
        tvHomeSupportedCache = supported
        return supported
    }

    internal suspend fun resolveActiveProfile(appContext: Context): UserProfileEntity? {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: UserProfileEntity.DEFAULT_ID
        return runSuspendCatching {
            DialbirdDatabase.getInstance(appContext).userProfileDao().getById(savedId)
        }.getOrNull()
    }

    internal fun resolveExternalRules(
        appContext: Context,
        activeProfile: UserProfileEntity?,
    ): ParentRules {
        val raw = ParentalControls(appContext).rules()
        val safeProfile = activeProfile ?: UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Restricted",
            isKidsProfile = true,
        )
        return ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(raw, safeProfile))
    }

    // ==================== PREVIEW CHANNEL ====================

    suspend fun syncHomeChannel(
        context: Context,
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity> = favoriteChannels,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        preserveExistingLiveCards: Boolean = false,
    ) = TvPreviewChannelPublisher.syncHomeChannel(
        context = context,
        favoriteChannels = favoriteChannels,
        liveGames = liveGames,
        allEnabledChannels = allEnabledChannels,
        channelPrefs = channelPrefs,
        preserveExistingLiveCards = preserveExistingLiveCards,
    )

    internal fun computeExpiredProviderIds(
        expiryByProviderId: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> = TvHomeLiveExpiryPolicy.expiredIds(expiryByProviderId, nowMs)

    suspend fun pruneExpiredLivePrograms(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = TvPreviewChannelPublisher.pruneExpiredLivePrograms(context, nowMs)

    internal fun queryPublishedChannelIds(context: Context): Set<String> =
        TvPreviewChannelPublisher.queryPublishedChannelIds(context)

    suspend fun refreshPublishedPosterArt(
        context: Context,
        allEnabledChannels: List<ChannelEntity>,
    ): Int = TvPreviewChannelPublisher.refreshPublishedPosterArt(context, allEnabledChannels)

    // ==================== WATCH NEXT ====================

    internal fun isWatchNextItemModuleEnabled(
        itemType: String,
        iptvLiveEnabled: Boolean,
        sportsEnabled: Boolean,
        dvrEnabled: Boolean,
        iptvVodEnabled: Boolean = true,
        plexEnabled: Boolean = true,
        offlineSourceType: String? = null,
    ): Boolean = TvWatchNextPublisher.isWatchNextItemModuleEnabled(
        itemType = itemType,
        iptvLiveEnabled = iptvLiveEnabled,
        sportsEnabled = sportsEnabled,
        dvrEnabled = dvrEnabled,
        iptvVodEnabled = iptvVodEnabled,
        plexEnabled = plexEnabled,
        offlineSourceType = offlineSourceType,
    )

    internal fun selectEligibleWatchNextItems(
        items: List<PlaybackProgressEntity>,
        iptvLiveEnabled: Boolean = true,
        sportsEnabled: Boolean = true,
        dvrEnabled: Boolean = true,
        maxItems: Int = 12,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
        iptvVodEnabled: Boolean = true,
        plexEnabled: Boolean = true,
        offlineSourceTypeByDownloadId: Map<String, String> = emptyMap(),
    ): List<PlaybackProgressEntity> = TvWatchNextPublisher.selectEligibleWatchNextItems(
        items = items,
        iptvLiveEnabled = iptvLiveEnabled,
        sportsEnabled = sportsEnabled,
        dvrEnabled = dvrEnabled,
        maxItems = maxItems,
        dismissedAtByKey = dismissedAtByKey,
        iptvVodEnabled = iptvVodEnabled,
        plexEnabled = plexEnabled,
        offlineSourceTypeByDownloadId = offlineSourceTypeByDownloadId,
    )

    internal fun isPlexEpisodeItem(item: PlexMediaItem): Boolean =
        TvWatchNextPublisher.isPlexEpisodeItem(item)

    internal fun selectEligiblePlexWatchNextItems(
        items: List<PlexMediaItem>,
        rules: ParentRules,
        maxItems: Int = 12,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
        serverMachineId: String = "",
        activeProfile: UserProfileEntity? = null,
    ): List<PlexMediaItem> = TvWatchNextPublisher.selectEligiblePlexWatchNextItems(
        items = items,
        rules = rules,
        maxItems = maxItems,
        dismissedAtByKey = dismissedAtByKey,
        serverMachineId = serverMachineId,
        activeProfile = activeProfile,
    )

    suspend fun publishWatchNext(
        context: Context,
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording> = emptyList(),
        allEnabledChannels: List<ChannelEntity> = emptyList(),
        liveReplayIds: Set<String>? = null,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ) = TvWatchNextPublisher.publishWatchNext(
        context = context,
        progressItems = progressItems,
        recordings = recordings,
        allEnabledChannels = allEnabledChannels,
        liveReplayIds = liveReplayIds,
        channelPrefs = channelPrefs,
        channelsByIdOverride = channelsByIdOverride,
        channelsByFeedKey = channelsByFeedKey,
        channelsByNormTitle = channelsByNormTitle,
    )

    suspend fun clearPlexWatchNext(context: Context) = TvWatchNextPublisher.clearPlexWatchNext(context)

    internal fun isPlexWatchNextSessionAuthorized(
        plexConfig: PlexConfig,
        latestCfg: PlexConfig?,
        hasActiveProfile: Boolean,
        plexModuleEnabled: Boolean,
        rulesRestrictedLockedReplays: Boolean,
    ): Boolean = TvWatchNextPublisher.isPlexWatchNextSessionAuthorized(
        plexConfig = plexConfig,
        latestCfg = latestCfg,
        hasActiveProfile = hasActiveProfile,
        plexModuleEnabled = plexModuleEnabled,
        rulesRestrictedLockedReplays = rulesRestrictedLockedReplays,
    )

    suspend fun publishPlexWatchNext(
        context: Context,
        items: List<PlexMediaItem>,
        plexConfig: PlexConfig,
        activeBaseUrl: String = "",
    ) = TvWatchNextPublisher.publishPlexWatchNext(context, items, plexConfig, activeBaseUrl)

    // ==================== DISMISSALS ====================

    internal fun normalizeDismissalKey(key: String?): String =
        TvHomeDismissalStore.normalizeDismissalKey(key)

    internal fun pruneAndMergeDismissedMap(
        existing: Map<String, Long>,
        keysToAdd: Collection<String> = emptyList(),
        keysToRemove: Collection<String> = emptyList(),
        dismissedAtMs: Long = System.currentTimeMillis(),
        maxEntries: Int = MAX_DISMISSED_ENTRIES,
        maxAgeMs: Long = DISMISSED_RETENTION_MS,
        nowMs: Long = dismissedAtMs,
    ): Map<String, Long> = TvHomeDismissalStore.pruneAndMergeDismissedMap(
        existing = existing,
        keysToAdd = keysToAdd,
        keysToRemove = keysToRemove,
        dismissedAtMs = dismissedAtMs,
        maxEntries = maxEntries,
        maxAgeMs = maxAgeMs,
        nowMs = nowMs,
    )

    internal fun pruneProgramIdMap(
        existing: Map<String, String>,
        updates: Map<String, String> = emptyMap(),
        maxEntries: Int = MAX_PROGRAM_ID_MAP_ENTRIES,
    ): Map<String, String> = TvHomeDismissalStore.pruneProgramIdMap(existing, updates, maxEntries)

    internal fun isWatchNextItemDismissed(
        item: PlaybackProgressEntity,
        targetIdentity: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean = TvHomeDismissalStore.isWatchNextItemDismissed(item, targetIdentity, dismissedAtByKey)

    internal fun isPlexItemDismissed(
        ratingKey: String,
        serverMachineId: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean = TvHomeDismissalStore.isPlexItemDismissed(ratingKey, serverMachineId, dismissedAtByKey)

    internal fun matchingDismissalKeysForPlaybackId(
        playedId: String,
        existingKeys: Set<String>,
    ): Set<String> = TvHomeDismissalStore.matchingDismissalKeysForPlaybackId(playedId, existingKeys)

    suspend fun handleWatchNextBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = TvHomeDismissalStore.handleWatchNextBrowsableDisabled(context, programId, nowMs)

    suspend fun handlePreviewProgramBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = TvHomeDismissalStore.handlePreviewProgramBrowsableDisabled(context, programId, nowMs)

    suspend fun handlePreviewProgramAddedToWatchNext(
        context: Context,
        previewProgramId: Long,
        watchNextProgramId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = TvHomeDismissalStore.handlePreviewProgramAddedToWatchNext(
        context = context,
        previewProgramId = previewProgramId,
        watchNextProgramId = watchNextProgramId,
        nowMs = nowMs,
    )

    fun unDismissItemOnPlayback(context: Context, playedId: String) =
        TvHomeDismissalStore.unDismissItemOnPlayback(context, playedId)

    // ==================== POSTERS ====================

    internal fun ensurePosterNamingMigrated(context: Context): Boolean =
        TvPosterCache.ensurePosterNamingMigrated(context)

    internal fun posterUrlAdmission(
        rawUrl: String?,
        configured: Set<LanArtworkOriginPolicy.Pin>,
    ): Pair<String, LanArtworkOriginPolicy.Pin?>? =
        TvPosterCache.posterUrlAdmission(rawUrl, configured)

    internal fun safePosterUri(
        rawUrl: String?,
        fallback: Uri,
        dnsLookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Uri = TvPosterCache.safePosterUri(rawUrl, fallback, dnsLookup)

    // ==================== SHARED PROVIDER HELPERS ====================

    internal fun hashDesiredContent(desired: Map<String, ContentValues>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((k, v) in desired) {
            md.update(k.toByteArray(Charsets.UTF_8))
            md.update(0)
            for (key in v.keySet().sorted()) {
                md.update(key.toByteArray(Charsets.UTF_8))
                md.update('='.code.toByte())
                md.update((v.get(key)?.toString() ?: "").toByteArray(Charsets.UTF_8))
                md.update(';'.code.toByte())
            }
            md.update('\n'.code.toByte())
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    internal fun safeProviderInsertAndParseId(resolver: ContentResolver, uri: Uri, values: ContentValues): Long? =
        runCatching {
            val inserted = resolver.insert(uri, values) ?: return@runCatching null
            ContentUris.parseId(inserted)
        }.getOrNull()

    internal fun safeProviderUpdate(resolver: ContentResolver, uri: Uri, values: ContentValues): Boolean =
        runCatching { resolver.update(uri, values, null, null) >= 0 }.getOrDefault(false)

    internal fun safeProviderDelete(resolver: ContentResolver, uri: Uri): Boolean =
        runCatching { resolver.delete(uri, null, null) >= 0 }.getOrDefault(false)
}
