package com.dialbird.app.apple

import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.ToastState
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.Strings
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import platform.Foundation.NSLocale
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUserDefaults
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier
import platform.Foundation.numberWithLongLong

/** Swift Keychain-backed key/value store bridged to KMP [AppleSecretStore]. */
interface AppleKeychainStringStore {
    fun getString(key: String): String?
    fun setString(key: String, value: String?)
    fun allKeys(): List<String>
    fun consumeCorruptionFlag(): Boolean
}

/** Optional Swift-side SMB / LAN DVR delegate for recording operations onto SMB NAS or LAN DVR Companion. */
interface AppleDvrDelegate {
    fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording
    fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    )
    fun stopRecording(recordingId: String)
    fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult
    fun resolvePlaybackUris(item: Recording): List<String>
    fun isChasePlayReady(item: Recording): Boolean
    fun testSmbConnection(config: SmbDvrConfig): SmbTestResult
}

/** Optional Swift-side LAN discovery / TLS clone bridge for iOS/iPadOS/tvOS. */
interface AppleLanBridgeDelegate {
    fun resolveLocalLanIp(): String
    fun generateQrMatrix(url: String, sizePx: Int): QrMatrix?
    fun readAssetText(assetName: String): String
    fun discoverSharingTvs(): List<DiscoveredCloneTv>
    fun probeServerCertificateFingerprint(host: String, port: Int): String
    fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String
}

/** NSUserDefaults-backed [PreferencesStore] for iOS, iPadOS, and tvOS. */
class AppleUserDefaultsPreferencesStore(
    suiteName: String? = null,
    private val keyPrefix: String = "dialbird.",
) : PreferencesStore {
    private val lock = SynchronizedObject()
    private val defaults: NSUserDefaults =
        if (!suiteName.isNullOrBlank()) {
            NSUserDefaults(suiteName = suiteName)
        } else {
            NSUserDefaults.standardUserDefaults
        }

    private fun fullKey(key: String): String = "$keyPrefix$key"

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(lock) {
        val obj = defaults.objectForKey(fullKey(key)) ?: return@synchronized defaultValue
        (obj as? NSNumber)?.boolValue ?: defaultValue
    }

    override fun getInt(key: String, defaultValue: Int): Int = synchronized(lock) {
        val obj = defaults.objectForKey(fullKey(key)) ?: return@synchronized defaultValue
        (obj as? NSNumber)?.intValue ?: defaultValue
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        val obj = defaults.objectForKey(fullKey(key)) ?: return@synchronized defaultValue
        (obj as? NSNumber)?.longLongValue ?: defaultValue
    }

    override fun getString(key: String, defaultValue: String?): String? = synchronized(lock) {
        val k = fullKey(key)
        if (defaults.objectForKey(k) == null) return@synchronized defaultValue
        defaults.stringForKey(k) ?: defaultValue
    }

    override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = synchronized(lock) {
        val raw = defaults.arrayForKey(fullKey(key)) ?: return@synchronized defaultValue
        raw.mapNotNull { it as? String }.toSet()
    }

    override fun contains(key: String): Boolean = synchronized(lock) {
        defaults.objectForKey(fullKey(key)) != null
    }

    override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean = synchronized(lock) {
        val ops = mutableListOf<() -> Unit>()
        val editor = object : PreferencesEditor {
            override fun putBoolean(key: String, value: Boolean): PreferencesEditor {
                ops.add { defaults.setBool(value, forKey = fullKey(key)) }
                return this
            }

            override fun putInt(key: String, value: Int): PreferencesEditor {
                ops.add { defaults.setInteger(value.toLong(), forKey = fullKey(key)) }
                return this
            }

            override fun putLong(key: String, value: Long): PreferencesEditor {
                ops.add { defaults.setObject(NSNumber.numberWithLongLong(value), forKey = fullKey(key)) }
                return this
            }

            override fun putString(key: String, value: String?): PreferencesEditor {
                ops.add {
                    val fk = fullKey(key)
                    if (value == null) defaults.removeObjectForKey(fk)
                    else defaults.setObject(value, forKey = fk)
                }
                return this
            }

            override fun putStringSet(key: String, value: Set<String>): PreferencesEditor {
                ops.add { defaults.setObject(value.toList(), forKey = fullKey(key)) }
                return this
            }

            override fun remove(key: String): PreferencesEditor {
                ops.add { defaults.removeObjectForKey(fullKey(key)) }
                return this
            }

            override fun clear(): PreferencesEditor {
                ops.add {
                    val existing = defaults.dictionaryRepresentation().keys.mapNotNull { it as? String }
                    for (k in existing) {
                        if (k.startsWith(keyPrefix)) defaults.removeObjectForKey(k)
                    }
                }
                return this
            }
        }
        editor.block()
        ops.forEach { it() }
        if (commit) defaults.synchronize()
        true
    }
}

