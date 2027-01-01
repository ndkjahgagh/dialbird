package com.dialbird.app.apple

import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PersonalizationHealthState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.KeyValueSecretStore
import com.dialbird.app.data.config.RawSecretRead
import com.dialbird.app.data.config.SecretKeySchema
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalControlsMessageResolver
import com.dialbird.app.data.config.DefaultParentalMessageResolver
import com.dialbird.app.data.config.CloneClientErrorCode
import com.dialbird.app.data.config.CloneClientException
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.SavedTrackDescriptor
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.ToastState
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.app.vm.ProviderHealth
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.dvrScheduleFailureForCode
import com.dialbird.app.vm.core.HostConnectivityGate
import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import com.dialbird.app.vm.core.PickedLocalMediaRef
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmAtomicBoolean
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.platformOsBootCount
import com.dialbird.app.vm.core.platformOsElapsedRealtimeMs
import com.dialbird.app.vm.plex.CheckedPlexSecretStore
import com.dialbird.app.vm.plex.PlexCredentialReadResult
import com.dialbird.app.vm.plex.PlexCredentialReadStatus
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeRegular
import platform.Foundation.NSLocale
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier
import platform.Foundation.numberWithLongLong
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

/** Only an error-free null means that the item is absent. Never print a credential. */
class AppleCredentialRead(val value: String?, val failed: Boolean)

/** Swift Keychain-backed key/value store bridged to KMP [AppleSecretStore]. */
interface AppleKeychainStringStore {
    fun getString(key: String): String?
    fun setString(key: String, value: String?)
    fun readCredential(key: String): AppleCredentialRead
    fun updateCredential(key: String, value: String?): Boolean
    fun allKeys(): List<String>
    fun consumeCorruptionFlag(): Boolean
}

/** Swift UserNotifications-backed reminder bridge for [AppleReminderAlarms] (H52). */
interface AppleReminderCompletion {
    fun complete(accepted: Boolean)
}

interface AppleReminderDelegate {
    fun submit(reminder: ReminderEntity, immediate: Boolean, result: AppleReminderCompletion)
    fun cancel(reminderId: String)
    fun warnsOnInexactAlarm(): Boolean
    fun inexactAlarmWarningMessage(): String?
}

/** Apple [ReminderAlarms] backed by [AppleReminderDelegate] (UNUserNotificationCenter on iOS/iPadOS; in-app notice on tvOS). */
private class AppleReminderAlarms(
    private val parental: ParentalControls,
    private val delegate: AppleReminderDelegate?,
    private val isTvDevice: Boolean,
) : ReminderAlarms {
    override var activeBannerReminderId: String? = null
    // The synchronous interface cannot confirm an asynchronous authorization prompt.
    override fun schedule(reminder: ReminderEntity): Boolean = false
    override suspend fun scheduleConfirmed(reminder: ReminderEntity) = submit(reminder, immediate = false)
    override suspend fun postNotificationConfirmed(reminder: ReminderEntity) = submit(reminder, immediate = true)

    private suspend fun submit(reminder: ReminderEntity, immediate: Boolean): Boolean {
        val native = delegate ?: return false
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            native.submit(reminder, immediate, object : AppleReminderCompletion {
                override fun complete(accepted: Boolean) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.success(accepted))
                    }
                }
            })
            continuation.invokeOnCancellation { native.cancel(reminder.reminderId) }
        }
    }
    override fun cancel(reminderId: String) {
        delegate?.cancel(reminderId)
    }
    override fun postNotificationNow(reminder: ReminderEntity): Boolean = false
    override fun parentRules(): ParentRules = parental.rules()
    override val deliversWithoutAppCode: Boolean get() = delegate != null && !isTvDevice
    override fun warnsOnInexactAlarm(): Boolean = delegate?.warnsOnInexactAlarm() ?: isTvDevice
    override fun inexactAlarmWarningMessage(): String? =
        delegate?.inexactAlarmWarningMessage()
            ?: if (isTvDevice) "Reminders on Apple TV appear while Dialbird is open." else null
    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
}

/** Outcome of an Apple DVR scheduling request routed through [AppleDvrDelegate]. */
sealed class AppleDvrScheduleResult {
    data class Scheduled(
        val recording: Recording,
        val appliedTrims: List<Recording> = emptyList(),
    ) : AppleDvrScheduleResult()
    /**
     * [errorCode]: the LAN DVR Companion's machine-readable reason (a `DvrScheduleErrorReason` name), localized by
     * the VM instead of the English [reason]; null for untyped failures (D-45).
     */
    data class Failed(val reason: String, val errorCode: String? = null) : AppleDvrScheduleResult()
}

/** The exception the VM reports for a failed companion schedule: typed (localized) when the companion sent a code. */
private fun AppleDvrScheduleResult.Failed.toScheduleException(fallback: String): Exception {
    val message = reason.ifBlank { fallback }
    return dvrScheduleFailureForCode(errorCode, message) ?: IllegalStateException(message)
}

/** Optional Swift-side SMB / LAN DVR delegate for recording operations onto SMB NAS or LAN DVR Companion. */
interface AppleDvrDelegate {
    fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): AppleDvrScheduleResult
    fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ): AppleDvrScheduleResult
    fun stopRecording(recordingId: String)
    fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult
    fun resolvePlaybackUris(item: Recording): List<String>
    fun isChasePlayReady(item: Recording): Boolean
    fun testSmbConnection(config: SmbDvrConfig): SmbTestResult
}

/** Optional Swift-side LAN discovery / TLS clone bridge for iOS/iPadOS/tvOS. */
class AppleCloneResponse(val value: String?, val failure: CloneClientErrorCode?, val status: Int) {
    internal fun requireValue(): String {
        if (failure != null || value.isNullOrBlank()) {
            throw CloneClientException(failure ?: CloneClientErrorCode.EMPTY_RESPONSE, status, "TV clone request failed")
        }
        return value
    }
}

interface AppleLanBridgeDelegate {
    fun resolveLocalLanIp(): String
    fun generateQrMatrix(url: String, sizePx: Int): QrMatrix?
    fun readAssetText(assetName: String): String
    fun discoverSharingTvs(): List<DiscoveredCloneTv>
    fun probeServerCertificateFingerprint(host: String, port: Int): AppleCloneResponse
    fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): AppleCloneResponse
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

