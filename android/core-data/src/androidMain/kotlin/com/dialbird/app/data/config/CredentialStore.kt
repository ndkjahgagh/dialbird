package com.dialbird.app.data.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware/Keystore-backed credential store for Xtream credentials, HTTP auth headers,
 * and playlist URLs. Writes become visible to callers only after durable persistence.
 */
class CredentialStore(context: Context) :
    KeyValueSecretStore(
        schema = SecretKeySchema.ANDROID,
        cache = sharedCache,
        trimExtraEpgUrls = true,
        failOnCheckedReadError = false,
    ),
    CustomSeedRecoveryStore {
    private val appCtx = context.applicationContext
    private val startupPrefs by lazy { appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE) }

    private fun isMainThread(): Boolean =
        runCatching { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }.getOrDefault(false)

    private fun elapsedRealtimeMs(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis())

    private fun prefs(): SharedPreferences {
        sharedPrefsInstance?.let { return it }
        val cachedErr = synchronized(prefsInitLock) {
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
                createEncryptedPrefs().also {
                    sharedPrefsInstance = it
                    lastInitFailure = null
                    lastInitFailureElapsedMs = 0L
                }
            } catch (e: Exception) {
                firstErr = e
                null
            }
        }
        if (firstAttempt != null) return firstAttempt

        val err1 = firstErr!!
        // P2-CFG-01: Never sleep, retry, or run Keystore corruption recovery on the main thread,
        // and never poison lastInitFailure so off-main callers can immediately retry/recover.
        if (isMainThread()) {
            throw err1
        }

        // Retry once off Main outside all locks in case Keystore was momentarily contended on cold boot.
        try {
            Thread.sleep(100L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        sharedPrefsInstance?.let { return it }

        var secondErr: Exception? = null
        val retryAttempt = synchronized(prefsInitLock) {
            sharedPrefsInstance?.let { return@synchronized it }
            try {
                createEncryptedPrefs().also {
                    sharedPrefsInstance = it
                    lastInitFailure = null
                    lastInitFailureElapsedMs = 0L
                }
            } catch (e: Exception) {
                secondErr = e
                null
            }
        }
        if (retryAttempt != null) return retryAttempt

        val err2 = secondErr!!
        // Strict lock order (sharedPrefsLock -> prefsInitLock) matches withStorageLock -> storageLocked -> prefs()
        // while serializing corruption recovery against concurrent cold-start createEncryptedPrefs() calls.
        return synchronized(sharedPrefsLock) {
            synchronized(prefsInitLock) {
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
    }

    private fun recoverCorruptedEncryptedPrefsLocked(): SharedPreferences {
        // Confirmed permanent keyset/tag corruption across two attempts: clear damaged store and recreate cleanly
        // instead of crash-looping on every launch (user will be prompted to re-enter credentials).
        sharedCache.clearAll()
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

    override fun beforeRead() {
        if (startupPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)) {
            throw IOException("Source credentials are unavailable until custom seed recovery completes")
        }
    }

    override fun ensureStorageReady() {
        prefs()
    }

    override fun <T> withStorageLock(block: () -> T): T = synchronized(sharedPrefsLock) { block() }

    private fun storageLocked(): SharedPreferences = sharedPrefsInstance ?: prefs()

    override fun readRawLocked(key: String): String? = storageLocked().getString(key, null)

    override fun containsRawKeyLocked(key: String): Boolean = storageLocked().contains(key)

    override fun writeRawLocked(key: String, value: String?, errorLabel: String) {
        val editor = storageLocked().edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        if (!editor.commit()) throw IOException("Could not $errorLabel")
    }

    override fun writeBatchRawLocked(updates: Map<String, String?>, errorLabel: String) {
        val editor = storageLocked().edit()
        for ((k, v) in updates) {
            if (v == null) editor.remove(k) else editor.putString(k, v)
        }
        if (!editor.commit()) throw IOException("Could not $errorLabel")
    }

    override fun allKeysLocked(): Set<String> = storageLocked().all.keys

    override fun allStringEntriesLocked(): Map<String, String> {
        val rawAll = storageLocked().all
        val out = LinkedHashMap<String, String>(rawAll.size)
        for ((k, v) in rawAll) {
            if (v is String) out[k] = v
        }
        return out
    }

    override fun markPendingDeletionRawLocked(key: String) {
        if (!storageLocked().edit().putBoolean(key, true).commit()) {
            throw IOException("Could not stage source removal")
        }
    }

    override fun removeSourceAndPendingRawLocked(sourceKey: String, pendingKey: String) {
        if (!storageLocked().edit().remove(sourceKey).remove(pendingKey).commit()) {
            throw IOException("Could not remove source credentials")
        }
    }

    override fun readSeedRecovery(): String? {
        ensureStorageReady()
        return withStorageLock { readRawLocked(SEED_RECOVERY_KEY) }
    }

    override fun writeSeedRecovery(value: String?) {
        ensureStorageReady()
        withStorageLock { writeRawLocked(SEED_RECOVERY_KEY, value, "persist custom seed recovery") }
    }

    companion object {
        private const val PREFS_FILE = "dialbird_secrets"
        private const val DIALBIRD_MASTER_KEY_ALIAS = "dialbird_secrets_master_key_v1"
        /** AOSP `android.security.KeyStoreException` code 17 (`ERROR_KEY_PERMANENTLY_INVALIDATED` / key invalidated). */
        private const val ANDROID_KEYSTORE_ERROR_KEY_PERMANENTLY_INVALIDATED = 17
        private const val SEED_RECOVERY_KEY = "custom_seed_recovery_v1"
        private val sharedPrefsLock = Any()
        private val prefsInitLock = Any()
        private val sharedCache = SecretStoreCache()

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
        private val missingAliasCountedThisProcess = AtomicBoolean(false)

        @Volatile
        private var lastInitFailure: Exception? = null

        @Volatile
        private var lastInitFailureElapsedMs: Long = 0L

        @Volatile
        private var sharedPrefsInstance: SharedPreferences? = null

        @Volatile
        private var singletonInstance: CredentialStore? = null

        private val keystoreRecoveredFlag = AtomicBoolean(false)

        val keystoreRecoveredFromCorruption: Boolean
            get() = keystoreRecoveredFlag.get()

        fun consumeCorruptionRecoveryFlag(): Boolean = keystoreRecoveredFlag.getAndSet(false)

        fun getInstance(context: Context): CredentialStore {
            return singletonInstance ?: synchronized(sharedPrefsLock) {
                singletonInstance ?: CredentialStore(context.applicationContext).also { singletonInstance = it }
            }
        }
    }
}
