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
        val deletedPrefs = runCatching { appCtx.deleteSharedPreferences(PREFS_FILE) }.getOrDefault(false)
        if (!deletedPrefs) {
            throw IOException("Refusing to delete AndroidKeyStore master key because $PREFS_FILE could not be deleted")
        }
        // Only delete Dialbird's dedicated MasterKey alias — never delete MasterKey.DEFAULT_MASTER_KEY_ALIAS
        // which may be shared by other EncryptedSharedPreferences stores in the process.
        runCatching {
            val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(DIALBIRD_MASTER_KEY_ALIAS)) {
                store.deleteEntry(DIALBIRD_MASTER_KEY_ALIAS)
            }
        }
        keystoreRecoveredFlag.set(true)
        missingAliasCountedThisProcess.set(false)
        runCatching {
            startupPrefs.edit()
                .remove(KEY_ACTIVE_MASTER_ALIAS)
                .putInt(KEY_MISSING_ALIAS_LAUNCHES, 0)
                .apply()
        }
        return createEncryptedPrefs(forceDedicatedAlias = true)
    }

    private fun vaultFilesExist(): Boolean {
        val prefsDir = java.io.File(appCtx.applicationInfo.dataDir, "shared_prefs")
        return java.io.File(prefsDir, "$PREFS_FILE.xml").exists() ||
            java.io.File(prefsDir, "$PREFS_FILE.xml.bak").exists()
    }

    private fun recordMissingAliasLaunchAndThrow(detail: String): Nothing {
        val launches = if (missingAliasCountedThisProcess.compareAndSet(false, true)) {
            val next = startupPrefs.getInt(KEY_MISSING_ALIAS_LAUNCHES, 0) + 1
            runCatching { startupPrefs.edit().putInt(KEY_MISSING_ALIAS_LAUNCHES, next).apply() }
            next
        } else {
            startupPrefs.getInt(KEY_MISSING_ALIAS_LAUNCHES, 1)
        }
        if (launches >= MAX_MISSING_ALIAS_LAUNCHES) {
            throw java.security.GeneralSecurityException(
                "Corrupted key material: $detail after $launches launches",
            )
        }
        throw IOException("$detail (launch $launches/$MAX_MISSING_ALIAS_LAUNCHES)")
    }

    private fun resolveMasterKeyAlias(forceDedicatedAlias: Boolean): String {
        if (forceDedicatedAlias) return DIALBIRD_MASTER_KEY_ALIAS
        val hasVault = vaultFilesExist()
        val savedAlias = runCatching { startupPrefs.getString(KEY_ACTIVE_MASTER_ALIAS, null) }
            .getOrNull()
            ?.takeIf { it == DIALBIRD_MASTER_KEY_ALIAS || it == MasterKey.DEFAULT_MASTER_KEY_ALIAS }
        val store = runCatching {
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        }.getOrNull()
        if (store == null) {
            // M49: Never mint a new dedicated key while a vault exists and KeyStore cannot be queried.
            if (hasVault) throw IOException("AndroidKeyStore unavailable while credential vault exists")
            return savedAlias ?: DIALBIRD_MASTER_KEY_ALIAS
        }
        val hasDedicated = runCatching { store.containsAlias(DIALBIRD_MASTER_KEY_ALIAS) }.getOrNull()
        val hasDefault = runCatching { store.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS) }.getOrNull()
        if (hasDedicated == null || hasDefault == null) {
            if (hasVault) throw IOException("AndroidKeyStore alias lookup failed while credential vault exists")
            return savedAlias ?: DIALBIRD_MASTER_KEY_ALIAS
        }
        if (savedAlias != null) {
            if (savedAlias == DIALBIRD_MASTER_KEY_ALIAS && hasDedicated) return DIALBIRD_MASTER_KEY_ALIAS
            if (savedAlias == MasterKey.DEFAULT_MASTER_KEY_ALIAS && hasDefault) return MasterKey.DEFAULT_MASTER_KEY_ALIAS
            if (!hasVault) return savedAlias
            recordMissingAliasLaunchAndThrow("Persisted credential master key alias missing")
        }
        if (hasDedicated) return DIALBIRD_MASTER_KEY_ALIAS
        if (hasVault) {
            if (hasDefault) return MasterKey.DEFAULT_MASTER_KEY_ALIAS
            // M49: Both aliases absent while vault files (.xml or .xml.bak) exist — refuse to mint a new key
            // until missing across MAX_MISSING_ALIAS_LAUNCHES consecutive launches.
            recordMissingAliasLaunchAndThrow("Credential master key alias missing while vault exists")
        }
        return DIALBIRD_MASTER_KEY_ALIAS
    }

    private fun createEncryptedPrefs(forceDedicatedAlias: Boolean = false): SharedPreferences {
        val alias = resolveMasterKeyAlias(forceDedicatedAlias)
        val masterKey = MasterKey.Builder(appCtx, alias)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        val created = EncryptedSharedPreferences.create(
            appCtx,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        missingAliasCountedThisProcess.set(false)
        runCatching {
            startupPrefs.edit()
                .putString(KEY_ACTIVE_MASTER_ALIAS, alias)
                .putInt(KEY_MISSING_ALIAS_LAUNCHES, 0)
                .apply()
        }
        return created
    }

    private fun ensureSeedRecoveryComplete() {
        if (startupPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)) {
            throw IOException("Source credentials are unavailable until custom seed recovery completes")
        }
    }

    override fun getSecrets(sourceId: String): SourceSecrets {
        ensureSeedRecoveryComplete()
        sharedCache[sourceId]?.let { return it }
        if (allSecretsHydrated) return SourceSecrets()
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            ensureSeedRecoveryComplete()
            sharedCache[sourceId]?.let { return it }
            if (allSecretsHydrated) return SourceSecrets()
            val raw = storage.getString(keyFor(sourceId), null) ?: return SourceSecrets()
            runCatching {
                json.decodeFromString<SourceSecrets>(raw).also { sharedCache[sourceId] = it }
            }.getOrNull() ?: SourceSecrets()
        }
    }

    override fun readSeedRecovery(): String? {
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            storage.getString(SEED_RECOVERY_KEY, null)
        }
    }

    override fun writeSeedRecovery(value: String?) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            val editor = storage.edit()
            if (value == null) editor.remove(SEED_RECOVERY_KEY) else editor.putString(SEED_RECOVERY_KEY, value)
            if (!editor.commit()) throw IOException("Could not persist custom seed recovery")
        }
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        setSecretsBatch(mapOf(sourceId to secrets))
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        val storage = prefs()
        synchronized(sharedPrefsLock) {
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

    override fun markPendingDeletion(id: String) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().putBoolean(DELETE_PREFIX + id, true).commit()) throw IOException("Could not stage source removal")
        }
    }

    override fun pendingDeletions(): Set<String> {
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            storage.all.keys.filter { it.startsWith(DELETE_PREFIX) }.map { it.removePrefix(DELETE_PREFIX) }.toSet()
        }
    }

    override fun clearPendingDeletion(id: String) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().remove(DELETE_PREFIX + id).commit()) throw IOException("Could not finish source removal")
        }
    }

    override fun deleteSecrets(sourceId: String) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().remove(keyFor(sourceId)).remove(DELETE_PREFIX + sourceId).commit()) {
                throw IOException("Could not remove source credentials")
            }
            sharedCache.remove(sourceId)
        }
    }

    private fun ensureAllHydratedLocked(storage: SharedPreferences) {
        if (allSecretsHydrated) return
        val rawAll = storage.all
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

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> {
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            val out = LinkedHashMap<String, String?>(sourceIds.size)
            for (id in sourceIds) {
                val k = keyFor(id)
                out[id] = if (storage.contains(k)) storage.getString(k, null) else null
            }
            out
        }
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        val storage = prefs()
        synchronized(sharedPrefsLock) {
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

    override fun allSecrets(): Map<String, SourceSecrets> {
        ensureSeedRecoveryComplete()
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            ensureSeedRecoveryComplete()
            ensureAllHydratedLocked(storage)
            LinkedHashMap(sharedCache)
        }
    }

    override fun getExtraEpgUrl(id: String): String {
        ensureSeedRecoveryComplete()
        extraEpgCache[id]?.let { return it }
        if (allSecretsHydrated) return ""
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            ensureSeedRecoveryComplete()
            extraEpgCache[id]?.let { return it }
            if (allSecretsHydrated) return ""
            val raw = storage.getString(extraEpgKeyFor(id), null)?.trim().orEmpty()
            if (raw.isNotEmpty()) extraEpgCache[id] = raw
            raw
        }
    }

    override fun setExtraEpgUrl(id: String, url: String) {
        setExtraEpgUrlsBatch(mapOf(id to url))
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            val editor = storage.edit()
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
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().remove(extraEpgKeyFor(id)).commit()) {
                throw IOException("Could not remove extra EPG credentials")
            }
            extraEpgCache.remove(id)
        }
    }

    override fun allExtraEpgUrls(): Map<String, String> {
        ensureSeedRecoveryComplete()
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            ensureSeedRecoveryComplete()
            ensureAllHydratedLocked(storage)
            LinkedHashMap(extraEpgCache)
        }
    }

    private inline fun <reified T> readJsonConfig(
        prefKey: String,
        isLoaded: () -> Boolean,
        getCached: () -> T?,
        setCached: (T?) -> Unit,
        defaultValue: () -> T,
    ): T {
        ensureSeedRecoveryComplete()
        if (isLoaded()) return getCached() ?: defaultValue()
        val storage = prefs()
        return synchronized(sharedPrefsLock) {
            ensureSeedRecoveryComplete()
            if (isLoaded()) return getCached() ?: defaultValue()
            val parsed = storage.getString(prefKey, null)?.let { raw ->
                runCatching { json.decodeFromString<T>(raw) }.getOrNull()
            }
            setCached(parsed)
            parsed ?: defaultValue()
        }
    }

    private inline fun <reified T> writeJsonConfig(
        prefKey: String,
        label: String,
        config: T,
        setCached: (T) -> Unit,
    ) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().putString(prefKey, json.encodeToString(config)).commit()) {
                throw IOException("Could not save $label")
            }
            setCached(config)
        }
    }

    private inline fun clearJsonConfig(
        prefKey: String,
        label: String,
        clearCached: () -> Unit,
    ) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().remove(prefKey).commit()) {
                throw IOException("Could not clear $label")
            }
            clearCached()
        }
    }

    override fun getSmbDvrConfig(): SmbDvrConfig = readJsonConfig(
        prefKey = SMB_DVR_CONFIG_KEY,
        isLoaded = { smbConfigLoaded },
        getCached = { smbConfigCache },
        setCached = { smbConfigCache = it; smbConfigLoaded = true },
        defaultValue = { SmbDvrConfig() },
    )

    override fun setSmbDvrConfig(config: SmbDvrConfig) = writeJsonConfig(
        prefKey = SMB_DVR_CONFIG_KEY,
        label = "SMB DVR configuration",
        config = config,
        setCached = { smbConfigCache = it; smbConfigLoaded = true },
    )

    override fun clearSmbDvrConfig() = clearJsonConfig(
        prefKey = SMB_DVR_CONFIG_KEY,
        label = "SMB DVR configuration",
        clearCached = { smbConfigCache = null; smbConfigLoaded = true },
    )

    override fun getJellyfinConfig(): JellyfinConfig = readJsonConfig(
        prefKey = JELLYFIN_CONFIG_KEY,
        isLoaded = { jellyfinConfigLoaded },
        getCached = { jellyfinConfigCache },
        setCached = { jellyfinConfigCache = it; jellyfinConfigLoaded = true },
        defaultValue = { JellyfinConfig() },
    )

    override fun setJellyfinConfig(config: JellyfinConfig) = writeJsonConfig(
        prefKey = JELLYFIN_CONFIG_KEY,
        label = "Jellyfin configuration",
        config = config,
        setCached = { jellyfinConfigCache = it; jellyfinConfigLoaded = true },
    )

    override fun clearJellyfinConfig() = clearJsonConfig(
        prefKey = JELLYFIN_CONFIG_KEY,
        label = "Jellyfin configuration",
        clearCached = { jellyfinConfigCache = null; jellyfinConfigLoaded = true },
    )

    override fun getPlexConfig(): PlexConfig = readJsonConfig(
        prefKey = PLEX_CONFIG_KEY,
        isLoaded = { plexConfigLoaded },
        getCached = { plexConfigCache },
        setCached = { plexConfigCache = it; plexConfigLoaded = true },
        defaultValue = { PlexConfig() },
    )

    override fun setPlexConfig(config: PlexConfig) = writeJsonConfig(
        prefKey = PLEX_CONFIG_KEY,
        label = "Plex configuration",
        config = config,
        setCached = { plexConfigCache = it; plexConfigLoaded = true },
    )

    override fun clearPlexConfig() = clearJsonConfig(
        prefKey = PLEX_CONFIG_KEY,
        label = "Plex configuration",
        clearCached = { plexConfigCache = null; plexConfigLoaded = true },
    )

    override fun getTmdbConfig(): TmdbConfig = readJsonConfig(
        prefKey = TMDB_CONFIG_KEY,
        isLoaded = { tmdbConfigLoaded },
        getCached = { tmdbConfigCache },
        setCached = { tmdbConfigCache = it; tmdbConfigLoaded = true },
        defaultValue = { TmdbConfig() },
    )

    override fun setTmdbConfig(config: TmdbConfig) = writeJsonConfig(
        prefKey = TMDB_CONFIG_KEY,
        label = "TMDB configuration",
        config = config,
        setCached = { tmdbConfigCache = it; tmdbConfigLoaded = true },
    )

    override fun clearTmdbConfig() = clearJsonConfig(
        prefKey = TMDB_CONFIG_KEY,
        label = "TMDB configuration",
        clearCached = { tmdbConfigCache = null; tmdbConfigLoaded = true },
    )

    override fun readBackupExtensions(): String? {
        val storage = prefs()
        return synchronized(sharedPrefsLock) { storage.getString("backup_extensions_v9", null) }
    }

    override fun writeBackupExtensions(value: String?) {
        val storage = prefs()
        synchronized(sharedPrefsLock) {
            if (!storage.edit().putString("backup_extensions_v9", value).commit()) {
                throw IOException("Could not persist backup extensions")
            }
        }
    }

    override fun getUserSyncConfig(): UserSyncConfig = readJsonConfig(
        prefKey = USER_SYNC_CONFIG_KEY,
        isLoaded = { userSyncConfigLoaded },
        getCached = { userSyncConfigCache },
        setCached = { userSyncConfigCache = it; userSyncConfigLoaded = true },
        defaultValue = { UserSyncConfig() },
    )

    override fun setUserSyncConfig(config: UserSyncConfig) = writeJsonConfig(
        prefKey = USER_SYNC_CONFIG_KEY,
        label = "user sync configuration",
        config = config,
        setCached = { userSyncConfigCache = it; userSyncConfigLoaded = true },
    )

    override fun clearUserSyncConfig() = clearJsonConfig(
        prefKey = USER_SYNC_CONFIG_KEY,
        label = "user sync configuration",
        clearCached = { userSyncConfigCache = null; userSyncConfigLoaded = true },
    )

    companion object {
        private const val PREFS_FILE = "dialbird_secrets"
        private const val DIALBIRD_MASTER_KEY_ALIAS = "dialbird_secrets_master_key_v1"
        /** AOSP `android.security.KeyStoreException` code 17 (`ERROR_KEY_PERMANENTLY_INVALIDATED` / key invalidated). */
        private const val ANDROID_KEYSTORE_ERROR_KEY_PERMANENTLY_INVALIDATED = 17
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
                    (t.numericErrorCode != android.security.KeyStoreException.ERROR_KEY_CORRUPTED &&
                        t.numericErrorCode != ANDROID_KEYSTORE_ERROR_KEY_PERMANENTLY_INVALIDATED)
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
        private const val KEY_ACTIVE_MASTER_ALIAS = "dialbird_credential_master_alias"
        private const val KEY_MISSING_ALIAS_LAUNCHES = "dialbird_credential_missing_alias_launches"
        private const val MAX_MISSING_ALIAS_LAUNCHES = 3
        private val missingAliasCountedThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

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
