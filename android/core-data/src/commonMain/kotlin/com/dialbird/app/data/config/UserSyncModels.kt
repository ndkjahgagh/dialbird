package com.dialbird.app.data.config

import com.dialbird.app.data.db.UserProfileEntity
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

@Serializable
data class SyncedProfile(
    val id: String,
    val name: String,
    val avatarColor: String = "#38BDF8",
    val isKidsProfile: Boolean = false,
    val pinHash: String = "",
    val allowedGroupsJson: String? = null,
    val countryFilterJson: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    val plexHomeUserUuid: String? = null,
    /** Older clients omit a null Plex field. A known null explicitly unlinks the profile. */
    val plexHomeBindingKnown: Boolean = plexHomeUserUuid != null,
) {
    internal fun effectivePlexHomeUserUuid(previous: String?): String? =
        if (!plexHomeBindingKnown && plexHomeUserUuid == null) previous
        else plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() }
}

@Serializable
data class SyncedFavorite(
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val channelId: String,
    val addedEpochSec: Long = 0L,
    val sortOrder: Int = 0,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

@Serializable
data class SyncedWatchProgress(
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val itemKey: String,
    val itemType: String,
    val itemId: String,
    val title: String,
    val channelId: String? = null,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtEpochMs: Long,
    val partIndex: Int = 0,
    val partPositionMs: Long = 0L,
    val deleted: Boolean = false,
    /** Blank from devices that do not store it. */
    val contentRating: String = "",
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

@Serializable
data class SyncedChannelPref(
    val channelId: String,
    val hidden: Boolean = false,
    val customEpgTvgId: String = "",
    val epgOffsetMinutes: Int = 0,
    val preferredVideoDecoder: String = "AUTO",
    val preferredAudioMode: String = "AUTO",
    val audioOffsetMs: Int = 0,
    val customSortOrder: Int = 0,
    val customTitle: String? = null,
    val customGroup: String? = null,
    val backupChannelId: String? = null,
    val preferredEngine: String = "AUTO",
    val audioGainPercent: Int = 100,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    // Older peers omit this field. An explicit empty list clears the additional slots.
    val backupChannelIds: List<String>? = null,
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

@Serializable
data class SyncedGroupPref(
    val groupKey: String,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

@Serializable
data class SyncedUxSettings(
    val showFormatBadges: Boolean = true,
    val subUseMargins: Boolean = false,
    val simpleTvMode: Boolean = false,
    val rewindOnResumeSec: Int = 0,
    val watchedThresholdPercent: Int = 90,
    val dohEnabled: Boolean = false,
    val dohProvider: String = "cloudflare",
    val updatedAtEpochMs: Long = 0L,
) {
    fun normalized(): SyncedUxSettings = copy(
        rewindOnResumeSec = rewindOnResumeSec.coerceIn(0, 30),
        watchedThresholdPercent = watchedThresholdPercent.coerceIn(75, 98),
        dohProvider = normalizeDohProviderId(dohProvider),
    )

    companion object {
        val VALID_DOH_PROVIDERS: Set<String> = setOf("cloudflare", "quad9", "google")

        fun normalizeDohProviderId(raw: String?): String {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return if (clean in VALID_DOH_PROVIDERS) clean else "cloudflare"
        }
    }
}

@Serializable
data class VodWatchlistItem(
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val itemKey: String,
    val itemKind: String,
    val itemId: String,
    val sourceId: String = "",
    val title: String,
    val posterUrl: String = "",
    val year: String = "",
    val serverIdentity: String = "",
    val userIdentity: String = "",
    val contentRating: String = "",
    val categoryName: String = "",
    val addedAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    /** Null means this legacy entry has no verified provider classification. */
    val isAdult: Boolean? = null,
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

/** Generic Apple names and typed Compose names refer to the same library item. */
fun watchlistKind(kind: String, source: String): String {
    val clean = kind.trim().lowercase()
    return when {
        source == "jellyfin" && clean in setOf("jellyfin_movie", "jellyfin_series", "jellyfin_episode") -> "jellyfin"
        source == "plex" && clean in setOf("plex_movie", "plex_series", "plex_episode", "plex_show") -> "plex"
        source.isNotBlank() && source != "plex" && source != "jellyfin" && clean in setOf("movie", "series") -> "iptv_$clean"
        else -> clean.ifEmpty { "vod" }
    }
}

internal fun VodWatchlistItem.canonicalWatchlistItem(): VodWatchlistItem {
    if (sourceId.isBlank() || itemKind.isBlank()) return this
    val canonical = watchlistKind(itemKind, sourceId)
    val originalKey = "${itemKind.lowercase()}:$sourceId:$itemId"
    if (itemKey != originalKey) return this
    return copy(itemKey = "$canonical:$sourceId:$itemId")
}

@Serializable
data class FollowedProgrammeRule(
    val id: String,
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val titleQuery: String,
    val channelId: String? = null,
    val channelName: String? = null,
    val notifyBeforeMinutes: Int = 10,
    val notifyEnabled: Boolean = true,
    val autoRecord: Boolean = false,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val deleted: Boolean = false,
    /** First confirmed remote publication timestamp for tombstones (S05); omitted on wire when 0. */
    val deletionPublishedAtEpochMs: Long = 0L,
)

@Serializable
data class SpeedTestHistoryEntry(
    val id: String,
    val testedAtEpochMs: Long,
    val targetLabel: String = "",
    val downloadMbps: Double = 0.0,
    val latencyMs: Long = 0L,
    val jitterMs: Long = 0L,
    val packetLossPercent: Double = 0.0,
    val protocol: String = "HTTPS",
    val detail: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UserSyncPayload(
    @Required @EncodeDefault(EncodeDefault.Mode.ALWAYS) val app: String = "Dialbird",
    @Required @EncodeDefault(EncodeDefault.Mode.ALWAYS) val schemaVersion: Int = CURRENT_SYNC_SCHEMA_VERSION,
    @Required @EncodeDefault(EncodeDefault.Mode.ALWAYS) val exportedAtEpochMs: Long = 0L,
    @Required @EncodeDefault(EncodeDefault.Mode.ALWAYS) val deviceId: String = "",
    val profiles: List<SyncedProfile> = emptyList(),
    val favorites: List<SyncedFavorite> = emptyList(),
    val watchProgress: List<SyncedWatchProgress> = emptyList(),
    val channelPrefs: List<SyncedChannelPref> = emptyList(),
    val groupPrefs: List<SyncedGroupPref> = emptyList(),
    val uxSettings: SyncedUxSettings? = null,
    val vodWatchlist: List<VodWatchlistItem> = emptyList(),
    val followedProgrammes: List<FollowedProgrammeRule> = emptyList(),
    val speedTestHistory: List<SpeedTestHistoryEntry> = emptyList(),
    val enabledAppModules: EnabledAppModules? = null,
    val enabledAppModulesUpdatedAtEpochMs: Long = 0L,
    val speedTestClearedAtEpochMs: Long = 0L,
    // Only digests, never a provider URL, stream reference or account name.
    val sourceKeys: Map<String, String> = emptyMap(),
    val channelKeys: Map<String, String> = emptyMap(),
    // Legacy 3.8.1 source digests (e.g., Dispatcharr keys that included dispatcharrApiUsername)
    // mapped from sourceId -> legacy digests for mixed 3.8.1/3.9.0 sync compatibility (DA-7).
    val legacySourceKeys: Map<String, List<String>> = emptyMap(),
    /** First publication of each deleted profile, independent of its edit timestamp. */
    val profileDeletionPublishedAtEpochMs: Map<String, Long> = emptyMap(),
) {
    companion object {
        const val CURRENT_SYNC_SCHEMA_VERSION = 3
    }
}

@Serializable
data class UserSyncTombstoneState(
    val favoriteTombstones: Map<String, Long> = emptyMap(), // "$profileId|$channelId" -> deletedAtEpochMs
    val progressTombstones: Map<String, Long> = emptyMap(), // "$profileId|$itemKey" -> deletedAtEpochMs
    val profileTombstones: Map<String, Long> = emptyMap(),  // profileId -> deletedAtEpochMs
    val favoriteUpdatedAt: Map<String, Long> = emptyMap(),
    val channelPrefUpdatedAt: Map<String, Long> = emptyMap(),
    val groupPrefUpdatedAt: Map<String, Long> = emptyMap(),
    val profileUpdatedAt: Map<String, Long> = emptyMap(),
    val lastKnownEnabledModules: EnabledAppModules? = null,
    val enabledModulesUpdatedAtMs: Long = 0L,
    val channelPrefTombstones: Map<String, Long> = emptyMap(),
    val groupPrefTombstones: Map<String, Long> = emptyMap(),
    /** Epoch ms of the most recent successful remote upload; entries newer than this are protected from pruning while sync is configured (M22). */
    val lastSuccessfulUploadEpochMs: Long = 0L,
    /** Confirmed first-publication epoch ms for local tombstones, protecting offline deletes from expiring before upload (S05). */
    val favoriteDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val progressDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val profileDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val channelPrefDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val groupPrefDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val watchlistDeletionPublishedAt: Map<String, Long> = emptyMap(),
    val followedDeletionPublishedAt: Map<String, Long> = emptyMap(),
)

@Serializable
enum class SyncParentalRelaxationKind {
    DELETE_KIDS_PROFILE,
    TURN_OFF_KIDS_MODE,
    CHANGE_PROFILE_PIN,
    WIDEN_KIDS_SCOPE,
    DELETE_PROTECTED_PROFILE,
}

@Serializable
data class SyncParentalRelaxation(
    val profileId: String,
    val profileName: String,
    val kind: SyncParentalRelaxationKind,
)

sealed class UserSyncResult {
    data class Success(
        val mergedPayload: UserSyncPayload,
        val syncedAtEpochMs: Long,
    ) : UserSyncResult()

    data class ParentalConfirmationRequired(
        val relaxations: List<SyncParentalRelaxation>,
        val mergedPayload: UserSyncPayload,
        val syncedAtEpochMs: Long,
        val reviewId: Long,
    ) : UserSyncResult()

    data object NotConfigured : UserSyncResult()

    data class Failed(val reason: String) : UserSyncResult()
}
