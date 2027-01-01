package com.dialbird.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.PrimaryKey
import com.dialbird.app.vod.savedVodItemId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class SourceType {
    M3U_PLAYLIST,
    XTREAM,
    STALKER,
    HDHOMERUN,
    DISPATCHARR,

    /** Tuner channels of the signed-in Jellyfin server. The row holds no credentials of its own. */
    JELLYFIN_LIVE,
    ;

    companion object {
        /** The one source row that the Jellyfin live TV switch turns on and off. */
        const val JELLYFIN_LIVE_SOURCE_ID = "jellyfin-live"

        /** Only the app's own player may open a tuner, so these channels cannot be recorded, cast or handed to another app. */
        fun playsOnlyInApp(sourceId: String): Boolean = sourceId == JELLYFIN_LIVE_SOURCE_ID

        fun fromString(raw: String?): SourceType {
            return when (raw?.trim()?.uppercase()) {
                "XTREAM" -> XTREAM
                "STALKER" -> STALKER
                "HDHOMERUN" -> HDHOMERUN
                "DISPATCHARR" -> DISPATCHARR
                "JELLYFIN_LIVE" -> JELLYFIN_LIVE
                else -> M3U_PLAYLIST
            }
        }
    }
}

enum class ClassificationMode {
    CURATED_PASSTHROUGH,
    RAW_PROVIDER_SMART_FILTER,
    ;

    companion object {
        fun fromString(raw: String?): ClassificationMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: RAW_PROVIDER_SMART_FILTER
    }
}

@Entity(tableName = "playlist_sources")
data class PlaylistSourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sourceType: String,
    val classificationMode: String,
    val priority: Int = 0,
    val maxConnections: Int = 1,
    val includeUnmatchedGroups: Boolean = false,
    val includeSportsReplayVod: Boolean = false,
    val userAgent: String = "",
    val epgOffsetMinutes: Int = 0,
    val enabled: Boolean = true,
    val lastSyncEpochSec: Long = 0L,
    val lastSyncChannelCount: Int = 0,
    val lastSyncEpgCount: Int = 0,
    val lastSyncError: String = "",
    val accountExpiryEpochSec: Long? = null,
    val playlistEtag: String = "",
    val playlistLastModified: String = "",
    val epgEtag: String = "",
    val epgLastModified: String = "",
    val serverTimezone: String = "",
    @ColumnInfo(defaultValue = "-1") val lastSyncReadCount: Int = -1,
    val providerConnectionLimit: Int? = null,
    val includedGroupsJson: String? = null,
    val manualExpiryEpochSec: Long? = null,
    /**
     * Size of the line-up behind the stored channel rows and a digest for each 500 channels read, blank when the
     * rows may differ from it. A leading "~" marks rows that the import adjusted after reading them all.
     */
    @ColumnInfo(defaultValue = "''") val lineupDigest: String = "",
    /**
     * Pre-identity raw-lineup digest covering incoming M3U candidates and mapping/filter config,
     * allowing unchanged M3U refreshes to short-circuit without decrypting [com.dialbird.app.data.ingest.M3uChannelStorage].
     */
    @ColumnInfo(defaultValue = "''") val rawLineupDigest: String = "",
)

@Entity(
    tableName = "channels",
    indices = [
        Index(value = ["sourceId", "visibility", "bucket"]),
        Index(value = ["sourceId", "channelId"]),
        Index(value = ["canonicalKey"]),
        Index(value = ["tvgIdLower"]),
    ],
)
data class ChannelEntity(
    @PrimaryKey val channelId: String,
    val sourceId: String,
    val streamRef: String,
    val tvgId: String = "",
    val tvgIdLower: String = "",
    val tvgName: String = "",
    val title: String,
    val rawGroup: String = "",
    val bucket: String = "",
    val visibility: String = "visible", // "visible" | "hidden_pool" | "standby" | "import_fallback"
    val channelNumber: Int? = null,
    val logoUrl: String = "",
    val callSign: String = "",
    val network: String = "",
    val canonicalKey: String = "",
    val secondaryNetworkKey: String = "",
    val fpsTier: Int = 1,
    val heightPx: Int = 720,
    val hasCatchup: Boolean = false,
    val catchupType: String = "",
    val catchupDays: Int = 0,
    val catchupSource: String = "",
    val streamUserAgent: String = "",
    val streamReferer: String = "",
    val normBlob: String = "",
    val paddedBlob: String = " ",
    val sortOrder: Int = 0,
    @ColumnInfo(defaultValue = "''") val drmScheme: String = "",
    @ColumnInfo(defaultValue = "''") val drmLicenseRef: String = "",
    /** Playlist-provided guide shift (M3U `tvg-shift`) in minutes, added to source/user EPG display offsets. */
    @ColumnInfo(defaultValue = "0") val tvgShiftMinutes: Int = 0,
    /** Playlist-provided catch-up time correction (M3U `catchup-correction`) in minutes. */
    @ColumnInfo(defaultValue = "0") val catchupCorrectionMinutes: Int = 0,
    /** Sealed [com.dialbird.app.data.config.StoredStreamHeaders] blob (per-entry `Cookie` / `Origin`). */
    @ColumnInfo(defaultValue = "''") val streamHeadersRef: String = "",
    /** Provider-declared adult flag (e.g. Xtream `is_adult=1`), enforced by Parental Controls (Room v15). */
    @ColumnInfo(defaultValue = "0") val isAdult: Boolean = false,
    /** Explicit provider declaration that catch-up/archive is disabled on this channel (T02, Room v23). */
    @ColumnInfo(defaultValue = "0") val catchupDisabled: Boolean = false,
)

