package com.dialbird.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.PrimaryKey

enum class SourceType {
    M3U_PLAYLIST,
    XTREAM,
    STALKER,
    HDHOMERUN,
    DISPATCHARR,
    ;

    companion object {
        fun fromString(raw: String?): SourceType {
            return when (raw?.trim()?.uppercase()) {
                "XTREAM" -> XTREAM
                "STALKER" -> STALKER
                "HDHOMERUN" -> HDHOMERUN
                "DISPATCHARR" -> DISPATCHARR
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
)

@Entity(
    tableName = "channels",
    indices = [
        Index(value = ["sourceId", "visibility", "bucket"]),
        Index(value = ["canonicalKey"]),
        Index(value = ["secondaryNetworkKey"]),
        Index(value = ["tvgIdLower"]),
        Index(value = ["callSign"]),
        Index(value = ["network"]),
        Index(value = ["visibility", "sortOrder"]),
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
    val visibility: String = "visible", // "visible" | "hidden_pool" | "standby"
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
        Index(value = ["sourceId"]),
        Index(value = ["endEpochSec", "startEpochSec"]),
        Index(value = ["tvgIdLower", "startEpochSec", "endEpochSec"]),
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

    internal fun withDisplayOffsetSeconds(offsetSec: Long): EpgProgramEntity {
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

@Entity(tableName = "favorite_channels")
data class FavoriteChannelEntity(
    @PrimaryKey val channelId: String,
    val addedEpochSec: Long = 0L,
    val sortOrder: Int = 0,
)

@Entity(tableName = "recent_channels")
data class RecentChannelEntity(
    @PrimaryKey val channelId: String,
    val lastWatchedEpochSec: Long,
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
            backupChannelId == null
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
    indices = [Index(value = ["updatedAtEpochMs"])],
)
data class PlaybackProgressEntity(
    @PrimaryKey val itemKey: String, // "$itemType:$itemId"
    val itemType: String,
    val itemId: String,
    val title: String,
    val channelId: String? = null,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtEpochMs: Long,
    @ColumnInfo(defaultValue = "0") val partIndex: Int = 0,
    @ColumnInfo(defaultValue = "0") val partPositionMs: Long = 0L,
) {
    companion object {
        fun buildKey(itemType: String, itemId: String): String = "$itemType:$itemId"
    }
}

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
    val ruleType: String, // "TEAM" | "KEYWORD" | "CHANNEL_SHOW"
    val matchQuery: String,
    val channelId: String? = null,
    val prePaddingMinutes: Int = 2,
    val postPaddingMinutes: Int = 30,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

data class BucketSummary(
    @ColumnInfo(name = "bucket") val bucket: String,
    @ColumnInfo(name = "cnt") val count: Int,
)

data class EpgChannelOption(
    @ColumnInfo(name = "tvgId") val tvgId: String,
    @ColumnInfo(name = "sampleTitle") val sampleTitle: String,
)

data class TvgSourcePair(
    @ColumnInfo(name = "tvgIdLower") val tvgIdLower: String,
    @ColumnInfo(name = "sourceId") val sourceId: String,
)