/** Fail-closed Apple Keychain-backed credential store for playlist secrets, SMB DVR, and Jellyfin. */
class AppleSecretStore(
    private val keychain: AppleKeychainStringStore,
) : SourceSecretProvider, SmbDvrSecretStore, JellyfinSecretStore {
    private val lock = SynchronizedObject()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    companion object {
        private const val SOURCE_PREFIX = "src:"
        private const val EXTRA_EPG_PREFIX = "xepg:"
        private const val PENDING_DEL_PREFIX = "pdel:"
        private const val SMB_KEY = "smb_config"
        private const val JELLYFIN_KEY = "jellyfin_config"
    }

    override fun getSecrets(sourceId: String): SourceSecrets = synchronized(lock) {
        val raw = keychain.getString("$SOURCE_PREFIX$sourceId") ?: return@synchronized SourceSecrets()
        runCatching { json.decodeFromString(SourceSecrets.serializer(), raw) }.getOrDefault(SourceSecrets())
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) = synchronized(lock) {
        keychain.setString("$SOURCE_PREFIX$sourceId", json.encodeToString(SourceSecrets.serializer(), secrets))
    }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = synchronized(lock) {
        sourceIds.associateWith { id -> keychain.getString("$SOURCE_PREFIX$id") }
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) = synchronized(lock) {
        for ((id, raw) in snapshot) {
            keychain.setString("$SOURCE_PREFIX$id", raw)
        }
    }

    override fun deleteSecrets(sourceId: String) = synchronized(lock) {
        keychain.setString("$SOURCE_PREFIX$sourceId", null)
    }

    override fun allSecrets(): Map<String, SourceSecrets> = synchronized(lock) {
        val out = LinkedHashMap<String, SourceSecrets>()
        for (k in keychain.allKeys()) {
            if (!k.startsWith(SOURCE_PREFIX)) continue
            val id = k.removePrefix(SOURCE_PREFIX)
            val raw = keychain.getString(k) ?: continue
            runCatching { json.decodeFromString(SourceSecrets.serializer(), raw) }.getOrNull()?.let {
                out[id] = it
            }
        }
        out
    }

    override fun getExtraEpgUrl(id: String): String = synchronized(lock) {
        keychain.getString("$EXTRA_EPG_PREFIX$id").orEmpty()
    }

    override fun setExtraEpgUrl(id: String, url: String) = synchronized(lock) {
        keychain.setString("$EXTRA_EPG_PREFIX$id", url)
    }

    override fun deleteExtraEpgUrl(id: String) = synchronized(lock) {
        keychain.setString("$EXTRA_EPG_PREFIX$id", null)
    }

    override fun allExtraEpgUrls(): Map<String, String> = synchronized(lock) {
        val out = LinkedHashMap<String, String>()
        for (k in keychain.allKeys()) {
            if (!k.startsWith(EXTRA_EPG_PREFIX)) continue
            val raw = keychain.getString(k) ?: continue
            out[k.removePrefix(EXTRA_EPG_PREFIX)] = raw
        }
        out
    }

    override fun markPendingDeletion(id: String) = synchronized(lock) {
        keychain.setString("$PENDING_DEL_PREFIX$id", "1")
    }

    override fun pendingDeletions(): Set<String> = synchronized(lock) {
        keychain.allKeys()
            .filter { it.startsWith(PENDING_DEL_PREFIX) }
            .mapTo(HashSet()) { it.removePrefix(PENDING_DEL_PREFIX) }
    }

    override fun clearPendingDeletion(id: String) = synchronized(lock) {
        keychain.setString("$PENDING_DEL_PREFIX$id", null)
    }

    override fun getSmbDvrConfig(): SmbDvrConfig = synchronized(lock) {
        val raw = keychain.getString(SMB_KEY) ?: return@synchronized SmbDvrConfig()
        runCatching { json.decodeFromString(SmbDvrConfig.serializer(), raw) }.getOrDefault(SmbDvrConfig())
    }

    override fun setSmbDvrConfig(config: SmbDvrConfig) = synchronized(lock) {
        keychain.setString(SMB_KEY, json.encodeToString(SmbDvrConfig.serializer(), config))
    }

    override fun clearSmbDvrConfig() = synchronized(lock) {
        keychain.setString(SMB_KEY, null)
    }

    override fun getJellyfinConfig(): JellyfinConfig = synchronized(lock) {
        val raw = keychain.getString(JELLYFIN_KEY) ?: return@synchronized JellyfinConfig()
        runCatching { json.decodeFromString(JellyfinConfig.serializer(), raw) }.getOrDefault(JellyfinConfig())
    }

    override fun setJellyfinConfig(config: JellyfinConfig) = synchronized(lock) {
        keychain.setString(JELLYFIN_KEY, json.encodeToString(JellyfinConfig.serializer(), config))
    }

    override fun clearJellyfinConfig() = synchronized(lock) {
        keychain.setString(JELLYFIN_KEY, null)
    }
}