/**
 * Dedicated unindexed staging table for bulk playlist channel ingestion (`F-06`, Room v13).
 *
 * Staging rows never touch `channels` or `channels_fts`, avoiding secondary B-tree churn across
 * 4 indexes, eliminating double FTS4 tokenization, and preventing transient search pollution while
 * a sync is in flight.
 */
@Entity(
    tableName = "channels_staging",
    primaryKeys = ["sourceId", "channelId"],
)
data class ChannelStagingEntity(
    val channelId: String,
    val sourceId: String,
    val streamRef: String,
    val tvgId: String = "",
    val tvgIdLower: String = "",
    val tvgName: String = "",
    val title: String,
    val rawGroup: String = "",
    val bucket: String = "",
    val visibility: String = "visible",
    val channelNumber: Int? = null,
    val logoUrl: String = "",
    val callSign: String = "",
    val network: String = "",
    val canonicalKey: String = "",
    val secondaryNetworkKey: String = "",
    val fpsTier: Int = 1,
    val heightPx: Int = 720,
    val hasCatchup: Boolean = false,
    val catchupType: String = "",
    val catchupDays: Int = 0,
    val catchupSource: String = "",
    val streamUserAgent: String = "",
    val streamReferer: String = "",
    val normBlob: String = "",
    val paddedBlob: String = " ",
    val sortOrder: Int = 0,
    @ColumnInfo(defaultValue = "''") val drmScheme: String = "",
    @ColumnInfo(defaultValue = "''") val drmLicenseRef: String = "",
    @ColumnInfo(defaultValue = "0") val tvgShiftMinutes: Int = 0,
    @ColumnInfo(defaultValue = "0") val catchupCorrectionMinutes: Int = 0,
    @ColumnInfo(defaultValue = "''") val streamHeadersRef: String = "",
    @ColumnInfo(defaultValue = "0") val isAdult: Boolean = false,
    @ColumnInfo(defaultValue = "0") val catchupDisabled: Boolean = false,
)

fun ChannelEntity.toStaging(stagingSourceId: String): ChannelStagingEntity = ChannelStagingEntity(
    channelId = channelId,
    sourceId = stagingSourceId,
    streamRef = streamRef,
    tvgId = tvgId,
    tvgIdLower = tvgIdLower,
    tvgName = tvgName,
    title = title,
    rawGroup = rawGroup,
    bucket = bucket,
    visibility = visibility,
    channelNumber = channelNumber,
    logoUrl = logoUrl,
    callSign = callSign,
    network = network,
    canonicalKey = canonicalKey,
    secondaryNetworkKey = secondaryNetworkKey,
    fpsTier = fpsTier,
    heightPx = heightPx,
    hasCatchup = hasCatchup,
    catchupType = catchupType,
    catchupDays = catchupDays,
    catchupSource = catchupSource,
    streamUserAgent = streamUserAgent,
    streamReferer = streamReferer,
    normBlob = normBlob,
    paddedBlob = paddedBlob,
    sortOrder = sortOrder,
    drmScheme = drmScheme,
    drmLicenseRef = drmLicenseRef,
    tvgShiftMinutes = tvgShiftMinutes,
    catchupCorrectionMinutes = catchupCorrectionMinutes,
    streamHeadersRef = streamHeadersRef,
    isAdult = isAdult,
    catchupDisabled = catchupDisabled,
)

@Fts4(contentEntity = ChannelEntity::class)
@Entity(tableName = "channels_fts")
data class ChannelFtsEntity(
    val title: String,
    val rawGroup: String,
    val bucket: String,
    val callSign: String,
    val network: String,
    val normBlob: String,
)

