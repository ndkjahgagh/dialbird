package com.dialbird.app.data.config

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.ingest.platformGzipCompress
import com.dialbird.app.data.ingest.platformGzipDecompressBounded
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.Recording
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class EncryptedBackupEnvelope(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val app: String = "Dialbird",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val format: String = ConfigBackupCodec.ENCRYPTED_FORMAT,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val envelopeVersion: Int = ConfigBackupCodec.ENCRYPTED_ENVELOPE_VERSION,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val kdf: String = ConfigBackupCodec.PBKDF2_ALGORITHM,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val iterations: Int = ConfigBackupCodec.PBKDF2_ITERATIONS,
    val saltB64: String,
    val ivB64: String,
    val ciphertextB64: String,
)

enum class BackupValidationError {
    TOO_LARGE,
    INVALID_FORMAT,
    UNSUPPORTED_VERSION,
    INCOMPLETE,
    PLAINTEXT_CREDENTIALS_REJECTED,
    INVALID_SOURCE_ID,
    INVALID_PRESET_ID,
    INVALID_EXTRA_EPG_ID,
    INVALID_RULE_ID,
    COLLIDING_SOURCE_AND_EPG_ID,
}

class BackupValidationException(
    val code: BackupValidationError,
    message: String,
) : IllegalArgumentException(message)

class EncryptedBackupPassphraseRequiredException(
    message: String = "Passphrase required to decrypt this Dialbird backup",
) : IllegalArgumentException(message)

class InvalidBackupPassphraseException(
    message: String = "Incorrect backup passphrase or corrupted encrypted backup",
) : IllegalArgumentException(message)

@Serializable
data class BackupSourceEntry(
    val id: String,
    val name: String,
    val sourceType: String = "M3U_PLAYLIST",
    val classificationMode: String = "RAW_PROVIDER_SMART_FILTER",
    val priority: Int = 0,
    val maxConnections: Int = 1,
    val providerConnectionLimit: Int? = null,
    val includeUnmatchedGroups: Boolean = false,
    val includeSportsReplayVod: Boolean = false,
    val userAgent: String = "",
    val epgOffsetMinutes: Int = 0,
    val catchupOffsetMinutes: Int = 0,
    val enabled: Boolean = true,
    val includedGroupsJson: String? = null,
    val manualExpiryEpochSec: Long? = null,
    val secrets: SourceSecrets? = null,
    /** Include/exclude filter text; "" means unfiltered and null means the backup predates this field. */
    val filterExpression: String? = null,
)

@Serializable
data class BackupGroupPrefEntry(
    val groupKey: String,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
)

@Serializable
data class BackupChannelPrefEntry(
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
    val backupChannelIdsJson: String = "[]",
) {
    fun toEntity(): ChannelPrefEntity = ChannelPrefEntity(
        channelId = channelId,
        hidden = hidden,
        customEpgTvgId = customEpgTvgId,
        epgOffsetMinutes = epgOffsetMinutes.coerceIn(-720, 720),
        preferredVideoDecoder = preferredVideoDecoder,
        preferredAudioMode = preferredAudioMode,
        audioOffsetMs = audioOffsetMs.coerceIn(-1000, 1000),
        customSortOrder = customSortOrder,
        customTitle = customTitle?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)?.takeIf { it.isNotEmpty() },
        customGroup = customGroup?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)?.takeIf { it.isNotEmpty() },
        backupChannelId = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId },
        preferredEngine = preferredEngine.ifBlank { "AUTO" },
        // Preserve -100 as the explicit 100% per-channel override sentinel (P2-07 / #140).
        audioGainPercent = if (audioGainPercent == -100) -100 else audioGainPercent.coerceIn(100, 200),
        backupChannelIdsJson = backupChannelIdsJson.trim().ifEmpty { "[]" },
    )
}

@Serializable
data class BackupFavoriteEntry(
    val channelId: String,
    val addedEpochSec: Long = 0L,
    val sortOrder: Int = 0,
    val profileId: String = UserProfileEntity.DEFAULT_ID,
)

@Serializable
data class BackupMultiViewPreset(
    val id: String,
    val name: String,
    val layoutMode: String,
    val channelIdsJson: String,
    val createdAtEpochMs: Long = 0L,
)