class AppleLocaleHost(
    private val prefs: PreferencesStore,
    private val onLocaleChanged: (String) -> Unit = {},
) : LocaleHost {
    override fun readStoredLanguageTag(): String = prefs.getString("app_language_tag", "").orEmpty()

    override fun writeStoredLanguageTag(normalizedTag: String) {
        prefs.edit { putString("app_language_tag", normalizedTag) }
    }

    override fun normalizeLanguageTag(tag: String): String =
        tag.trim().replace('_', '-')

    override fun activeLocaleTag(): String =
        readStoredLanguageTag().ifBlank { NSLocale.currentLocale.localeIdentifier.replace('_', '-') }

    override fun applyApplicationLocale(normalizedTag: String) {
        onLocaleChanged(normalizedTag)
    }

    override fun systemTimeZone(): TimeZone = TimeZone.currentSystemDefault()
}

class AppleDvrPlatform(
    private val prefs: PreferencesStore,
    private val delegate: AppleDvrDelegate? = null,
    private val dbProvider: () -> DialbirdDatabase? = { null },
    private val smbSecretStore: SmbDvrSecretStore? = null,
) : DvrPlatform {
    override fun putDvrPadding(pre: Int, post: Int) {
        prefs.edit {
            putInt("dvr_pre_padding_min", pre)
            putInt("dvr_post_padding_min", post)
        }
    }

    override fun putCommercialSkipMode(mode: com.dialbird.app.data.config.CommercialSkipMode) {
        prefs.edit { putString("commercial_skip_mode", mode.name) }
    }

    override fun putCommercialJumpSec(sec: Int) {
        prefs.edit { putInt("commercial_jump_sec", sec) }
    }

    override suspend fun scheduleRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
    ): Recording = withContext(Dispatchers.IO) {
        val now = Clock.System.now().toEpochMilliseconds()
        val effectiveStart = (item.startMs - prePaddingMinutes * 60_000L).coerceAtLeast(now)
        val effectiveEnd = maxOf(item.endMs + postPaddingMinutes * 60_000L, effectiveStart + 60_000L)
        val normalized = item.copy(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            status = Recording.SCHEDULED,
        )
        val scheduled = delegate?.scheduleRecording(normalized, prePaddingMinutes, postPaddingMinutes) ?: normalized
        dbProvider()?.recordingDao()?.upsert(scheduled)
        scheduled
    }

    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {
        withContext(Dispatchers.IO) {
            val dao = dbProvider()?.recordingDao()
            for (trim in trims) {
                dao?.deleteIdle(trim.recordingId)
            }
            val now = Clock.System.now().toEpochMilliseconds()
            val effectiveStart = (item.startMs - prePaddingMinutes * 60_000L).coerceAtLeast(now)
            val effectiveEnd = maxOf(item.endMs + postPaddingMinutes * 60_000L, effectiveStart + 60_000L)
            val normalized = item.copy(
                startMs = effectiveStart,
                endMs = effectiveEnd,
                prePaddingMinutes = prePaddingMinutes,
                postPaddingMinutes = postPaddingMinutes,
                status = Recording.SCHEDULED,
            )
            delegate?.scheduleAutoDvrRecording(normalized, prePaddingMinutes, postPaddingMinutes, trims)
            dao?.upsert(normalized)
        }
    }

    override fun stopRecordingService(recordingId: String) {
        delegate?.stopRecording(recordingId)
    }

    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
        withContext(Dispatchers.IO) {
            val res = if (delegate != null) {
                delegate.removeRecording(item, forceRemoveRowOnly)
            } else {
                val smbRel = item.smbRelativePath?.takeIf { it.isNotBlank() }
                if (smbRel != null && !forceRemoveRowOnly) {
                    val cfg = smbSecretStore?.getSmbDvrConfig()
                    if (cfg == null || !cfg.isConfigured) {
                        RecordingRemoveResult.StorageDeleteFailed(
                            storage = "NAS",
                            reason = "SMB NAS storage is not configured.",
                        )
                    } else {
                        val currentTarget = SmbRecordingStorage.computeTargetId(cfg)
                        if (!item.smbTargetId.isNullOrBlank() && item.smbTargetId != currentTarget) {
                            RecordingRemoveResult.NasTargetMismatch
                        } else {
                            when (val delRes = SmbRecordingStorage.deleteRecordingResult(cfg, smbRel)) {
                                is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                                    runCatching { SmbSharedDvrIndex.removeRecording(cfg, item.id) }
                                    RecordingRemoveResult.Removed
                                }
                                is SmbDeleteResult.Failed -> RecordingRemoveResult.StorageDeleteFailed(
                                    storage = "NAS",
                                    reason = delRes.reason,
                                )
                            }
                        }
                    }
                } else {
                    RecordingRemoveResult.Removed
                }
            }
            if (res is RecordingRemoveResult.Removed) {
                val dao = dbProvider()?.recordingDao()
                if (item.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                    dao?.deleteSharedIndexCacheRow(item.id)
                } else {
                    dao?.deleteIdle(item.id)
                }
            }
            res
        }

    override fun clearSafTreeUri() {
        prefs.edit { remove("apple_dvr_tree_uri") }
    }

    override fun readConfiguredSafTreeUri(): String? = prefs.getString("apple_dvr_tree_uri")

    override fun isSafTreeWritable(treeUri: String): Boolean = treeUri.isNotBlank()

    override fun persistSafTreeUri(treeUri: String): Boolean {
        saveSafTreeUri(treeUri)
        return true
    }

    override fun saveSafTreeUri(treeUri: String) {
        prefs.edit { putString("apple_dvr_tree_uri", treeUri) }
    }

    override fun describeConfiguredTree(): String? = readConfiguredSafTreeUri()

    override fun resolvePlaybackUris(item: Recording): List<String> =
        delegate?.resolvePlaybackUris(item) ?: emptyList()

    override fun isChasePlayReady(item: Recording): Boolean =
        delegate?.isChasePlayReady(item) ?: false

    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult =
        delegate?.testSmbConnection(config) ?: SmbRecordingStorage().testConnection(config)

    override fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> {
        val raw = prefs.getStringSet("pending_nas_manifest_removals", emptySet())
        return raw.mapNotNull { PendingNasManifestRemoval.decode(it) }
    }

    override fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        val cur = prefs.getStringSet("pending_nas_manifest_removals", emptySet()).toMutableSet()
        if (cur.remove(entry.encode())) {
            prefs.edit { putStringSet("pending_nas_manifest_removals", cur) }
        }
    }
}