/** Fail-closed Apple Keychain-backed credential store for playlist secrets, SMB DVR, Jellyfin, Plex, TMDB, and User Sync. */
internal class AppleSecretStore(
    private val keychain: AppleKeychainStringStore,
) : KeyValueSecretStore(
    schema = SecretKeySchema.APPLE,
    cache = null,
    trimExtraEpgUrls = true,
    failOnCheckedReadError = true,
), CheckedPlexSecretStore {
    private val lock = SynchronizedObject()

    override fun <T> withStorageLock(block: () -> T): T = synchronized(lock) { block() }

    override fun readRawLocked(key: String): String? = keychain.getString(key)

    override fun readRawCheckedLocked(key: String): RawSecretRead {
        val res = keychain.readCredential(key)
        return RawSecretRead(value = res.value, failed = res.failed)
    }

    override fun writeRawLocked(key: String, value: String?, errorLabel: String) {
        check(keychain.updateCredential(key, value)) { "Keychain update failed" }
    }

    override fun allKeysLocked(): Set<String> = keychain.allKeys().toSet()

    private var cachedPlexConfig: PlexConfig? = null
    private var plexReadFailed = false

    private fun readPlexStatusLocked(): PlexCredentialReadResult {
        cachedPlexConfig?.let { return PlexCredentialReadResult(PlexCredentialReadStatus.OK, it) }
        val result = keychain.readCredential(schema.plexKey)
        if (result.failed) {
            plexReadFailed = true
            return PlexCredentialReadResult(PlexCredentialReadStatus.UNAVAILABLE, null)
        }
        val raw = result.value
        if (raw == null) {
            val empty = PlexConfig()
            cachedPlexConfig = empty
            plexReadFailed = false
            return PlexCredentialReadResult(PlexCredentialReadStatus.OK, empty)
        }
        val config = decodeConfigOrNull(PlexConfig.serializer(), raw)
        if (config == null) {
            // Accessible Keychain holds corrupt unreadable JSON: keep readPlexConfigOrNull() null,
            // but clear plexReadFailed so sign-in / manual setup / setPlexConfig() can overwrite and recover (VM-H-14).
            plexReadFailed = false
            return PlexCredentialReadResult(PlexCredentialReadStatus.CORRUPT, null)
        }
        cachedPlexConfig = config
        plexReadFailed = false
        return PlexCredentialReadResult(PlexCredentialReadStatus.OK, config)
    }

    override fun readPlexConfigChecked(): PlexCredentialReadResult = synchronized(lock) {
        readPlexStatusLocked()
    }

    override fun readPlexConfigOrNull(): PlexConfig? = readPlexConfigChecked().config

    // Swift playback callbacks require a non-throwing, non-null getter. Never cache
    // this locked fallback or use it to prepare an edit.
    override fun getPlexConfig(): PlexConfig = readPlexConfigOrNull() ?: PlexConfig(homeSessionLocked = true)

    override fun setPlexConfig(config: PlexConfig) = synchronized(lock) {
        // A caller may have prepared an edit from the locked fallback after a transient Keychain failure;
        // require a fresh read before accepting edits after unavailability, while allowing accessible
        // corrupt JSON to be overwritten cleanly to avoid re-auth deadlock (VM-H-14).
        check(!plexReadFailed) { "Plex credentials unavailable" }
        val status = readPlexStatusLocked().status
        check(status != PlexCredentialReadStatus.UNAVAILABLE) { "Plex credentials unavailable" }
        val raw = encodeConfig(PlexConfig.serializer(), config)
        check(keychain.updateCredential(schema.plexKey, raw)) { "Plex credential write failed" }
        cachedPlexConfig = config
        plexReadFailed = false
    }

    override fun clearPlexConfig() = synchronized(lock) {
        // Keep a temporarily locked/unavailable Keychain item intact, while allowing explicit disconnect
        // to delete a corrupt/malformed payload so Plex re-authentication is never bricked (VM-H-14).
        check(!keychain.readCredential(schema.plexKey).failed) { "Plex credentials unavailable" }
        check(keychain.updateCredential(schema.plexKey, null)) { "Plex credential delete failed" }
        cachedPlexConfig = null
        plexReadFailed = false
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
        readStoredLanguageTag().ifBlank {
            NSLocale.currentLocale.localeIdentifier
                .substringBefore('@')
                .replace('_', '-')
                .trim()
                .ifEmpty { "en" }
        }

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
    ): Recording = commitCompanionSchedule { db ->
        val dvrDelegate = delegate
            ?: throw IllegalStateException("DVR scheduling requires a paired LAN DVR Companion.")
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
        val scheduled = when (val result = dvrDelegate.scheduleRecording(normalized, prePaddingMinutes, postPaddingMinutes)) {
            is AppleDvrScheduleResult.Scheduled -> result.recording
            is AppleDvrScheduleResult.Failed ->
                throw result.toScheduleException("Recording could not be scheduled.")
        }
        if (scheduled.status == Recording.FAILED) {
            throw IllegalStateException(scheduled.detail.ifBlank { "Recording could not be scheduled." })
        }
        db.runInWriteTransaction {
            val dao = db.recordingDao()
            dao.deleteDismissedAtSlot(scheduled.channelId, scheduled.startMs)
            dao.upsert(scheduled)
        }
        scheduled
    }

    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {
        commitCompanionSchedule { db ->
            val dvrDelegate = delegate
                ?: throw IllegalStateException("Auto-DVR scheduling requires a paired LAN DVR Companion.")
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
            com.dialbird.app.recording.requireCurrentAutoDvrRule(db)
            val (scheduled, appliedTrims) = when (
                val result = dvrDelegate.scheduleAutoDvrRecording(normalized, prePaddingMinutes, postPaddingMinutes, trims)
            ) {
                is AppleDvrScheduleResult.Scheduled -> result.recording to result.appliedTrims
                is AppleDvrScheduleResult.Failed ->
                    throw result.toScheduleException("Auto-DVR recording could not be scheduled.")
            }
            if (scheduled.status == Recording.FAILED) {
                throw IllegalStateException(scheduled.detail.ifBlank { "Auto-DVR recording could not be scheduled." })
            }
            db.runInWriteTransaction {
                val dao = db.recordingDao()
                for (applied in appliedTrims) {
                    val cur = dao.find(applied.id) ?: continue
                    if (cur.status != Recording.SCHEDULED) continue
                    val effStart = applied.startMs
                    val effEnd = applied.endMs
                    val effPre = DvrPaddingPolicy.clampPre(applied.prePaddingMinutes)
                    val effPost = DvrPaddingPolicy.clampPost(applied.postPaddingMinutes)
                    if (effEnd > effStart &&
                        (effStart != cur.startMs ||
                            effEnd != cur.endMs ||
                            effPre != cur.prePaddingMinutes ||
                            effPost != cur.postPaddingMinutes)
                    ) {
                        dao.updateScheduledWindow(cur.id, effStart, effEnd, effPre, effPost)
                    }
                }
                dao.deleteDismissedAtSlot(scheduled.channelId, scheduled.startMs)
                dao.upsert(scheduled)
            }
        }
    }

    private suspend fun <T> commitCompanionSchedule(block: suspend (DialbirdDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            val db = dbProvider() ?: error("Recording storage is unavailable.")
            // Once submitted, a remote commit must finish reconciliation and local persistence even
            // if the requesting screen or Auto-DVR scan is cancelled in the meantime.
            withContext(NonCancellable) { block(db) }
        }

    /**
     * H11: Reconciles local Apple-scheduled / Companion-owned rows in Room against the Companion's
     * visible recording list. Profile filters and concurrent schedules can omit valid rows.
     */
    private val removalLock = SynchronizedObject()
    private val activeRemovals = mutableSetOf<String>()

    suspend fun reconcileCompanionRows(items: List<Recording>) {
        withContext(Dispatchers.IO) {
            val db = dbProvider() ?: return@withContext
            val byId = items.associateBy { it.id }
            val preRows = db.recordingDao().getAll()
            val corroboratedTargetIds = HashMap<String, String>()
            val activeSmbCfg = runSuspendCatching { smbSecretStore?.getSmbDvrConfig() }.getOrNull()
                ?.takeIf { it.isConfigured }
            val activeSmbTargetId = activeSmbCfg?.let { SmbRecordingStorage.computeTargetId(it) }
            if (activeSmbCfg != null && !activeSmbTargetId.isNullOrBlank()) {
                val canonicalSubdir = SmbRecordingStorage.sanitizeSubdir(activeSmbCfg.subdir).orEmpty()
                val needsCorroboration = preRows.mapNotNull { row ->
                    if (row.sourceId == Recording.NAS_SHARED_SOURCE_ID || row.status == Recording.DELETING) return@mapNotNull null
                    val remote = byId[row.id] ?: return@mapNotNull null
                    val remoteRel = remote.smbRelativePath?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val rowRel = row.smbRelativePath?.takeIf { it.isNotBlank() }
                    val remoteTarget = remote.smbTargetId?.takeIf { it.isNotBlank() }
                    val rowTarget = row.smbTargetId?.takeIf { it.isNotBlank() }
                    val alreadyResolved = remoteTarget != null ||
                        (rowTarget != null && (rowRel == null || rowRel == remoteRel))
                    if (alreadyResolved) return@mapNotNull null
                    val cleanRel = SmbRecordingStorage.sanitizeRelativeFilePath(remoteRel) ?: return@mapNotNull null
                    val relSubdir = cleanRel.substringBeforeLast('\\', "")
                    if (!relSubdir.equals(canonicalSubdir, ignoreCase = true)) return@mapNotNull null
                    row.id to cleanRel
                }
                if (needsCorroboration.isNotEmpty()) {
                    withTimeoutOrNull(2_500L) {
                        val sharedIndex = runSuspendCatching { SmbSharedDvrIndex.readIndex(activeSmbCfg) }.getOrNull()
                        val indexById = sharedIndex?.entries?.associateBy { it.id }.orEmpty()
                        for ((id, cleanRel) in needsCorroboration) {
                            ensureActive()
                            val entry = indexById[id]
                            val expectedRel = entry?.let {
                                if (canonicalSubdir.isEmpty()) it.fileName else "$canonicalSubdir\\${it.fileName}"
                            }
                            if (expectedRel != null && cleanRel.equals(expectedRel, ignoreCase = true)) {
                                corroboratedTargetIds[id] = activeSmbTargetId
                                continue
                            }
                            val sizeRes = runSuspendCatching {
                                SmbRecordingStorage.recordingSizeResult(activeSmbCfg, cleanRel)
                            }.getOrNull()
                            if (sizeRes is SmbSizeResult.Found) {
                                corroboratedTargetIds[id] = activeSmbTargetId
                            }
                        }
                    }
                }
            }
            db.runInWriteTransaction {
                val dao = db.recordingDao()
                val localRows = dao.getAll()
                for (row in localRows) {
                    // M171: Release orphaned DELETING rows left behind by an interrupted kill/suspend.
                    if (row.status == Recording.DELETING) {
                        if (synchronized(removalLock) { row.id in activeRemovals }) continue
                        val remote = byId[row.id]
                        if (remote != null) {
                            dao.releaseDeleting(row.id, remote.status)
                        } else if (!row.smbRelativePath.isNullOrBlank()) {
                            dao.releaseDeleting(row.id, Recording.PARTIAL)
                        } else {
                            dao.releaseDeleting(row.id, Recording.FAILED)
                        }
                        continue
                    }
                    if (row.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
                    val remote = byId[row.id]
                    if (remote != null) {
                        val remoteRel = remote.smbRelativePath?.takeIf { it.isNotBlank() }
                        val rowRel = row.smbRelativePath?.takeIf { it.isNotBlank() }
                        val remoteTarget = remote.smbTargetId?.takeIf { it.isNotBlank() }
                        val rowTarget = row.smbTargetId?.takeIf { it.isNotBlank() }
                        val nextTargetId = when {
                            remoteRel == null -> rowTarget
                            rowRel == null || remoteRel == rowRel -> rowTarget ?: remoteTarget ?: corroboratedTargetIds[row.id]
                            else -> remoteTarget ?: corroboratedTargetIds[row.id]
                        }
                        val updated = row.copy(
                            status = remote.status,
                            detail = remote.detail,
                            detailCode = remote.detailCode,
                            startMs = remote.startMs,
                            endMs = remote.endMs,
                            smbRelativePath = remoteRel ?: row.smbRelativePath,
                            smbTargetId = nextTargetId,
                            failoverCount = remote.failoverCount,
                            adMarkersJson = remote.adMarkersJson?.takeIf { it.isNotBlank() } ?: row.adMarkersJson,
                        )
                        if (updated != row) {
                            dao.upsert(updated)
                        }
                    }
                    // Missing rows require explicit deletion, never infer it from a filtered snapshot.
                }
            }
        }
    }

    override fun stopRecordingService(recordingId: String) {
        delegate?.stopRecording(recordingId)
    }

    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult {
        if (!synchronized(removalLock) { activeRemovals.add(item.id) }) return RecordingRemoveResult.BlockedActive
        return try {
            removeClaimedRecording(item, forceRemoveRowOnly)
        } finally {
            synchronized(removalLock) { activeRemovals.remove(item.id) }
        }
    }

    private suspend fun removeClaimedRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
        withContext(Dispatchers.IO) {
            val dao = dbProvider()?.recordingDao()
            val isSharedNas = item.sourceId == Recording.NAS_SHARED_SOURCE_ID
            var claimedPreviousStatus: String? = null
            if (!isSharedNas && item.status == Recording.SCHEDULED) {
                // A Companion refresh can advance the local row while the confirmation
                // (including a list-only retry) is open. Keep its receipt intact.
                if (dao?.claimScheduledCancellation(item.id) != 1) {
                    return@withContext RecordingRemoveResult.BlockedActive
                }
                claimedPreviousStatus = Recording.SCHEDULED
            } else if (!isSharedNas && dao != null) {
                val existing = dao.find(item.id)
                if (existing != null) {
                    if (existing.status == Recording.ACTIVE || existing.status == Recording.DELETING) {
                        return@withContext RecordingRemoveResult.BlockedActive
                    }
                    if (dao.claimDeleting(item.id) == 0) {
                        return@withContext RecordingRemoveResult.BlockedActive
                    }
                    claimedPreviousStatus = existing.status
                }
            }
            val res = try {
                if (delegate != null) {
                    val delegateRes = delegate.removeRecording(item, forceRemoveRowOnly)
                    // M52: Update the shared NAS manifest in Kotlin so failures enter the durable pending-removal retry queue.
                    if (delegateRes is RecordingRemoveResult.Removed &&
                        !forceRemoveRowOnly &&
                        !item.smbRelativePath.isNullOrBlank()
                    ) {
                        val cfg = smbSecretStore?.getSmbDvrConfig()
                        if (cfg != null && cfg.isConfigured) {
                            val currentTarget = SmbRecordingStorage.computeTargetId(cfg)
                        val smbTargetOk = !item.smbTargetId.isNullOrBlank() && item.smbTargetId == currentTarget
                            if (smbTargetOk) {
                                val manifestOk = runCatching {
                                    SmbSharedDvrIndex.removeRecording(cfg, item.id)
                                }.getOrDefault(false)
                                if (!manifestOk && !currentTarget.isNullOrBlank()) {
                                    recordPendingNasManifestRemoval(
                                        PendingNasManifestRemoval(
                                            targetId = currentTarget,
                                            subdir = cfg.subdir,
                                            recordingId = item.id,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    delegateRes
            } else if ((!isSharedNas || item.originDevice?.contains("Companion", ignoreCase = true) == true) && !forceRemoveRowOnly) {
                    RecordingRemoveResult.StorageDeleteFailed(
                        storage = "Companion",
                        reason = "LAN DVR Companion is not paired.",
                    )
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
                        if (item.smbTargetId.isNullOrBlank() || item.smbTargetId != currentTarget) {
                                RecordingRemoveResult.NasTargetMismatch
                            } else {
                                when (val delRes = SmbRecordingStorage.deleteRecordingResult(cfg, smbRel)) {
                                    is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                                        val manifestOk = runCatching {
                                            SmbSharedDvrIndex.removeRecording(cfg, item.id)
                                        }.getOrDefault(false)
                                        if (!manifestOk && !currentTarget.isNullOrBlank()) {
                                            recordPendingNasManifestRemoval(
                                                PendingNasManifestRemoval(
                                                    targetId = currentTarget,
                                                    subdir = cfg.subdir,
                                                    recordingId = item.id,
                                                ),
                                            )
                                        }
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
            } catch (t: Throwable) {
                if (claimedPreviousStatus != null && dao != null) {
                    withContext(NonCancellable) {
                        runCatching { dao.releaseDeleting(item.id, claimedPreviousStatus) }
                    }
                }
                throw t
            }
            withContext(NonCancellable) {
                if (res is RecordingRemoveResult.Removed) {
                    if (isSharedNas) {
                        dao?.deleteSharedIndexCacheRow(item.id)
                    } else {
                        val shouldDismiss = claimedPreviousStatus == Recording.SCHEDULED &&
                            item.endMs > Clock.System.now().toEpochMilliseconds()
                        if (shouldDismiss) {
                            if ((dao?.dismissClaimedScheduled(item.id) ?: 0) == 0) {
                                dao?.deleteIdle(item.id)
                            }
                        } else {
                            dao?.deleteIdle(item.id)
                        }
                    }
                } else if (claimedPreviousStatus != null) {
                    dao?.releaseDeleting(item.id, claimedPreviousStatus)
                }
            }
            res
        }

    private fun recordPendingNasManifestRemoval(entry: PendingNasManifestRemoval): Unit = synchronized(removalLock) {
        val cur = prefs.getStringSet("pending_nas_manifest_removals", emptySet()).toMutableSet()
        if (cur.add(entry.encode())) {
            prefs.edit(commit = true) { putStringSet("pending_nas_manifest_removals", cur) }
        }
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
        delegate?.testSmbConnection(config) ?: SmbRecordingStorage.testConnection(config)

    override fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> {
        val raw = prefs.getStringSet("pending_nas_manifest_removals", emptySet())
        return raw.mapNotNull { PendingNasManifestRemoval.decode(it) }
    }

    override fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval): Unit = synchronized(removalLock) {
        val cur = prefs.getStringSet("pending_nas_manifest_removals", emptySet())
        val next = cur.filterTo(LinkedHashSet()) { raw ->
            val decoded = PendingNasManifestRemoval.decode(raw)
            decoded != entry && raw != entry.encode()
        }
        if (next.size != cur.size) {
            prefs.edit(commit = true) { putStringSet("pending_nas_manifest_removals", next) }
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

class ApplePlexPlatform(
    private val storePlatform: StorePlatformHost,
    private val deviceModelName: String,
    private val onClearArtworkCache: () -> Unit,
    private val isTvDevice: Boolean,
) : PlexPlatform {
    constructor(
        storePlatform: StorePlatformHost,
        deviceModelName: String,
        onClearArtworkCache: () -> Unit = {},
    ) : this(
        storePlatform = storePlatform,
        deviceModelName = deviceModelName,
        onClearArtworkCache = onClearArtworkCache,
        isTvDevice = storePlatform.isTvDevice(),
    )

    override fun clearPlexArtworkAuth() {
        IptvHttpClient.clearPlexArtworkAuth()
        onClearArtworkCache()
    }
    override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {
        IptvHttpClient.setPlexArtworkAuth(origin.toString(), token)
    }
    override fun deviceModel(): String? = deviceModelName.trim().ifBlank { NSProcessInfo.processInfo.hostName }
    override fun platformName(): String = if (isTvDevice) "tvOS" else "iOS"
    override fun platformVersion(): String {
        val raw = NSProcessInfo.processInfo.operatingSystemVersionString.trim()
        return OS_VERSION_RE.find(raw)?.value ?: raw.take(32)
    }
    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()
    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
    ): Boolean {
        val trimmedRel = relativePath.trim()
        val leaf = trimmedRel.substringAfterLast('\\').substringAfterLast('/')
        return probeSmbShare(
            config = config,
            host = host,
            shareName = shareName,
            relativePath = relativePath,
            isConnectivityProbe = trimmedRel.isEmpty() || leaf == "probe",
        )
    }

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
        isConnectivityProbe: Boolean,
    ): Boolean {
        val cleanHost = host.trim()
        val cleanShare = shareName.trim().trim('/', '\\')
        if (cleanHost.isEmpty() || cleanShare.isEmpty()) return false
        if (!SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) return false
        val smbCfg = SmbDvrConfig(
            enabled = true,
            host = cleanHost,
            share = cleanShare,
            subdir = "",
            username = config.smbUsername,
            password = config.smbPassword,
            domain = config.smbDomain,
            allowUnencryptedSmb2Fallback = config.smbAllowUnencryptedSmb2Fallback,
        )
        val trimmedRel = relativePath.trim()
        val probePath = trimmedRel.ifEmpty { ".dialbird_smb_probe" }
        val res = withContext(Dispatchers.IO) {
            withTimeoutOrNull(2_500L) {
                runSuspendCatching {
                    SmbRecordingStorage.recordingSizeResult(smbCfg, probePath)
                }.getOrDefault(SmbSizeResult.Unreachable)
            } ?: SmbSizeResult.Unreachable
        }
        return if (isConnectivityProbe) {
            res is SmbSizeResult.Found || res is SmbSizeResult.NotFound
        } else {
            res is SmbSizeResult.Found
        }
    }

    private companion object {
        val OS_VERSION_RE = Regex("""\d+(?:\.\d+){1,2}""")
    }
}

@Serializable
private data class AppleVodCaptionOffsetEntry(
    val scopeKey: String,
    val captionOffsetMs: Int = 0,
    val updatedAtMs: Long = 0L,
)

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
        bridge?.probeServerCertificateFingerprint(host, port)?.requireValue()
            ?: throw CloneClientException(CloneClientErrorCode.NETWORK_ERROR, message = "TV clone unavailable")
    override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String =
        bridge?.pullBackupJson(host, port, pin, expectedFingerprintPrefix)?.requireValue()
            ?: throw CloneClientException(CloneClientErrorCode.NETWORK_ERROR, message = "TV clone unavailable")
}

internal fun appleDolbyVisionAvailable(config: PlayerEngineConfig?, displaySupportsDolbyVision: () -> Boolean): Boolean =
    config != null && config.playbackEnginePreference != PlaybackEnginePreference.COMPATIBILITY &&
        config.videoDecoderMode != VideoDecoderMode.SOFTWARE && displaySupportsDolbyVision()

class AppleStorePlatformHost(
    private val prefs: PreferencesStore,
    private val isTvDeviceFlag: Boolean,
    private val appVersion: String,
    private val supportsPip: Boolean,
    private val keychain: AppleKeychainStringStore? = null,
    private val sportsBundleJsonLoader: () -> String? = { null },
    private val dolbyVisionAvailable: () -> Boolean = { false },
    storageDirPath: String? = null,
    private val syncMessages: com.dialbird.app.data.ingest.SyncMessageResolver? = null,
    private val reminderDelegate: AppleReminderDelegate? = null,
) : StorePlatformHost {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val baseDir: String = storageDirPath?.trim()?.takeIf { it.isNotEmpty() }
        ?: (NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).firstOrNull() as? String)
            ?.let { "$it/Dialbird" }
        ?: NSTemporaryDirectory().trimEnd('/')

    override fun createSyncRepository(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
    ): SyncRepository = SyncRepository(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        messageResolver = syncMessages,
        userPrefs = prefs,
        replaceReminderAlarms = { changes ->
            reminderDelegate?.let { delegate ->
                changes.keys.forEach(delegate::cancel)
                changes.values.filterNot { it.fired }.forEach { row ->
                    delegate.submit(row, false, object : AppleReminderCompletion {
                        override fun complete(accepted: Boolean) = Unit
                    })
                }
            }
        },
        guideHealthStore = GuideHealthStore(storagePath = "$baseDir/${GuideHealthStore.FILE_NAME}".toPath()),
        extraEpgScopePrefs = prefs,
    )

    private val startupCatalogFile = "$baseDir/cache/${StartupCatalogCache.FILE_NAME}"
    private val verifiedStatsFile = "$baseDir/verified_stream_stats.json"
    private val vodTrackPrefsFile = "$baseDir/vod_track_prefs_v1.json"
    private val vodCaptionOffsetsFile = "$baseDir/vod_caption_offsets_v1.json"

    private val startupLock = SynchronizedObject()
    private val verifiedLock = SynchronizedObject()
    private val verifiedEntries = LinkedHashMap<String, VerifiedStreamStats>()
    private var verifiedLoaded = false

    private val vodPrefLock = SynchronizedObject()
    private val vodPrefEntries = LinkedHashMap<String, VodTrackPreferenceEntry>()
    private var vodPrefLoaded = false

    private val vodOffsetLock = SynchronizedObject()
    private val vodOffsetEntries = LinkedHashMap<String, AppleVodCaptionOffsetEntry>()
    private var vodOffsetLoaded = false

    // M172: Keep transient Android-style savedState strictly in memory (D-12 parity) and purge legacy UserDefaults keys.
    private val savedStateLock = SynchronizedObject()
    private val savedStateStrings = LinkedHashMap<String, String>()
    private val savedStateLists = LinkedHashMap<String, List<String>>()

    init {
        val defaults = NSUserDefaults.standardUserDefaults
        if (!defaults.boolForKey(LEGACY_SAVED_STATE_PURGED_KEY)) {
            for (rawKey in defaults.dictionaryRepresentation().keys) {
                val k = rawKey as? String ?: continue
                if (k.startsWith("dialbird.saved_state_") || k.startsWith("saved_state_")) {
                    defaults.removeObjectForKey(k)
                }
            }
            defaults.setBool(true, forKey = LEGACY_SAVED_STATE_PURGED_KEY)
        }
    }

    override fun isTvDevice(): Boolean = isTvDeviceFlag
    override fun supportsHandheldPip(): Boolean = supportsPip && !isTvDeviceFlag
    override fun appVersionName(): String = appVersion
    override fun elapsedRealtimeMs(): Long = platformOsElapsedRealtimeMs()
    override fun bootCount(): Int = platformOsBootCount()
    override fun consumeCredentialStoreCorruptionRecoveryFlag(): Boolean = keychain?.consumeCorruptionFlag() ?: false
    override fun savedStateGetString(key: String): String? = synchronized(savedStateLock) {
        savedStateStrings[key]
    }
    override fun savedStateSetString(key: String, value: String?) {
        synchronized(savedStateLock) {
            if (value == null) savedStateStrings.remove(key) else savedStateStrings[key] = value
        }
    }
    override fun savedStateGetStringList(key: String): List<String>? = synchronized(savedStateLock) {
        savedStateLists[key]
    }
    override fun savedStateSetStringList(key: String, value: List<String>?) {
        synchronized(savedStateLock) {
            if (value == null) savedStateLists.remove(key) else savedStateLists[key] = value.toList()
        }
    }

    override fun hydrateStrictHttpsPref(): Boolean = StreamUrlResolver.hydrateStrictHttpsPref(prefs)

    override fun syncStrictHttpsPref(enabled: Boolean) {
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(enabled)
    }

    override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        synchronized(startupLock) {
            if (parentalEnabled) {
                deleteFile(startupCatalogFile)
                return@synchronized null to StartupCacheStats()
            }
            val len = fileSizeBytes(startupCatalogFile) ?: return@synchronized null to StartupCacheStats()
            if (len !in 2L..MAX_STARTUP_CACHE_BYTES) {
                deleteFile(startupCatalogFile)
                return@synchronized null to StartupCacheStats()
            }
            val raw = readUtf8File(startupCatalogFile) ?: run {
                deleteFile(startupCatalogFile)
                return@synchronized null to StartupCacheStats()
            }
            val snap = StartupCatalogCache.decode(raw)
            if (snap == null) {
                deleteFile(startupCatalogFile)
                return@synchronized null to StartupCacheStats()
            }
            val stats = StartupCacheStats(
                exists = true,
                sizeBytes = len,
                channelCount = snap.channels.size,
                epgChannelCount = snap.guideSummaries.size,
                savedAtEpochSec = snap.savedAtEpochSec,
            )
            (if (enabled) snap else null) to stats
        }

    override fun clearStartupCatalogCache() {
        synchronized(startupLock) {
            deleteFile(startupCatalogFile)
        }
    }

    fun saveStartupCatalog(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        synchronized(startupLock) {
            val candidates = sequenceOf(
                snapshot,
                snapshot.copy(guideSummaries = emptyMap()),
                snapshot.copy(guideSummaries = emptyMap(), channels = snapshot.channels.take(1_000)),
                snapshot.copy(guideSummaries = emptyMap(), channels = snapshot.channels.take(400)),
            )
            var chosen: StartupCatalogSnapshot? = null
            var chosenEncoded: String? = null
            var chosenSize = 0L
            for (cand in candidates) {
                val encoded = StartupCatalogCache.encode(cand)
                val byteLen = encoded.encodeToByteArray().size.toLong()
                if (byteLen <= MAX_STARTUP_CACHE_BYTES) {
                    chosen = cand
                    chosenEncoded = encoded
                    chosenSize = byteLen
                    break
                }
            }
            if (chosen == null || chosenEncoded == null) {
                deleteFile(startupCatalogFile)
                return@synchronized false to StartupCacheStats()
            }
            if (!writeUtf8FileAtomic(startupCatalogFile, chosenEncoded)) {
                return@synchronized false to StartupCacheStats()
            }
            val savedStats = StartupCacheStats(
                exists = true,
                sizeBytes = chosenSize,
                channelCount = chosen.channels.size,
                epgChannelCount = chosen.guideSummaries.size,
                savedAtEpochSec = chosen.savedAtEpochSec,
            )
            true to savedStats
        }

    override fun readVerifiedStreamStats(): Map<String, VerifiedStreamStats> = synchronized(verifiedLock) {
        val nowMs = currentTimeMs()
        ensureVerifiedLoadedLocked(nowMs)
        snapshotVerifiedLocked(nowMs)
    }

    override fun recordVerifiedStreamStats(
        channelId: String,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        hdrFormat: String,
    ): Boolean {
        if (channelId.isBlank() || width <= 0 || height <= 0) return false
        val cleanHdr = VerifiedStreamStatsFormatter.normalizeHdrLabel(hdrFormat)
        val titleHash = title.hashCode()
        val safeFps = fps.coerceAtLeast(0)
        val nowMs = currentTimeMs()
        return synchronized(verifiedLock) {
            ensureVerifiedLoadedLocked(nowMs)
            val cur = verifiedEntries[channelId]
            val unchanged = cur != null &&
                cur.width == width &&
                cur.height == height &&
                cur.fps == safeFps &&
                cur.hdrFormat == cleanHdr &&
                cur.titleHash == titleHash &&
                (nowMs - cur.observedAtMs) < 6L * 60L * 60L * 1000L
            if (unchanged) return@synchronized false
            verifiedEntries.remove(channelId)
            verifiedEntries[channelId] = VerifiedStreamStats(
                width = width,
                height = height,
                fps = safeFps,
                hdrFormat = cleanHdr,
                titleHash = titleHash,
                observedAtMs = nowMs,
            )
            while (verifiedEntries.size > MAX_LRU_ENTRIES) {
                val eldest = verifiedEntries.keys.firstOrNull() ?: break
                verifiedEntries.remove(eldest)
            }
            persistVerifiedLocked()
            true
        }
    }

    override fun snapshotVerifiedStreamStats(): Map<String, VerifiedStreamStats> = synchronized(verifiedLock) {
        val nowMs = currentTimeMs()
        ensureVerifiedLoadedLocked(nowMs)
        snapshotVerifiedLocked(nowMs)
    }

    override fun formatVerifiedBadge(stats: VerifiedStreamStats): String =
        VerifiedStreamStatsFormatter.formatBadge(stats)

    override fun getVodTrackPref(scopeKey: String): VodTrackPreferenceEntry? {
        if (scopeKey.isBlank()) return null
        val nowMs = currentTimeMs()
        return synchronized(vodPrefLock) {
            ensureVodPrefsLoadedLocked(nowMs)
            val existing = vodPrefEntries.remove(scopeKey) ?: return@synchronized null
            vodPrefEntries[scopeKey] = existing
            existing
        }
    }

    override fun saveVodAudioPref(scopeKey: String, option: MediaTrackOption) {
        if (scopeKey.isBlank()) return
        val nowMs = currentTimeMs()
        val descriptor = SavedTrackDescriptor(
            language = VodTrackMatcher.normalizeLanguageCode(option.language),
            label = option.rawLabel.ifBlank { option.label }.trim(),
            channelCount = option.channelCount.coerceAtLeast(0),
            mimeType = option.mimeType.trim(),
        )
        synchronized(vodPrefLock) {
            ensureVodPrefsLoadedLocked(nowMs)
            val prev = vodPrefEntries.remove(scopeKey)
            vodPrefEntries[scopeKey] = (prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)).copy(
                audio = descriptor,
                updatedAtMs = nowMs,
            )
            while (vodPrefEntries.size > MAX_LRU_ENTRIES) {
                val eldest = vodPrefEntries.keys.firstOrNull() ?: break
                vodPrefEntries.remove(eldest)
            }
            persistVodPrefsLocked()
        }
    }

    override fun saveVodSubtitlePref(scopeKey: String, option: MediaTrackOption?) {
        if (scopeKey.isBlank()) return
        val nowMs = currentTimeMs()
        synchronized(vodPrefLock) {
            ensureVodPrefsLoadedLocked(nowMs)
            val prev = vodPrefEntries.remove(scopeKey)
            val base = prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)
            vodPrefEntries[scopeKey] = if (option == null) {
                base.copy(
                    subtitleMode = SavedSubtitleMode.OFF,
                    subtitle = null,
                    updatedAtMs = nowMs,
                )
            } else {
                base.copy(
                    subtitleMode = SavedSubtitleMode.SELECTED,
                    subtitle = SavedTrackDescriptor(
                        language = VodTrackMatcher.normalizeLanguageCode(option.language),
                        label = option.rawLabel.ifBlank { option.label }.trim(),
                        channelCount = 0,
                        mimeType = option.mimeType.trim(),
                        isForced = option.isForced,
                        isHearingImpaired = option.isHearingImpaired,
                    ),
                    updatedAtMs = nowMs,
                )
            }
            while (vodPrefEntries.size > MAX_LRU_ENTRIES) {
                val eldest = vodPrefEntries.keys.firstOrNull() ?: break
                vodPrefEntries.remove(eldest)
            }
            persistVodPrefsLocked()
        }
    }

    override fun resetVodSubtitlePref(scopeKey: String) {
        if (scopeKey.isBlank()) return
        val nowMs = currentTimeMs()
        synchronized(vodPrefLock) {
            ensureVodPrefsLoadedLocked(nowMs)
            val prev = vodPrefEntries[scopeKey] ?: return
            if (prev.audio == null) {
                vodPrefEntries.remove(scopeKey)
            } else {
                vodPrefEntries[scopeKey] = prev.copy(
                    subtitleMode = SavedSubtitleMode.UNSET,
                    subtitle = null,
                    updatedAtMs = nowMs,
                )
            }
            persistVodPrefsLocked()
        }
    }

    override fun getVodCaptionOffsetMs(scopeKey: String): Int? {
        if (scopeKey.isBlank()) return null
        val nowMs = currentTimeMs()
        return synchronized(vodOffsetLock) {
            ensureVodOffsetsLoadedLocked(nowMs)
            val existing = vodOffsetEntries.remove(scopeKey) ?: return@synchronized null
            vodOffsetEntries[scopeKey] = existing
            existing.captionOffsetMs.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS)
        }
    }

    override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) {
        if (scopeKey.isBlank()) return
        val clamped = offsetMs.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS)
        val nowMs = currentTimeMs()
        synchronized(vodOffsetLock) {
            ensureVodOffsetsLoadedLocked(nowMs)
            if (clamped == 0) {
                if (vodOffsetEntries.remove(scopeKey) != null) {
                    persistVodOffsetsLocked()
                }
            } else {
                vodOffsetEntries.remove(scopeKey)
                vodOffsetEntries[scopeKey] = AppleVodCaptionOffsetEntry(
                    scopeKey = scopeKey,
                    captionOffsetMs = clamped,
                    updatedAtMs = nowMs,
                )
                while (vodOffsetEntries.size > MAX_LRU_ENTRIES) {
                    val eldest = vodOffsetEntries.keys.firstOrNull() ?: break
                    vodOffsetEntries.remove(eldest)
                }
                persistVodOffsetsLocked()
            }
        }
    }

    override fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(
        videoCodecs = setOf("h264", "hevc", "vp9"),
        supportsDolbyVisionDisplay = dolbyVisionAvailable(),
        passthroughAudioCodecs = if (isTvDeviceFlag) setOf("ac3", "eac3") else emptySet(),
    )

    override fun redactDiagnosticText(raw: String): String {
        var out = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(raw.trim())
        out = SENSITIVE_HEADERS_RE.replace(out, "[redacted]")
        out = SENSITIVE_DETAILS_RE.replace(out, "[redacted]")
        for (rawSecret in StreamUrlResolver.activeConfiguredSecrets()) {
            val secret = rawSecret.trim()
            if (secret.length < 3) continue
            out = if (secret.length < 5) {
                Regex("(?<![A-Za-z0-9])${Regex.escape(secret)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
                    .replace(out, "[redacted]")
            } else {
                out.replace(secret, "[redacted]", ignoreCase = true)
            }
        }
        return out
    }

    override fun createSportsConfigLoader(prefs: PreferencesStore): com.dialbird.app.sports.SportsConfigLoader =
        com.dialbird.app.sports.SportsConfigLoader(
            rawConfigProvider = sportsBundleJsonLoader,
            prefs = prefs,
            // Reseed followed-team metadata (aliases, home call signs, RSN keywords) on every app version bump.
            seedVersion = com.dialbird.app.DialbirdBuildConstants.VERSION_CODE,
            onDecodeFailure = { exc ->
                println("Dialbird SportsConfigLoader: bundled sports config unavailable (${exc::class.simpleName}: ${exc.message})")
            },
        )

    private fun ensureVerifiedLoadedLocked(nowMs: Long) {
        if (verifiedLoaded) return
        verifiedLoaded = true
        val raw = readUtf8File(verifiedStatsFile) ?: return
        if (raw.encodeToByteArray().size.toLong() !in 1L..MAX_VERIFIED_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<Map<String, VerifiedStreamStats>>(raw)
        }.getOrNull() ?: return
        verifiedEntries.clear()
        for ((k, v) in decoded) {
            if (v.width > 0 && v.height > 0 && nowMs - v.observedAtMs <= MAX_VERIFIED_AGE_MS) {
                verifiedEntries[k] = v
                if (verifiedEntries.size >= MAX_LRU_ENTRIES) break
            }
        }
    }

    private fun snapshotVerifiedLocked(nowMs: Long): Map<String, VerifiedStreamStats> {
        val it = verifiedEntries.entries.iterator()
        var evicted = false
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.observedAtMs > MAX_VERIFIED_AGE_MS) {
                it.remove()
                evicted = true
            }
        }
        if (evicted) persistVerifiedLocked()
        return LinkedHashMap(verifiedEntries)
    }

    private fun persistVerifiedLocked() {
        var encoded = json.encodeToString(verifiedEntries.toMap())
        while (encoded.encodeToByteArray().size.toLong() > MAX_VERIFIED_DISK_BYTES && verifiedEntries.isNotEmpty()) {
            val dropCount = maxOf(1, verifiedEntries.size / 10)
            repeat(dropCount) {
                val eldest = verifiedEntries.keys.firstOrNull() ?: return@repeat
                verifiedEntries.remove(eldest)
            }
            encoded = json.encodeToString(verifiedEntries.toMap())
        }
        if (encoded.encodeToByteArray().size.toLong() <= MAX_VERIFIED_DISK_BYTES) {
            writeUtf8FileAtomic(verifiedStatsFile, encoded)
        }
    }

    private fun ensureVodPrefsLoadedLocked(nowMs: Long) {
        if (vodPrefLoaded) return
        vodPrefLoaded = true
        val raw = readUtf8File(vodTrackPrefsFile) ?: return
        if (raw.encodeToByteArray().size.toLong() !in 1L..MAX_VOD_PREFS_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<List<VodTrackPreferenceEntry>>(raw)
        }.getOrNull() ?: return
        vodPrefEntries.clear()
        for (item in decoded) {
            if (item.scopeKey.isNotBlank() && (nowMs - item.updatedAtMs) <= MAX_VOD_PREFS_AGE_MS) {
                vodPrefEntries[item.scopeKey] = item
                if (vodPrefEntries.size >= MAX_LRU_ENTRIES) break
            }
        }
    }

    private fun persistVodPrefsLocked() {
        var encoded = json.encodeToString(vodPrefEntries.values.toList())
        while (encoded.encodeToByteArray().size.toLong() > MAX_VOD_PREFS_DISK_BYTES && vodPrefEntries.isNotEmpty()) {
            val dropCount = maxOf(1, vodPrefEntries.size / 10)
            repeat(dropCount) {
                val eldest = vodPrefEntries.keys.firstOrNull() ?: return@repeat
                vodPrefEntries.remove(eldest)
            }
            encoded = json.encodeToString(vodPrefEntries.values.toList())
        }
        if (encoded.encodeToByteArray().size.toLong() <= MAX_VOD_PREFS_DISK_BYTES) {
            writeUtf8FileAtomic(vodTrackPrefsFile, encoded)
        }
    }

    private fun ensureVodOffsetsLoadedLocked(nowMs: Long) {
        if (vodOffsetLoaded) return
        vodOffsetLoaded = true
        val raw = readUtf8File(vodCaptionOffsetsFile) ?: return
        if (raw.encodeToByteArray().size.toLong() !in 1L..MAX_VOD_PREFS_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<List<AppleVodCaptionOffsetEntry>>(raw)
        }.getOrNull() ?: return
        vodOffsetEntries.clear()
        for (item in decoded) {
            if (item.scopeKey.isNotBlank() && (nowMs - item.updatedAtMs) <= MAX_VOD_PREFS_AGE_MS) {
                vodOffsetEntries[item.scopeKey] = item.copy(
                    captionOffsetMs = item.captionOffsetMs.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS),
                )
                if (vodOffsetEntries.size >= MAX_LRU_ENTRIES) break
            }
        }
    }

    private fun persistVodOffsetsLocked() {
        var encoded = json.encodeToString(vodOffsetEntries.values.toList())
        while (encoded.encodeToByteArray().size.toLong() > MAX_VOD_PREFS_DISK_BYTES && vodOffsetEntries.isNotEmpty()) {
            val dropCount = maxOf(1, vodOffsetEntries.size / 10)
            repeat(dropCount) {
                val eldest = vodOffsetEntries.keys.firstOrNull() ?: return@repeat
                vodOffsetEntries.remove(eldest)
            }
            encoded = json.encodeToString(vodOffsetEntries.values.toList())
        }
        if (encoded.encodeToByteArray().size.toLong() <= MAX_VOD_PREFS_DISK_BYTES) {
            writeUtf8FileAtomic(vodCaptionOffsetsFile, encoded)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun fileSizeBytes(path: String): Long? = runCatching {
        val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)
            ?: return@runCatching null
        if (attrs[NSFileType] != NSFileTypeRegular) return@runCatching null
        (attrs[NSFileSize] as? NSNumber)?.longLongValue
    }.getOrNull()

    @OptIn(ExperimentalForeignApi::class)
    private fun readUtf8File(path: String): String? = runCatching {
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(path)) return@runCatching null
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
    }.getOrNull()

    @OptIn(ExperimentalForeignApi::class)
    private fun writeUtf8FileAtomic(path: String, content: String): Boolean = runCatching {
        val dir = path.substringBeforeLast('/', "")
        if (dir.isNotEmpty()) {
            NSFileManager.defaultManager.createDirectoryAtPath(
                path = dir,
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            )
        }
        @Suppress("CAST_NEVER_SUCCEEDS")
        (content as NSString).writeToFile(
            path = path,
            atomically = true,
            encoding = NSUTF8StringEncoding,
            error = null,
        )
    }.getOrDefault(false)

    @OptIn(ExperimentalForeignApi::class)
    private fun deleteFile(path: String) {
        runCatching {
            val fm = NSFileManager.defaultManager
            if (fm.fileExistsAtPath(path)) {
                fm.removeItemAtPath(path, error = null)
            }
        }
    }

    private companion object {
        const val LEGACY_SAVED_STATE_PURGED_KEY = "dialbird_migration.legacy_saved_state_purged_v2"
        const val MAX_STARTUP_CACHE_BYTES = 4L * 1024L * 1024L
        const val MAX_LRU_ENTRIES = 500
        const val MAX_VERIFIED_DISK_BYTES = 128L * 1024L
        const val MAX_VERIFIED_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        const val MAX_VOD_PREFS_DISK_BYTES = 256L * 1024L
        const val MAX_VOD_PREFS_AGE_MS = 365L * 24L * 60L * 60L * 1000L
        const val MIN_CAPTION_OFFSET_MS = -10_000
        const val MAX_CAPTION_OFFSET_MS = 10_000

        val SENSITIVE_HEADERS_RE = Regex(
            """(?:^|\b)(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))\s*(?::|=)\s*[^\r\n]+""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )
        val SENSITIVE_DETAILS_RE = Regex(
            """\b(?:bearer|basic)\s+\S+|""" +
                """["']?(?:user(?:name)?|pass(?:word|phrase)?|pwd|token|auth(?:orization)?|api[_-]?key|secret|cookie|mac|exportheadervalue)["']?\s*(?::|=)\s*(?:"[^"\r\n]+"|'[^'\r\n]+'|\S+)|""" +
                """\b(?:[0-9a-f]{2}(?::|-)){5}[0-9a-f]{2}\b|""" +
                """\blocalhost(?::\d{1,5})?(?:/\S*)?\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}

private class AppleSourceSyncPlatform(
    private val reminders: AppleReminderDelegate?,
    private val storePlatform: AppleStorePlatformHost,
    private val playbackActiveProvider: () -> Boolean,
    private val runningRecordingsProvider: () -> Boolean,
    private val periodicScheduler: InProcessPeriodicSyncScheduler,
    private val meteredProvider: () -> Boolean,
    private val onlineProvider: () -> Boolean,
) : SourceSyncPlatform {
    override fun cancelReminderAlarm(reminderId: String) { reminders?.cancel(reminderId) }
    override fun clearVodReplayCache() = Unit
    override fun clearStartupCache() = storePlatform.clearStartupCatalogCache()
    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        storePlatform.saveStartupCatalog(snapshot)
    override fun schedulePeriodicSync(
        intervalHours: Int,
        enabled: Boolean,
        allowMetered: Boolean?,
        forceUpdate: Boolean,
    ) {
        periodicScheduler.configure(
            intervalHours = intervalHours,
            enabled = enabled,
            forceUpdate = forceUpdate,
        )
    }
    override fun hasInternetCapability(): Boolean = onlineProvider()
    override fun isActiveNetworkMetered(): Boolean = meteredProvider()
    override fun isPlaybackActiveOrRecent(): Boolean = playbackActiveProvider()
    override fun hasRunningRecordings(): Boolean = runningRecordingsProvider()
}

class AppleVodDownloadPlatformHost(
    downloadsDirPath: String?,
    private val prefs: PreferencesStore?,
) : VodDownloadPlatformHost {
    constructor(downloadsDirPath: String?) : this(downloadsDirPath = downloadsDirPath, prefs = null)

    private val normalizedDir: String? = downloadsDirPath?.trim()?.takeIf { it.isNotEmpty() }

    @OptIn(ExperimentalForeignApi::class)
    override fun downloadsDirPath(): String? {
        val dir = normalizedDir ?: return null
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(dir)) {
            fm.createDirectoryAtPath(
                dir,
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            )
        }
        return dir
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun deleteLocalFile(path: String): Boolean {
        val clean = path.trim()
        if (clean.isEmpty()) return false
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(clean)) return true
        return fm.removeItemAtPath(clean, error = null)
    }

    override fun maxOfflineStorageBytes(): Long {
        val p = prefs ?: return 0L
        val explicitBytes = p.getLong("plex_offline_max_storage_bytes", 0L)
        if (explicitBytes > 0L) return explicitBytes
        val gb = p.getInt("plex_offline_max_storage_gb", 0)
        return if (gb > 0) gb.toLong() * 1024L * 1024L * 1024L else 0L
    }
}

/**
 * Synchronous Swift-friendly local-media filesystem bridge for Apple targets (G01).
 * Avoids exporting `KotlinSuspendFunction1` batch callbacks across ObjC/SKIE boundaries;
 * [AppleLocalMediaDelegateAdapter] dispatches every call on [Dispatchers.IO] and streams
 * directory entries in bounded chunks with cooperative coroutine cancellation.
 */
interface AppleLocalMediaDirectoryCursor {
    /** null means incomplete traversal. Only an empty batch signals a successful end. */
    fun readBatch(limit: Int): List<LocalMediaFsEntry>?
    fun close()
}

interface AppleLocalMediaDelegate {
    val deviceId: String
    val supportsFolderPicker: Boolean
    val supportsSingleFilePicker: Boolean
    fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult
    fun openDirectory(platformAccessRef: String): AppleLocalMediaDirectoryCursor?
    fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry?
    fun computeLightweightFingerprint(
        platformAccessRef: String,
        relativePath: String,
        providerFileId: String,
        sizeBytes: Long,
    ): String
    fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String?
}

internal class AppleLocalMediaDelegateAdapter(
    private val delegate: AppleLocalMediaDelegate,
) : LocalMediaPlatform {
    override val supportsFolderPicker: Boolean get() = delegate.supportsFolderPicker
    override val supportsSingleFilePicker: Boolean get() = delegate.supportsSingleFilePicker

    override val platformFs: LocalMediaPlatformFs = object : LocalMediaPlatformFs {
        override val deviceId: String get() = delegate.deviceId

        override suspend fun probeRoot(
            platformAccessRef: String,
            scope: LocalRootScope,
        ): LocalRootProbeResult = withContext(Dispatchers.IO) {
            delegate.probeRoot(platformAccessRef, scope)
        }

        override suspend fun enumerateDirectoryBatches(
            platformAccessRef: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            withContext(Dispatchers.IO) {
                val cursor = delegate.openDirectory(platformAccessRef)
                    ?: error("Local media directory is unavailable")
                try {
                    val limit = batchSize.coerceIn(1, 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val batch = cursor.readBatch(limit)
                            ?: error("Local media directory traversal was interrupted")
                        currentCoroutineContext().ensureActive()
                        if (batch.isEmpty()) break
                        onBatch(batch)
                    }
                } finally {
                    cursor.close()
                }
            }
        }

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? =
            withContext(Dispatchers.IO) {
                delegate.inspectSingleFile(platformAccessRef)
            }

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String = withContext(Dispatchers.IO) {
            delegate.computeLightweightFingerprint(
                platformAccessRef = platformAccessRef,
                relativePath = relativePath,
                providerFileId = providerFileId,
                sizeBytes = sizeBytes,
            )
        }

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? =
            delegate.resolvePlayableUri(rootAccessRef, asset)
    }
}

private class DelegatingLocalMediaPlatform(
    initial: LocalMediaPlatform = NoOpLocalMediaPlatform,
) : LocalMediaPlatform {
    private val delegateRef = VmAtomicReference(initial)

    fun setDelegate(platform: LocalMediaPlatform) {
        delegateRef.set(platform)
    }

    override val platformFs: LocalMediaPlatformFs = object : LocalMediaPlatformFs {
        override val deviceId: String get() = delegateRef.get().platformFs.deviceId

        override suspend fun probeRoot(
            platformAccessRef: String,
            scope: LocalRootScope,
        ): LocalRootProbeResult = delegateRef.get().platformFs.probeRoot(platformAccessRef, scope)

        override suspend fun enumerateDirectoryBatches(
            platformAccessRef: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) = delegateRef.get().platformFs.enumerateDirectoryBatches(platformAccessRef, batchSize, onBatch)

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? =
            delegateRef.get().platformFs.inspectSingleFile(platformAccessRef)

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String = delegateRef.get().platformFs.computeLightweightFingerprint(
            platformAccessRef, relativePath, providerFileId, sizeBytes,
        )

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? =
            delegateRef.get().platformFs.resolvePlayableUri(rootAccessRef, asset)
    }

    override val supportsFolderPicker: Boolean get() = delegateRef.get().supportsFolderPicker
    override val supportsSingleFilePicker: Boolean get() = delegateRef.get().supportsSingleFilePicker
    override suspend fun pickFolder(): PickedLocalMediaRef? = delegateRef.get().pickFolder()
    override suspend fun pickSingleFile(): PickedLocalMediaRef? = delegateRef.get().pickSingleFile()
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
    onClearPlexArtworkCache: () -> Unit = {},
    dolbyVisionAvailable: () -> Boolean = { false },
    onLocalPlaybackActive: (Boolean) -> Unit = {},
    platformDownloadsDir: String? = null,
    vodDownloadPlatformHost: VodDownloadPlatformHost? = null,
    reminderDelegate: AppleReminderDelegate? = null,
) {
    private val scopeJob = SupervisorJob()
    private val disposing = VmAtomicBoolean()
    private val connectivity = HostConnectivityGate().also {
        (playbackEngine as? ApplePlaybackEngineBase)?.setConnectivityGate(it)
    }
    private val databaseClosed = CompletableDeferred<Unit>()
    val scope: CoroutineScope = CoroutineScope(scopeJob + Dispatchers.Main)
    val prefs: PreferencesStore = AppleUserDefaultsPreferencesStore(suiteName = preferencesSuiteName)
    private val parentalPrefs: PreferencesStore = AppleUserDefaultsPreferencesStore(
        suiteName = preferencesSuiteName,
        keyPrefix = "dialbird_parental.",
    ).also { isolated ->
        ParentalControls.migrateLegacyKeys(from = prefs, to = isolated)
    }
    private val appleSecretStore: AppleSecretStore = AppleSecretStore(
        keychainStore
            ?: throw IllegalStateException(
                "DialbirdAppleContainer requires a non-null AppleKeychainStringStore; refusing fail-open ephemeral RAM fallback.",
            ),
    )
    val secretStore: SourceSecretProvider = appleSecretStore
    private val smbSecretStore: SmbDvrSecretStore = appleSecretStore
    private val jellyfinSecretStore: JellyfinSecretStore = appleSecretStore
    private val plexSecretStore: PlexSecretStore = appleSecretStore
    private val tmdbSecretStore: TmdbSecretStore = appleSecretStore
    private val userSyncSecretStore: UserSyncSecretStore = appleSecretStore
    private val resolvedVodDownloadHost: VodDownloadPlatformHost = vodDownloadPlatformHost
        ?: AppleVodDownloadPlatformHost(
            downloadsDirPath = platformDownloadsDir?.takeIf { it.isNotBlank() }
                ?: dbPath.substringBeforeLast('/', "").takeIf { it.isNotBlank() }?.let { "$it/vod_downloads" },
            prefs = prefs,
        )
    val db: DialbirdDatabase = DialbirdDatabase.buildAppleDatabase(dbPath = dbPath)
    val localeHost: LocaleHost = AppleLocaleHost(prefs = prefs, onLocaleChanged = onLocaleChanged)
    private val storeRef = VmAtomicReference<DialbirdStore?>(null)
    private val appleStorePlatform = AppleStorePlatformHost(
        syncMessages = strings as? com.dialbird.app.data.ingest.SyncMessageResolver,
        reminderDelegate = reminderDelegate,
        prefs = prefs,
        isTvDeviceFlag = isTvDevice,
        appVersion = appVersion,
        supportsPip = supportsPip,
        keychain = keychainStore,
        sportsBundleJsonLoader = sportsBundleJsonLoader,
        dolbyVisionAvailable = {
            appleDolbyVisionAvailable(storeRef.get()?.currentEngineConfig(), dolbyVisionAvailable)
        },
        storageDirPath = dbPath.substringBeforeLast('/', "").ifBlank { null },
    )
    val storePlatform: StorePlatformHost = appleStorePlatform
    private val periodicSyncScheduler = InProcessPeriodicSyncScheduler(
        scope = scope,
        refresh = { allowWhileBusy ->
            storeRef.get()?.runInProcessPeriodicRefresh(allowWhileBusy) ?: PeriodicRefreshOutcome.DISABLED
        },
    )
    private val parentalControls: ParentalControls = ParentalControls(
        prefs = parentalPrefs,
        messageResolver = strings as? ParentalControlsMessageResolver ?: DefaultParentalMessageResolver,
        elapsed = appleStorePlatform::elapsedRealtimeMs,
        bootCount = appleStorePlatform::bootCount,
    )
    private val appleDvrPlatform = AppleDvrPlatform(
        prefs = prefs,
        delegate = dvrDelegate,
        dbProvider = { db },
        smbSecretStore = smbSecretStore,
    )
    private val localMediaPlatformHolder = DelegatingLocalMediaPlatform()
    val store: DialbirdStore = DialbirdStore(
        parentScope = scope,
        prefs = prefs,
        parental = parentalControls,
        secretStore = secretStore,
        smbSecretStore = smbSecretStore,
        jellyfinSecretStore = jellyfinSecretStore,
        tmdbSecretStore = tmdbSecretStore,
        userSyncSecretStore = userSyncSecretStore,
        vodDownloadPlatform = resolvedVodDownloadHost,
        dbProvider = { db },
        playbackEngine = playbackEngine,
        storePlatform = storePlatform,
        localeHost = localeHost,
        dvrPlatform = appleDvrPlatform,
        reminderAlarms = AppleReminderAlarms(
            parental = parentalControls,
            delegate = reminderDelegate,
            isTvDevice = isTvDevice,
        ),
        sourceSyncPlatform = AppleSourceSyncPlatform(
            reminders = reminderDelegate,
            storePlatform = appleStorePlatform,
            playbackActiveProvider = { playbackEngine.hasActivePlayback() },
            runningRecordingsProvider = {
                storeRef.get()?.uiState?.value?.recordings?.any { it.status == Recording.ACTIVE } == true
            },
            periodicScheduler = periodicSyncScheduler,
            meteredProvider = { !resolvedVodDownloadHost.isWifiConnected() },
            onlineProvider = { connectivity.isOnline },
        ),
        jellyfinPlatform = AppleJellyfinPlatform(
            storePlatform = storePlatform,
            deviceModelName = deviceModelName,
            onClearArtworkCache = onClearJellyfinArtworkCache,
        ),
        plexSecretStore = plexSecretStore,
        plexPlatform = ApplePlexPlatform(
            storePlatform = storePlatform,
            deviceModelName = deviceModelName,
            onClearArtworkCache = onClearPlexArtworkCache,
            isTvDevice = isTvDevice,
        ),
        lanPlatform = AppleLanPlatform(localeHost = localeHost, bridge = lanBridgeDelegate),
        strings = strings,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = Dispatchers.Main.immediate,
        localMediaPlatform = localMediaPlatformHolder,
    ).also { storeRef.set(it) }

    val uiState: StateFlow<MainUiState> get() = store.uiState
    fun homeChannels(state: MainUiState, recentLimit: Int): AppleHomeChannels =
        AppleModelBuilders.homeChannels(state, recentLimit, store.visiblePositions(state.visibleChannels))

    fun sideGuideChannels(state: MainUiState, activeChannelId: String, limit: Int): List<ChannelEntity> {
        val index = if (activeChannelId.isBlank()) -1 else store.visiblePositions(state.visibleChannels)[activeChannelId] ?: -1
        return AppleModelBuilders.sideGuideWindow(state, index, limit)
    }

    fun shelfChannels(state: MainUiState, limit: Int): AppleTopShelfChannels =
        AppleModelBuilders.shelfChannels(state, limit, store.visiblePositions(state.visibleChannels))
    val upNextCountdownSec: StateFlow<Int> get() = store.upNextCountdownSecFlow
    val currentUpNextCountdownSec: Int get() = upNextCountdownSec.value

    private val lastInteractionMs = VmAtomicLong(platformOsElapsedRealtimeMs())
    fun noteParentalActivity() { lastInteractionMs.set(platformOsElapsedRealtimeMs()) }

    private val displaySlots = playbackEngine.slots
    val displayPlaybackActive: Boolean get() = displaySlots.value.values.any {
        it.status == SlotPlaybackStatus.READY && it.playWhenReady && it.isPlaying
    }

    init {
        // The shared activity gate also covers open, paused recordings for sync
        // and reminders. Display wake follows actual local playback separately.
        scope.launch {
            displaySlots.map { displayPlaybackActive }.distinctUntilChanged().collectLatest { onLocalPlaybackActive(it) }
        }
        scope.launch {
            uiState.map { state ->
                Triple(
                    state.parentalIdleRelockMinutes,
                    ParentalIdleRelockPolicy.hasUnlockedState(
                        state.parent.unlocked, state.kidsSettingsUnlocked, state.activeProfile.isKidsProfile,
                    ),
                    ParentalIdleRelockPolicy.isVideoPlaying(state),
                )
            }.distinctUntilChanged().collectLatest { (minutes, unlocked, playing) ->
                noteParentalActivity()
                ParentalIdleRelockPolicy.runTimer(
                    minutes, unlocked, playing,
                    nowMs = { platformOsElapsedRealtimeMs() },
                    lastActivityMs = { lastInteractionMs.get() },
                ) {
                    store.lockKidsSettings()
                    store.lockParentalControls()
                }
            }
        }
    }
    val toastState: StateFlow<ToastState?> get() = store.toastState
    val syncStatusText: StateFlow<String> get() = store.syncStatusText
    val providerHealth: StateFlow<Map<String, ProviderHealth>> get() = store.providerHealth
    val savedGuideSearches: SavedGuideSearches get() = store.savedGuideSearches
    val plexWatchHistoryHubId: String get() = PLEX_WATCH_HISTORY_HUB_ID
    val plexContinueWatchingHubId: String get() = PLEX_CONTINUE_WATCHING_HUB_ID

    /** Reports the device's network path. Playback held during an outage reopens when the path returns. */
    fun setNetworkOnline(online: Boolean) {
        if (connectivity.update(online) && !disposing.get()) store.onConnectivityRestored()
    }

    fun checkProvider(sourceId: String) = store.checkProvider(sourceId)
    fun clearProviderHealth() = store.clearProviderHealth()

    @Throws(Exception::class)
    suspend fun runSavedGuideSearch(
        owner: String,
        search: SavedGuideSearch,
        limit: Int = 150,
    ): List<EpgSearchResult> = store.runSavedGuideSearch(owner = owner, search = search, limit = limit)

    fun editChannelGrouping(profileId: String, edit: ChannelGrouping.Edit) =
        store.editChannelGrouping(profileId = profileId, edit = edit)

    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? =
        store.buildActivePlexSeekPreview(positionMs)

    fun buildActiveJellyfinTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? =
        store.buildActiveJellyfinTrickplayTileSpec(positionMs)

    fun setJellyfinSkipSegmentMode(mode: JellyfinSkipSegmentMode) =
        store.setJellyfinSkipSegmentMode(mode)

    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? =
        store.evaluateJellyfinAutoSkipAtPosition(positionMs)

    fun setMultiViewLayoutPreset(preset: MultiViewLayoutPreset) =
        store.setMultiViewLayoutPreset(preset)

    fun setVideoDecoderMode(mode: VideoDecoderMode) =
        store.setVideoDecoderMode(mode)

    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) =
        store.setChannelDecoderOverride(channelId, mode)

    fun refreshDispatcharrDvr(silent: Boolean = true) =
        store.refreshDispatcharrDvr(silent)

    @Throws(Exception::class)
    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int,
        postPaddingMin: Int,
    ): String? = store.scheduleDispatcharrRecording(
        channel = channel,
        title = title,
        startMs = startMs,
        endMs = endMs,
        prePaddingMin = prePaddingMin,
        postPaddingMin = postPaddingMin,
    )

    val offlineStorageCapGb: Int
        get() = prefs.getInt("plex_offline_max_storage_gb", 0).coerceAtLeast(0)

    val maxOfflineStorageBytes: Long
        get() {
            val explicitBytes = prefs.getLong("plex_offline_max_storage_bytes", 0L)
            if (explicitBytes > 0L) return explicitBytes
            val gb = offlineStorageCapGb
            return if (gb > 0) gb.toLong() * 1024L * 1024L * 1024L else 0L
        }

    fun setOfflineStorageCapGb(gb: Int): Boolean {
        val st = store.uiState.value
        if (st.isMutationRestricted || st.isProfileSelectionRequired) return false
        val clamped = gb.coerceIn(0, 1024)
        return prefs.edit {
            putInt("plex_offline_max_storage_gb", clamped)
            remove("plex_offline_max_storage_bytes")
        }
    }

    // Profiles & Kids Mode
    val activeProfile: UserProfileEntity get() = store.uiState.value.activeProfile
    val profiles: List<UserProfileEntity> get() = store.uiState.value.profiles
    val showProfilePicker: Boolean get() = store.uiState.value.showProfilePicker
    val isProfileSelectionRequired: Boolean get() = store.uiState.value.isProfileSelectionRequired
    val isKidsModeRestricted: Boolean get() = store.uiState.value.isKidsModeRestricted

    fun openProfilePicker() = store.openProfilePicker()
    fun dismissProfilePicker() = store.dismissProfilePicker()

    @Throws(Exception::class)
    suspend fun switchProfile(profileId: String, pinInput: String? = null, targetPinInput: String? = null): Boolean =
        store.switchProfile(profileId, pinInput, targetPinInput)

    @Throws(Exception::class)
    suspend fun createProfile(
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Boolean = false,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
    ): UserProfileEntity = store.createProfile(
        name = name,
        avatarColor = avatarColor,
        isKidsProfile = isKidsProfile,
        allowedGroupsJson = allowedGroupsJson,
        countryFilterJson = countryFilterJson,
        pin = pin,
    )

    @Throws(Exception::class)
    suspend fun updateProfile(
        profileId: String,
        name: String? = null,
        avatarColor: String? = null,
        isKidsProfile: Boolean? = null,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        clearPin: Boolean = false,
        clearAllowedGroups: Boolean = false,
        clearCountryFilter: Boolean = false,
        authPin: String? = null,
    ): UserProfileEntity? = store.updateProfile(
        profileId = profileId,
        name = name,
        avatarColor = avatarColor,
        isKidsProfile = isKidsProfile,
        allowedGroupsJson = allowedGroupsJson,
        countryFilterJson = countryFilterJson,
        pin = pin,
        clearPin = clearPin && pin.isNullOrBlank(),
        clearAllowedGroups = clearAllowedGroups,
        clearCountryFilter = clearCountryFilter,
        authPin = authPin,
    )

    @Throws(Exception::class)
    suspend fun deleteProfile(profileId: String, authPin: String? = null): Boolean = store.deleteProfile(profileId, authPin)
    @Throws(Exception::class)
    suspend fun unlockKidsSettings(pinInput: String?): Boolean = store.unlockKidsSettings(pinInput)
    /** D-19 step 1: verifies the Kids-exit (parent/admin) PIN without switching profiles. */
    @Throws(Exception::class)
    suspend fun verifyKidsExitPin(pinInput: String?): Boolean = store.verifyKidsExitPin(pinInput)
    fun lockKidsSettings() = store.lockKidsSettings()

    // Manual Catch-Up & Diagnostics
    val catchupDiagnostics: CatchupDiagnosticsState get() = store.uiState.value.catchupDiagnostics
    fun playManualCatchup(channel: ChannelEntity, startEpochSec: Long, durationMinutes: Int = 120) =
        store.playManualCatchup(channel, startEpochSec, durationMinutes)
    fun runCatchupDiagnostics(channel: ChannelEntity) = store.runCatchupDiagnostics(channel)
    fun dismissCatchupDiagnostics() = store.dismissCatchupDiagnostics()

    // Audio Boost & Dual Engine Preference
    val audioGainPercent: Int get() = store.uiState.value.audioGainPercent
    val playbackEnginePreference: PlaybackEnginePreference get() = store.uiState.value.playbackEnginePreference
    val activeEngineBackend: String get() = store.uiState.value.singlePlayer.activeEngineBackend

    fun setAudioGainPercent(percent: Int, channelId: String? = null) =
        store.setAudioGainPercent(percent, channelId)
    fun setPlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String? = null) =
        store.setPlaybackEnginePreference(pref, channelId)

    // Jellyfin MediaSegments
    val activeMediaSegments: List<JellyfinMediaSegment> get() = store.uiState.value.singlePlayer.activeMediaSegments
    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? = store.activeSkipSegment(positionMs)
    fun skipActiveMediaSegment() = store.skipActiveMediaSegment()

    // Offline VOD Downloads
    val vodDownloads: List<VodDownloadEntity> get() = store.uiState.value.vodDownloads
    fun enqueueIptvVodDownload(item: VodCatalogItem, episode: VodEpisodeItem? = null): String =
        store.enqueueIptvVodDownload(item, episode)
    fun enqueueJellyfinDownload(item: JellyfinItem) = store.enqueueJellyfinDownload(item)
    fun pauseVodDownload(downloadId: String) = store.pauseVodDownload(downloadId)
    fun resumeVodDownload(downloadId: String) = store.resumeVodDownload(downloadId)
    fun deleteVodDownload(downloadId: String) = store.deleteVodDownload(downloadId)
    fun playOfflineDownload(downloadId: String) = store.playOfflineDownload(downloadId)

    // Opt-In TMDB Enrichment & Cast Filter
    val tmdbConfigured: Boolean get() = store.uiState.value.tmdbConfigured
    val tmdbMetadataByKey: Map<String, VodMetadataCacheEntity> get() = store.uiState.value.tmdbMetadataByKey
    val personFilterQuery: String get() = store.uiState.value.personFilterQuery

    fun setTmdbReadToken(token: String) = store.setTmdbReadToken(token)
    fun enrichVodMetadata(kind: VodKind, title: String, year: String = "") =
        store.enrichVodMetadata(kind, title, year)
    fun filterVodByPerson(personName: String) = store.filterVodByPerson(personName)
    fun filteredIptvVodItems(): List<VodCatalogItem> = store.filteredIptvVodItems()
    fun filteredJellyfinBrowseItems(): List<JellyfinItem> = store.filteredJellyfinBrowseItems()

    // Self-Hosted Encrypted User Sync
    val userSyncConfig: UserSyncConfig get() = store.uiState.value.userSyncConfig
    val userSyncStatus: UserSyncStatus get() = store.uiState.value.userSyncStatus

    @Throws(Exception::class)
    suspend fun saveUserSyncConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = null,
        passphrase: String? = null,
    ): Boolean = store.saveUserSyncConfig(config, passwordOrToken, passphrase)
    fun clearUserSyncConfig() = store.clearUserSyncConfig()
    @Throws(Exception::class)
    suspend fun testUserSyncConnectionNow(): Boolean = store.testUserSyncConnectionNow()
    fun syncNowWithUserRemote() = store.syncNowWithUserRemote()
    @Throws(Exception::class)
    suspend fun syncNowWithUserRemoteAsync(): UserSyncResult = store.syncNowWithUserRemoteAsync()
    @Throws(Exception::class)
    suspend fun confirmPendingParentalRelaxationSync(authPin: String, reviewId: Long): UserSyncResult =
        store.confirmPendingParentalRelaxationSync(authPin, reviewId)
    fun dismissPendingParentalRelaxationSync(reviewId: Long) = store.dismissPendingParentalRelaxationSync(reviewId)

    @Throws(Exception::class)
    suspend fun reconcileCompanionRecordings(items: List<Recording>) =
        appleDvrPlatform.reconcileCompanionRows(items)

    fun onForeground() {
        store.onForegroundStart()
        periodicSyncScheduler.nudge()
    }
    fun onBackground(keepLiveAudioAlive: Boolean = false, keepPictureInPicture: Boolean = false) =
        store.onBackgroundStop(
            keepLiveAudioAlive = keepLiveAudioAlive,
            keepPictureInPicture = keepPictureInPicture,
        )
    fun beginSavedRecordingPipSession(): Long = store.beginSavedRecordingPipSession()
    fun currentSavedRecordingPipToken(): Long = store.currentSavedRecordingPipToken()
    fun onPictureInPictureStoppedWhileBackgrounded() = store.onPictureInPictureStoppedWhileBackgrounded()

    fun onPictureInPictureStoppedWhileBackgrounded(generation: Long?) =
        store.onPictureInPictureStoppedWhileBackgrounded(generation)

    // ==================== WAVE 2B APPLE BRIDGE WRAPPERS (D06, T01, T05, P01, P05, S01-S04, G01-G03) ====================

    fun handleReminderDeepLink(
        reminderId: String,
        channelId: String = "",
        gameId: String = "",
        expectedTriggerEpochSec: Long? = null,
    ) = store.handleReminderDeepLink(reminderId, channelId, gameId, expectedTriggerEpochSec)

    @Throws(Exception::class)
    suspend fun acceptHeldGuideFeed(sourceId: String, feedKey: String = "*") =
        store.acceptHeldGuideFeed(sourceId, feedKey)

    fun confirmPlayPlexOfflineAlternate() = store.confirmPlayPlexOfflineAlternate()

    fun dismissPlexOfflineAlternatePrompt() = store.dismissPlexOfflineAlternatePrompt()

    fun downloadActiveIptvVodItem(): Boolean = store.downloadActiveIptvVodItem()

    @Throws(Exception::class)
    suspend fun persistSelectedPartStreams(
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = false,
    ): Boolean = store.plexController.persistSelectedPartStreams(
        partId = partId,
        audioStreamId = audioStreamId,
        subtitleStreamId = subtitleStreamId,
        allParts = allParts,
    )

    // Local Media (G01)
    fun setLocalMediaPlatform(platform: LocalMediaPlatform) {
        localMediaPlatformHolder.setDelegate(platform)
    }

    @Throws(Exception::class)
    suspend fun localMediaAccessRefs(): List<String> = withContext(Dispatchers.IO) {
        db.localMediaDao().getAllRoots().map { it.platformAccessRef }
    }

    fun setLocalMediaDelegate(delegate: AppleLocalMediaDelegate) {
        localMediaPlatformHolder.setDelegate(AppleLocalMediaDelegateAdapter(delegate))
    }

    @Throws(Exception::class)
    suspend fun openLocalMediaSingleFile(
        platformAccessRef: String,
        displayName: String? = null,
    ): Boolean = store.openLocalMediaSingleFile(platformAccessRef, displayName)

    @Throws(Exception::class)
    suspend fun addLocalMediaRoot(
        platformAccessRef: String,
        displayName: String,
    ): LocalMediaRootEntity = store.addLocalMediaRoot(platformAccessRef, displayName)

    fun scanLocalMediaRoot(rootId: String) {
        store.scanLocalMediaRoot(rootId)
    }

    fun cancelLocalMediaScan() = store.cancelLocalMediaScan()

    @Throws(Exception::class)
    suspend fun reconnectLocalMediaRoot(
        rootId: String,
        newPlatformAccessRef: String,
        newDisplayName: String? = null,
    ): Boolean = store.reconnectLocalMediaRoot(rootId, newPlatformAccessRef, newDisplayName)

    @Throws(Exception::class)
    suspend fun forgetLocalMediaRoot(
        rootId: String,
        clearProgress: Boolean = false,
    ) = store.forgetLocalMediaRoot(rootId, clearProgress)

    fun playLocalMediaEdition(editionId: String, startOver: Boolean = false) =
        store.playLocalMediaEdition(editionId, startOver)

    // Cross-Provider Work Copy Chooser (G02)
    fun openUnifiedContinueWatchingCopy(copy: WorkCopyOption, startOver: Boolean = false): Boolean =
        store.openUnifiedContinueWatchingCopy(copy, startOver)

    @Throws(Exception::class)
    suspend fun groupWorkCopies(copyKeys: List<String>, targetGroupId: String) =
        store.groupWorkCopies(copyKeys, targetGroupId)

    @Throws(Exception::class)
    suspend fun ungroupWorkCopy(copyKey: String) =
        store.ungroupWorkCopy(copyKey)

    @Throws(Exception::class)
    suspend fun resetWorkCopyGroupingOverride(copyKey: String) =
        store.resetWorkCopyGroupingOverride(copyKey)

    @Throws(Exception::class)
    suspend fun refreshUnifiedWorkCopyGroups(): List<UnifiedWorkCopyGroup> =
        store.refreshUnifiedWorkCopyGroups()

    // Playback Route & Recovery Diagnostics (G03)
    val playbackDiagnosticsState: StateFlow<PlaybackDiagnosticsUiState>
        get() = store.playbackDiagnosticsFlow

    fun buildRedactedPlaybackDetailsText(): String =
        store.buildRedactedPlaybackDetailsText()

    fun onChannelLogoLoadFailed(channelId: String, sourceId: String = "") =
        store.onChannelLogoLoadFailed(channelId, sourceId)

    // Personalization Health & Offline Outbox Resolution (S01 / S03 / S04 / P03)
    fun repairPersonalizationStore(
        watchlist: Boolean,
        followed: Boolean,
        keepRecoverableBase: Boolean,
    ): PersonalizationHealthState = store.repairPersonalizationStore(
        watchlist = watchlist,
        followed = followed,
        keepRecoverableBase = keepRecoverableBase,
    )

    fun repairPersonalizationPerStore(
        repairWatchlist: Boolean,
        keepWatchlistBase: Boolean,
        repairFollowed: Boolean,
        keepFollowedBase: Boolean,
    ): PersonalizationHealthState = store.repairPersonalizationPerStore(
        repairWatchlist = repairWatchlist,
        keepWatchlistBase = keepWatchlistBase,
        repairFollowed = repairFollowed,
        keepFollowedBase = keepFollowedBase,
    )

    @Throws(Exception::class)
    suspend fun refreshOutboxSyncStatus(): OutboxSyncStatus = store.refreshOutboxSyncStatus()

    @Throws(Exception::class)
    suspend fun resolveOutboxConflictUseLocal(entry: PlexOfflineProgressOutboxEntity): Boolean =
        store.resolveOutboxConflictUseLocal(entry)

    @Throws(Exception::class)
    suspend fun resolveOutboxConflictUseServer(entry: PlexOfflineProgressOutboxEntity): Boolean =
        store.resolveOutboxConflictUseServer(entry)

    @Throws(Exception::class)
    suspend fun retryBlockedOutboxEntry(entry: PlexOfflineProgressOutboxEntity): Boolean =
        store.retryBlockedOutboxEntry(entry)

    // Dispatcharr Pending Bookings (D01)
    @Throws(Exception::class)
    suspend fun dismissPendingDispatcharrBooking(requestId: String) =
        store.dismissPendingDispatcharrBooking(requestId)

    @Throws(Exception::class)
    suspend fun retryPendingDispatcharrBooking(requestId: String): String? =
        store.retryPendingDispatcharrBooking(requestId)

    @Throws(Exception::class)
    suspend fun reconcilePendingDispatcharrBookings(sourceId: String? = null) =
        store.reconcilePendingDispatcharrBookings(sourceId)

    fun dispose() {
        if (!disposing.compareAndSet(false, true)) return
        try {
            periodicSyncScheduler.stop()
            store.onCleared()
        } finally {
            storeRef.set(null)
            // Cancellation alone can leave a Room statement executing on an IO worker.
            // Wait for all children without blocking Main, which some of them need to finish.
            scopeJob.invokeOnCompletion {
                try {
                    db.close()
                    databaseClosed.complete(Unit)
                } catch (failure: Throwable) {
                    databaseClosed.completeExceptionally(failure)
                }
            }
            scopeJob.cancel()
        }
    }

    /** For callers that need to remove or reopen the database immediately after shutdown. */
    @Throws(Exception::class)
    suspend fun disposeAndJoin() {
        withContext(Dispatchers.Main.immediate) { dispose() }
        databaseClosed.await()
    }
}