@Entity(
    tableName = "epg_programs",
    indices = [
        Index(value = ["endEpochSec", "startEpochSec"]),
        Index(value = ["startEpochSec"]),
        Index(value = ["tvgIdLower", "endEpochSec", "startEpochSec", "sourceId"]),
        Index(value = ["sourceId", "endEpochSec", "tvgIdLower"]),
        Index(value = ["sourceId", "feedKey", "startEpochSec", "endEpochSec"]),
    ],
)
data class EpgProgramEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sourceId: String,
    val tvgIdLower: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val title: String,
    val subtitle: String = "",
    val description: String = "",
    val category: String = "",
    val isLive: Boolean = false,
    val isNew: Boolean = false,
    val iconUrl: String = "",
    val normBlob: String = "",
    val isSpecificMatchup: Boolean = false,
    /** Stable within a playlist across XMLTV feed reordering. Zero denotes legacy/unattributed rows. */
    @ColumnInfo(defaultValue = "0") val feedKey: Long = 0L,
    /** Sanitized XMLTV `catchup-id` persisted with the row so replays survive restarts and HTTP 304 (M02). */
    @ColumnInfo(defaultValue = "") val catchupId: String = "",
    /** Sanitized XMLTV `<rating>` value (e.g. `TV-PG`, `PG-13`, `MPAA:R`). */
    @ColumnInfo(defaultValue = "") val contentRating: String = "",
    /** True when XMLTV included `<previously-shown/>` (enables New-only Auto-DVR rerun dedup). */
    @ColumnInfo(defaultValue = "0") val isPreviouslyShown: Boolean = false,
    /** True when XMLTV included `<premiere>`. */
    @ColumnInfo(defaultValue = "0") val isPremiere: Boolean = false,
    /** Sanitized XMLTV `<date>` original air date/year (e.g. `2026` or `20261218`). */
    @ColumnInfo(defaultValue = "") val originalAirDate: String = "",
    /** True when the stop time was inferred (e.g. equal start/stop or missing stop in XMLTV) rather than authoritative (Room v24). */
    @ColumnInfo(defaultValue = "0") val isEndTimeInferred: Boolean = false,
) {
    @field:Ignore
    private var displayOffsetSeconds = 0L

    // equals() must include displayOffsetSeconds: providerStart/EndEpochSec (catch-up URLs, progress
    // keys) depend on it, and compose_stability.conf marks this class stable, so Compose skips on
    // equals(). The data-class equals would ignore this body var, so two copies with the same visible
    // times but different offsets (for example id=0 rows rebuilt from StartupCatalogCache) would compare
    // equal and a skipped composable could keep the stale provider times. The generated hashCode()
    // stays valid: anything equal here is also equal on the constructor fields.
    // EpgProgramEntityEqualityTest fails if a field is added without updating this list.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EpgProgramEntity) return false
        return id == other.id &&
            displayOffsetSeconds == other.displayOffsetSeconds &&
            startEpochSec == other.startEpochSec &&
            endEpochSec == other.endEpochSec &&
            isLive == other.isLive &&
            isNew == other.isNew &&
            isSpecificMatchup == other.isSpecificMatchup &&
            feedKey == other.feedKey &&
            catchupId == other.catchupId &&
            contentRating == other.contentRating &&
            isPreviouslyShown == other.isPreviouslyShown &&
            isPremiere == other.isPremiere &&
            originalAirDate == other.originalAirDate &&
            isEndTimeInferred == other.isEndTimeInferred &&
            sourceId == other.sourceId &&
            tvgIdLower == other.tvgIdLower &&
            title == other.title &&
            subtitle == other.subtitle &&
            description == other.description &&
            category == other.category &&
            iconUrl == other.iconUrl &&
            normBlob == other.normBlob
    }

    fun providerStartEpochSec(): Long = startEpochSec - displayOffsetSeconds
    fun providerEndEpochSec(): Long = endEpochSec - displayOffsetSeconds

    fun withDisplayOffset(minutes: Int): EpgProgramEntity =
        withDisplayOffsetSeconds(minutes * 60L)

    fun withDisplayOffsetSeconds(offsetSec: Long): EpgProgramEntity {
        if (offsetSec == displayOffsetSeconds) return this
        return copy(startEpochSec = providerStartEpochSec() + offsetSec, endEpochSec = providerEndEpochSec() + offsetSec)
            .also { it.displayOffsetSeconds = offsetSec }
    }

    fun withAdditionalDisplayOffset(deltaMinutes: Int): EpgProgramEntity {
        if (deltaMinutes == 0) return this
        val totalOffset = displayOffsetSeconds + deltaMinutes * 60L
        return copy(startEpochSec = providerStartEpochSec() + totalOffset, endEpochSec = providerEndEpochSec() + totalOffset)
            .also { it.displayOffsetSeconds = totalOffset }
    }

    /**
     * Strips heavy description/search-blob fields for summary caches while preserving [displayOffsetSeconds] (`M74`).
     */
    fun strippedForSummary(): EpgProgramEntity =
        if (description.isEmpty() && normBlob.isEmpty()) {
            this
        } else {
            copy(description = "", normBlob = "").also { it.displayOffsetSeconds = this.displayOffsetSeconds }
        }

    fun withContentRating(rating: String): EpgProgramEntity =
        if (rating == contentRating) this
        else copy(contentRating = rating).also { it.displayOffsetSeconds = this.displayOffsetSeconds }
}

@Fts4(
    contentEntity = EpgProgramEntity::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
)
@Entity(tableName = "epg_programs_fts")
data class EpgProgramFtsEntity(
    val title: String,
    val subtitle: String,
    val description: String,
    val category: String,
)

/**
 * Dedicated staging table for bulk XMLTV / Stalker EPG ingestion (`F-06`, Room v13).
 *
 * Has no FTS4 content-sync triggers so 100k-500k parsed program rows are never tokenized twice
 * before `runWithDeferredFtsRebuild()` promotes them atomically into `epg_programs`.
 */
@Entity(
    tableName = "epg_programs_staging",
    indices = [
        Index(value = ["sourceId", "tvgIdLower", "startEpochSec", "endEpochSec"]),
    ],
)
data class EpgProgramStagingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sourceId: String,
    val tvgIdLower: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val title: String,
    val subtitle: String = "",
    val description: String = "",
    val category: String = "",
    val isLive: Boolean = false,
    val isNew: Boolean = false,
    val iconUrl: String = "",
    val normBlob: String = "",
    val isSpecificMatchup: Boolean = false,
    @ColumnInfo(defaultValue = "0") val feedKey: Long = 0L,
    @ColumnInfo(defaultValue = "") val catchupId: String = "",
    @ColumnInfo(defaultValue = "") val contentRating: String = "",
    @ColumnInfo(defaultValue = "0") val isPreviouslyShown: Boolean = false,
    @ColumnInfo(defaultValue = "0") val isPremiere: Boolean = false,
    @ColumnInfo(defaultValue = "") val originalAirDate: String = "",
    @ColumnInfo(defaultValue = "0") val isEndTimeInferred: Boolean = false,
)

