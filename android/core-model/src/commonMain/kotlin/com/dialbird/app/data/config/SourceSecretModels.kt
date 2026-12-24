package com.dialbird.app.data.config

import kotlinx.serialization.Serializable

@Serializable
data class SourceSecrets(
    val playlistUrl: String = "",
    val epgUrl: String = "",
    val xtreamBaseUrl: String = "",
    val xtreamBackupBaseUrl: String = "",
    val xtreamFallbackBaseUrls: List<String> = emptyList(),
    val xtreamUsername: String = "",
    val xtreamPassword: String = "",
    val exportHeaderName: String = "",
    val exportHeaderValue: String = "",
    val discoveredEpgUrls: List<String> = emptyList(),
    val streamStorageKey: String = "",
    val sharedConnectionAccount: String = "",
    val configuredMaxConnections: Int? = null,
    val epgCacheScope: String = "",
    val portalUrl: String = "",
    val portalMac: String = "",
    val portalUser: String = "",
    val portalPassword: String = "",
    val hdhomerunHost: String = "",
    /** DISPATCHARR: normalized base URL (no trailing '/', no query/userinfo). */
    val dispatcharrUrl: String = "",
    /** DISPATCHARR: optional channel profile name (ignored when XC credentials are set). */
    val dispatcharrProfile: String = "",
    /** DISPATCHARR: optional REST API username for server DVR control (`/api/accounts/token/`). */
    val dispatcharrApiUsername: String = "",
    /** DISPATCHARR: optional REST API password for server DVR control (encrypted in CredentialStore). */
    val dispatcharrApiPassword: String = "",
    /** DISPATCHARR: cached JWT access token or static API token (encrypted in CredentialStore). */
    val dispatcharrApiToken: String = "",
    /** Explicit user opt-in allowing private-LAN stream/EPG/DRM access from a local `.m3u` file (P0-08). */
    val allowPrivateLanForLocalPlaylist: Boolean = false,
    /** STALKER: optional box identity from the provider. Sent only when filled in, never made up. */
    val portalSerial: String = "",
    val portalDeviceId: String = "",
    val portalDeviceId2: String = "",
    val portalSignature: String = "",
) {
    /** The filled-in box identity, by the name a portal knows it by. */
    fun portalIdentity(): Map<String, String> = mapOf(
        "sn" to portalSerial,
        "device_id" to portalDeviceId,
        "device_id2" to portalDeviceId2,
        "signature" to portalSignature,
    ).filterValues { it.isNotBlank() }

    override fun toString(): String = "SourceSecrets([redacted])"
}

@Serializable
data class SmbDvrConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val share: String = "",
    val subdir: String = "Dialbird",
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val allowUnencryptedSmb2Fallback: Boolean = false,
) {
    override fun toString(): String = "SmbDvrConfig([redacted])"

    val isConfigured: Boolean
        get() = enabled && host.isNotBlank() && share.isNotBlank()
}

@Serializable
data class JellyfinConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val serverName: String = "",
    val serverId: String = "",
    val userId: String = "",
    val username: String = "",
    val accessToken: String = "",
    val deviceId: String = "",
    val maxStreamingBitrateBps: Int = 0, // 0 = Auto (Direct Play preferred)
) {
    override fun toString(): String = "JellyfinConfig([redacted])"

    val isConfigured: Boolean
        get() = enabled && serverUrl.isNotBlank() && userId.isNotBlank() && accessToken.isNotBlank()
}

interface SourceSecretProvider {
    /** Opaque backup-only fields. May contain relay credentials, so use only the vault. */
    fun readBackupExtensions(): String? = null
    fun writeBackupExtensions(value: String?) {
        check(value == null) { "This store cannot securely preserve backup extensions" }
    }
    fun getSecrets(sourceId: String): SourceSecrets
    fun setSecrets(sourceId: String, secrets: SourceSecrets)
    /**
     * Persists multiple source secret records.
     *
     * Note: the default implementation iterates [setSecrets] non-atomically (a crash or error mid-loop
     * can leave partial writes). Vault-backed implementations should override this method to perform
     * a single atomic write/commit.
     */
    fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        for ((sourceId, secrets) in updates) setSecrets(sourceId, secrets)
    }
    fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = emptyMap()
    fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {}
    fun deleteSecrets(sourceId: String)
    fun allSecrets(): Map<String, SourceSecrets>
    fun getExtraEpgUrl(id: String): String = ""
    fun setExtraEpgUrl(id: String, url: String) {}
    /**
     * Persists multiple extra-EPG URLs.
     *
     * Note: the default implementation iterates [setExtraEpgUrl] non-atomically. Vault-backed
     * implementations should override this method to commit all updates atomically.
     */
    fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        for ((id, url) in updates) setExtraEpgUrl(id, url)
    }
    fun deleteExtraEpgUrl(id: String) {}
    fun allExtraEpgUrls(): Map<String, String> = emptyMap()
    fun getSmbDvrConfig(): SmbDvrConfig? = null
    fun getJellyfinConfig(): JellyfinConfig? = null
    fun getPlexConfig(): PlexConfig? = null
    fun getTmdbConfig(): TmdbConfig? = null
    fun getUserSyncConfig(): UserSyncConfig? = null
    fun markPendingDeletion(id: String) {}
    fun pendingDeletions(): Set<String> = emptySet()
    fun clearPendingDeletion(id: String) {}
}

@Serializable
data class TmdbConfig(
    val enabled: Boolean = false,
    val apiReadAccessToken: String = "",
) {
    override fun toString(): String = "TmdbConfig([redacted])"

    val isConfigured: Boolean
        get() = enabled && apiReadAccessToken.isNotBlank()
}

