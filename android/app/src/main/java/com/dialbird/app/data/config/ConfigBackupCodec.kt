package com.dialbird.app.data.config

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
    val enabled: Boolean = true,
    val includedGroupsJson: String? = null,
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
    val syncOnMetered: Boolean = false,
    val showUnhealthyFeeds: Boolean = false,
    val afrMode: String = "SEAMLESS_ONLY",
    val afrSwitchDelayMs: Int = 0,
    val liveBufferProfile: String = "NORMAL",
    val audioOutputMode: String = "AUTO",
    val videoDecoderMode: String = "HARDWARE",
    val abrPolicy: String = "AUTO_ABR",
    val tunneledPlayback: Boolean = false,
    val audioSyncOffsetMs: Int = 0,
    val stereoDownmix: Boolean = false,
    val previewInGuide: Boolean = true,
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
    val commercialSkipMode: String = CommercialSkipMode.PROMPT.name,
    val commercialJumpSec: Int = CommercialSkipPolicy.DEFAULT_JUMP_SEC,
)

@Serializable
data class DialbirdBackupPayload(
    val app: String = "Dialbird",
    val schemaVersion: Int = ConfigBackupCodec.CURRENT_SCHEMA_VERSION,
    val exportedAtEpochSec: Long = System.currentTimeMillis() / 1000L,
    val includesCredentials: Boolean = false,
    val sources: List<BackupSourceEntry> = emptyList(),
    val favoriteChannelIds: List<String> = emptyList(),
    val groupPrefs: List<BackupGroupPrefEntry> = emptyList(),
    val channelPrefs: List<BackupChannelPrefEntry> = emptyList(),
    val myTeams: List<BackupMyTeamEntry> = emptyList(),
    val settings: BackupPlaybackSettings = BackupPlaybackSettings(),
    val multiViewPresets: List<BackupMultiViewPreset> = emptyList(),
    val extraEpgSources: List<BackupExtraEpgSource> = emptyList(),
    val autoDvrRules: List<BackupAutoDvrRule> = emptyList(),
)

typealias AppConfigBackup = DialbirdBackupPayload
typealias BackupChannelPref = BackupChannelPrefEntry

object ConfigBackupCodec {
    const val CURRENT_SCHEMA_VERSION = 5

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    internal fun urlMayContainCredentials(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return true
        val parsed = trimmed.toHttpUrlOrNull() ?: return true
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return true
        val httpEquivalent = parsed.newBuilder().scheme("http").build().toString()
        return !StreamUrlResolver.isCredentialSafeTransport(httpEquivalent, credentialed = false)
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
    ): String {
        val effectiveSettings = when {
            smbDvrConfig != null -> settings.copy(
                smbEnabled = smbDvrConfig.enabled,
                smbHost = smbDvrConfig.host,
                smbShare = smbDvrConfig.share,
                smbSubdir = smbDvrConfig.subdir,
                smbDomain = smbDvrConfig.domain,
                smbUsername = if (includeCredentials) smbDvrConfig.username else "",
                smbPassword = if (includeCredentials) smbDvrConfig.password else "",
            )
            !includeCredentials -> settings.copy(smbUsername = "", smbPassword = "")
            else -> settings
        }
        val payload = DialbirdBackupPayload(
            app = "Dialbird",
            schemaVersion = CURRENT_SCHEMA_VERSION,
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
                    enabled = s.enabled,
                    includedGroupsJson = s.includedGroupsJson,
                    secrets = if (includeCredentials) secretProvider.getSecrets(s.id).copy(streamStorageKey = "", epgCacheScope = "") else null,
                )
            },
            favoriteChannelIds = favoriteIds,
            groupPrefs = groupPrefs.map {
                BackupGroupPrefEntry(groupKey = it.groupKey, hidden = it.hidden, sortOrder = it.sortOrder)
            },
            channelPrefs = channelPrefs.map {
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
                val exportedUrl = if (includeCredentials || !urlMayContainCredentials(epg.epgUrl)) {
                    epg.epgUrl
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
                )
            },
        )
        return json.encodeToString(payload)
    }

    fun decodeJson(rawJson: String): DialbirdBackupPayload {
        val root = json.parseToJsonElement(rawJson) as? JsonObject
            ?: throw IllegalArgumentException("Expected a Dialbird backup object")
        val version = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull
        require(version != null && version in 1..CURRENT_SCHEMA_VERSION) { "Unsupported or missing Dialbird backup version" }
        require(root["sources"] is JsonArray && root["settings"] is JsonObject &&
            root["favoriteChannelIds"] is JsonArray &&
            ((root["exportedAtEpochSec"] as? JsonPrimitive)?.longOrNull ?: 0L) > 0L) {
            "Incomplete Dialbird backup"
        }
        val payload = json.decodeFromString<DialbirdBackupPayload>(rawJson)
        require(payload.sources.all { it.id.isNotBlank() && !it.id.endsWith("__staging") } &&
            payload.sources.distinctBy { it.id }.size == payload.sources.size) { "Invalid or repeated source ID" }
        require(payload.multiViewPresets.all { it.id.isNotBlank() } &&
            payload.multiViewPresets.distinctBy { it.id }.size == payload.multiViewPresets.size) { "Invalid or repeated multi-view preset ID" }
        require(payload.extraEpgSources.all { it.id.isNotBlank() && !it.id.endsWith("__staging") } &&
            payload.extraEpgSources.distinctBy { it.id }.size == payload.extraEpgSources.size) { "Invalid or repeated extra EPG source ID" }
        require(payload.autoDvrRules.all { it.id.isNotBlank() } &&
            payload.autoDvrRules.distinctBy { it.id }.size == payload.autoDvrRules.size) { "Invalid or repeated Auto-DVR rule ID" }
        return payload
    }

    private val sensitiveFieldRegex = Regex(
        """"(xtreamPassword|xtreamUsername|xtreamBaseUrl|xtreamBackupBaseUrl|portalPassword|portalUser|portalMac|portalUrl|playlistUrl|epgUrl|discoveredEpgUrls|exportHeaderValue|smbPassword|smbUsername)"\s*:\s*("[^"]+"|\[[^\]]*"[^"]+")""",
    )
    private val includesCredsRegex = Regex(""""includesCredentials"\s*:\s*true""")

    fun containsSensitiveSecrets(rawJson: String): Boolean {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return false
        val parsed = runCatching { decodeJson(trimmed) }.getOrNull()
        if (parsed != null) {
            return parsed.includesCredentials ||
                parsed.sources.any { it.secrets != null } ||
                parsed.extraEpgSources.any { urlMayContainCredentials(it.epgUrl) } ||
                parsed.settings.smbPassword.isNotBlank() ||
                parsed.settings.smbUsername.isNotBlank()
        }
        return includesCredsRegex.containsMatchIn(trimmed) || sensitiveFieldRegex.containsMatchIn(trimmed)
    }
}