fun EpgProgramEntity.toStaging(
    stagingSourceId: String = sourceId,
    feedKeyOverride: Long = feedKey,
): EpgProgramStagingEntity = EpgProgramStagingEntity(
    sourceId = stagingSourceId,
    tvgIdLower = tvgIdLower,
    startEpochSec = startEpochSec,
    endEpochSec = endEpochSec,
    title = title,
    subtitle = subtitle,
    description = description,
    category = category,
    isLive = isLive,
    isNew = isNew,
    iconUrl = iconUrl,
    normBlob = normBlob,
    isSpecificMatchup = isSpecificMatchup,
    feedKey = feedKeyOverride,
    catchupId = catchupId,
    contentRating = contentRating,
    isPreviouslyShown = isPreviouslyShown,
    isPremiere = isPremiere,
    originalAirDate = originalAirDate,
    isEndTimeInferred = isEndTimeInferred,
)

@Entity(
    tableName = "sports_replays",
    indices = [
        Index(value = ["sourceId", "addedEpochSec"]),
    ],
)
data class SportsReplayEntity(
    @PrimaryKey val replayId: String,
    val sourceId: String,
    val categoryName: String,
    val title: String,
    val streamRef: String,
    val containerExt: String = "mp4",
    val addedEpochSec: Long = 0L,
    val iconUrl: String = "",
    val normBlob: String = "",
)

@Entity(tableName = "group_prefs")
data class GroupPrefEntity(
    @PrimaryKey val groupKey: String,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
)

@Entity(tableName = "user_profiles")
data class UserProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(defaultValue = "'#38BDF8'") val avatarColor: String = "#38BDF8",
    @ColumnInfo(defaultValue = "0") val isKidsProfile: Boolean = false,
    @ColumnInfo(defaultValue = "''") val pinHash: String = "",
    val allowedGroupsJson: String? = null,
    val countryFilterJson: String? = null,
    @ColumnInfo(defaultValue = "0") val createdAtEpochMs: Long = 0L,
    val plexHomeUserUuid: String? = null,
) {
    companion object {
        const val DEFAULT_ID = "default"
    }
}

@Entity(
    tableName = "favorite_channels",
    primaryKeys = ["profileId", "channelId"],
)
data class FavoriteChannelEntity(
    val channelId: String,
    val addedEpochSec: Long = 0L,
    val sortOrder: Int = 0,
    @ColumnInfo(defaultValue = "'default'") val profileId: String = UserProfileEntity.DEFAULT_ID,
)

@Entity(
    tableName = "recent_channels",
    primaryKeys = ["profileId", "channelId"],
)
data class RecentChannelEntity(
    val channelId: String,
    val lastWatchedEpochSec: Long,
    @ColumnInfo(defaultValue = "'default'") val profileId: String = UserProfileEntity.DEFAULT_ID,
)

@Entity(tableName = "channel_prefs")
data class ChannelPrefEntity(
    @PrimaryKey val channelId: String,
    val hidden: Boolean = false,
    val customEpgTvgId: String = "",
    val epgOffsetMinutes: Int = 0,
    val preferredVideoDecoder: String = "AUTO", // "AUTO" | "HARDWARE" | "SOFTWARE"
    val preferredAudioMode: String = "AUTO", // "AUTO" | "HDMI_PASSTHROUGH" | "SOFTWARE_PCM"
    val audioOffsetMs: Int = 0,
    val customSortOrder: Int = 0,
    val customTitle: String? = null,
    val customGroup: String? = null,
    val backupChannelId: String? = null,
    @ColumnInfo(defaultValue = "'AUTO'") val preferredEngine: String = "AUTO",
    @ColumnInfo(defaultValue = "100") val audioGainPercent: Int = 100,
    /** Ordered up-to-3-slot backup chain JSON array (allows hidden/standby alternates). */
    @ColumnInfo(defaultValue = "'[]'") val backupChannelIdsJson: String = "[]",
) {
    fun isDefault(): Boolean =
        !hidden &&
            customEpgTvgId.isEmpty() &&
            epgOffsetMinutes == 0 &&
            preferredVideoDecoder == "AUTO" &&
            preferredAudioMode == "AUTO" &&
            audioOffsetMs == 0 &&
            customSortOrder == 0 &&
            customTitle == null &&
            customGroup == null &&
            backupChannelId == null &&
            preferredEngine == "AUTO" &&
            audioGainPercent == 100 &&
            (backupChannelIdsJson.isBlank() || backupChannelIdsJson == "[]")

    /** Slot one stays in the legacy column. Only the remaining choices belong in the JSON array. */
    fun withBackupChain(ids: List<String>): ChannelPrefEntity {
        val ordered = ids.asSequence().map { it.trim() }
            .filter { it.isNotEmpty() && it != channelId }
            .distinct().take(MAX_BACKUP_SLOTS).toList()
        return copy(
            backupChannelId = ordered.firstOrNull(),
            backupChannelIdsJson = Json.encodeToString(ordered.drop(1)),
        )
    }

    /** Edit the current row under the preference mutex. An existing choice trades places. */
    fun withBackupSlot(slot: Int, id: String?): ChannelPrefEntity {
        val ordered = effectiveBackupChannelIds().toMutableList()
        if (slot !in 0 until MAX_BACKUP_SLOTS || slot > ordered.size) return this
        val next = id?.trim()
        if (next == null) {
            if (slot !in ordered.indices) return this
            ordered.removeAt(slot)
        } else {
            if (next.isEmpty() || next == channelId) return this
            val previous = ordered.indexOf(next)
            if (slot == ordered.size) {
                if (previous >= 0) return this
                ordered.add(next)
            } else {
                if (previous >= 0) ordered[previous] = ordered[slot]
                ordered[slot] = next
            }
        }
        return withBackupChain(ordered)
    }

    /** A clear from the single-backup editor must clear the whole chain. */
    fun withPrimaryBackup(id: String?): ChannelPrefEntity {
        val next = id?.trim()?.takeIf { it.isNotEmpty() && it != channelId }
            ?: return copy(backupChannelId = null, backupChannelIdsJson = "[]")
        if (next == backupChannelId) return this
        val rest = effectiveBackupChannelIds().drop(1).filterNot { it == next }
        return copy(backupChannelId = next, backupChannelIdsJson = Json.encodeToString(rest))
    }

    internal fun backupSlots(): List<String> =
        if (backupChannelIdsJson == "[]") emptyList()
        else copy(backupChannelId = null).effectiveBackupChannelIds()

    /** Returns ordered unique backup channel IDs (max 3), excluding self, merging legacy [backupChannelId]. */
    fun effectiveBackupChannelIds(): List<String> {
        val out = LinkedHashSet<String>(MAX_BACKUP_SLOTS)
        backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId }?.let(out::add)
        val raw = backupChannelIdsJson.trim()
        if (raw.startsWith("[") && raw.endsWith("]") && raw.length > 2) {
            runCatching {
                kotlinx.serialization.json.Json.decodeFromString<List<String>>(raw)
            }.getOrDefault(emptyList()).forEach { id ->
                val clean = id.trim()
                if (clean.isNotEmpty() && clean != channelId && out.size < MAX_BACKUP_SLOTS) {
                    out.add(clean)
                }
            }
        }
        return out.take(MAX_BACKUP_SLOTS)
    }

    companion object {
        const val MAX_CUSTOM_TITLE_LENGTH = 80
        const val MAX_CUSTOM_GROUP_LENGTH = 60
        const val MAX_BACKUP_SLOTS = 3
    }
}

