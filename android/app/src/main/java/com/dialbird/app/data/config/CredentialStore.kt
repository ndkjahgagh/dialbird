package com.dialbird.app.data.config

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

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
) {
    val isConfigured: Boolean
        get() = enabled && host.isNotBlank() && share.isNotBlank()
}

interface SourceSecretProvider {
    fun getSecrets(sourceId: String): SourceSecrets
    fun setSecrets(sourceId: String, secrets: SourceSecrets)
    fun deleteSecrets(sourceId: String)
    fun allSecrets(): Map<String, SourceSecrets>
    fun markPendingDeletion(id: String) {}
    fun pendingDeletions(): Set<String> = emptySet()
    fun clearPendingDeletion(id: String) {}
}

class InMemorySecretStore : SourceSecretProvider {
    private val map = LinkedHashMap<String, SourceSecrets>()

    @Synchronized
    override fun getSecrets(sourceId: String): SourceSecrets = map[sourceId] ?: SourceSecrets()

    @Synchronized
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        map[sourceId] = secrets
    }

    @Synchronized
    override fun deleteSecrets(sourceId: String) {
        map.remove(sourceId)
    }

    @Synchronized
    override fun allSecrets(): Map<String, SourceSecrets> = LinkedHashMap(map)
}

/**
 * Hardware/Keystore-backed credential store for Xtream credentials, HTTP auth headers,
 * and playlist URLs. Writes become visible to callers only after durable persistence.
 */
class CredentialStore(context: Context) : SourceSecretProvider {
    private val appCtx = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun prefs(): SharedPreferences = synchronized(sharedPrefsLock) {
        sharedPrefsInstance ?: createEncryptedPrefs().also { sharedPrefsInstance = it }
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appCtx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appCtx,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun getSecrets(sourceId: String): SourceSecrets = synchronized(sharedPrefsLock) {
        sharedCache[sourceId] ?: prefs().getString(keyFor(sourceId), null)?.let { raw ->
            json.decodeFromString<SourceSecrets>(raw).also { sharedCache[sourceId] = it }
        } ?: SourceSecrets()
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        setSecretsBatch(mapOf(sourceId to secrets))
    }

    fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        synchronized(sharedPrefsLock) {
            val storage = prefs()
            val merged = updates.mapValues { (id, update) ->
                val oldKey = getSecrets(id).streamStorageKey
                if (oldKey.isEmpty()) update else update.copy(streamStorageKey = oldKey)
            }
            val editor = storage.edit()
            for ((id, item) in merged) editor.putString(keyFor(id), json.encodeToString(item))
            if (!editor.commit()) throw IOException("Could not save source credentials")
            sharedCache.putAll(merged)
        }
    }

    override fun markPendingDeletion(id: String) = synchronized(sharedPrefsLock) {
        if (!prefs().edit().putBoolean(DELETE_PREFIX + id, true).commit()) throw IOException("Could not stage source removal")
    }

    override fun pendingDeletions(): Set<String> = synchronized(sharedPrefsLock) {
        prefs().all.keys.filter { it.startsWith(DELETE_PREFIX) }.map { it.removePrefix(DELETE_PREFIX) }.toSet()
    }

    override fun clearPendingDeletion(id: String) = synchronized(sharedPrefsLock) {
        if (!prefs().edit().remove(DELETE_PREFIX + id).commit()) throw IOException("Could not finish source removal")
    }

    override fun deleteSecrets(sourceId: String) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(keyFor(sourceId)).remove(DELETE_PREFIX + sourceId).commit()) {
                throw IOException("Could not remove source credentials")
            }
            sharedCache.remove(sourceId)
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> = synchronized(sharedPrefsLock) {
        prefs().all.entries.filter { it.key.startsWith(PREFIX) }.associate { (k, v) ->
            k.removePrefix(PREFIX) to json.decodeFromString<SourceSecrets>(v as String)
        }
    }

    fun getSmbDvrConfig(): SmbDvrConfig = synchronized(sharedPrefsLock) {
        smbConfigCache ?: prefs().getString(SMB_DVR_CONFIG_KEY, null)?.let { raw ->
            runCatching { json.decodeFromString<SmbDvrConfig>(raw) }.getOrNull()?.also { smbConfigCache = it }
        } ?: SmbDvrConfig()
    }

    fun setSmbDvrConfig(config: SmbDvrConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(SMB_DVR_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save SMB DVR configuration")
            }
            smbConfigCache = config
        }
    }

    fun clearSmbDvrConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(SMB_DVR_CONFIG_KEY).commit()) {
                throw IOException("Could not clear SMB DVR configuration")
            }
            smbConfigCache = null
        }
    }

    companion object {
        private const val PREFS_FILE = "dialbird_secrets"
        private const val PREFIX = "src_"
        private const val DELETE_PREFIX = "pending_delete_"
        private const val SMB_DVR_CONFIG_KEY = "smb_dvr_config"
        private val sharedPrefsLock = Any()
        private val sharedCache = ConcurrentHashMap<String, SourceSecrets>()

        @Volatile
        private var smbConfigCache: SmbDvrConfig? = null

        @Volatile
        private var sharedPrefsInstance: SharedPreferences? = null

        @Volatile
        private var singletonInstance: CredentialStore? = null

        fun getInstance(context: Context): CredentialStore {
            return singletonInstance ?: synchronized(sharedPrefsLock) {
                singletonInstance ?: CredentialStore(context.applicationContext).also { singletonInstance = it }
            }
        }

        private fun keyFor(sourceId: String): String = "$PREFIX$sourceId"
    }
}
