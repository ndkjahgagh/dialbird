package com.dialbird.app.data.config

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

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
)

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
    val tvPipEnabled: Boolean = false,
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
    val countryFilterMode: String = com.dialbird.app.data.mapping.CountryFilterMode.INCLUDE_ONLY.name,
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
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DialbirdBackupPayload(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val app: String = "Dialbird",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val schemaVersion: Int = ConfigBackupCodec.CURRENT_SCHEMA_VERSION,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val exportedAtEpochSec: Long = System.currentTimeMillis() / 1000L,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val includesCredentials: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val sources: List<BackupSourceEntry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val favoriteChannelIds: List<String> = emptyList(),
    val groupPrefs: List<BackupGroupPrefEntry> = emptyList(),
    val channelPrefs: List<BackupChannelPrefEntry> = emptyList(),
    val resetChannelPrefIds: List<String> = emptyList(),
    val myTeams: List<BackupMyTeamEntry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val settings: BackupPlaybackSettings = BackupPlaybackSettings(),
    val multiViewPresets: List<BackupMultiViewPreset> = emptyList(),
    val extraEpgSources: List<BackupExtraEpgSource> = emptyList(),
    val autoDvrRules: List<BackupAutoDvrRule> = emptyList(),
)

typealias AppConfigBackup = DialbirdBackupPayload
typealias BackupChannelPref = BackupChannelPrefEntry

object ConfigBackupCodec {
    // v8 adds the DISPATCHARR sourceType and SourceSecrets.dispatcharrUrl/dispatcharrProfile.
    // Bumped so older app versions (which accept only 1..7) reject a v8 backup instead of
    // silently importing a DISPATCHARR source as an M3U playlist with no URL.
    const val CURRENT_SCHEMA_VERSION = 8

    /** Newest schema that carries no DISPATCHARR source; older app versions (1..7) still import these backups. */
    const val PRE_DISPATCHARR_SCHEMA_VERSION = 7

    /**
     * Schema version written on export: 8 only when a DISPATCHARR source is included (so older apps reject it
     * instead of importing it as an M3U with no URL); otherwise 7, so backups and TV-to-TV clones without
     * Dispatcharr keep working with a TV still on the previous app version.
     */
    internal fun exportSchemaVersion(sourceTypes: Collection<String>): Int =
        if (sourceTypes.any { SourceType.fromString(it) == SourceType.DISPATCHARR }) {
            CURRENT_SCHEMA_VERSION
        } else {
            PRE_DISPATCHARR_SCHEMA_VERSION
        }
    const val ENCRYPTED_ENVELOPE_VERSION = 6
    const val ENCRYPTED_FORMAT = "dialbird-encrypted-backup"
    const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val PBKDF2_ITERATIONS = 600_000
    const val MIN_PASSPHRASE_LENGTH = 8
    const val MAX_PLAYLIST_SOURCES = 25
    const val MAX_AUTO_DVR_RULES = 200
    const val MAX_MULTI_VIEW_PRESETS = 100
    const val MAX_EXTRA_EPG_SOURCES = 50
    const val MAX_MY_TEAMS = 500
    const val MAX_BACKUP_BYTES = 2 * 1024 * 1024
    private const val SALT_BYTES = 16
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    fun isReservedSourceId(id: String): Boolean {
        val clean = id.trim()
        return clean.isEmpty() ||
            clean.equals(com.dialbird.app.recording.Recording.NAS_SHARED_SOURCE_ID, ignoreCase = true) ||
            "__staging" in clean ||
            clean.startsWith("__stg__")
    }