class AppleJellyfinPlatform(
    private val storePlatform: StorePlatformHost,
    private val deviceModelName: String,
    private val onClearArtworkCache: () -> Unit = {},
) : JellyfinPlatform {
    override fun shutdownJellyfinImageLoader() = onClearArtworkCache()
    override fun clearJellyfinArtworkAuth() = IptvHttpClient.clearJellyfinArtworkAuth()
    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) =
        IptvHttpClient.setJellyfinArtworkAuth(origin.toString(), authHeader)
    override fun deviceModel(): String? = deviceModelName.trim().ifBlank { NSProcessInfo.processInfo.hostName }
    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()
}

class AppleLanPlatform(
    private val localeHost: LocaleHost,
    private val bridge: AppleLanBridgeDelegate? = null,
) : LanPlatform {
    override fun resolveLocalLanIp(): String = bridge?.resolveLocalLanIp().orEmpty().ifBlank { "127.0.0.1" }
    override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = bridge?.generateQrMatrix(url, sizePx)
    override fun readAssetText(assetName: String): String = bridge?.readAssetText(assetName).orEmpty()
    override fun storedLanguageTag(): String = localeHost.readStoredLanguageTag()
    override fun activeLocaleTag(): String = localeHost.activeLocaleTag()
    override fun discoverSharingTvs(): List<DiscoveredCloneTv> = bridge?.discoverSharingTvs().orEmpty()
    override fun probeServerCertificateFingerprint(host: String, port: Int): String =
        bridge?.probeServerCertificateFingerprint(host, port).orEmpty()
    override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String =
        bridge?.pullBackupJson(host, port, pin, expectedFingerprintPrefix).orEmpty()
}