@Serializable
enum class UserSyncBackend {
    NONE,
    SMB_NAS,
    WEBDAV,
    ;

    companion object {
        fun fromString(raw: String?): UserSyncBackend =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NONE
    }
}

@Serializable
data class UserSyncConfig(
    val enabled: Boolean = false,
    val backend: UserSyncBackend = UserSyncBackend.NONE,
    val webDavBaseUrl: String = "",
    val webDavUsername: String = "",
    val webDavPassword: String = "",
    val webDavAllowPrivateLanHttp: Boolean = false,
    val smbRelativePath: String = "DialbirdSync/dialbird-sync.json",
    val syncPassphrase: String = "",
    val lastSyncEpochMs: Long = 0L,
) {
    override fun toString(): String = "UserSyncConfig([redacted])"

    val isConfigured: Boolean
        get() = enabled && syncPassphrase.trim().length >= 8 && when (backend) {
            UserSyncBackend.NONE -> false
            UserSyncBackend.SMB_NAS -> smbRelativePath.isNotBlank()
            UserSyncBackend.WEBDAV -> webDavBaseUrl.isNotBlank()
        }
}

/** The SMB DVR slice of the credential store. */
interface SmbDvrSecretStore {
    fun getSmbDvrConfig(): SmbDvrConfig
    fun setSmbDvrConfig(config: SmbDvrConfig)
    fun clearSmbDvrConfig()
}

/** The Jellyfin slice of the credential store. */
interface JellyfinSecretStore {
    fun getJellyfinConfig(): JellyfinConfig
    fun setJellyfinConfig(config: JellyfinConfig)
    fun clearJellyfinConfig()
}

/** The opt-in user-key TMDB slice of the credential store. */
interface TmdbSecretStore {
    fun getTmdbConfig(): TmdbConfig
    fun setTmdbConfig(config: TmdbConfig)
    fun clearTmdbConfig()
}

/** The user-owned encrypted sync slice of the credential store. */
interface UserSyncSecretStore {
    fun getUserSyncConfig(): UserSyncConfig
    fun setUserSyncConfig(config: UserSyncConfig)
    fun clearUserSyncConfig()
}

@Serializable
data class PlexSmbPathMapping(
    val serverPathPrefix: String = "",
    val smbShare: String = "",
    val smbSubdir: String = "",
    val id: String = "",
)

@Serializable
data class PlexConfig(
    val enabled: Boolean = false,
    val accountToken: String = "",
    val clientIdentifier: String = "",
    val username: String = "",
    val email: String = "",
    val serverName: String = "",
    val serverMachineId: String = "",
    val serverAccessToken: String = "",
    val ownerUserUuid: String = "",
    val activeHomeUserUuid: String = "",
    val activeHomeUserTitle: String = "",
    val homeUserTokens: Map<String, String> = emptyMap(),
    val lanBaseUrls: List<String> = emptyList(),
    val tailscaleBaseUrls: List<String> = emptyList(),
    val wanBaseUrls: List<String> = emptyList(),
    val preferredPlaybackMode: PlexPlaybackMode = PlexPlaybackMode.AUTO,
    val remoteMaxBitrateKbps: Int = 20_000,
    val transcodeMaxBitrateKbps: Int = 12_000,
    val allowSmbDirectPath: Boolean = true,
    val smbHostOverride: String = "",
    val smbUsername: String = "",
    val smbPassword: String = "",
    val smbDomain: String = "",
    val smbAllowUnencryptedSmb2Fallback: Boolean = false,
    val smbPathMappings: List<PlexSmbPathMapping> = emptyList(),
    val homeSessionLocked: Boolean = false,
    /** H36: Persisted owner UUID verified by a hydrated Home roster as a single unprotected owner (allows offline cold start). */
    val verifiedSingleUnprotectedOwnerUuid: String = "",
) {
    override fun toString(): String = "PlexConfig([redacted])"

    val isConfigured: Boolean
        get() = enabled && accountToken.isNotBlank()

    val hasTrackedHomeUsers: Boolean
        get() = homeSessionLocked ||
            ownerUserUuid.isNotBlank() ||
            activeHomeUserUuid.isNotBlank() ||
            homeUserTokens.isNotEmpty()

    fun effectiveTokenForUser(userUuid: String? = null, strict: Boolean = hasTrackedHomeUsers): String {
        if (homeSessionLocked) return ""
        val explicitUuid = userUuid?.trim()?.takeIf { it.isNotEmpty() }
        val targetUuid = explicitUuid ?: activeHomeUserUuid.trim()
        if (strict && targetUuid.isEmpty()) return ""
        if (targetUuid.isNotEmpty()) {
            val tokenMatch = homeUserTokens[targetUuid]
                ?: homeUserTokens.entries.firstOrNull { it.key.trim().equals(targetUuid, ignoreCase = true) }?.value
            tokenMatch?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val cleanOwner = ownerUserUuid.trim()
            return if (cleanOwner.isNotEmpty() && targetUuid.equals(cleanOwner, ignoreCase = true)) {
                serverAccessToken.trim().ifBlank { accountToken.trim() }
            } else {
                ""
            }
        }
        return serverAccessToken.trim().ifBlank { accountToken.trim() }
    }
}

/** The Plex Media Server slice of the credential store. */
interface PlexSecretStore {
    fun getPlexConfig(): PlexConfig
    fun setPlexConfig(config: PlexConfig)
    fun clearPlexConfig()
}