@Entity(
    tableName = "reminders",
    indices = [Index(value = ["triggerEpochSec", "fired"])],
)
data class ReminderEntity(
    @PrimaryKey val reminderId: String,
    val title: String,
    val subtitle: String = "",
    val channelId: String = "",
    val gameId: String = "",
    val triggerEpochSec: Long,
    val fired: Boolean = false,
)

@Entity(tableName = "my_teams")
data class MyTeamEntity(
    @PrimaryKey val teamKey: String,
    val displayName: String,
    val shortName: String,
    val badgeCode: String,
    val primaryColor: String = "#1E293B",
    val accentColor: String = "#38BDF8",
    val aliasesJson: String = "[]",
    val homeDmaCitiesJson: String = "[]",
    val homeDmaCallSignsJson: String = "{}",
    val rsnKeywordsJson: String = "[]",
    val leaguesJson: String = "[]",
    val enabled: Boolean = false,
    val sortOrder: Int = 0,
)

@Entity(
    tableName = "playback_progress",
    primaryKeys = ["profileId", "itemKey"],
    indices = [
        Index(value = ["profileId", "updatedAtEpochMs"]),
        Index(value = ["itemKey"]),
    ],
)
data class PlaybackProgressEntity(
    val itemKey: String, // "$itemType:$itemId"
    val itemType: String,
    val itemId: String,
    val title: String,
    val channelId: String? = null,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtEpochMs: Long,
    @ColumnInfo(defaultValue = "0") val partIndex: Int = 0,
    @ColumnInfo(defaultValue = "0") val partPositionMs: Long = 0L,
    @ColumnInfo(defaultValue = "'default'") val profileId: String = UserProfileEntity.DEFAULT_ID,
    /** Rating of what was played, blank when unknown. An item flagged as adult stores [com.dialbird.app.data.config.ParentalGate.ADULT_RATING]. */
    @ColumnInfo(defaultValue = "''") val contentRating: String = "",
) {
    companion object {
        fun buildKey(itemType: String, itemId: String): String {
            // Keep existing bookmarks addressable after M3U items gain a source tag.
            val id = if (itemType == "iptv_vod" || itemType == "vod") savedVodItemId(itemId) else itemId
            return "$itemType:$id"
        }
    }
}

@Entity(
    tableName = "vod_downloads",
    indices = [Index(value = ["profileId", "updatedAtEpochMs"])],
)
data class VodDownloadEntity(
    @PrimaryKey val downloadId: String,
    @ColumnInfo(defaultValue = "'default'") val profileId: String = UserProfileEntity.DEFAULT_ID,
    val sourceId: String,
    val itemKind: String,
    val itemId: String,
    val seriesId: String? = null,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val title: String,
    val subtitle: String = "",
    val posterUrl: String = "",
    val streamRef: String,
    val localPath: String,
    @ColumnInfo(defaultValue = "0") val bytesDownloaded: Long = 0L,
    @ColumnInfo(defaultValue = "-1") val totalBytes: Long = -1L,
    val status: String,
    val errorDetail: String = "",
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "'ORIGINAL'") val downloadMode: String = "ORIGINAL",
    @ColumnInfo(defaultValue = "'[]'") val subtitleSidecarsJson: String = "[]",
    @ColumnInfo(defaultValue = "'[]'") val markersJson: String = "[]",
    @ColumnInfo(defaultValue = "''") val plexServerMachineId: String = "",
    @ColumnInfo(defaultValue = "''") val plexUserUuid: String = "",
    /** Reserved since schema v16. Offline artwork currently uses posterUrl and no separate poster/still file. */
    @ColumnInfo(defaultValue = "''") val localPosterPath: String = "",
    /** Reserved since schema v16. Offline artwork currently uses posterUrl and no separate backdrop file. */
    @ColumnInfo(defaultValue = "''") val localBackdropPath: String = "",
) {
    companion object {
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_DOWNLOADING = "DOWNLOADING"
        const val STATUS_PAUSED = "PAUSED"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_CANCELLED = "CANCELLED"
    }
}