class AppleStorePlatformHost(
    private val prefs: PreferencesStore,
    private val isTvDeviceFlag: Boolean,
    private val appVersion: String,
    private val supportsPip: Boolean,
    private val keychain: AppleKeychainStringStore? = null,
    private val sportsBundleJsonLoader: () -> String? = { null },
    private val onLocalPlaybackActive: (Boolean) -> Unit = {},
) : StorePlatformHost {
    override fun isTvDevice(): Boolean = isTvDeviceFlag
    override fun supportsHandheldPip(): Boolean = supportsPip && !isTvDeviceFlag
    override fun appVersionName(): String = appVersion
    override fun consumeCredentialStoreCorruptionRecoveryFlag(): Boolean = keychain?.consumeCorruptionFlag() ?: false
    override fun savedStateGetString(key: String): String? = prefs.getString("saved_state_$key")
    override fun savedStateSetString(key: String, value: String?) {
        prefs.edit {
            if (value == null) remove("saved_state_$key")
            else putString("saved_state_$key", value)
        }
    }
    override fun savedStateGetStringList(key: String): List<String>? {
        val raw = prefs.getString("saved_state_list_$key") ?: return null
        return raw.split('\u0001').filter { it.isNotEmpty() }
    }
    override fun savedStateSetStringList(key: String, value: List<String>?) {
        prefs.edit {
            if (value == null) remove("saved_state_list_$key")
            else putString("saved_state_list_$key", value.joinToString("\u0001"))
        }
    }
    override fun onLocalPlaybackActiveChanged(active: Boolean) = onLocalPlaybackActive(active)
    override fun loadSportsConfigBundle(): com.dialbird.app.sports.SportsConfigBundle =
        createSportsConfigLoader(prefs).loadBundledConfig()

    override fun createSportsConfigLoader(prefs: PreferencesStore): com.dialbird.app.sports.SportsConfigLoader =
        com.dialbird.app.sports.SportsConfigLoader(
            rawConfigProvider = sportsBundleJsonLoader,
            prefs = prefs,
        )
}

