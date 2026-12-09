package com.dialbird.app.data.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap


/**
 * Hardware/Keystore-backed credential store for Xtream credentials, HTTP auth headers,
 * and playlist URLs. Writes become visible to callers only after durable persistence.
 */
class CredentialStore(context: Context) :
    SourceSecretProvider,
    CustomSeedRecoveryStore,
    SmbDvrSecretStore,
    JellyfinSecretStore,
    PlexSecretStore,
    TmdbSecretStore,
    UserSyncSecretStore {
    private val appCtx = context.applicationContext
    private val startupPrefs by lazy { appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE) }
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun isMainThread(): Boolean =
        runCatching { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }.getOrDefault(false)

    private fun elapsedRealtimeMs(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis())

    private fun prefs(): SharedPreferences {
        sharedPrefsInstance?.let { return it }
        val cachedErr = synchronized(sharedPrefsLock) {
            sharedPrefsInstance?.let { return it }
            val err = lastInitFailure
            if (err != null && (elapsedRealtimeMs() - lastInitFailureElapsedMs) < INIT_FAILURE_COOLDOWN_MS) {
                err
            } else {
                null
            }
        }
        if (cachedErr != null) throw cachedErr

        var firstErr: Exception? = null
        val firstAttempt = synchronized(prefsInitLock) {
            sharedPrefsInstance?.let { return@synchronized it }
            try {
                createEncryptedPrefs()
            } catch (e: Exception) {
                firstErr = e
                null
            }
        }
        if (firstAttempt != null) {
            return synchronized(sharedPrefsLock) {
                sharedPrefsInstance ?: firstAttempt.also {
                    sharedPrefsInstance = it
                    lastInitFailure = null
                    lastInitFailureElapsedMs = 0L
                }
            }
        }

        val err1 = firstErr!!
        // P2-CFG-01: Never sleep, retry, or run Keystore corruption recovery on the main thread,
        // and never poison lastInitFailure so off-main callers can immediately retry/recover.
        if (isMainThread()) {
            throw err1
        }

        // Retry once off Main outside all locks in case Keystore was momentarily contended on cold boot.
        runCatching { Thread.sleep(100L) }
        sharedPrefsInstance?.let { return it }

        var secondErr: Exception? = null
        val retryAttempt = synchronized(prefsInitLock) {
            sharedPrefsInstance?.let { return@synchronized it }
            try {
                createEncryptedPrefs()
            } catch (e: Exception) {
                secondErr = e
                null
            }
        }
        if (retryAttempt != null) {
            return synchronized(sharedPrefsLock) {
                sharedPrefsInstance ?: retryAttempt.also {
                    sharedPrefsInstance = it
                    lastInitFailure = null
                    lastInitFailureElapsedMs = 0L
                }
            }
        }

        val err2 = secondErr!!
        return synchronized(sharedPrefsLock) {
            sharedPrefsInstance?.let { return@synchronized it }
            // The vault contains the recovery journal. Keep it available for retry when a seed is pending.
            if (!isPermanentKeysetCorruption(err1) || !isPermanentKeysetCorruption(err2) ||
                startupPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)
            ) {
                lastInitFailure = err2
                lastInitFailureElapsedMs = elapsedRealtimeMs()
                throw err2
            }
            try {
                recoverCorruptedEncryptedPrefsLocked().also {
                    sharedPrefsInstance = it
                    lastInitFailure = null
                    lastInitFailureElapsedMs = 0L
                }
            } catch (e: Exception) {
                lastInitFailure = e
                lastInitFailureElapsedMs = elapsedRealtimeMs()
                throw e
            }
        }
    }

    private fun recoverCorruptedEncryptedPrefsLocked(): SharedPreferences {
        // Confirmed permanent keyset/tag corruption across two attempts: clear damaged store and recreate cleanly
        // instead of crash-looping on every launch (user will be prompted to re-enter credentials).
        allSecretsHydrated = false
        smbConfigLoaded = false
        jellyfinConfigLoaded = false
        plexConfigLoaded = false
        tmdbConfigLoaded = false
        userSyncConfigLoaded = false
        sharedCache.clear()
        extraEpgCache.clear()
        smbConfigCache = null
        jellyfinConfigCache = null
        plexConfigCache = null
        tmdbConfigCache = null
        userSyncConfigCache = null
        runCatching { appCtx.deleteSharedPreferences(PREFS_FILE) }
        runCatching {
            val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                store.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }
        keystoreRecoveredFlag.set(true)
        return createEncryptedPrefs()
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

    private fun ensureSeedRecoveryComplete() {
        if (startupPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)) {
            throw IOException("Source credentials are unavailable until custom seed recovery completes")
        }
    }

    override fun getSecrets(sourceId: String): SourceSecrets = synchronized(sharedPrefsLock) {
        ensureSeedRecoveryComplete()
        sharedCache[sourceId]?.let { return it }
        if (allSecretsHydrated) return SourceSecrets()
        val raw = prefs().getString(keyFor(sourceId), null) ?: return SourceSecrets()
        runCatching {
            json.decodeFromString<SourceSecrets>(raw).also { sharedCache[sourceId] = it }
        }.getOrNull() ?: SourceSecrets()
    }

    override fun readSeedRecovery(): String? = synchronized(sharedPrefsLock) {
        prefs().getString(SEED_RECOVERY_KEY, null)
    }

    override fun writeSeedRecovery(value: String?) {
        synchronized(sharedPrefsLock) {
            val editor = prefs().edit()
            if (value == null) editor.remove(SEED_RECOVERY_KEY) else editor.putString(SEED_RECOVERY_KEY, value)
            if (!editor.commit()) throw IOException("Could not persist custom seed recovery")
        }
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        setSecretsBatch(mapOf(sourceId to secrets))
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        synchronized(sharedPrefsLock) {
            val storage = prefs()
            val merged = updates.mapValues { (id, update) ->
                val existing = sharedCache[id] ?: storage.getString(keyFor(id), null)?.let { raw ->
                    runCatching { json.decodeFromString<SourceSecrets>(raw) }.getOrNull()
                }
                val oldKey = existing?.streamStorageKey.orEmpty()
                val effectiveKey = update.streamStorageKey.takeIf { it.isNotBlank() } ?: oldKey
                if (effectiveKey == update.streamStorageKey) update else update.copy(streamStorageKey = effectiveKey)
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

    private fun ensureAllHydratedLocked() {
        if (allSecretsHydrated) return
        val rawAll = prefs().all
        val tempSecrets = LinkedHashMap<String, SourceSecrets>()
        val tempExtras = LinkedHashMap<String, String>()
        for ((k, v) in rawAll) {
            when {
                k.startsWith(PREFIX) -> {
                    val str = v as? String ?: continue
                    val decoded = runCatching { json.decodeFromString<SourceSecrets>(str) }.getOrNull() ?: continue
                    tempSecrets[k.removePrefix(PREFIX)] = decoded
                }
                k.startsWith(EXTRA_EPG_PREFIX) -> {
                    val str = v as? String ?: continue
                    val clean = str.trim()
                    if (clean.isNotEmpty()) tempExtras[k.removePrefix(EXTRA_EPG_PREFIX)] = clean
                }
            }
        }
        sharedCache.clear()
        sharedCache.putAll(tempSecrets)
        extraEpgCache.clear()
        extraEpgCache.putAll(tempExtras)
        allSecretsHydrated = true
    }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = synchronized(sharedPrefsLock) {
        val storage = prefs()
        val out = LinkedHashMap<String, String?>(sourceIds.size)
        for (id in sourceIds) {
            val k = keyFor(id)
            out[id] = if (storage.contains(k)) storage.getString(k, null) else null
        }
        out
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        synchronized(sharedPrefsLock) {
            val storage = prefs()
            val editor = storage.edit()
            for ((id, raw) in snapshot) {
                val k = keyFor(id)
                if (raw == null) {
                    editor.remove(k)
                } else {
                    editor.putString(k, raw)
                }
            }
            if (!editor.commit()) throw IOException("Could not restore credential snapshot")
            for ((id, raw) in snapshot) {
                if (raw == null) {
                    sharedCache.remove(id)
                } else {
                    val decoded = runCatching { json.decodeFromString<SourceSecrets>(raw) }.getOrNull()
                    if (decoded != null) sharedCache[id] = decoded else sharedCache.remove(id)
                }
            }
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> = synchronized(sharedPrefsLock) {
        ensureSeedRecoveryComplete()
        ensureAllHydratedLocked()
        LinkedHashMap(sharedCache)
    }

    override fun getExtraEpgUrl(id: String): String {
        extraEpgCache[id]?.let { return it }
        if (allSecretsHydrated) return ""
        return synchronized(sharedPrefsLock) {
            extraEpgCache[id]?.let { return it }
            if (allSecretsHydrated) return ""
            val raw = prefs().getString(extraEpgKeyFor(id), null)?.trim().orEmpty()
            if (raw.isNotEmpty()) extraEpgCache[id] = raw
            raw
        }
    }

    override fun setExtraEpgUrl(id: String, url: String) {
        setExtraEpgUrlsBatch(mapOf(id to url))
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        synchronized(sharedPrefsLock) {
            val editor = prefs().edit()
            val cleaned = LinkedHashMap<String, String>(updates.size)
            for ((id, rawUrl) in updates) {
                val clean = rawUrl.trim()
                cleaned[id] = clean
                if (clean.isEmpty()) editor.remove(extraEpgKeyFor(id)) else editor.putString(extraEpgKeyFor(id), clean)
            }
            if (!editor.commit()) throw IOException("Could not save extra EPG credentials")
            for ((id, clean) in cleaned) {
                if (clean.isEmpty()) extraEpgCache.remove(id) else extraEpgCache[id] = clean
            }
        }
    }

    override fun deleteExtraEpgUrl(id: String) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(extraEpgKeyFor(id)).commit()) {
                throw IOException("Could not remove extra EPG credentials")
            }
            extraEpgCache.remove(id)
        }
    }

    override fun allExtraEpgUrls(): Map<String, String> = synchronized(sharedPrefsLock) {
        ensureAllHydratedLocked()
        LinkedHashMap(extraEpgCache)
    }

    override fun getSmbDvrConfig(): SmbDvrConfig {
        if (smbConfigLoaded) return smbConfigCache ?: SmbDvrConfig()
        return synchronized(sharedPrefsLock) {
            if (smbConfigLoaded) return smbConfigCache ?: SmbDvrConfig()
            val parsed = prefs().getString(SMB_DVR_CONFIG_KEY, null)?.let { raw ->
                runCatching { json.decodeFromString<SmbDvrConfig>(raw) }.getOrNull()
            }
            smbConfigCache = parsed
            smbConfigLoaded = true
            parsed ?: SmbDvrConfig()
        }
    }

    override fun setSmbDvrConfig(config: SmbDvrConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(SMB_DVR_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save SMB DVR configuration")
            }
            smbConfigCache = config
            smbConfigLoaded = true
        }
    }

    override fun clearSmbDvrConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(SMB_DVR_CONFIG_KEY).commit()) {
                throw IOException("Could not clear SMB DVR configuration")
            }
            smbConfigCache = null
            smbConfigLoaded = true
        }
    }

    override fun getJellyfinConfig(): JellyfinConfig {
        if (jellyfinConfigLoaded) return jellyfinConfigCache ?: JellyfinConfig()
        return synchronized(sharedPrefsLock) {
            if (jellyfinConfigLoaded) return jellyfinConfigCache ?: JellyfinConfig()
            val parsed = prefs().getString(JELLYFIN_CONFIG_KEY, null)?.let { raw ->
                runCatching { json.decodeFromString<JellyfinConfig>(raw) }.getOrNull()
            }
            jellyfinConfigCache = parsed
            jellyfinConfigLoaded = true
            parsed ?: JellyfinConfig()
        }
    }

    override fun setJellyfinConfig(config: JellyfinConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(JELLYFIN_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save Jellyfin configuration")
            }
            jellyfinConfigCache = config
            jellyfinConfigLoaded = true
        }
    }

    override fun clearJellyfinConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(JELLYFIN_CONFIG_KEY).commit()) {
                throw IOException("Could not clear Jellyfin configuration")
            }
            jellyfinConfigCache = null
            jellyfinConfigLoaded = true
        }
    }

    override fun getPlexConfig(): PlexConfig {
        if (plexConfigLoaded) return plexConfigCache ?: PlexConfig()
        return synchronized(sharedPrefsLock) {
            if (plexConfigLoaded) return plexConfigCache ?: PlexConfig()
            val parsed = prefs().getString(PLEX_CONFIG_KEY, null)?.let { raw ->
                runCatching { json.decodeFromString<PlexConfig>(raw) }.getOrNull()
            }
            plexConfigCache = parsed
            plexConfigLoaded = true
            parsed ?: PlexConfig()
        }
    }

    override fun setPlexConfig(config: PlexConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(PLEX_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save Plex configuration")
            }
            plexConfigCache = config
            plexConfigLoaded = true
        }
    }

    override fun clearPlexConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(PLEX_CONFIG_KEY).commit()) {
                throw IOException("Could not clear Plex configuration")
            }
            plexConfigCache = null
            plexConfigLoaded = true
        }
    }

    override fun getTmdbConfig(): TmdbConfig {
        if (tmdbConfigLoaded) return tmdbConfigCache ?: TmdbConfig()
        return synchronized(sharedPrefsLock) {
            if (tmdbConfigLoaded) return tmdbConfigCache ?: TmdbConfig()
            val parsed = prefs().getString(TMDB_CONFIG_KEY, null)?.let { raw ->
                runCatching { json.decodeFromString<TmdbConfig>(raw) }.getOrNull()
            }
            tmdbConfigCache = parsed
            tmdbConfigLoaded = true
            parsed ?: TmdbConfig()
        }
    }

    override fun setTmdbConfig(config: TmdbConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(TMDB_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save TMDB configuration")
            }
            tmdbConfigCache = config
            tmdbConfigLoaded = true
        }
    }

    override fun clearTmdbConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(TMDB_CONFIG_KEY).commit()) {
                throw IOException("Could not clear TMDB configuration")
            }
            tmdbConfigCache = null
            tmdbConfigLoaded = true
        }
    }

    override fun getUserSyncConfig(): UserSyncConfig {
        if (userSyncConfigLoaded) return userSyncConfigCache ?: UserSyncConfig()
        return synchronized(sharedPrefsLock) {
            if (userSyncConfigLoaded) return userSyncConfigCache ?: UserSyncConfig()
            val parsed = prefs().getString(USER_SYNC_CONFIG_KEY, null)?.let { raw ->
                runCatching { json.decodeFromString<UserSyncConfig>(raw) }.getOrNull()
            }
            userSyncConfigCache = parsed
            userSyncConfigLoaded = true
            parsed ?: UserSyncConfig()
        }
    }

    override fun setUserSyncConfig(config: UserSyncConfig) {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().putString(USER_SYNC_CONFIG_KEY, json.encodeToString(config)).commit()) {
                throw IOException("Could not save user sync configuration")
            }
            userSyncConfigCache = config
            userSyncConfigLoaded = true
        }
    }

    override fun clearUserSyncConfig() {
        synchronized(sharedPrefsLock) {
            if (!prefs().edit().remove(USER_SYNC_CONFIG_KEY).commit()) {
                throw IOException("Could not clear user sync configuration")
            }
            userSyncConfigCache = null
            userSyncConfigLoaded = true
        }
    }

    companion object {
        private const val PREFS_FILE = "dialbird_secrets"
        private const val SEED_RECOVERY_KEY = "custom_seed_recovery_v1"
        private const val PREFIX = "src_"
        private const val EXTRA_EPG_PREFIX = "xepg_url_"
        private const val DELETE_PREFIX = "pending_delete_"
        private const val SMB_DVR_CONFIG_KEY = "smb_dvr_config"
        private const val JELLYFIN_CONFIG_KEY = "jellyfin_config"
        private const val PLEX_CONFIG_KEY = "plex_config"
        private const val TMDB_CONFIG_KEY = "tmdb_config"
        private const val USER_SYNC_CONFIG_KEY = "user_sync_config"
        private val sharedPrefsLock = Any()
        private val prefsInitLock = Any()
        private val sharedCache = ConcurrentHashMap<String, SourceSecrets>()
        private val extraEpgCache = ConcurrentHashMap<String, String>()

        private fun isInvalidProtobuf(t: Throwable): Boolean {
            var cls: Class<*>? = t.javaClass
            while (cls != null) {
                val n = cls.name
                if (n == "com.google.crypto.tink.shaded.protobuf.InvalidProtocolBufferException" ||
                    cls.simpleName.contains("InvalidProtocolBuffer", ignoreCase = true)
                ) {
                    return true
                }
                cls = cls.superclass
            }
            return false
        }

        private fun isNonPermanentAndroidKeyStoreError(t: Throwable): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && t is android.security.KeyStoreException) {
                return t.isTransientFailure ||
                    t.requiresUserAuthentication() ||
                    t.isSystemError ||
                    (t.numericErrorCode != android.security.KeyStoreException.ERROR_KEY_CORRUPTED && t.numericErrorCode != 17)
            }
            if (t.javaClass.name == "android.security.KeyStoreException") {
                val transient = runCatching {
                    t.javaClass.getMethod("isTransientFailure").invoke(t) as? Boolean
                }.getOrNull()
                return transient ?: true
            }
            return false
        }

        fun isPermanentKeysetCorruption(error: Throwable?): Boolean {
            if (error == null) return false
            val chain = ArrayList<Throwable>(12)
            var cur: Throwable? = error
            while (cur != null && chain.size < 12 && chain.none { it === cur }) {
                chain.add(cur)
                cur = cur.cause
            }
            // Never wipe credentials on transient/ambiguous Keystore, Binder, IO, unlock, or key-lookup failures.
            if (chain.any { t ->
                    t is java.security.ProviderException ||
                        t is android.os.RemoteException ||
                        t is android.security.keystore.UserNotAuthenticatedException ||
                        t is java.security.KeyStoreException ||
                        t is java.security.UnrecoverableKeyException ||
                        (t is IOException && !isInvalidProtobuf(t)) ||
                        isNonPermanentAndroidKeyStoreError(t)
                }
            ) {
                return false
            }
            return chain.any { t ->
                t is javax.crypto.AEADBadTagException ||
                    t is android.security.keystore.KeyPermanentlyInvalidatedException ||
                    isInvalidProtobuf(t) ||
                    (t.javaClass == java.security.GeneralSecurityException::class.java &&
                        t.message.orEmpty().let { msg ->
                            msg.contains("invalid keyset", ignoreCase = true) ||
                                msg.contains("corrupted key material", ignoreCase = true) ||
                                msg.contains("cannot decrypt", ignoreCase = true) ||
                                msg.contains("decryption failed", ignoreCase = true)
                        })
            }
        }

        private const val INIT_FAILURE_COOLDOWN_MS = 5_000L

        @Volatile
        private var lastInitFailure: Exception? = null

        @Volatile
        private var lastInitFailureElapsedMs: Long = 0L

        @Volatile
        private var allSecretsHydrated: Boolean = false

        @Volatile
        private var smbConfigLoaded: Boolean = false

        @Volatile
        private var smbConfigCache: SmbDvrConfig? = null

        @Volatile
        private var jellyfinConfigLoaded: Boolean = false

        @Volatile
        private var jellyfinConfigCache: JellyfinConfig? = null

        @Volatile
        private var plexConfigLoaded: Boolean = false

        @Volatile
        private var plexConfigCache: PlexConfig? = null

        @Volatile
        private var tmdbConfigLoaded: Boolean = false

        @Volatile
        private var tmdbConfigCache: TmdbConfig? = null

        @Volatile
        private var userSyncConfigLoaded: Boolean = false

        @Volatile
        private var userSyncConfigCache: UserSyncConfig? = null

        @Volatile
        private var sharedPrefsInstance: SharedPreferences? = null

        @Volatile
        private var singletonInstance: CredentialStore? = null

        private val keystoreRecoveredFlag = java.util.concurrent.atomic.AtomicBoolean(false)

        val keystoreRecoveredFromCorruption: Boolean
            get() = keystoreRecoveredFlag.get()

        fun consumeCorruptionRecoveryFlag(): Boolean = keystoreRecoveredFlag.getAndSet(false)

        fun getInstance(context: Context): CredentialStore {
            return singletonInstance ?: synchronized(sharedPrefsLock) {
                singletonInstance ?: CredentialStore(context.applicationContext).also { singletonInstance = it }
            }
        }

        private fun keyFor(sourceId: String): String = "$PREFIX$sourceId"
        private fun extraEpgKeyFor(id: String): String = "$EXTRA_EPG_PREFIX$id"
    }
}