@Entity(tableName = "vod_metadata_cache")
data class VodMetadataCacheEntity(
    @PrimaryKey val cacheKey: String,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val title: String,
    val year: String = "",
    val overview: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val ratingVoteAvg: Double = 0.0,
    val castJson: String = "[]",
    val directorsJson: String = "[]",
    val genresJson: String = "[]",
    val fetchedAtEpochSec: Long = 0L,
)

@Entity(tableName = "multiview_presets")
data class MultiViewPresetEntity(
    @PrimaryKey val id: String,
    val name: String,
    val layoutMode: String,
    val channelIdsJson: String,
    val createdAtEpochMs: Long,
)

@Entity(tableName = "extra_epg_sources")
data class ExtraEpgSourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val epgUrl: String,
    val enabled: Boolean = true,
    val etag: String? = null,
    val lastSyncEpochSec: Long = 0L,
    val programCount: Int = 0,
    val lastError: String? = null,
)

@Entity(tableName = "auto_dvr_rules")
data class AutoDvrRuleEntity(
    @PrimaryKey val id: String,
    val label: String,
    val ruleType: String, // "TEAM" | "KEYWORD" | "CHANNEL_SHOW" | "RECURRING"
    val matchQuery: String,
    val channelId: String? = null,
    val prePaddingMinutes: Int = 2,
    val postPaddingMinutes: Int = 30,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = currentEpochMillis(),
    /** When true, skip reruns flagged `<previously-shown/>` and prefer `<new/>`/`<premiere/>`. */
    @ColumnInfo(defaultValue = "0") val newOnly: Boolean = false,
    /** Recurring wall-clock schedule: `"" | "DAILY" | "WEEKDAYS" | "WEEKLY:<1..7>" | "MONTHLY:<1..31>"`. */
    @ColumnInfo(defaultValue = "''") val recurrenceRule: String = "",
    /** Local wall-clock start time in minutes since midnight (`0..1439`), or `-1` when unset. */
    @ColumnInfo(defaultValue = "-1") val recurrenceStartMinutes: Int = -1,
    /** Duration in minutes for recurring wall-clock captures (`0` when unset). */
    @ColumnInfo(defaultValue = "0") val recurrenceDurationMinutes: Int = 0,
)

@Entity(
    tableName = "plex_offline_progress_outbox",
    primaryKeys = ["profileId", "plexUserUuid", "serverMachineId", "ratingKey"],
    indices = [
        Index(value = ["syncedAtEpochMs", "updatedAtEpochMs"]),
        Index(value = ["serverMachineId", "syncState", "updatedAtEpochMs"]),
    ],
)
data class PlexOfflineProgressOutboxEntity(
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val plexUserUuid: String,
    val serverMachineId: String,
    val ratingKey: String,
    val positionMs: Long,
    val durationMs: Long,
    @ColumnInfo(defaultValue = "0") val markedWatched: Boolean = false,
    val updatedAtEpochMs: Long,
    val syncedAtEpochMs: Long? = null,
    @ColumnInfo(defaultValue = "0") val retryCount: Int = 0,
    @ColumnInfo(defaultValue = "''") val lastError: String = "",
    @ColumnInfo(defaultValue = "'PENDING'") val syncState: String = SYNC_STATE_PENDING,
    @ColumnInfo(defaultValue = "''") val failedOperation: String = "",
    @ColumnInfo(defaultValue = "0") val lastHttpStatus: Int = 0,
    @ColumnInfo(defaultValue = "0") val timelineSyncedAtEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "'PROGRESS'") val actionType: String = ACTION_PROGRESS,
    @ColumnInfo(defaultValue = "0") val baselineKnown: Boolean = false,
    @ColumnInfo(defaultValue = "0") val baselineWatched: Boolean = false,
    @ColumnInfo(defaultValue = "0") val baselinePositionMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val baselineLastPlayedMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val lastConfirmedPositionMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val lastConfirmedEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val conflictRemoteWatched: Boolean = false,
    @ColumnInfo(defaultValue = "0") val conflictRemotePositionMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val conflictRemoteLastPlayedMs: Long = 0L,
    @ColumnInfo(defaultValue = "''") val mediaSourceId: String = "",
    @ColumnInfo(defaultValue = "''") val providerServerId: String = "",
    /** Wall-clock time of the most recent retry/attempt without mutating user-event [updatedAtEpochMs] (S03, Room v24). */
    @ColumnInfo(defaultValue = "0") val lastAttemptEpochMs: Long = 0L,
    /** Monotonic row revision incremented on every local queue/retry/resolution mutation (S04, Room v24). */
    @ColumnInfo(defaultValue = "0") val queueRevision: Long = 0L,
) {
    companion object {
        const val SYNC_STATE_PENDING = "PENDING"
        const val SYNC_STATE_TIMELINE_SENT = "TIMELINE_SENT"
        const val SYNC_STATE_SYNCED = "SYNCED"
        const val SYNC_STATE_BLOCKED = "BLOCKED"
        const val SYNC_STATE_CONFLICT = "CONFLICT"
        const val SYNC_STATE_ABANDONED = "ABANDONED"

        const val ACTION_PROGRESS = "PROGRESS"
        const val ACTION_EXPLICIT_RESTART = "EXPLICIT_RESTART"
        const val ACTION_MARK_WATCHED = "MARK_WATCHED"
        const val ACTION_RESET = "RESET"

        const val OP_FETCH_METADATA = "FETCH_METADATA"
        const val OP_REPORT_PROGRESS = "REPORT_PROGRESS"
        const val OP_MARK_WATCHED = "MARK_WATCHED"
    }
}