/**
 * Single SKIE-friendly composition root for the unified Apple Multiplatform SwiftUI app (iOS, iPadOS, tvOS).
 */
class DialbirdAppleContainer(
    dbPath: String,
    playbackEngine: PlaybackEngine,
    isTvDevice: Boolean,
    appVersion: String,
    supportsPip: Boolean,
    deviceModelName: String,
    keychainStore: AppleKeychainStringStore? = null,
    dvrDelegate: AppleDvrDelegate? = null,
    lanBridgeDelegate: AppleLanBridgeDelegate? = null,
    preferencesSuiteName: String? = null,
    strings: Strings = KeyTokenStrings,
    sportsBundleJsonLoader: () -> String? = { null },
    onLocaleChanged: (String) -> Unit = {},
    onClearJellyfinArtworkCache: () -> Unit = {},
    onLocalPlaybackActive: (Boolean) -> Unit = {},
) {
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val prefs: PreferencesStore = AppleUserDefaultsPreferencesStore(suiteName = preferencesSuiteName)
    val secretStore: SourceSecretProvider =
        if (keychainStore != null) AppleSecretStore(keychainStore) else com.dialbird.app.vm.core.InMemorySecretStore()
    val db: DialbirdDatabase = DialbirdDatabase.buildAppleDatabase(dbPath = dbPath)
    val localeHost: LocaleHost = AppleLocaleHost(prefs = prefs, onLocaleChanged = onLocaleChanged)
    val storePlatform: StorePlatformHost = AppleStorePlatformHost(
        prefs = prefs,
        isTvDeviceFlag = isTvDevice,
        appVersion = appVersion,
        supportsPip = supportsPip,
        keychain = keychainStore,
        sportsBundleJsonLoader = sportsBundleJsonLoader,
        onLocalPlaybackActive = onLocalPlaybackActive,
    )
    val store: DialbirdStore = DialbirdStore(
        parentScope = scope,
        prefs = prefs,
        secretStore = secretStore,
        smbSecretStore = (secretStore as? SmbDvrSecretStore) ?: com.dialbird.app.vm.core.InMemorySecretStore(),
        jellyfinSecretStore = (secretStore as? JellyfinSecretStore) ?: com.dialbird.app.vm.core.InMemorySecretStore(),
        dbProvider = { db },
        playbackEngine = playbackEngine,
        storePlatform = storePlatform,
        localeHost = localeHost,
        dvrPlatform = AppleDvrPlatform(
            prefs = prefs,
            delegate = dvrDelegate,
            dbProvider = { db },
            smbSecretStore = (secretStore as? SmbDvrSecretStore) ?: com.dialbird.app.vm.core.InMemorySecretStore(),
        ),
        jellyfinPlatform = AppleJellyfinPlatform(
            storePlatform = storePlatform,
            deviceModelName = deviceModelName,
            onClearArtworkCache = onClearJellyfinArtworkCache,
        ),
        lanPlatform = AppleLanPlatform(localeHost = localeHost, bridge = lanBridgeDelegate),
        strings = strings,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = Dispatchers.Main.immediate,
    )

    val uiState: StateFlow<MainUiState> get() = store.uiState
    val toastState: StateFlow<ToastState?> get() = store.toastState
    val syncStatusText: StateFlow<String> get() = store.syncStatusText

    fun onForeground() = store.onForegroundStart()
    fun onBackground(keepLiveAudioAlive: Boolean = false) = store.onBackgroundStop(keepLiveAudioAlive = keepLiveAudioAlive)

    fun dispose() {
        store.onCleared()
        scope.cancel()
        runCatching { db.close() }
    }
}