@Serializable
data class BackupExtraEpgSource(
    val id: String,
    val name: String,
    val epgUrl: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class BackupAutoDvrRule(
    val id: String,
    val label: String,
    val ruleType: String,
    val matchQuery: String,
    val channelId: String? = null,
    val prePaddingMinutes: Int = 2,
    val postPaddingMinutes: Int = 30,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = 0L,
    val newOnly: Boolean = false,
    val recurrenceRule: String = "",
    val recurrenceStartMinutes: Int = -1,
    val recurrenceDurationMinutes: Int = 0,
)

@Serializable
data class FavoriteChannelFolder(
    val id: String,
    val name: String,
    val channelIds: List<String> = emptyList(),
)

@Serializable
data class VodCollection(
    val id: String,
    val name: String,
    val itemKeys: List<String> = emptyList(),
)

@Serializable
data class BackupNetworkRelaySettings(
    val proxyUrl: String = "",
    val udpxyBaseUrl: String = "",
)

class DecryptedBackupSession internal constructor(
    val plaintextJson: String,
    internal val salt: ByteArray,
    internal val iterations: Int,
    private val keyBytes: ByteArray,
) {
    internal fun keyBytesRef(): ByteArray = keyBytes

    fun close() {
        keyBytes.fill(0)
    }
}

@Serializable
data class BackupMyTeamEntry(
    val teamKey: String,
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

@Serializable
data class BackupPlaybackSettings(
    val useDeviceLocalTimezone: Boolean = true,
    val manualTimezoneId: String = "",
    val use24HourTime: Boolean = false,
    val autoResumeLastChannel: Boolean = false,
    val defaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    val multiViewDecoderCap: Int = 2,
    val epgRefreshIntervalHours: Int = 12,
    val bgSyncEnabled: Boolean = true,
    val bgSyncScope: String = BackgroundSyncScope.FULL_CATALOG_AND_EPG.name,
    val syncOnLaunch: Boolean = true,
    val startupCatalogCacheEnabled: Boolean = true,
    val syncOnMetered: Boolean = false,
    val showUnhealthyFeeds: Boolean = true,
    val afrMode: String = "SEAMLESS_ONLY",
    val afrSwitchDelayMs: Int = 0,
    val liveBufferProfile: String = "NORMAL",
    val audioOutputMode: String = "AUTO",
    val videoDecoderMode: String = "HARDWARE",
    val abrPolicy: String = "AUTO_ABR",
    val tunneledPlayback: Boolean = false,
    val audioSyncOffsetMs: Int = 0,
    val stereoDownmix: Boolean = false,
    val previewInGuide: Boolean = false,
    val showCornerClock: Boolean = false,
    val invertChannelUpDown: Boolean = false,
    val themeMode: String = "",
    val themeLightStartMin: Int = 7 * 60,
    val themeDarkStartMin: Int = 20 * 60,
    val onboardingCompleted: Boolean = true,
    val selectedRegions: List<String> = emptyList(),
    val selectedMetros: List<String> = emptyList(),
    val enabledLeagues: List<String> = emptyList(),
    val appLanguageTag: String = "",
    val dvrPrePaddingMin: Int = 0,
    val dvrPostPaddingMin: Int = 15,
    val liveTimeshiftSec: Int = 0,
    val bgAudioEnabled: Boolean = false,
    val biometricParentalEnabled: Boolean = false,
    val remoteKeyBindings: RemoteKeyBindings = RemoteKeyBindings(),
    val captionStyle: CaptionStylePrefs = CaptionStylePrefs(),
    val smbEnabled: Boolean = false,
    val smbHost: String = "",
    val smbShare: String = "",
    val smbSubdir: String = "Dialbird",
    val smbDomain: String = "",
    val smbUsername: String = "",
    val smbPassword: String = "",
    val smbAllowUnencryptedSmb2Fallback: Boolean = false,
    val commercialSkipMode: String = CommercialSkipMode.PROMPT.name,
    val commercialJumpSec: Int = CommercialSkipPolicy.DEFAULT_JUMP_SEC,
    val strictHttpsCredentials: Boolean? = null,
    val allowedCountries: List<String> = emptyList(),
    val countryFilterIncludeUntagged: Boolean = true,
    val countryFilterMode: String = CountryFilterMode.INCLUDE_ONLY.name,
    val titleOptimizerEnabled: Boolean = false,
    val titleOptimizerStripCountryPrefixes: Boolean = true,
    val titleOptimizerWords: List<String>? = null,
    val multiViewSmartScaling: Boolean = true,
    val iptvVodEnabled: Boolean = false,
    val jellyfinEnabled: Boolean = false,
    val jellyfinServerUrl: String = "",
    val jellyfinServerName: String = "",
    val jellyfinServerId: String = "",
    val jellyfinUserId: String = "",
    val jellyfinUsername: String = "",
    val jellyfinAccessToken: String = "",
    val jellyfinMaxStreamingBitrateBps: Int = 0,
    val autoPreviewInGuide: Boolean = false,
    val afrScope: String = "ALL",
    val broadcastLoudnessMode: String = "OFF",
    val autoPlayNextEpisode: Boolean = true,
    val preferredVodAudioLang: String = "",
    val preferredVodSubtitleLang: String = "",
    val enabledModules: EnabledAppModules? = null,
    val dohEnabled: Boolean = false,
    val dohProvider: String = "cloudflare",
    val showFormatBadges: Boolean = true,
    val subUseMargins: Boolean = false,
    val simpleTvMode: Boolean = false,
    val rewindOnResumeSec: Int = 0,
    val watchedThresholdPercent: Int = 90,
    val jellyfinSkipMode: String = "PROMPT",
    val audioGainPercent: Int = 100,
    val playbackEnginePreference: String = "AUTO",
    val doviProfile7Mode: String = "CONVERT_TO_8_1",
    val pgsHdrBrightnessPercent: Int = 70,
    val useLibassForAss: Boolean = true,
    val forceTrueHdPassthrough: Boolean = false,
    val plexAudioPassthroughCodecs: List<String>? = null,
    val plexSubtitlePolicy: String = "CLIENT_SIDE_NEVER_BURN",
    val introDbEnabled: Boolean = false,
    val parentalIdleRelockMinutes: Int? = null,
    val tvGuideGridMode: Boolean? = null,
)

/**
 * D-44: Parental Controls content limits (Block adult content, Maximum rating). The PIN, locked channels and
 * locked groups are not part of a backup. Absent in pre-3.4.3 backups, which then leave the current limits alone.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BackupParentalContentLimits(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val blockAdult: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val maxRating: String? = null,
)

@Serializable
data class BackupProfileEntry(
    val id: String,
    val name: String,
    val avatarColor: String = "#38BDF8",
    val isKidsProfile: Boolean = false,
    val pinHash: String = "",
    val allowedGroupsJson: String? = null,
    val countryFilterJson: String? = null,
    val createdAtEpochMs: Long = 0L,
    val plexHomeUserUuid: String? = null,
) {
    fun toEntity(): UserProfileEntity {
        val cleanId = id.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        val fallbackName = if (cleanId == UserProfileEntity.DEFAULT_ID) "Default" else "Profile"
        return UserProfileEntity(
            id = cleanId,
            name = name.trim().ifBlank { fallbackName }.take(60),
            avatarColor = avatarColor.trim().ifBlank { "#38BDF8" },
            isKidsProfile = if (cleanId == UserProfileEntity.DEFAULT_ID) false else isKidsProfile,
            pinHash = pinHash,
            allowedGroupsJson = allowedGroupsJson,
            countryFilterJson = countryFilterJson,
            createdAtEpochMs = createdAtEpochMs,
            plexHomeUserUuid = plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

@Serializable
data class BackupSavedGuideSearch(
    val name: String,
    val query: String,
    val category: String = "",
    val time: String = "ANY",
    val excludeRecorded: Boolean = false,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DialbirdBackupPayload(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val app: String = "Dialbird",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val schemaVersion: Int = ConfigBackupCodec.CURRENT_SCHEMA_VERSION,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val exportedAtEpochSec: Long = Clock.System.now().epochSeconds,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val includesCredentials: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val sources: List<BackupSourceEntry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val favoriteChannelIds: List<String> = emptyList(),
    val profileFavorites: List<BackupFavoriteEntry> = emptyList(),
    val groupPrefs: List<BackupGroupPrefEntry> = emptyList(),
    val channelPrefs: List<BackupChannelPrefEntry> = emptyList(),
    val resetChannelPrefIds: List<String> = emptyList(),
    val myTeams: List<BackupMyTeamEntry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val settings: BackupPlaybackSettings = BackupPlaybackSettings(),
    val multiViewPresets: List<BackupMultiViewPreset> = emptyList(),
    val extraEpgSources: List<BackupExtraEpgSource> = emptyList(),
    val autoDvrRules: List<BackupAutoDvrRule> = emptyList(),
    val profiles: List<BackupProfileEntry> = emptyList(),
    val plexConfig: PlexConfig? = null,
    val tmdbConfig: TmdbConfig? = null,
    val userSyncConfig: UserSyncConfig? = null,
    val uxSettings: SyncedUxSettings? = null,
    val vodWatchlist: List<VodWatchlistItem> = emptyList(),
    val followedProgrammes: List<FollowedProgrammeRule> = emptyList(),
    val parentalContentLimits: BackupParentalContentLimits? = null,
    val channelGroupings: Map<String, Map<String, String>> = emptyMap(),
    val guideSearches: Map<String, List<BackupSavedGuideSearch>> = emptyMap(),
    val scoreAlertsEnabled: Boolean? = null,
    val scoreAlertsSpoilerSafe: Boolean? = null,
    val favoriteFolders: Map<String, List<FavoriteChannelFolder>> = emptyMap(),
    val vodCollections: Map<String, List<VodCollection>> = emptyMap(),
    val networkRelay: BackupNetworkRelaySettings? = null,
) {
    /**
     * Resolves profile-scoped favorites when present, preserving non-default profile IDs
     * instead of flattening every row to `"default"`, and falling back to [favoriteChannelIds]
     * for legacy single-profile backups.
     */
    fun resolvedFavoriteEntities(defaultAddedEpochSec: Long = 0L): List<FavoriteChannelEntity> {
        if (profileFavorites.isEmpty()) {
            return favoriteChannelIds.distinct().mapIndexed { idx, cid ->
                FavoriteChannelEntity(
                    channelId = cid,
                    addedEpochSec = defaultAddedEpochSec,
                    sortOrder = idx,
                    profileId = UserProfileEntity.DEFAULT_ID,
                )
            }
        }
        val out = LinkedHashMap<Pair<String, String>, FavoriteChannelEntity>(profileFavorites.size + favoriteChannelIds.size)
        for (fav in profileFavorites) {
            val pid = fav.profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
            val added = fav.addedEpochSec.takeIf { it > 0L } ?: defaultAddedEpochSec
            out[pid to fav.channelId] = FavoriteChannelEntity(
                channelId = fav.channelId,
                addedEpochSec = added,
                sortOrder = fav.sortOrder,
                profileId = pid,
            )
        }
        var nextDefaultOrder = (profileFavorites.filter { it.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } == UserProfileEntity.DEFAULT_ID }
            .maxOfOrNull { it.sortOrder } ?: -1) + 1
        for (cid in favoriteChannelIds) {
            val key = UserProfileEntity.DEFAULT_ID to cid
            if (key !in out) {
                out[key] = FavoriteChannelEntity(
                    channelId = cid,
                    addedEpochSec = defaultAddedEpochSec,
                    sortOrder = nextDefaultOrder++,
                    profileId = UserProfileEntity.DEFAULT_ID,
                )
            }
        }
        return out.values.toList()
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class ConfigBackupCodecBase()

object ConfigBackupCodec : ConfigBackupCodecBase() {
    // Only a catalog exceeding the original limit requires a new reader. Continue to
    // produce the oldest compatible version for ordinary exports.
    const val CURRENT_SCHEMA_VERSION = 10
    private const val EXTENDED_CATALOG_SCHEMA_VERSION = 10
    private const val CHANNEL_BACKUPS_SCHEMA_VERSION = 9
    const val DISPATCHARR_SCHEMA_VERSION = 8
    const val PRE_DISPATCHARR_SCHEMA_VERSION = 7

    fun exportSchemaVersion(sourceTypes: Collection<String>, usesV9Features: Boolean = false): Int = when {
        sourceTypes.size > LEGACY_MAX_PLAYLIST_SOURCES -> EXTENDED_CATALOG_SCHEMA_VERSION
        usesV9Features -> CHANNEL_BACKUPS_SCHEMA_VERSION
        sourceTypes.any { SourceType.fromString(it) == SourceType.DISPATCHARR } -> DISPATCHARR_SCHEMA_VERSION
        else -> PRE_DISPATCHARR_SCHEMA_VERSION
    }

    const val GZIP_ENCRYPTED_ENVELOPE_VERSION = 8
    const val ENCRYPTED_ENVELOPE_VERSION = 7
    const val LEGACY_ENCRYPTED_ENVELOPE_VERSION = 6
    const val MAX_DECOMPRESSED_SYNC_JSON_BYTES = 16 * 1024 * 1024

    private fun compressSyncPayload(text: String): ByteArray {
        val bytes = text.encodeToByteArray()
        if (bytes.size > MAX_DECOMPRESSED_SYNC_JSON_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Sync exceeds the decompressed size limit")
        }
        return platformGzipCompress(bytes)
    }
    const val ENCRYPTED_FORMAT = "dialbird-encrypted-backup"
    private val ENCRYPTED_ENVELOPE_KEYS = setOf(
        "app",
        "format",
        "envelopeVersion",
        "kdf",
        "iterations",
        "saltB64",
        "ivB64",
        "ciphertextB64",
    )
    const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val PBKDF2_ITERATIONS = 600_000
    const val MIN_PASSPHRASE_LENGTH = 8
    private const val LEGACY_MAX_PLAYLIST_SOURCES = 25
    // Two full historical catalogs can be combined without losing export or restore.
    const val MAX_PLAYLIST_SOURCES = 2 * LEGACY_MAX_PLAYLIST_SOURCES
    const val MAX_AUTO_DVR_RULES = 200
    const val MAX_MULTI_VIEW_PRESETS = 100
    const val MAX_EXTRA_EPG_SOURCES = 50
    const val MAX_MY_TEAMS = 500
    const val MAX_FAVORITE_CHANNEL_IDS = 10_000
    const val MAX_PROFILE_FAVORITES = 50_000
    const val MAX_GROUP_PREFS = 5_000
    const val MAX_CHANNEL_PREFS = 20_000
    const val MAX_RESET_CHANNEL_PREF_IDS = 20_000
    const val MAX_PROFILES = 64
    const val MAX_VOD_WATCHLIST = 5_000
    const val MAX_FOLLOWED_PROGRAMMES = 500
    const val MAX_BACKUP_BYTES = 2 * 1024 * 1024
    private const val MAX_SECRET_SCAN_CHARS = 16 * 1024 * 1024
    private const val SALT_BYTES = 16
    private const val GCM_IV_BYTES = 12

    fun isReservedSourceId(id: String): Boolean {
        val clean = id.trim()
        return clean.isEmpty() ||
            clean.equals(Recording.NAS_SHARED_SOURCE_ID, ignoreCase = true) ||
            "__staging" in clean ||
            clean.startsWith("__stg__")
    }

    private val SHORT_CREDENTIAL_QUERY_KEYS = setOf(
        "u", "p", "k", "t", "tok", "key", "auth", "pass", "pwd", "user", "username", "password", "token", "x-plex-token", "apikey", "api_key", "sig", "signature", "mac", "session", "sid",
    )
    private val HEX_OR_OPAQUE_TOKEN_SEG_RE = Regex("""^[A-Fa-f0-9]{16,}$|^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_\-]{16,}$""")

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = false
    }

    fun urlMayContainCredentials(
        rawUrl: String,
        knownSecrets: Collection<String> = emptySet(),
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return true
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return true
        return urlMayContainCredentialsParsed(parsed, trimmed, knownSecrets)
    }

    fun urlMayContainCredentialsParsed(
        parsed: ParsedHttpUrl,
        rawTrimmed: String = parsed.toString(),
        knownSecrets: Collection<String> = emptySet(),
        checkXtreamPath: Boolean = true,
    ): Boolean {
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return true
        if (knownSecrets.isNotEmpty() && StreamUrlResolver.containsKnownSecret(parsed, knownSecrets)) return true
        for (i in 0 until parsed.querySize) {
            val k = parsed.queryParameterName(i).trim().lowercase()
            val v = parsed.queryParameterValue(i)?.trim().orEmpty()
            if (k in SHORT_CREDENTIAL_QUERY_KEYS && v.isNotEmpty()) return true
        }
        if (parsed.pathSegments.any { seg ->
                val clean = seg.trim()
                HEX_OR_OPAQUE_TOKEN_SEG_RE.matches(clean.substringBefore('.'))
            }
        ) {
            return true
        }
        if (checkXtreamPath && UrlSecurityPolicy.looksLikeXtreamPath(parsed)) return true
        return !UrlSecurityPolicy.isCredentialSafeTransportParsed(
            url = parsed,
            raw = rawTrimmed,
            credentialed = false,
            knownSecrets = emptyList(),
            ignoreScheme = true,
        )
    }

    private fun isSupportedEncryptedEnvelopeVersion(ver: Int?): Boolean =
        ver == GZIP_ENCRYPTED_ENVELOPE_VERSION ||
            ver == ENCRYPTED_ENVELOPE_VERSION ||
            ver == LEGACY_ENCRYPTED_ENVELOPE_VERSION

    private fun buildEnvelopeAad(
        app: String,
        format: String,
        envelopeVersion: Int,
        kdf: String,
        iterations: Int,
        saltB64: String,
        ivB64: String,
    ): ByteArray = "$app|$format|$envelopeVersion|$kdf|$iterations|$saltB64|$ivB64".encodeToByteArray()

    fun isEncryptedEnvelope(rawJson: String): Boolean {
        if (rawJson.length > MAX_BACKUP_BYTES) return false
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return false
        if (trimmed.encodeToByteArray().size > MAX_BACKUP_BYTES) return false
        val root = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return false
        val fmt = (root["format"] as? JsonPrimitive)?.content
        val ver = (root["envelopeVersion"] as? JsonPrimitive)?.intOrNull
        return fmt == ENCRYPTED_FORMAT && isSupportedEncryptedEnvelopeVersion(ver)
    }

    private fun isStrictEncryptedEnvelope(trimmed: String): Boolean {
        if (trimmed.length > MAX_BACKUP_BYTES || !trimmed.startsWith("{")) return false
        val root = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return false
        val fmt = (root["format"] as? JsonPrimitive)?.content
        val ver = (root["envelopeVersion"] as? JsonPrimitive)?.intOrNull
        if (fmt != ENCRYPTED_FORMAT || !isSupportedEncryptedEnvelopeVersion(ver)) return false
        return root.keys.all { it in ENCRYPTED_ENVELOPE_KEYS }
    }

    fun requireBackupEnvelopeSize(envelopeJson: String, maxBytes: Int = MAX_BACKUP_BYTES) {
        if (envelopeJson.encodeToByteArray().size > maxBytes) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Encrypted backup exceeds the 2 MiB size limit")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun encryptBackupJson(plaintextJson: String, passphrase: String): String =
        encryptBackupBytes(
            payloadBytes = plaintextJson.encodeToByteArray(),
            passphrase = passphrase,
            envelopeVersion = ENCRYPTED_ENVELOPE_VERSION,
        )

    /**
     * Gzip-compresses [plaintextJson] before AES-256-GCM encryption under [GZIP_ENCRYPTED_ENVELOPE_VERSION] (v8)
     * so large sync payloads (e.g. 5k-20k channel prefs) fit comfortably under the 2 MiB envelope cap (M66).
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun encryptCompressedBackupJson(plaintextJson: String, passphrase: String): String =
        encryptBackupBytes(
            payloadBytes = compressSyncPayload(plaintextJson),
            passphrase = passphrase,
            envelopeVersion = GZIP_ENCRYPTED_ENVELOPE_VERSION,
        )

    @OptIn(ExperimentalEncodingApi::class)
    private fun encryptBackupBytes(
        payloadBytes: ByteArray,
        passphrase: String,
        envelopeVersion: Int,
    ): String {
        require(passphrase.length >= MIN_PASSPHRASE_LENGTH) {
            "Backup passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }
        val salt = PlatformCrypto.randomBytes(SALT_BYTES)
        val iv = PlatformCrypto.randomBytes(GCM_IV_BYTES)
        val saltB64 = Base64.Default.encode(salt)
        val ivB64 = Base64.Default.encode(iv)
        val aad = buildEnvelopeAad(
            app = "Dialbird",
            format = ENCRYPTED_FORMAT,
            envelopeVersion = envelopeVersion,
            kdf = PBKDF2_ALGORITHM,
            iterations = PBKDF2_ITERATIONS,
            saltB64 = saltB64,
            ivB64 = ivB64,
        )
        val keyBytes = deriveAesKey(passphrase, salt, PBKDF2_ITERATIONS)
        val ciphertext = try {
            PlatformCrypto.sealAesGcmWithAad(keyBytes, iv, payloadBytes, aad)
        } finally {
            keyBytes.fill(0)
        }
        val envelope = json.encodeToString(
            EncryptedBackupEnvelope(
                envelopeVersion = envelopeVersion,
                saltB64 = saltB64,
                ivB64 = ivB64,
                ciphertextB64 = Base64.Default.encode(ciphertext),
            )
        )
        requireBackupEnvelopeSize(envelope)
        return envelope
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun encryptCompressedBackupJsonWithKey(
        plaintextJson: String,
        session: DecryptedBackupSession,
        fallbackPassphrase: String,
    ): String {
        val payloadBytes = compressSyncPayload(plaintextJson)
        val keyRef = session.keyBytesRef()
        // Always upgrade legacy KDF iteration counts to PBKDF2_ITERATIONS with a fresh salt.
        if (session.iterations != PBKDF2_ITERATIONS || session.salt.size != SALT_BYTES || keyRef.size != 32 || keyRef.all { it == 0.toByte() }) {
            return encryptBackupBytes(
                payloadBytes = payloadBytes,
                passphrase = fallbackPassphrase,
                envelopeVersion = GZIP_ENCRYPTED_ENVELOPE_VERSION,
            )
        }
        // Always mint a fresh random 12-byte GCM IV so (key, IV) is never reused.
        val iv = PlatformCrypto.randomBytes(GCM_IV_BYTES)
        val saltB64 = Base64.Default.encode(session.salt)
        val ivB64 = Base64.Default.encode(iv)
        val aad = buildEnvelopeAad(
            app = "Dialbird",
            format = ENCRYPTED_FORMAT,
            envelopeVersion = GZIP_ENCRYPTED_ENVELOPE_VERSION,
            kdf = PBKDF2_ALGORITHM,
            iterations = PBKDF2_ITERATIONS,
            saltB64 = saltB64,
            ivB64 = ivB64,
        )
        val ciphertext = PlatformCrypto.sealAesGcmWithAad(keyRef, iv, payloadBytes, aad)
        val envelope = json.encodeToString(
            EncryptedBackupEnvelope(
                envelopeVersion = GZIP_ENCRYPTED_ENVELOPE_VERSION,
                saltB64 = saltB64,
                ivB64 = ivB64,
                ciphertextB64 = Base64.Default.encode(ciphertext),
            )
        )
        requireBackupEnvelopeSize(envelope)
        return envelope
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun decryptBackupJson(envelopeJson: String, passphrase: String): String {
        val session = decryptBackupJsonWithReusableKey(envelopeJson, passphrase)
        return try {
            session.plaintextJson
        } finally {
            session.close()
        }
    }

    /**
     * P177: Decrypts [envelopeJson] and retains the derived AES-256 key inside the returned
     * [DecryptedBackupSession] so a single decrypt -> merge -> re-encrypt cycle derives PBKDF2 once.
     * Callers MUST invoke [DecryptedBackupSession.close] in `finally`.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun decryptBackupJsonWithReusableKey(envelopeJson: String, passphrase: String): DecryptedBackupSession {
        if (passphrase.isBlank()) throw EncryptedBackupPassphraseRequiredException()
        requireBackupEnvelopeSize(envelopeJson)
        val env = runCatching { json.decodeFromString<EncryptedBackupEnvelope>(envelopeJson) }.getOrNull()
            ?: throw InvalidBackupPassphraseException("Invalid encrypted backup envelope")
        require(env.format == ENCRYPTED_FORMAT) {
            "Unsupported encrypted backup envelope"
        }
        if (env.envelopeVersion > GZIP_ENCRYPTED_ENVELOPE_VERSION) {
            throw IllegalArgumentException(
                "This encrypted sync/backup uses format v${env.envelopeVersion} and requires a newer version of Dialbird — please update the app",
            )
        }
        require(isSupportedEncryptedEnvelopeVersion(env.envelopeVersion)) {
            "Unsupported encrypted backup envelope"
        }
        require(env.kdf == PBKDF2_ALGORITHM && env.iterations in 100_000..2_000_000) {
            "Unsupported backup KDF parameters"
        }
        val salt = runCatching { Base64.Default.decode(env.saltB64) }.getOrNull()
            ?.takeIf { it.size == SALT_BYTES } ?: throw InvalidBackupPassphraseException()
        val iv = runCatching { Base64.Default.decode(env.ivB64) }.getOrNull()
            ?.takeIf { it.size == GCM_IV_BYTES } ?: throw InvalidBackupPassphraseException()
        val ct = runCatching { Base64.Default.decode(env.ciphertextB64) }.getOrNull()
            ?.takeIf { it.size >= 16 } ?: throw InvalidBackupPassphraseException()
        val keyBytes = deriveAesKey(passphrase, salt, env.iterations)
        val plainBytes = try {
            if (env.envelopeVersion >= ENCRYPTED_ENVELOPE_VERSION) {
                val aad = buildEnvelopeAad(
                    app = env.app,
                    format = env.format,
                    envelopeVersion = env.envelopeVersion,
                    kdf = env.kdf,
                    iterations = env.iterations,
                    saltB64 = env.saltB64,
                    ivB64 = env.ivB64,
                )
                PlatformCrypto.openAesGcmWithAad(keyBytes, iv, ct, aad)
            } else {
                PlatformCrypto.openAesGcm(keyBytes, iv, ct)
            }
        } catch (_: Exception) {
            keyBytes.fill(0)
            throw InvalidBackupPassphraseException()
        }
        val plaintext = if (env.envelopeVersion == GZIP_ENCRYPTED_ENVELOPE_VERSION) {
            val decompressed = try {
                platformGzipDecompressBounded(plainBytes, MAX_DECOMPRESSED_SYNC_JSON_BYTES)
            } catch (e: okio.IOException) {
                keyBytes.fill(0)
                if (e.message?.contains("exceeded", ignoreCase = true) == true) {
                    throw BackupValidationException(
                        BackupValidationError.TOO_LARGE,
                        "Decrypted sync payload exceeds the ${MAX_DECOMPRESSED_SYNC_JSON_BYTES / (1024 * 1024)} MiB decompressed limit",
                    )
                }
                throw InvalidBackupPassphraseException("Corrupt compressed encrypted backup payload")
            }
            decompressed.decodeToString()
        } else {
            if (plainBytes.size > MAX_BACKUP_BYTES) {
                keyBytes.fill(0)
                throw BackupValidationException(BackupValidationError.TOO_LARGE, "Decrypted backup exceeds the 2 MiB size limit")
            }
            plainBytes.decodeToString()
        }
        return DecryptedBackupSession(
            plaintextJson = plaintext,
            salt = salt,
            iterations = env.iterations,
            keyBytes = keyBytes,
        )
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val chars = passphrase.toCharArray()
        return try {
            PlatformCrypto.pbkdf2HmacSha256(chars, salt, iterations, 256)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun exportEncryptedJson(
        sources: List<PlaylistSourceEntity>,
        secretProvider: SourceSecretProvider,
        favoriteIds: List<String>,
        groupPrefs: List<GroupPrefEntity>,
        channelPrefs: List<ChannelPrefEntity> = emptyList(),
        myTeams: List<MyTeamEntity>,
        settings: BackupPlaybackSettings,
        passphrase: String,
        multiViewPresets: List<MultiViewPresetEntity> = emptyList(),
        extraEpgSources: List<ExtraEpgSourceEntity> = emptyList(),
        autoDvrRules: List<AutoDvrRuleEntity> = emptyList(),
        smbDvrConfig: SmbDvrConfig? = null,
        jellyfinConfig: JellyfinConfig? = null,
        sourceCatchupOffsets: Map<String, Int> = emptyMap(),
        sourceFilters: Map<String, String> = emptyMap(),
        profileFavorites: List<FavoriteChannelEntity> = emptyList(),
        profiles: List<UserProfileEntity> = emptyList(),
        plexConfig: PlexConfig? = null,
        tmdbConfig: TmdbConfig? = null,
        userSyncConfig: UserSyncConfig? = null,
        uxSettings: SyncedUxSettings? = null,
        vodWatchlist: List<VodWatchlistItem> = emptyList(),
        followedProgrammes: List<FollowedProgrammeRule> = emptyList(),
        parentalContentLimits: BackupParentalContentLimits? = null,
        channelGroupings: Map<String, Map<String, String>> = emptyMap(),
        guideSearches: Map<String, List<BackupSavedGuideSearch>> = emptyMap(),
        scoreAlertsEnabled: Boolean? = null,
        scoreAlertsSpoilerSafe: Boolean? = null,
        favoriteFolders: Map<String, List<FavoriteChannelFolder>> = emptyMap(),
        vodCollections: Map<String, List<VodCollection>> = emptyMap(),
        networkRelay: BackupNetworkRelaySettings? = null,
    ): String {
        val plain = exportJson(
            sources = sources,
            secretProvider = secretProvider,
            favoriteIds = favoriteIds,
            groupPrefs = groupPrefs,
            channelPrefs = channelPrefs,
            myTeams = myTeams,
            settings = settings,
            includeCredentials = true,
            multiViewPresets = multiViewPresets,
            extraEpgSources = extraEpgSources,
            autoDvrRules = autoDvrRules,
            smbDvrConfig = smbDvrConfig,
            jellyfinConfig = jellyfinConfig,
            sourceCatchupOffsets = sourceCatchupOffsets,
            sourceFilters = sourceFilters,
            profileFavorites = profileFavorites,
            profiles = profiles,
            plexConfig = plexConfig,
            tmdbConfig = tmdbConfig,
            userSyncConfig = userSyncConfig,
            uxSettings = uxSettings,
            vodWatchlist = vodWatchlist,
            followedProgrammes = followedProgrammes,
            parentalContentLimits = parentalContentLimits,
            channelGroupings = channelGroupings,
            guideSearches = guideSearches,
            scoreAlertsEnabled = scoreAlertsEnabled,
            scoreAlertsSpoilerSafe = scoreAlertsSpoilerSafe,
            favoriteFolders = favoriteFolders.filterValues { it.isNotEmpty() },
            vodCollections = vodCollections.filterValues { it.isNotEmpty() },
            networkRelay = networkRelay,
        )
        // Allow for Base64 expansion, the authentication tag and the JSON envelope.
        // Keep small exports readable by older v7 clients.
        return if (plain.encodeToByteArray().size > (MAX_BACKUP_BYTES - 1024) / 4 * 3) {
            encryptCompressedBackupJson(plain, passphrase)
        } else {
            encryptBackupJson(plain, passphrase)
        }
    }

    fun exportJson(
        sources: List<PlaylistSourceEntity>,
        secretProvider: SourceSecretProvider,
        favoriteIds: List<String>,
        groupPrefs: List<GroupPrefEntity>,
        channelPrefs: List<ChannelPrefEntity> = emptyList(),
        myTeams: List<MyTeamEntity>,
        settings: BackupPlaybackSettings,
        includeCredentials: Boolean,
        multiViewPresets: List<MultiViewPresetEntity> = emptyList(),
        extraEpgSources: List<ExtraEpgSourceEntity> = emptyList(),
        autoDvrRules: List<AutoDvrRuleEntity> = emptyList(),
        smbDvrConfig: SmbDvrConfig? = null,
        jellyfinConfig: JellyfinConfig? = null,
        sourceCatchupOffsets: Map<String, Int> = emptyMap(),
        sourceFilters: Map<String, String> = emptyMap(),
        profileFavorites: List<FavoriteChannelEntity> = emptyList(),
        profiles: List<UserProfileEntity> = emptyList(),
        plexConfig: PlexConfig? = null,
        tmdbConfig: TmdbConfig? = null,
        userSyncConfig: UserSyncConfig? = null,
        uxSettings: SyncedUxSettings? = null,
        vodWatchlist: List<VodWatchlistItem> = emptyList(),
        followedProgrammes: List<FollowedProgrammeRule> = emptyList(),
        parentalContentLimits: BackupParentalContentLimits? = null,
        channelGroupings: Map<String, Map<String, String>> = emptyMap(),
        guideSearches: Map<String, List<BackupSavedGuideSearch>> = emptyMap(),
        scoreAlertsEnabled: Boolean? = null,
        scoreAlertsSpoilerSafe: Boolean? = null,
        favoriteFolders: Map<String, List<FavoriteChannelFolder>> = emptyMap(),
        vodCollections: Map<String, List<VodCollection>> = emptyMap(),
        networkRelay: BackupNetworkRelaySettings? = null,
    ): String {
        val withSmb = when {
            smbDvrConfig != null -> settings.copy(
                smbEnabled = smbDvrConfig.enabled,
                smbHost = smbDvrConfig.host,
                smbShare = smbDvrConfig.share,
                smbSubdir = smbDvrConfig.subdir,
                smbDomain = smbDvrConfig.domain,
                smbUsername = if (includeCredentials) smbDvrConfig.username else "",
                smbPassword = if (includeCredentials) smbDvrConfig.password else "",
                smbAllowUnencryptedSmb2Fallback = smbDvrConfig.allowUnencryptedSmb2Fallback,
            )
            !includeCredentials -> settings.copy(smbUsername = "", smbPassword = "")
            else -> settings
        }
        val withJf = when {
            includeCredentials && jellyfinConfig != null -> withSmb.copy(
                jellyfinEnabled = jellyfinConfig.enabled,
                jellyfinServerUrl = jellyfinConfig.serverUrl,
                jellyfinServerName = jellyfinConfig.serverName,
                jellyfinServerId = jellyfinConfig.serverId,
                jellyfinUserId = jellyfinConfig.userId,
                jellyfinUsername = jellyfinConfig.username,
                jellyfinAccessToken = jellyfinConfig.accessToken,
                jellyfinMaxStreamingBitrateBps = jellyfinConfig.maxStreamingBitrateBps,
            )
            !includeCredentials -> withSmb.copy(
                jellyfinEnabled = false,
                jellyfinServerUrl = "",
                jellyfinServerName = "",
                jellyfinServerId = "",
                jellyfinUserId = "",
                jellyfinUsername = "",
                jellyfinAccessToken = "",
                jellyfinMaxStreamingBitrateBps = jellyfinConfig?.maxStreamingBitrateBps ?: withSmb.jellyfinMaxStreamingBitrateBps,
            )
            else -> withSmb
        }
        val effectiveSettings = uxSettings?.normalized()?.let { ux ->
            withJf.copy(
                dohEnabled = ux.dohEnabled,
                dohProvider = ux.dohProvider,
                showFormatBadges = ux.showFormatBadges,
                subUseMargins = ux.subUseMargins,
                simpleTvMode = ux.simpleTvMode,
                rewindOnResumeSec = ux.rewindOnResumeSec,
                watchedThresholdPercent = ux.watchedThresholdPercent,
            )
        } ?: withJf
        val knownSecrets = if (includeCredentials) emptySet() else {
            buildSet {
                for (sec in secretProvider.allSecrets().values) {
                    addAll(StreamUrlResolver.extractKnownSecrets(sec))
                }
                for (extraUrl in secretProvider.allExtraEpgUrls().values) {
                    addAll(StreamUrlResolver.extractUrlSecrets(extraUrl))
                }
                smbDvrConfig?.password?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                jellyfinConfig?.accessToken?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                plexConfig?.accountToken?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                plexConfig?.serverAccessToken?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                plexConfig?.homeUserTokens?.values?.forEach { t -> t.trim().takeIf { it.length >= 3 }?.let(::add) }
                tmdbConfig?.apiReadAccessToken?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                userSyncConfig?.webDavPassword?.trim()?.takeIf { it.length >= 3 }?.let(::add)
                userSyncConfig?.syncPassphrase?.trim()?.takeIf { it.length >= 3 }?.let(::add)
            }
        }
        val exportedPlex = when {
            plexConfig == null -> null
            includeCredentials -> plexConfig
            else -> plexConfig.copy(
                accountToken = "",
                serverAccessToken = "",
                homeUserTokens = emptyMap(),
                lanBaseUrls = sanitizeServerUrlList(plexConfig.lanBaseUrls, knownSecrets),
                tailscaleBaseUrls = sanitizeServerUrlList(plexConfig.tailscaleBaseUrls, knownSecrets),
                wanBaseUrls = sanitizeServerUrlList(plexConfig.wanBaseUrls, knownSecrets),
                smbUsername = "",
                smbPassword = "",
            )
        }
        val exportedTmdb = when {
            tmdbConfig == null -> null
            includeCredentials -> tmdbConfig
            else -> tmdbConfig.copy(apiReadAccessToken = "")
        }
        val exportedUserSync = when {
            userSyncConfig == null -> null
            includeCredentials -> userSyncConfig
            else -> userSyncConfig.copy(
                webDavBaseUrl = sanitizeWebDavBaseUrl(userSyncConfig.webDavBaseUrl, knownSecrets),
                webDavUsername = "",
                webDavPassword = "",
                syncPassphrase = "",
            )
        }
        val exportedNetworkRelay = when {
            networkRelay == null -> null
            includeCredentials -> networkRelay
            else -> networkRelay.copy(
                proxyUrl = sanitizeWebDavBaseUrl(networkRelay.proxyUrl, knownSecrets),
                udpxyBaseUrl = sanitizeWebDavBaseUrl(networkRelay.udpxyBaseUrl, knownSecrets),
            ).takeIf { it.proxyUrl.isNotBlank() || it.udpxyBaseUrl.isNotBlank() }
        }
        val usesV9Features = favoriteFolders.values.any { it.isNotEmpty() } ||
            vodCollections.values.any { it.isNotEmpty() } ||
            exportedNetworkRelay != null ||
            channelPrefs.any { it.backupChannelIdsJson.isNotBlank() && it.backupChannelIdsJson != "[]" } ||
            autoDvrRules.any { it.newOnly || it.recurrenceRule.isNotBlank() }
        val payload = DialbirdBackupPayload(
            app = "Dialbird",
            schemaVersion = exportSchemaVersion(sources.map { it.sourceType }, usesV9Features = usesV9Features),
            exportedAtEpochSec = Clock.System.now().epochSeconds,
            includesCredentials = includeCredentials,
            sources = sources.map { s ->
                BackupSourceEntry(
                    id = s.id,
                    name = s.name,
                    sourceType = s.sourceType,
                    classificationMode = s.classificationMode,
                    priority = s.priority,
                    maxConnections = s.maxConnections,
                    providerConnectionLimit = s.providerConnectionLimit,
                    includeUnmatchedGroups = s.includeUnmatchedGroups,
                    includeSportsReplayVod = s.includeSportsReplayVod,
                    userAgent = s.userAgent,
                    epgOffsetMinutes = s.epgOffsetMinutes,
                    catchupOffsetMinutes = (sourceCatchupOffsets[s.id] ?: 0).coerceIn(-720, 720),
                    enabled = s.enabled,
                    includedGroupsJson = s.includedGroupsJson,
                    manualExpiryEpochSec = SourceExpiryPolicy.sanitizeEpochSec(s.manualExpiryEpochSec),
                    secrets = if (includeCredentials) secretProvider.getSecrets(s.id).copy(streamStorageKey = "", epgCacheScope = "") else null,
                    filterExpression = sourceFilters[s.id].orEmpty(),
                )
            },
            favoriteChannelIds = favoriteIds.ifEmpty {
                profileFavorites.filter { it.profileId == UserProfileEntity.DEFAULT_ID }.map { it.channelId }
            },
            profileFavorites = profileFavorites.map {
                BackupFavoriteEntry(
                    channelId = it.channelId,
                    addedEpochSec = it.addedEpochSec,
                    sortOrder = it.sortOrder,
                    profileId = it.profileId.ifBlank { UserProfileEntity.DEFAULT_ID },
                )
            },
            groupPrefs = groupPrefs.map {
                BackupGroupPrefEntry(groupKey = it.groupKey, hidden = it.hidden, sortOrder = it.sortOrder)
            },
            channelPrefs = channelPrefs.filterNot { it.isDefault() }.map {
                BackupChannelPrefEntry(
                    channelId = it.channelId,
                    hidden = it.hidden,
                    customEpgTvgId = it.customEpgTvgId,
                    epgOffsetMinutes = it.epgOffsetMinutes,
                    preferredVideoDecoder = it.preferredVideoDecoder,
                    preferredAudioMode = it.preferredAudioMode,
                    audioOffsetMs = it.audioOffsetMs,
                    customSortOrder = it.customSortOrder,
                    customTitle = it.customTitle,
                    customGroup = it.customGroup,
                    backupChannelId = it.backupChannelId,
                    preferredEngine = it.preferredEngine,
                    audioGainPercent = it.audioGainPercent,
                    backupChannelIdsJson = it.backupChannelIdsJson,
                )
            },
            resetChannelPrefIds = channelPrefs.filter { it.isDefault() }.map { it.channelId },
            myTeams = myTeams.map {
                BackupMyTeamEntry(
                    teamKey = it.teamKey,
                    displayName = it.displayName,
                    shortName = it.shortName,
                    badgeCode = it.badgeCode,
                    primaryColor = it.primaryColor,
                    accentColor = it.accentColor,
                    aliasesJson = it.aliasesJson,
                    homeDmaCitiesJson = it.homeDmaCitiesJson,
                    homeDmaCallSignsJson = it.homeDmaCallSignsJson,
                    rsnKeywordsJson = it.rsnKeywordsJson,
                    leaguesJson = it.leaguesJson,
                    enabled = it.enabled,
                    sortOrder = it.sortOrder,
                )
            },
            settings = effectiveSettings,
            multiViewPresets = multiViewPresets.map {
                BackupMultiViewPreset(
                    id = it.id,
                    name = it.name,
                    layoutMode = it.layoutMode,
                    channelIdsJson = it.channelIdsJson,
                    createdAtEpochMs = it.createdAtEpochMs,
                )
            },
            extraEpgSources = extraEpgSources.map { epg ->
                val actualUrl = secretProvider.getExtraEpgUrl(epg.id).ifBlank { epg.epgUrl }.trim()
                val exportedUrl = if (includeCredentials || !urlMayContainCredentials(actualUrl, knownSecrets)) {
                    actualUrl
                } else {
                    ""
                }
                BackupExtraEpgSource(
                    id = epg.id,
                    name = epg.name,
                    epgUrl = exportedUrl,
                    enabled = epg.enabled,
                )
            },
            autoDvrRules = autoDvrRules.map { rule ->
                BackupAutoDvrRule(
                    id = rule.id,
                    label = rule.label,
                    ruleType = rule.ruleType,
                    matchQuery = rule.matchQuery,
                    channelId = rule.channelId,
                    prePaddingMinutes = rule.prePaddingMinutes,
                    postPaddingMinutes = rule.postPaddingMinutes,
                    enabled = rule.enabled,
                    createdAtEpochMs = rule.createdAtEpochMs,
                    newOnly = rule.newOnly,
                    recurrenceRule = rule.recurrenceRule,
                    recurrenceStartMinutes = rule.recurrenceStartMinutes,
                    recurrenceDurationMinutes = rule.recurrenceDurationMinutes,
                )
            },
            profiles = profiles.map { p ->
                BackupProfileEntry(
                    id = p.id,
                    name = p.name,
                    avatarColor = p.avatarColor,
                    isKidsProfile = p.isKidsProfile,
                    pinHash = if (includeCredentials) p.pinHash else "",
                    allowedGroupsJson = p.allowedGroupsJson,
                    countryFilterJson = p.countryFilterJson,
                    createdAtEpochMs = p.createdAtEpochMs,
                    plexHomeUserUuid = p.plexHomeUserUuid,
                )
            },
            plexConfig = exportedPlex,
            tmdbConfig = exportedTmdb,
            userSyncConfig = exportedUserSync,
            uxSettings = uxSettings?.normalized(),
            vodWatchlist = vodWatchlist.filterNot { it.deleted },
            followedProgrammes = followedProgrammes.filterNot { it.deleted },
            parentalContentLimits = parentalContentLimits?.let {
                it.copy(maxRating = ParentalGate.normalizeMaxRatingChoice(it.maxRating))
            },
            channelGroupings = channelGroupings.filterValues { it.isNotEmpty() },
            guideSearches = guideSearches.filterValues { it.isNotEmpty() },
            scoreAlertsEnabled = scoreAlertsEnabled,
            scoreAlertsSpoilerSafe = scoreAlertsSpoilerSafe,
            favoriteFolders = favoriteFolders.filterValues { it.isNotEmpty() },
            vodCollections = vodCollections.filterValues { it.isNotEmpty() },
            networkRelay = exportedNetworkRelay,
        )
        // Validate the actual exported collections (after filtering and normalization) before
        // returning bytes to the file, clone or encryption path. Never silently truncate a backup.
        validatePayload(payload, allowCredentials = includeCredentials)
        val encoded = json.encodeToString(payload)
        if (encoded.encodeToByteArray().size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Exported backup exceeds the 2 MiB size limit")
        }
        return encoded
    }

    fun decodeJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = true,
    ): DialbirdBackupPayload {
        if (rawJson.encodeToByteArray().size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds the 2 MiB size limit")
        }
        val wasEncrypted = isEncryptedEnvelope(rawJson)
        val effectiveJson = if (wasEncrypted) {
            if (passphrase.isNullOrBlank()) throw EncryptedBackupPassphraseRequiredException()
            decryptBackupJson(rawJson, passphrase)
        } else {
            rawJson
        }
        if (effectiveJson.encodeToByteArray().size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds the 2 MiB size limit")
        }
        val root = runCatching { json.parseToJsonElement(effectiveJson) as? JsonObject }.getOrNull()
            ?: throw BackupValidationException(BackupValidationError.INVALID_FORMAT, "Expected a Dialbird backup object")
        val version = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull
        if (version == null || !isAcceptedSchemaVersion(version)) {
            throw BackupValidationException(BackupValidationError.UNSUPPORTED_VERSION, "Unsupported or missing Dialbird backup version")
        }
        if (root["sources"] !is JsonArray || root["settings"] !is JsonObject ||
            root["favoriteChannelIds"] !is JsonArray ||
            ((root["exportedAtEpochSec"] as? JsonPrimitive)?.longOrNull ?: 0L) <= 0L
        ) {
            throw BackupValidationException(BackupValidationError.INCOMPLETE, "Incomplete Dialbird backup")
        }
        enforceCollectionCaps(
            schemaVersion = version,
            sourcesCount = (root["sources"] as? JsonArray)?.size ?: 0,
            autoDvrCount = (root["autoDvrRules"] as? JsonArray)?.size ?: 0,
            presetsCount = (root["multiViewPresets"] as? JsonArray)?.size ?: 0,
            extraEpgCount = (root["extraEpgSources"] as? JsonArray)?.size ?: 0,
            myTeamsCount = (root["myTeams"] as? JsonArray)?.size ?: 0,
            favoritesCount = (root["favoriteChannelIds"] as? JsonArray)?.size ?: 0,
            profileFavoritesCount = (root["profileFavorites"] as? JsonArray)?.size ?: 0,
            groupPrefsCount = (root["groupPrefs"] as? JsonArray)?.size ?: 0,
            channelPrefsCount = (root["channelPrefs"] as? JsonArray)?.size ?: 0,
            resetChannelPrefsCount = (root["resetChannelPrefIds"] as? JsonArray)?.size ?: 0,
            profilesCount = (root["profiles"] as? JsonArray)?.size ?: 0,
            watchlistCount = (root["vodWatchlist"] as? JsonArray)?.size ?: 0,
            followedCount = (root["followedProgrammes"] as? JsonArray)?.size ?: 0,
        )
        val payload = runCatching { json.decodeFromString<DialbirdBackupPayload>(effectiveJson) }.getOrElse {
            throw BackupValidationException(BackupValidationError.INVALID_FORMAT, "Malformed Dialbird backup payload")
        }
        validatePayload(payload, allowCredentials = wasEncrypted || allowPlaintextCredentials)
        return payload
    }

    private fun validatePayload(payload: DialbirdBackupPayload, allowCredentials: Boolean) {
        enforceCollectionCaps(
            schemaVersion = payload.schemaVersion,
            sourcesCount = payload.sources.size,
            autoDvrCount = payload.autoDvrRules.size,
            presetsCount = payload.multiViewPresets.size,
            extraEpgCount = payload.extraEpgSources.size,
            myTeamsCount = payload.myTeams.size,
            favoritesCount = payload.favoriteChannelIds.size,
            profileFavoritesCount = payload.profileFavorites.size,
            groupPrefsCount = payload.groupPrefs.size,
            channelPrefsCount = payload.channelPrefs.size,
            resetChannelPrefsCount = payload.resetChannelPrefIds.size,
            profilesCount = payload.profiles.size,
            watchlistCount = payload.vodWatchlist.size,
            followedCount = payload.followedProgrammes.size,
        )
        if (!allowCredentials) {
            if (hasAnyCredentialSecrets(payload)) {
                throw BackupValidationException(
                    BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED,
                    "Credentialed backups must be encrypted with a passphrase",
                )
            }
        }
        if (payload.profiles.isNotEmpty() &&
            (!payload.profiles.all { it.id.isNotBlank() } ||
                payload.profiles.distinctBy { it.id.trim() }.size != payload.profiles.size)
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_FORMAT, "Invalid or repeated profile ID")
        }
        if (!payload.sources.all { !isReservedSourceId(it.id) } ||
            payload.sources.distinctBy { it.id.trim() }.size != payload.sources.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_SOURCE_ID, "Invalid or repeated source ID")
        }
        if (!payload.multiViewPresets.all { it.id.isNotBlank() } ||
            payload.multiViewPresets.distinctBy { it.id.trim() }.size != payload.multiViewPresets.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_PRESET_ID, "Invalid or repeated multi-view preset ID")
        }
        if (!payload.extraEpgSources.all { !isReservedSourceId(it.id) } ||
            payload.extraEpgSources.distinctBy { it.id.trim() }.size != payload.extraEpgSources.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_EXTRA_EPG_ID, "Invalid or repeated extra EPG source ID")
        }
        val sourceIds = payload.sources.mapTo(HashSet(payload.sources.size)) { it.id.trim() }
        if (payload.extraEpgSources.any { it.id.trim() in sourceIds }) {
            throw BackupValidationException(
                BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID,
                "Backup contains colliding playlist and extra EPG source ID",
            )
        }
        if (!payload.autoDvrRules.all { it.id.isNotBlank() } ||
            payload.autoDvrRules.distinctBy { it.id.trim() }.size != payload.autoDvrRules.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_RULE_ID, "Invalid or repeated Auto-DVR rule ID")
        }
    }

    private fun hasAnyCredentialSecrets(payload: DialbirdBackupPayload): Boolean =
        payload.includesCredentials ||
            payload.sources.any { it.secrets != null } ||
            payload.extraEpgSources.any { urlMayContainCredentials(it.epgUrl) } ||
            payload.settings.smbUsername.isNotBlank() ||
            payload.settings.smbPassword.isNotBlank() ||
            payload.settings.jellyfinAccessToken.isNotBlank() ||
            payload.plexConfig?.let { p ->
                p.accountToken.isNotBlank() ||
                    p.serverAccessToken.isNotBlank() ||
                    p.homeUserTokens.values.any { it.isNotBlank() } ||
                    p.lanBaseUrls.any(::urlMayContainCredentials) ||
                    p.tailscaleBaseUrls.any(::urlMayContainCredentials) ||
                    p.wanBaseUrls.any(::urlMayContainCredentials) ||
                    p.smbUsername.isNotBlank() ||
                    p.smbPassword.isNotBlank()
            } == true ||
            payload.tmdbConfig?.apiReadAccessToken?.isNotBlank() == true ||
            payload.profiles.any { it.pinHash.isNotBlank() } ||
            payload.userSyncConfig?.let { u ->
                urlMayContainCredentials(u.webDavBaseUrl) ||
                    u.webDavBaseUrl.contains('?') ||
                    u.webDavBaseUrl.contains('#') ||
                    u.webDavUsername.isNotBlank() ||
                    u.webDavPassword.isNotBlank() ||
                    u.syncPassphrase.isNotBlank()
            } == true ||
            payload.networkRelay?.let { relay ->
                listOf(relay.proxyUrl, relay.udpxyBaseUrl).any { urlMayContainCredentials(it) || '@' in it }
            } == true

    private fun sanitizeServerUrlList(urls: List<String>, knownSecrets: Collection<String>): List<String> =
        urls.mapNotNull { raw ->
            sanitizeWebDavBaseUrl(raw, knownSecrets).takeIf { it.isNotEmpty() }
        }.distinct()

    private fun sanitizeWebDavBaseUrl(
        rawUrl: String,
        knownSecrets: Collection<String> = emptySet(),
    ): String {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) return ""
        val parsed = clean.toParsedHttpUrlOrNull()
            ?: return ""
        val stripped = parsed.newBuilder()
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
        // P1-06: Blank URLs that still carry path-embedded opaque tokens or known secrets so
        // credential-free exports never leak tokens and pass decodeJson(allowPlaintextCredentials = false).
        return if (urlMayContainCredentials(stripped, knownSecrets)) "" else stripped
    }

    private fun enforceCollectionCaps(
        schemaVersion: Int,
        sourcesCount: Int,
        autoDvrCount: Int,
        presetsCount: Int,
        extraEpgCount: Int,
        myTeamsCount: Int,
        favoritesCount: Int,
        profileFavoritesCount: Int = 0,
        groupPrefsCount: Int,
        channelPrefsCount: Int,
        resetChannelPrefsCount: Int,
        profilesCount: Int = 0,
        watchlistCount: Int = 0,
        followedCount: Int = 0,
    ) {
        val sourceLimit = if (schemaVersion >= EXTENDED_CATALOG_SCHEMA_VERSION) MAX_PLAYLIST_SOURCES
            else LEGACY_MAX_PLAYLIST_SOURCES
        if (sourcesCount > sourceLimit) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $sourceLimit playlist sources")
        }
        if (autoDvrCount > MAX_AUTO_DVR_RULES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_AUTO_DVR_RULES Auto-DVR rules")
        }
        if (presetsCount > MAX_MULTI_VIEW_PRESETS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_MULTI_VIEW_PRESETS multi-view presets")
        }
        if (extraEpgCount > MAX_EXTRA_EPG_SOURCES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_EXTRA_EPG_SOURCES extra EPG sources")
        }
        if (myTeamsCount > MAX_MY_TEAMS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_MY_TEAMS teams")
        }
        if (favoritesCount > MAX_FAVORITE_CHANNEL_IDS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_FAVORITE_CHANNEL_IDS favorites")
        }
        if (profileFavoritesCount > MAX_PROFILE_FAVORITES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_PROFILE_FAVORITES profile favorites")
        }
        if (groupPrefsCount > MAX_GROUP_PREFS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_GROUP_PREFS group preferences")
        }
        if (channelPrefsCount > MAX_CHANNEL_PREFS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_CHANNEL_PREFS channel preferences")
        }
        if (resetChannelPrefsCount > MAX_RESET_CHANNEL_PREF_IDS) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_RESET_CHANNEL_PREF_IDS reset channel preferences")
        }
        if (profilesCount > MAX_PROFILES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_PROFILES profiles")
        }
        if (watchlistCount > MAX_VOD_WATCHLIST) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_VOD_WATCHLIST watchlist entries")
        }
        if (followedCount > MAX_FOLLOWED_PROGRAMMES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds maximum of $MAX_FOLLOWED_PROGRAMMES followed programme rules")
        }
    }

    fun isAcceptedSchemaVersion(v: Int): Boolean = v in 1..CURRENT_SCHEMA_VERSION

    private val sensitiveFieldRegex = Regex(
        """"(xtreamPassword|xtreamUsername|xtreamBaseUrl|xtreamBackupBaseUrl|xtreamFallbackBaseUrls|portalPassword|portalUser|portalMac|portalUrl|playlistUrl|epgUrl|discoveredEpgUrls|exportHeaderValue|streamStorageKey|smbPassword|smbUsername|jellyfinAccessToken|dispatcharrUrl|dispatcharrApiUsername|dispatcharrApiPassword|dispatcharrApiToken|accountToken|serverAccessToken|homeUserTokens|apiReadAccessToken|webDavUsername|webDavPassword|syncPassphrase|pinHash|proxyUrl)"\s*:\s*("[^"]+"|\[[^\]"]*"[^"]+"|\{[^}]*"[^"]+"\s*:\s*"[^"]+")""",
    )
    private val includesCredsRegex = Regex(""""includesCredentials"\s*:\s*true""")

    fun containsSensitiveSecrets(rawJson: String): Boolean {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.length > MAX_SECRET_SCAN_CHARS) return true
        val byteLen = trimmed.encodeToByteArray().size
        if (byteLen <= MAX_BACKUP_BYTES) {
            if (isStrictEncryptedEnvelope(trimmed)) return false
            val parsed = runCatching { decodeJson(trimmed) }.getOrNull()
            if (parsed != null) {
                return hasAnyCredentialSecrets(parsed)
            }
        }
        return includesCredsRegex.containsMatchIn(trimmed) || sensitiveFieldRegex.containsMatchIn(trimmed)
    }
}