/** Durable crash-recovery checkpoint bridging Room commit and PreferencesStore apply during household sync (S02). */
@Entity(tableName = "sync_apply_checkpoint")
data class SyncApplyCheckpointEntity(
    @PrimaryKey val id: String,
    val operationId: String,
    val phase: String,
    val snapshotTimestampMs: Long,
    val payloadJson: String,
    val updatedAtEpochMs: Long,
) {
    companion object {
        const val PHASE_ROOM_COMMITTED = "ROOM_COMMITTED"
    }
}

/** Persisted pending Dispatcharr recording intent for timeout/restart idempotent reconciliation (D01). */
@Entity(
    tableName = "dispatcharr_pending_bookings",
    indices = [Index(value = ["sourceId", "status", "submittedAtEpochMs"])],
)
data class DispatcharrPendingBookingEntity(
    @PrimaryKey val requestId: String,
    val sourceId: String,
    val channelId: Int,
    val programTitle: String,
    val rawStartEpochSec: Long,
    val rawEndEpochSec: Long,
    val paddedStartEpochSec: Long,
    val paddedEndEpochSec: Long,
    val submittedAtEpochMs: Long,
    val status: String,
    val matchedRecordingId: Int? = null,
    @ColumnInfo(defaultValue = "''") val lastError: String = "",
    /** Verified normalized server+account binding key preventing cross-server replay after source edits (D01, Room v24). */
    @ColumnInfo(defaultValue = "''") val destinationBindingKey: String = "",
) {
    companion object {
        const val STATUS_SUBMITTING = "SUBMITTING"
        const val STATUS_CHECKING = "CHECKING"
        const val STATUS_AMBIGUOUS = "AMBIGUOUS"
        const val STATUS_MATCHED = "MATCHED"
        const val STATUS_REFUSED = "REFUSED"
        const val STATUS_QUARANTINED = "QUARANTINED"
    }
}

/** User-granted read-only local media folder or single-file root (G01). */
@Entity(tableName = "local_media_roots")
data class LocalMediaRootEntity(
    @PrimaryKey val rootId: String,
    val deviceId: String,
    val platformAccessRef: String,
    val displayName: String,
    val scope: String, // "DIRECTORY" | "SINGLE_FILE"
    val permissionStatus: String, // "GRANTED" | "DISCONNECTED" | "REVOKED"
    @ColumnInfo(defaultValue = "''") val volumeId: String = "",
    @ColumnInfo(defaultValue = "0") val lastCompleteScanEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val lastScanCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val lastSkippedCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val createdAtEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
) {
    companion object {
        const val SCOPE_DIRECTORY = "DIRECTORY"
        const val SCOPE_SINGLE_FILE = "SINGLE_FILE"

        const val STATUS_GRANTED = "GRANTED"
        const val STATUS_DISCONNECTED = "DISCONNECTED"
        const val STATUS_REVOKED = "REVOKED"
    }
}

/** Indexed local video or external subtitle asset under a [LocalMediaRootEntity] (G01). */
@Entity(
    tableName = "local_media_assets",
    indices = [
        Index(value = ["rootId"]),
        Index(value = ["contentFingerprint"]),
    ],
)
data class LocalMediaAssetEntity(
    @PrimaryKey val assetId: String,
    val rootId: String,
    @ColumnInfo(defaultValue = "''") val providerFileId: String = "",
    val relativePath: String,
    val fileName: String,
    @ColumnInfo(defaultValue = "''") val mimeType: String = "",
    @ColumnInfo(defaultValue = "0") val sizeBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val modifiedEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "''") val contentFingerprint: String = "",
    @ColumnInfo(defaultValue = "'AVAILABLE'") val availabilityStatus: String = AVAILABILITY_AVAILABLE,
    @ColumnInfo(defaultValue = "'VIDEO'") val mediaKind: String = KIND_VIDEO,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
) {
    companion object {
        const val AVAILABILITY_AVAILABLE = "AVAILABLE"
        const val AVAILABILITY_DISCONNECTED = "DISCONNECTED"
        const val AVAILABILITY_MISSING = "MISSING"
        const val AVAILABILITY_AMBIGUOUS = "AMBIGUOUS"

        const val KIND_VIDEO = "VIDEO"
        const val KIND_SUBTITLE = "SUBTITLE"
    }
}

