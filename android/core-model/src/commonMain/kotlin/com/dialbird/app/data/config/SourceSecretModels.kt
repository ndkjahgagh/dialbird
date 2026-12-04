package com.dialbird.app.data.config

import kotlinx.serialization.Serializable

@Serializable
data class SourceSecrets(
    val playlistUrl: String = "",
    val epgUrl: String = "",
    val xtreamBaseUrl: String = "",
    val xtreamBackupBaseUrl: String = "",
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
)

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
    val isConfigured: Boolean
        get() = enabled && serverUrl.isNotBlank() && userId.isNotBlank() && accessToken.isNotBlank()
}

interface SourceSecretProvider {
    fun getSecrets(sourceId: String): SourceSecrets
    fun setSecrets(sourceId: String, secrets: SourceSecrets)
    fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        for ((sourceId, secrets) in updates) setSecrets(sourceId, secrets)
    }
    fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = emptyMap()
    fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {}
    fun deleteSecrets(sourceId: String)
    fun allSecrets(): Map<String, SourceSecrets>
    fun getExtraEpgUrl(id: String): String = ""
    fun setExtraEpgUrl(id: String, url: String) {}
    fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        for ((id, url) in updates) setExtraEpgUrl(id, url)
    }
    fun deleteExtraEpgUrl(id: String) {}
    fun allExtraEpgUrls(): Map<String, String> = emptyMap()
    fun getSmbDvrConfig(): SmbDvrConfig? = null
    fun getJellyfinConfig(): JellyfinConfig? = null
    fun markPendingDeletion(id: String) {}
    fun pendingDeletions(): Set<String> = emptySet()
    fun clearPendingDeletion(id: String) {}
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