    private val SHORT_CREDENTIAL_QUERY_KEYS = setOf(
        "u", "p", "k", "t", "tok", "key", "auth", "pass", "pwd", "user", "username", "password", "token", "apikey", "api_key", "sig", "signature", "mac", "session", "sid",
    )
    private val HEX_OR_OPAQUE_TOKEN_SEG_RE = Regex("""^[A-Fa-f0-9]{16,}$|^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_\-]{16,}$""")

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = false
    }

    internal fun urlMayContainCredentials(
        rawUrl: String,
        knownSecrets: Collection<String> = emptySet(),
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return true
        val parsed = trimmed.toHttpUrlOrNull() ?: return true
        return urlMayContainCredentialsParsed(parsed, trimmed, knownSecrets)
    }

    internal fun urlMayContainCredentialsParsed(
        parsed: okhttp3.HttpUrl,
        rawTrimmed: String = parsed.toString(),
        knownSecrets: Collection<String> = emptySet(),
    ): Boolean {
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return true
        if (knownSecrets.isNotEmpty() && StreamUrlResolver.containsKnownSecret(parsed, knownSecrets)) return true
        for (i in 0 until parsed.querySize) {
            val k = parsed.queryParameterName(i).trim().lowercase(java.util.Locale.ROOT)
            val v = parsed.queryParameterValue(i)?.trim().orEmpty()
            if (k in SHORT_CREDENTIAL_QUERY_KEYS && v.isNotEmpty()) return true
        }
        // Reject opaque long token/hex path segments commonly used in tokenized XMLTV URLs
        if (parsed.pathSegments.any { seg ->
                val clean = seg.trim()
                clean.isNotEmpty() && '.' !in clean && HEX_OR_OPAQUE_TOKEN_SEG_RE.matches(clean)
            }
        ) {
            return true
        }
        val httpParsed = if (parsed.isHttps) parsed.newBuilder().scheme("http").build() else parsed
        val httpEquivalent = if (parsed.isHttps) httpParsed.toString() else rawTrimmed
        if (StreamUrlResolver.looksLikePlaintextXtreamPath(httpEquivalent)) return true
        return !StreamUrlResolver.isCredentialSafeTransportParsed(httpParsed, httpEquivalent, credentialed = false, knownSecrets = knownSecrets)
    }

    fun isEncryptedEnvelope(rawJson: String): Boolean {
        if (rawJson.length > MAX_BACKUP_BYTES) return false
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return false
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) return false
        val root = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return false
        val fmt = (root["format"] as? JsonPrimitive)?.content
        val ver = (root["envelopeVersion"] as? JsonPrimitive)?.intOrNull
        return fmt == ENCRYPTED_FORMAT && ver == ENCRYPTED_ENVELOPE_VERSION
    }

    fun encryptBackupJson(plaintextJson: String, passphrase: String): String {
        require(passphrase.length >= MIN_PASSPHRASE_LENGTH) {
            "Backup passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(rng::nextBytes)
        val iv = ByteArray(GCM_IV_BYTES).also(rng::nextBytes)
        val keyBytes = deriveAesKey(passphrase, salt, PBKDF2_ITERATIONS)
        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(plaintextJson.toByteArray(Charsets.UTF_8))
        } finally {
            keyBytes.fill(0)
        }
        val b64 = Base64.getEncoder()
        return json.encodeToString(
            EncryptedBackupEnvelope(
                saltB64 = b64.encodeToString(salt),
                ivB64 = b64.encodeToString(iv),
                ciphertextB64 = b64.encodeToString(ciphertext),
            )
        )
    }

    fun decryptBackupJson(envelopeJson: String, passphrase: String): String {
        if (passphrase.isBlank()) throw EncryptedBackupPassphraseRequiredException()
        val env = runCatching { json.decodeFromString<EncryptedBackupEnvelope>(envelopeJson) }.getOrNull()
            ?: throw InvalidBackupPassphraseException("Invalid encrypted backup envelope")
        require(env.format == ENCRYPTED_FORMAT && env.envelopeVersion == ENCRYPTED_ENVELOPE_VERSION) {
            "Unsupported encrypted backup envelope"
        }
        require(env.kdf == PBKDF2_ALGORITHM && env.iterations in 100_000..2_000_000) {
            "Unsupported backup KDF parameters"
        }
        val dec = Base64.getDecoder()
        val salt = runCatching { dec.decode(env.saltB64) }.getOrNull()
            ?.takeIf { it.size == SALT_BYTES } ?: throw InvalidBackupPassphraseException()
        val iv = runCatching { dec.decode(env.ivB64) }.getOrNull()
            ?.takeIf { it.size == GCM_IV_BYTES } ?: throw InvalidBackupPassphraseException()
        val ct = runCatching { dec.decode(env.ciphertextB64) }.getOrNull()
            ?.takeIf { it.size >= 16 } ?: throw InvalidBackupPassphraseException()
        val keyBytes = deriveAesKey(passphrase, salt, env.iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            throw InvalidBackupPassphraseException()
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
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
        )
        val envelope = encryptBackupJson(plain, passphrase)
        if (envelope.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Encrypted backup exceeds the 2 MiB size limit")
        }
        return envelope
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
        val effectiveSettings = when {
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
        val payload = DialbirdBackupPayload(
            app = "Dialbird",
            schemaVersion = exportSchemaVersion(sources.map { it.sourceType }),
            exportedAtEpochSec = System.currentTimeMillis() / 1000L,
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
                )
            },
            favoriteChannelIds = favoriteIds,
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
            extraEpgSources = run {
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
                    }
                }
                extraEpgSources.map { epg ->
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
                }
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
                )
            },
        )
        val encoded = json.encodeToString(payload)
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Exported backup exceeds the 2 MiB size limit")
        }
        return encoded
    }

    fun decodeJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = true,
    ): DialbirdBackupPayload {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) {
            throw BackupValidationException(BackupValidationError.TOO_LARGE, "Backup exceeds the 2 MiB size limit")
        }
        val wasEncrypted = isEncryptedEnvelope(rawJson)
        val effectiveJson = if (wasEncrypted) {
            if (passphrase.isNullOrBlank()) throw EncryptedBackupPassphraseRequiredException()
            decryptBackupJson(rawJson, passphrase)
        } else {
            rawJson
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
        val payload = runCatching { json.decodeFromString<DialbirdBackupPayload>(effectiveJson) }.getOrElse {
            throw BackupValidationException(BackupValidationError.INVALID_FORMAT, "Malformed Dialbird backup payload")
        }
        if (!allowPlaintextCredentials && !wasEncrypted) {
            val hasPlaintextCreds = payload.includesCredentials ||
                payload.sources.any { it.secrets != null } ||
                payload.extraEpgSources.any { urlMayContainCredentials(it.epgUrl) } ||
                payload.settings.smbUsername.isNotBlank() ||
                payload.settings.smbPassword.isNotBlank() ||
                payload.settings.jellyfinAccessToken.isNotBlank()
            if (hasPlaintextCreds) {
                throw BackupValidationException(
                    BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED,
                    "Credentialed backups must be encrypted with a passphrase",
                )
            }
        }
        if (!payload.sources.all { !isReservedSourceId(it.id) } ||
            payload.sources.distinctBy { it.id }.size != payload.sources.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_SOURCE_ID, "Invalid or repeated source ID")
        }
        if (!payload.multiViewPresets.all { it.id.isNotBlank() } ||
            payload.multiViewPresets.distinctBy { it.id }.size != payload.multiViewPresets.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_PRESET_ID, "Invalid or repeated multi-view preset ID")
        }
        if (!payload.extraEpgSources.all { !isReservedSourceId(it.id) } ||
            payload.extraEpgSources.distinctBy { it.id }.size != payload.extraEpgSources.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_EXTRA_EPG_ID, "Invalid or repeated extra EPG source ID")
        }
        val sourceIds = payload.sources.mapTo(HashSet(payload.sources.size)) { it.id }
        if (payload.extraEpgSources.any { it.id in sourceIds }) {
            throw BackupValidationException(
                BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID,
                "Backup contains colliding playlist and extra EPG source ID",
            )
        }
        if (!payload.autoDvrRules.all { it.id.isNotBlank() } ||
            payload.autoDvrRules.distinctBy { it.id }.size != payload.autoDvrRules.size
        ) {
            throw BackupValidationException(BackupValidationError.INVALID_RULE_ID, "Invalid or repeated Auto-DVR rule ID")
        }
        return payload
    }

    internal fun isAcceptedSchemaVersion(v: Int): Boolean = v in 1..CURRENT_SCHEMA_VERSION

    private val sensitiveFieldRegex = Regex(
        """"(xtreamPassword|xtreamUsername|xtreamBaseUrl|xtreamBackupBaseUrl|portalPassword|portalUser|portalMac|portalUrl|playlistUrl|epgUrl|discoveredEpgUrls|exportHeaderValue|smbPassword|smbUsername|jellyfinAccessToken|dispatcharrUrl|dispatcharrApiUsername|dispatcharrApiPassword|dispatcharrApiToken)"\s*:\s*("[^"]+"|\[[^\]]*"[^"]+")""",
    )
    private val includesCredsRegex = Regex(""""includesCredentials"\s*:\s*true""")

    fun containsSensitiveSecrets(rawJson: String): Boolean {
        if (rawJson.length > MAX_BACKUP_BYTES) return false
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) return false
        if (isEncryptedEnvelope(trimmed)) return false
        val parsed = runCatching { decodeJson(trimmed) }.getOrNull()
        if (parsed != null) {
            return parsed.includesCredentials ||
                parsed.sources.any { it.secrets != null } ||
                parsed.extraEpgSources.any { urlMayContainCredentials(it.epgUrl) } ||
                parsed.settings.smbPassword.isNotBlank() ||
                parsed.settings.smbUsername.isNotBlank() ||
                parsed.settings.jellyfinAccessToken.isNotBlank()
        }
        return includesCredsRegex.containsMatchIn(trimmed) || sensitiveFieldRegex.containsMatchIn(trimmed)
    }
}