/** Logical playable local edition (single file or verified multipart stack) under a [LocalMediaRootEntity] (G01). */
@Entity(
    tableName = "local_media_editions",
    indices = [Index(value = ["rootId"])],
)
data class LocalMediaEditionEntity(
    @PrimaryKey val editionId: String,
    val rootId: String,
    @ColumnInfo(defaultValue = "''") val workGroupKey: String = "",
    val title: String,
    @ColumnInfo(defaultValue = "''") val cutLabel: String = "",
    val year: Int? = null,
    @ColumnInfo(defaultValue = "0") val durationMs: Long = 0L,
    @ColumnInfo(defaultValue = "'[]'") val orderedPartAssetIdsJson: String = "[]",
    @ColumnInfo(defaultValue = "'EXACT'") val matchConfidence: String = CONFIDENCE_EXACT,
    @ColumnInfo(defaultValue = "'AVAILABLE'") val availabilityStatus: String = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
    /** JSON-encoded external IDs (e.g. `{"imdb":"tt...","tmdb":"...","tvdb":"..."}`) parsed from filename/folder markers (G02, Room v24). */
    @ColumnInfo(defaultValue = "''") val externalIdsJson: String = "",
) {
    companion object {
        const val CONFIDENCE_EXACT = "EXACT"
        const val CONFIDENCE_MULTIPART = "MULTIPART"
        const val CONFIDENCE_AMBIGUOUS = "AMBIGUOUS"
    }
}

/** Discovered external or embedded track metadata attached to a [LocalMediaEditionEntity] (G01). */
@Entity(
    tableName = "local_media_tracks",
    indices = [Index(value = ["editionId"])],
)
data class LocalMediaTrackEntity(
    @PrimaryKey val trackId: String,
    val editionId: String,
    @ColumnInfo(defaultValue = "''") val sourceAssetId: String = "",
    val kind: String, // "SUBTITLE" | "AUDIO"
    @ColumnInfo(defaultValue = "''") val language: String = "",
    @ColumnInfo(defaultValue = "''") val role: String = "",
    @ColumnInfo(defaultValue = "''") val label: String = "",
    @ColumnInfo(defaultValue = "0") val isForced: Boolean = false,
    @ColumnInfo(defaultValue = "0") val isSdh: Boolean = false,
    @ColumnInfo(defaultValue = "1") val isExternal: Boolean = true,
    @ColumnInfo(defaultValue = "'OK'") val parseStatus: String = "OK",
    @ColumnInfo(defaultValue = "0") val isAmbiguous: Boolean = false,
) {
    companion object {
        const val KIND_SUBTITLE = "SUBTITLE"
        const val KIND_AUDIO = "AUDIO"
    }
}

/** Profile-scoped local confirmed playback progress for a [LocalMediaEditionEntity] (G01). Never queued to remote outboxes. */
@Entity(
    tableName = "local_media_progress",
    primaryKeys = ["profileId", "editionId"],
)
data class LocalMediaProgressEntity(
    val profileId: String,
    val editionId: String,
    @ColumnInfo(defaultValue = "''") val partAssetId: String = "",
    @ColumnInfo(defaultValue = "0") val confirmedPartPositionMs: Long = 0L,
    val knownTitlePositionMs: Long? = null,
    @ColumnInfo(defaultValue = "0") val durationMs: Long = 0L,
    @ColumnInfo(defaultValue = "0") val completed: Boolean = false,
    @ColumnInfo(defaultValue = "0") val localRevision: Long = 0L,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
)

/** Reversible user override for grouping or separating copies of a work across sources (G02). */
@Entity(tableName = "work_copy_grouping_overrides")
data class WorkCopyGroupingOverrideEntity(
    @PrimaryKey val copyKey: String,
    @ColumnInfo(defaultValue = "''") val overrideGroupId: String = "",
    @ColumnInfo(defaultValue = "0") val separated: Boolean = false,
    @ColumnInfo(defaultValue = "0") val preferredRank: Int = 0,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
)

@Entity(
    tableName = "plex_download_rules",
    primaryKeys = ["profileId", "serverMachineId", "seriesRatingKey"],
)
data class PlexDownloadRuleEntity(
    val profileId: String = UserProfileEntity.DEFAULT_ID,
    val serverMachineId: String,
    val seriesRatingKey: String,
    @ColumnInfo(defaultValue = "''") val seriesTitle: String = "",
    @ColumnInfo(defaultValue = "3") val keepNextUnwatchedCount: Int = 3,
    @ColumnInfo(defaultValue = "1") val autoDeleteWatchedAndSynced: Boolean = true,
    @ColumnInfo(defaultValue = "1") val wifiOnly: Boolean = true,
    @ColumnInfo(defaultValue = "'ORIGINAL'") val downloadMode: String = "ORIGINAL",
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
    @ColumnInfo(defaultValue = "0") val updatedAtEpochMs: Long = 0L,
)

data class EpgChannelOption(
    @ColumnInfo(name = "tvgId") val tvgId: String,
    @ColumnInfo(name = "sampleTitle") val sampleTitle: String,
)

data class TvgSourcePair(
    @ColumnInfo(name = "tvgIdLower") val tvgIdLower: String,
    @ColumnInfo(name = "sourceId") val sourceId: String,
)

/** A [TvgSourcePair] with the end of its last programme, so a later window can be checked without a query. */
data class TvgSourceSupply(
    @ColumnInfo(name = "tvgIdLower") val tvgIdLower: String,
    @ColumnInfo(name = "sourceId") val sourceId: String,
    @ColumnInfo(name = "lastEndEpochSec") val lastEndEpochSec: Long,
)
