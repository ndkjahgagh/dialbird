package com.dialbird.app.data.config

import com.dialbird.app.data.db.UserProfileEntity
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Platform-neutral key/value preferences abstraction so configuration, parental controls,
 * and catalog sync modules run identically on Android, Desktop/JVM, and Apple.
 */
interface PreferencesStore {
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun getString(key: String, defaultValue: String? = null): String?
    fun getStringSet(key: String, defaultValue: Set<String> = emptySet()): Set<String>
    fun contains(key: String): Boolean
    fun edit(commit: Boolean = false, block: PreferencesEditor.() -> Unit): Boolean
}

interface PreferencesEditor {
    fun putBoolean(key: String, value: Boolean): PreferencesEditor
    fun putInt(key: String, value: Int): PreferencesEditor
    fun putLong(key: String, value: Long): PreferencesEditor
    fun putString(key: String, value: String?): PreferencesEditor
    fun putStringSet(key: String, value: Set<String>): PreferencesEditor
    fun remove(key: String): PreferencesEditor
    fun clear(): PreferencesEditor
}

/** Thread-safe in-memory [PreferencesStore] suitable for unit tests and ephemeral sessions. */
class InMemoryPreferencesStore : PreferencesStore {
    private val lock = SynchronizedObject()
    private val values = LinkedHashMap<String, Any?>()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(lock) {
        values[key] as? Boolean ?: defaultValue
    }

    override fun getInt(key: String, defaultValue: Int): Int = synchronized(lock) {
        values[key] as? Int ?: defaultValue
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        values[key] as? Long ?: defaultValue
    }

    override fun getString(key: String, defaultValue: String?): String? = synchronized(lock) {
        if (key in values) values[key] as? String else defaultValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = synchronized(lock) {
        (values[key] as? Set<String>)?.toSet() ?: defaultValue
    }

    override fun contains(key: String): Boolean = synchronized(lock) { key in values }

    override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
        synchronized(lock) {
            val staged = LinkedHashMap(values)
            val editor = object : PreferencesEditor {
                override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }
                override fun putInt(key: String, value: Int) = apply { staged[key] = value }
                override fun putLong(key: String, value: Long) = apply { staged[key] = value }
                override fun putString(key: String, value: String?) = apply {
                    if (value == null) staged.remove(key) else staged[key] = value
                }
                override fun putStringSet(key: String, value: Set<String>) = apply {
                    staged[key] = value.toSet()
                }
                override fun remove(key: String) = apply { staged.remove(key) }
                override fun clear() = apply { staged.clear() }
            }
            editor.block()
            values.clear()
            values.putAll(staged)
            return true
        }
    }
}

/** Canonical preference keys for module gating across Android, Desktop, and Apple targets. */
object ModulePreferenceKeys {
    const val KEY_ENABLED_APP_MODULES_JSON = "enabled_app_modules_json"
    const val KEY_MODULES_CONFIGURED = "modules_configured"
    const val KEY_IPTV_VOD_ENABLED = "iptv_vod_enabled"

    const val PREF_MODULE_IPTV_LIVE = "pref_module_iptv_live"
    const val PREF_MODULE_SPORTS = "pref_module_sports"
    const val PREF_MODULE_DVR = "pref_module_dvr"
    const val PREF_MODULE_PLEX = "pref_module_plex"
    const val PREF_MODULE_JELLYFIN = "pref_module_jellyfin"

    const val DESKTOP_MODULE_IPTV_LIVE = "module_iptv_live_enabled"
    const val DESKTOP_MODULE_SPORTS = "module_sports_enabled"
    const val DESKTOP_MODULE_DVR = "module_dvr_enabled"
    const val DESKTOP_MODULE_PLEX = "module_plex_enabled"
    const val DESKTOP_MODULE_JELLYFIN = "module_jellyfin_enabled"
}

/** Observed saved data signals used to safely infer enabled modules on v3.3.0 upgrade or backup restore. */
data class ModuleUpgradeSignals(
    val onboardingCompleted: Boolean = false,
    val hasIptvSources: Boolean = false,
    val hasDvrData: Boolean = false,
    val hasMyTeams: Boolean = false,
    val iptvVodConfigured: Boolean = false,
    val plexConfigured: Boolean = false,
    val jellyfinConfigured: Boolean = false,
    val explicitModulesOverride: EnabledAppModules? = null,
    val isPreToggleBackupRestore: Boolean = false,
)

/**
 * Shared multiplatform module-gating persistence and upgrade/restore inference policy.
 * Preserves explicit user `false` choices once persisted, while inferring `enabled = true`
 * when upgrading from v3.3.0 or restoring pre-toggle payloads that lack explicit module keys.
 */
object ModuleGatingPolicy {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun readExplicitFlagOrNull(prefs: PreferencesStore, vararg keys: String): Boolean? {
        for (key in keys) {
            if (prefs.contains(key)) {
                return prefs.getBoolean(key, false)
            }
        }
        return null
    }

    fun readPersistedModulesOrNull(prefs: PreferencesStore): EnabledAppModules? {
        val raw = prefs.getString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, null)
            ?.takeIf { it.isNotBlank() }
        if (raw != null) {
            val decoded = runCatching { json.decodeFromString<EnabledAppModules>(raw) }.getOrNull()
            if (decoded != null) return decoded.ensureValidSelection()
        }
        if (!prefs.getBoolean(ModulePreferenceKeys.KEY_MODULES_CONFIGURED, false)) {
            return null
        }
        val iptvLive = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE,
            ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE,
        ) ?: true
        val sportsHub = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_SPORTS,
            ModulePreferenceKeys.DESKTOP_MODULE_SPORTS,
        ) ?: true
        val dvrRecordings = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_DVR,
            ModulePreferenceKeys.DESKTOP_MODULE_DVR,
        ) ?: true
        val iptvVod = readExplicitFlagOrNull(prefs, ModulePreferenceKeys.KEY_IPTV_VOD_ENABLED) ?: false
        val plex = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_PLEX,
            ModulePreferenceKeys.DESKTOP_MODULE_PLEX,
        ) ?: false
        val jellyfin = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_JELLYFIN,
            ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN,
        ) ?: false
        return EnabledAppModules(
            iptvLive = iptvLive,
            sportsHub = sportsHub,
            dvrRecordings = dvrRecordings,
            iptvVod = iptvVod,
            plex = plex,
            jellyfin = jellyfin,
        ).ensureValidSelection()
    }

    internal fun writeModulesToEditor(
        editor: PreferencesEditor,
        modules: EnabledAppModules,
        configured: Boolean = true,
    ): EnabledAppModules {
        val normalized = modules.ensureValidSelection()
        val encoded = json.encodeToString(normalized)
        editor.putString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, encoded)
        editor.putBoolean(ModulePreferenceKeys.KEY_MODULES_CONFIGURED, configured)
        editor.putBoolean(ModulePreferenceKeys.KEY_IPTV_VOD_ENABLED, normalized.iptvVod)
        editor.putBoolean(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE, normalized.iptvLive)
        editor.putBoolean(ModulePreferenceKeys.PREF_MODULE_SPORTS, normalized.effectiveSports)
        editor.putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, normalized.effectiveDvr)
        editor.putBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, normalized.plex)
        editor.putBoolean(ModulePreferenceKeys.PREF_MODULE_JELLYFIN, normalized.jellyfin)
        editor.putBoolean(ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE, normalized.iptvLive)
        editor.putBoolean(ModulePreferenceKeys.DESKTOP_MODULE_SPORTS, normalized.effectiveSports)
        editor.putBoolean(ModulePreferenceKeys.DESKTOP_MODULE_DVR, normalized.effectiveDvr)
        editor.putBoolean(ModulePreferenceKeys.DESKTOP_MODULE_PLEX, normalized.plex)
        editor.putBoolean(ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN, normalized.jellyfin)
        return normalized
    }

    fun persistModules(
        prefs: PreferencesStore,
        modules: EnabledAppModules,
        configured: Boolean = true,
        commit: Boolean = false,
    ) {
        // P1-47 & S02: Write JSON + legacy boolean keys + personalization revision in a single atomic edit block.
        UxPreferencesStore.withPersonalizationLock {
            prefs.edit(commit = commit) {
                writeModulesToEditor(this, modules, configured = configured)
                UxPreferencesStore.bumpPersonalizationRevisionLocked(prefs, this)
            }
        }
    }

    fun isDvrModuleEnabledInPrefs(prefs: PreferencesStore): Boolean {
        // P1-47: Align precedence with readPersistedModulesOrNull (JSON blob first, legacy flags fallback).
        readPersistedModulesOrNull(prefs)?.let { return it.effectiveDvr }
        val explicitIptv = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE,
            ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE,
        )
        val explicitDvr = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_DVR,
            ModulePreferenceKeys.DESKTOP_MODULE_DVR,
        )
        if (explicitIptv != null || explicitDvr != null) {
            return (explicitIptv ?: true) && (explicitDvr ?: true)
        }
        return true
    }

    /**
     * WP-01: Returns true ONLY when the user has explicitly persisted DVR enabled (either in the
     * unified module JSON or legacy module flags). Clean/uninitialized and quarantined preference
     * files return false so background logon tasks are not registered before user consent.
     */
    fun isDvrExplicitlyEnabledInPrefs(prefs: PreferencesStore): Boolean {
        readPersistedModulesOrNull(prefs)?.let { return it.effectiveDvr }
        val explicitIptv = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE,
            ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE,
        )
        val explicitDvr = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_DVR,
            ModulePreferenceKeys.DESKTOP_MODULE_DVR,
        )
        if (explicitDvr != null) {
            return (explicitIptv ?: true) && explicitDvr
        }
        return false
    }

    fun resolveModulesForUpgradeOrRestore(
        prefs: PreferencesStore,
        currentModules: EnabledAppModules,
        modulesAlreadyConfigured: Boolean,
        signals: ModuleUpgradeSignals,
    ): Pair<EnabledAppModules, Boolean> {
        signals.explicitModulesOverride?.let { explicit ->
            return explicit.ensureValidSelection() to true
        }

        if (signals.isPreToggleBackupRestore) {
            val inferred = if (!modulesAlreadyConfigured) {
                val hasAnyVodConfigured = signals.plexConfigured || signals.jellyfinConfigured || signals.iptvVodConfigured
                val iptvLive = signals.hasIptvSources || signals.hasDvrData || signals.onboardingCompleted || !hasAnyVodConfigured
                EnabledAppModules(
                    iptvLive = iptvLive,
                    sportsHub = iptvLive,
                    dvrRecordings = iptvLive && (signals.hasDvrData || signals.onboardingCompleted),
                    iptvVod = signals.iptvVodConfigured,
                    plex = signals.plexConfigured,
                    jellyfin = signals.jellyfinConfigured,
                )
            } else {
                val base = readPersistedModulesOrNull(prefs) ?: currentModules
                val nextIptv = base.iptvLive || signals.hasIptvSources || signals.hasDvrData
                val nextDvr = base.dvrRecordings || (nextIptv && signals.hasDvrData)
                val nextSports = base.sportsHub || (nextIptv && (signals.hasIptvSources || signals.hasMyTeams))
                EnabledAppModules(
                    iptvLive = nextIptv,
                    sportsHub = nextSports,
                    dvrRecordings = nextDvr,
                    iptvVod = base.iptvVod || signals.iptvVodConfigured,
                    plex = base.plex || signals.plexConfigured,
                    jellyfin = base.jellyfin || signals.jellyfinConfigured,
                    pinPlexRail = base.pinPlexRail,
                )
            }
            return inferred.ensureValidSelection() to true
        }

        val persisted = readPersistedModulesOrNull(prefs)
        if (modulesAlreadyConfigured && persisted != null) {
            return persisted.ensureValidSelection() to true
        }

        val explicitIptv = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE,
            ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE,
        )
        val explicitSports = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_SPORTS,
            ModulePreferenceKeys.DESKTOP_MODULE_SPORTS,
        )
        val explicitDvr = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_DVR,
            ModulePreferenceKeys.DESKTOP_MODULE_DVR,
        )
        val explicitVod = readExplicitFlagOrNull(prefs, ModulePreferenceKeys.KEY_IPTV_VOD_ENABLED)
        val explicitPlex = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_PLEX,
            ModulePreferenceKeys.DESKTOP_MODULE_PLEX,
        )
        val explicitJellyfin = readExplicitFlagOrNull(
            prefs,
            ModulePreferenceKeys.PREF_MODULE_JELLYFIN,
            ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN,
        )
        val hasAnyPartialExplicitKey = listOf(
            explicitIptv,
            explicitSports,
            explicitDvr,
            explicitVod,
            explicitPlex,
            explicitJellyfin,
        ).any { it != null }
        val hasLegacyData = signals.onboardingCompleted ||
            signals.hasIptvSources ||
            signals.hasDvrData ||
            signals.iptvVodConfigured ||
            signals.plexConfigured ||
            signals.jellyfinConfigured

        if (!hasLegacyData && !hasAnyPartialExplicitKey) {
            return currentModules to false
        }

        val inferredIptv = explicitIptv ?: (
            signals.hasIptvSources ||
                signals.hasDvrData ||
                signals.onboardingCompleted ||
                !(signals.plexConfigured || signals.jellyfinConfigured)
            )
        val inferredSports = explicitSports ?: inferredIptv
        val inferredDvr = explicitDvr ?: (signals.hasDvrData || signals.onboardingCompleted)
        val inferredVod = explicitVod ?: signals.iptvVodConfigured
        val inferredPlex = explicitPlex ?: signals.plexConfigured
        val inferredJellyfin = explicitJellyfin ?: signals.jellyfinConfigured

        val inferred = EnabledAppModules(
            iptvLive = inferredIptv,
            sportsHub = inferredSports,
            dvrRecordings = inferredDvr,
            iptvVod = inferredVod,
            plex = inferredPlex,
            jellyfin = inferredJellyfin,
            pinPlexRail = currentModules.pinPlexRail,
        ).ensureValidSelection()
        return inferred to true
    }
}

/** Canonical preference keys for v3.4.0 synced UX settings, watchlist, follow rules, and diagnostics. */
object UxPreferenceKeys {
    const val KEY_SHOW_FORMAT_BADGES = "pref_show_format_badges"
    const val KEY_SUB_USE_MARGINS = "pref_sub_use_margins"
    const val KEY_SIMPLE_TV_MODE = "pref_simple_tv_mode"
    const val KEY_REWIND_ON_RESUME_SEC = "pref_rewind_on_resume_sec"
    const val KEY_WATCHED_THRESHOLD_PERCENT = "pref_watched_threshold_percent"
    const val KEY_DOH_ENABLED = "pref_doh_enabled"
    const val KEY_DOH_PROVIDER = "pref_doh_provider"
    const val KEY_UX_SETTINGS_UPDATED_AT_MS = "pref_ux_settings_updated_at_ms"
    const val KEY_VOD_WATCHLIST_JSON = "pref_vod_watchlist_json"
    const val KEY_FOLLOWED_PROGRAMMES_JSON = "pref_followed_programmes_json"
    const val KEY_SPEED_TEST_CLEARED = "pref_speed_test_cleared_ms"
    const val KEY_SPEED_TEST_HISTORY_JSON = "pref_speed_test_history_json"
    /** Monotonic revision incremented atomically on every personalization write (S02). */
    const val KEY_PERSONALIZATION_REVISION = "personalization_revision"
    /** Separate monotonic revision incremented atomically on tombstone metadata writes (S02). */
    const val KEY_TOMBSTONE_REVISION = "sync_tombstone_revision"
}

/** Explicit health state of a persisted household personalization store (S01). */
enum class PersonalizationStoreHealthState {
    ABSENT,
    VALID,
    RECOVERABLE_BASE,
    UNREADABLE_BASE,
}

/** Returns the monotonic personalization revision for this [PreferencesStore] (S02). */
fun PreferencesStore.personalizationRevision(): Long = UxPreferencesStore.personalizationRevision(this)

/** Returns the monotonic sync tombstone revision for this [PreferencesStore] (S02). */
fun PreferencesStore.tombstoneRevision(): Long = UxPreferencesStore.tombstoneRevision(this)

/**
 * Explicit four-state read outcome for persisted household personalization stores
 * (VOD watchlist and Followed Programmes) so corrupt edit journals or base snapshots
 * are never confused with an empty list (S01).
 */
sealed class PersonalizationReadResult<out T> {
    data object Absent : PersonalizationReadResult<Nothing>()
    data class Valid<T>(val items: List<T>) : PersonalizationReadResult<T>()
    data class RecoverableBase<T>(
        val baseItems: List<T>,
        val rawBase: String,
        val rawEdits: String,
    ) : PersonalizationReadResult<T>()

    data class UnreadableBase(
        val rawBase: String?,
        val rawEdits: String?,
    ) : PersonalizationReadResult<Nothing>()

    val healthState: PersonalizationStoreHealthState
        get() = when (this) {
            Absent -> PersonalizationStoreHealthState.ABSENT
            is Valid -> PersonalizationStoreHealthState.VALID
            is RecoverableBase -> PersonalizationStoreHealthState.RECOVERABLE_BASE
            is UnreadableBase -> PersonalizationStoreHealthState.UNREADABLE_BASE
        }

    val isDamaged: Boolean
        get() = this is RecoverableBase || this is UnreadableBase

    val recoverableItemCount: Int
        get() = when (this) {
            is RecoverableBase -> baseItems.size
            Absent, is Valid, is UnreadableBase -> 0
        }

    /** True only when a valid base snapshot with at least one recoverable item exists (S01). */
    val canKeepRecoverableBase: Boolean
        get() = this is RecoverableBase && baseItems.isNotEmpty()

    val readableItems: List<T>
        get() = when (this) {
            is Valid -> items
            is RecoverableBase -> baseItems
            Absent, is UnreadableBase -> emptyList()
        }
}

/** Thrown when a bulk replace or sync attempts to overwrite a damaged personalization store before repair (S01). */
class CorruptPersonalizationStoreException(
    val storeKey: String,
    message: String,
) : IllegalStateException(message)

/**
 * Multiplatform persistence helpers for synced UX preferences, profile-scoped VOD watchlist,
 * Follow-a-Programme rules, and Speed Test / Diagnostics history without any Room schema bump.
 */
object UxPreferencesStore {
    const val MAX_VOD_WATCHLIST_ITEMS = ConfigBackupCodec.MAX_VOD_WATCHLIST
    const val MAX_FOLLOWED_PROGRAMMES = ConfigBackupCodec.MAX_FOLLOWED_PROGRAMMES
    private const val MAX_ACTIVE_WATCHLIST_ITEMS = MAX_VOD_WATCHLIST_ITEMS
    private const val MAX_ACTIVE_FOLLOWED_RULES = MAX_FOLLOWED_PROGRAMMES
    // Every active item can be removed between two syncs, and a forgotten removal is undone by the next one.
    private const val MAX_WATCHLIST_TOMBSTONES = MAX_ACTIVE_WATCHLIST_ITEMS
    private const val MAX_FOLLOWED_TOMBSTONES = 500
    const val DEFAULT_MAX_SPEED_TEST_ENTRIES = 50
    // Bounded recovery copy caps: snapshots exceeding these limits set *_recovery_truncated=true
    // instead of writing silently cut, unparseable JSON into recovery keys (S01).
    private const val MAX_RECOVERY_BASE_CHARS = 4 * 1024 * 1024
    private const val MAX_RECOVERY_EDITS_CHARS = 512 * 1024
    private const val MAX_WATCHLIST_TEXT_CHARS = 512
    private const val MAX_WATCHLIST_URL_CHARS = 2048
    private const val MAX_FOLLOWED_TEXT_CHARS = 512

    private val lock = SynchronizedObject()

    fun personalizationRevision(prefs: PreferencesStore): Long = synchronized(lock) {
        prefs.getLong(UxPreferenceKeys.KEY_PERSONALIZATION_REVISION, 0L)
    }

    internal fun bumpPersonalizationRevisionLocked(prefs: PreferencesStore, editor: PreferencesEditor): Long {
        val next = prefs.getLong(UxPreferenceKeys.KEY_PERSONALIZATION_REVISION, 0L) + 1L
        editor.putLong(UxPreferenceKeys.KEY_PERSONALIZATION_REVISION, next)
        return next
    }

    fun tombstoneRevision(prefs: PreferencesStore): Long = synchronized(lock) {
        prefs.getLong(UxPreferenceKeys.KEY_TOMBSTONE_REVISION, 0L)
    }

    internal fun bumpTombstoneRevisionLocked(prefs: PreferencesStore, editor: PreferencesEditor): Long {
        val next = prefs.getLong(UxPreferenceKeys.KEY_TOMBSTONE_REVISION, 0L) + 1L
        editor.putLong(UxPreferenceKeys.KEY_TOMBSTONE_REVISION, next)
        return next
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    fun hasPersistedUxSettings(prefs: PreferencesStore): Boolean = synchronized(lock) {
        prefs.contains(UxPreferenceKeys.KEY_UX_SETTINGS_UPDATED_AT_MS) ||
            prefs.contains(UxPreferenceKeys.KEY_SHOW_FORMAT_BADGES) ||
            prefs.contains(UxPreferenceKeys.KEY_SUB_USE_MARGINS) ||
            prefs.contains(UxPreferenceKeys.KEY_SIMPLE_TV_MODE) ||
            prefs.contains(UxPreferenceKeys.KEY_REWIND_ON_RESUME_SEC) ||
            prefs.contains(UxPreferenceKeys.KEY_WATCHED_THRESHOLD_PERCENT) ||
            prefs.contains(UxPreferenceKeys.KEY_DOH_ENABLED) ||
            prefs.contains(UxPreferenceKeys.KEY_DOH_PROVIDER)
    }

    fun readUxSettings(prefs: PreferencesStore): SyncedUxSettings = synchronized(lock) {
        SyncedUxSettings(
            showFormatBadges = prefs.getBoolean(UxPreferenceKeys.KEY_SHOW_FORMAT_BADGES, true),
            subUseMargins = prefs.getBoolean(UxPreferenceKeys.KEY_SUB_USE_MARGINS, false),
            simpleTvMode = prefs.getBoolean(UxPreferenceKeys.KEY_SIMPLE_TV_MODE, false),
            rewindOnResumeSec = prefs.getInt(UxPreferenceKeys.KEY_REWIND_ON_RESUME_SEC, 0),
            watchedThresholdPercent = prefs.getInt(UxPreferenceKeys.KEY_WATCHED_THRESHOLD_PERCENT, 90),
            dohEnabled = prefs.getBoolean(UxPreferenceKeys.KEY_DOH_ENABLED, false),
            dohProvider = prefs.getString(UxPreferenceKeys.KEY_DOH_PROVIDER, "cloudflare") ?: "cloudflare",
            updatedAtEpochMs = prefs.getLong(UxPreferenceKeys.KEY_UX_SETTINGS_UPDATED_AT_MS, 0L),
        ).normalized()
    }

    fun writeUxSettings(
        prefs: PreferencesStore,
        settings: SyncedUxSettings,
        updatedAtMs: Long = settings.updatedAtEpochMs.takeIf { it > 0L } ?: Clock.System.now().toEpochMilliseconds(),
        commit: Boolean = false,
    ): SyncedUxSettings = synchronized(lock) {
        val norm = settings.normalized().copy(updatedAtEpochMs = updatedAtMs)
        prefs.edit(commit = commit) {
            putBoolean(UxPreferenceKeys.KEY_SHOW_FORMAT_BADGES, norm.showFormatBadges)
            putBoolean(UxPreferenceKeys.KEY_SUB_USE_MARGINS, norm.subUseMargins)
            putBoolean(UxPreferenceKeys.KEY_SIMPLE_TV_MODE, norm.simpleTvMode)
            putInt(UxPreferenceKeys.KEY_REWIND_ON_RESUME_SEC, norm.rewindOnResumeSec)
            putInt(UxPreferenceKeys.KEY_WATCHED_THRESHOLD_PERCENT, norm.watchedThresholdPercent)
            putBoolean(UxPreferenceKeys.KEY_DOH_ENABLED, norm.dohEnabled)
            putString(UxPreferenceKeys.KEY_DOH_PROVIDER, norm.dohProvider)
            putLong(UxPreferenceKeys.KEY_UX_SETTINGS_UPDATED_AT_MS, norm.updatedAtEpochMs)
            bumpPersonalizationRevisionLocked(prefs, this)
        }
        norm
    }

    /** Returns `null` when persisted JSON is non-blank and corrupt so callers never silently overwrite stored data (`P2-29`). */
    // The base snapshot and edit journal are updated in one preference transaction.
    // A tap persists only its changed row. Compact outside the UI thread and only
    // publish if no intervening sync, profile removal or edit changed either value.
    private val writer = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private class Journal<T>(
        val key: String,
        private val decode: (String) -> List<T>,
        private val encode: (List<T>) -> String,
        private val identity: (T) -> Pair<String, String>,
        private val deleted: (T) -> Boolean,
        private val timestamp: (T) -> Long,
        private val maxDeleted: Int,
    ) {
        val editsKey = key + "_edits"
        val recoveryBaseKey = key + "_recovery_base"
        val recoveryEditsKey = key + "_recovery_edits"
        val recoveryTruncatedKey = key + "_recovery_truncated"
        private var base: String? = null
        private var edits = ""
        private var snapshot: List<T>? = null

        private fun preserveRecoverySnapshotLocked(
            prefs: PreferencesStore,
            rawBase: String?,
            rawEdits: String?,
        ) {
            // Bounded one-time copy preserving the original raw values without mutating key or editsKey (S01).
            // Never slice JSON mid-object: if a blob exceeds the cap, record *_recovery_truncated=true instead.
            if (prefs.contains(recoveryBaseKey) || prefs.contains(recoveryEditsKey) || prefs.contains(recoveryTruncatedKey)) return
            if (rawBase == null && rawEdits == null) return
            val baseFits = rawBase == null || rawBase.length <= MAX_RECOVERY_BASE_CHARS
            val editsFits = rawEdits == null || rawEdits.length <= MAX_RECOVERY_EDITS_CHARS
            val truncated = !baseFits || !editsFits
            prefs.edit(commit = true) {
                if (rawBase != null && baseFits) putString(recoveryBaseKey, rawBase)
                if (rawEdits != null && editsFits) putString(recoveryEditsKey, rawEdits)
                putBoolean(recoveryTruncatedKey, truncated)
            }
        }

        fun readResult(
            prefs: PreferencesStore,
            captureRecoverySnapshot: Boolean = true,
        ): PersonalizationReadResult<T> {
            val raw = if (prefs.contains(key)) prefs.getString(key, null) else null
            val rawEdits = prefs.getString(editsKey, null)
            val log = rawEdits.orEmpty()
            if (raw.isNullOrBlank() && log.isBlank()) {
                base = raw
                edits = ""
                snapshot = null
                return PersonalizationReadResult.Absent
            }
            if (raw == base && log == edits) {
                snapshot?.let { return PersonalizationReadResult.Valid(it) }
            }
            if (!raw.isNullOrBlank()) {
                val decodedBase = runCatching { decode(raw) }.getOrNull()
                if (decodedBase == null) {
                    if (captureRecoverySnapshot) {
                        preserveRecoverySnapshotLocked(prefs, rawBase = raw, rawEdits = rawEdits)
                    }
                    return PersonalizationReadResult.UnreadableBase(rawBase = raw, rawEdits = rawEdits)
                }
                if (log.isBlank()) {
                    base = raw
                    edits = ""
                    snapshot = decodedBase
                    return PersonalizationReadResult.Valid(decodedBase)
                }
                val decodedDelta = runCatching { decode("[$log]") }.getOrNull()
                if (decodedDelta == null) {
                    if (captureRecoverySnapshot) {
                        preserveRecoverySnapshotLocked(prefs, rawBase = raw, rawEdits = log)
                    }
                    return PersonalizationReadResult.RecoverableBase(
                        baseItems = decodedBase,
                        rawBase = raw,
                        rawEdits = log,
                    )
                }
                val merged = (decodedDelta + decodedBase).distinctBy(identity)
                val rows = merged.filterNot(deleted) + merged.filter(deleted).sortedByDescending(timestamp).take(maxDeleted)
                base = raw
                edits = log
                snapshot = rows
                return PersonalizationReadResult.Valid(rows)
            }
            // Base is absent/blank, edits are present: decode edits independently.
            val decodedDelta = runCatching { decode("[$log]") }.getOrNull()
            if (decodedDelta == null) {
                if (captureRecoverySnapshot) {
                    preserveRecoverySnapshotLocked(prefs, rawBase = raw, rawEdits = log)
                }
                return PersonalizationReadResult.UnreadableBase(rawBase = raw, rawEdits = log)
            }
            val merged = decodedDelta.distinctBy(identity)
            val rows = merged.filterNot(deleted) + merged.filter(deleted).sortedByDescending(timestamp).take(maxDeleted)
            base = raw
            edits = log
            snapshot = rows
            return PersonalizationReadResult.Valid(rows)
        }

        fun read(prefs: PreferencesStore): List<T>? = when (val res = readResult(prefs, captureRecoverySnapshot = false)) {
            PersonalizationReadResult.Absent -> emptyList()
            is PersonalizationReadResult.Valid -> res.items
            is PersonalizationReadResult.RecoverableBase,
            is PersonalizationReadResult.UnreadableBase,
            -> null
        }

        fun encodeRows(rows: List<T>): String = encode(rows)

        fun markReplacedLocked(raw: String) {
            base = raw
            edits = ""
            snapshot = null
        }

        fun clearRecoverySnapshot(prefs: PreferencesStore) {
            if (!prefs.contains(recoveryBaseKey) && !prefs.contains(recoveryEditsKey) && !prefs.contains(recoveryTruncatedKey)) return
            prefs.edit(commit = true) {
                remove(recoveryBaseKey)
                remove(recoveryEditsKey)
                remove(recoveryTruncatedKey)
            }
        }

        fun isRecoveryTruncated(prefs: PreferencesStore): Boolean =
            prefs.getBoolean(recoveryTruncatedKey, false)

        fun write(prefs: PreferencesStore, rows: List<T>, commit: Boolean, change: T?) {
            if (commit || change == null || edits.length >= 256 * 1024) {
                val raw = encode(rows)
                check(
                    prefs.edit(commit = commit) {
                        putString(key, raw)
                        remove(editsKey)
                        bumpPersonalizationRevisionLocked(prefs, this)
                    },
                )
                base = raw
                edits = ""
                snapshot = null // A restore can contain legacy aliases. Normalize them before the next edit.
                return
            }
            val raw = base
            val entry = encode(listOf(change)).removeSurrounding("[", "]")
            val log = if (edits.isEmpty()) entry else entry + "," + edits
            check(
                prefs.edit {
                    putString(editsKey, log)
                    bumpPersonalizationRevisionLocked(prefs, this)
                },
            )
            edits = log
            snapshot = rows
            writer.launch {
                kotlinx.coroutines.delay(250)
                if (synchronized(lock) { prefs.getString(editsKey, null) != log }) return@launch
                val compact = encode(rows)
                val normalized = decode(compact)
                synchronized(lock) {
                    if (prefs.getString(key, null) == raw && prefs.getString(editsKey, null) == log &&
                        prefs.edit { putString(key, compact); remove(editsKey) }
                    ) {
                        base = compact
                        edits = ""
                        snapshot = normalized
                    }
                }
            }
        }
    }

    internal fun <T> withPersonalizationLock(block: () -> T): T = synchronized(lock) { block() }

    private val watchJournal = Journal<VodWatchlistItem>(
        UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON,
        { raw -> json.decodeFromString<List<VodWatchlistItem>>(raw).map { it.canonicalWatchlistItem() }
            .sortedWith(compareByDescending<VodWatchlistItem> { it.updatedAtEpochMs }.thenByDescending { it.deleted })
            .distinctBy { it.profileId to it.itemKey } },
        { json.encodeToString(it) }, { it.profileId to it.itemKey }, { it.deleted }, { it.updatedAtEpochMs }, MAX_WATCHLIST_TOMBSTONES,
    )
    private val followJournal = Journal<FollowedProgrammeRule>(
        UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON,
        { json.decodeFromString<List<FollowedProgrammeRule>>(it) }, { json.encodeToString(it) },
        { it.profileId to it.id }, { it.deleted }, { it.updatedAtEpochMs }, MAX_FOLLOWED_TOMBSTONES,
    )

    fun readVodWatchlistResult(prefs: PreferencesStore): PersonalizationReadResult<VodWatchlistItem> = synchronized(lock) {
        watchJournal.readResult(prefs, captureRecoverySnapshot = true)
    }

    fun readFollowedProgrammesResult(prefs: PreferencesStore): PersonalizationReadResult<FollowedProgrammeRule> = synchronized(lock) {
        followJournal.readResult(prefs, captureRecoverySnapshot = true)
    }

    private fun tryDecodeVodWatchlistLocked(prefs: PreferencesStore): List<VodWatchlistItem>? = watchJournal.read(prefs)

    private fun readVodWatchlistLocked(
        prefs: PreferencesStore,
        profileId: String?,
        includeDeleted: Boolean,
    ): List<VodWatchlistItem> {
        // S01: Display recoverable base rows alongside a UI warning rather than pretending the list is empty.
        val all = watchJournal.readResult(prefs, captureRecoverySnapshot = false).readableItems
        return all.filter { item ->
            (profileId == null || item.profileId == profileId) &&
                (includeDeleted || !item.deleted)
        }.sortedByDescending { it.addedAtEpochMs }
    }

    private fun normalizeWatchlistForStorage(item: VodWatchlistItem): VodWatchlistItem =
        if (item.title.length <= MAX_WATCHLIST_TEXT_CHARS &&
            item.posterUrl.length <= MAX_WATCHLIST_URL_CHARS &&
            item.categoryName.length <= MAX_WATCHLIST_TEXT_CHARS &&
            item.contentRating.length <= MAX_WATCHLIST_TEXT_CHARS &&
            item.year.length <= MAX_WATCHLIST_TEXT_CHARS
        ) {
            item
        } else {
            item.copy(
                title = item.title.take(MAX_WATCHLIST_TEXT_CHARS),
                posterUrl = item.posterUrl.take(MAX_WATCHLIST_URL_CHARS),
                categoryName = item.categoryName.take(MAX_WATCHLIST_TEXT_CHARS),
                contentRating = item.contentRating.take(MAX_WATCHLIST_TEXT_CHARS),
                year = item.year.take(MAX_WATCHLIST_TEXT_CHARS),
            )
        }

    private fun prepareWatchlistForWrite(items: List<VodWatchlistItem>): List<VodWatchlistItem> {
        val active = items.filterNot { it.deleted }
            .map(::normalizeWatchlistForStorage)
            .sortedByDescending { it.addedAtEpochMs }
        require(active.size <= MAX_ACTIVE_WATCHLIST_ITEMS) { "Household VodWatchlist limit exceeded" }
        val tombstones = items.filter { it.deleted }
            .map(::normalizeWatchlistForStorage)
            .sortedByDescending { it.updatedAtEpochMs }
            .take(MAX_WATCHLIST_TOMBSTONES)
        return active + tombstones
    }

    private fun replaceVodWatchlistAllLocked(
        prefs: PreferencesStore,
        items: List<VodWatchlistItem>,
        commit: Boolean = false,
        change: VodWatchlistItem? = null,
        alreadyValidatedHealthy: Boolean = false,
    ) {
        if (!alreadyValidatedHealthy) {
            val current = watchJournal.readResult(prefs, captureRecoverySnapshot = true)
            if (current.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON,
                    message = "VOD watchlist store is damaged and cannot be overwritten until repaired.",
                )
            }
        }
        val prepared = prepareWatchlistForWrite(items)
        watchJournal.write(prefs, prepared, commit, change)
    }

    fun readVodWatchlist(
        prefs: PreferencesStore,
        profileId: String? = null,
        includeDeleted: Boolean = false,
    ): List<VodWatchlistItem> = synchronized(lock) {
        readVodWatchlistLocked(prefs, profileId, includeDeleted)
    }

    fun isInVodWatchlist(
        prefs: PreferencesStore,
        profileId: String,
        itemKey: String,
    ): Boolean = synchronized(lock) {
        readVodWatchlistLocked(prefs, profileId = profileId, includeDeleted = false)
            .any { it.itemKey == itemKey }
    }

    private fun nextWatchlistEdit(rows: List<VodWatchlistItem>, profile: String, key: String, now: Long): Long {
        val last = rows.firstOrNull { it.profileId == profile && it.itemKey == key }?.updatedAtEpochMs ?: return now
        return maxOf(now, last.coerceAtMost(Long.MAX_VALUE - 1) + 1)
    }

    fun toggleVodWatchlistItem(
        prefs: PreferencesStore,
        profileId: String,
        item: VodWatchlistItem,
        effectiveKey: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        commit: Boolean = false,
    ): Pair<Boolean, List<VodWatchlistItem>> = synchronized(lock) {
        val decoded = tryDecodeVodWatchlistLocked(prefs) ?: return false to emptyList()
        val scopedProfile = profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
        val existing = decoded.firstOrNull { cur ->
            cur.profileId == scopedProfile && !cur.deleted && (
                cur.itemKey == effectiveKey ||
                    (cur.itemId == item.itemId &&
                        cur.itemKind.equals(item.itemKind, ignoreCase = true) &&
                        (item.sourceId.isBlank() || cur.sourceId.isBlank() || cur.sourceId == item.sourceId))
                )
        }
        return if (existing != null) {
            val deleteTs = maxOf(existing.updatedAtEpochMs + 1L, nowMs)
            val tombstone = existing.copy(deleted = true, updatedAtEpochMs = deleteTs)
            val updated = listOf(tombstone) + decoded.filterNot {
                it.profileId == scopedProfile && it.itemKey == existing.itemKey
            }
            replaceVodWatchlistAllLocked(prefs, updated, commit = commit, change = tombstone, alreadyValidatedHealthy = true)
            val active = updated.filter { it.profileId == scopedProfile && !it.deleted }
                .sortedByDescending { it.addedAtEpochMs }
            false to active
        } else {
            if (decoded.count { !it.deleted } >= MAX_ACTIVE_WATCHLIST_ITEMS) {
                return false to readVodWatchlistLocked(prefs, scopedProfile, false)
            }
            val normalized = item.copy(
                profileId = scopedProfile,
                itemKey = effectiveKey,
                addedAtEpochMs = if (item.addedAtEpochMs > 0L) item.addedAtEpochMs else nowMs,
                updatedAtEpochMs = nextWatchlistEdit(decoded, scopedProfile, effectiveKey, maxOf(item.updatedAtEpochMs, nowMs)),
                deleted = false,
            )
            val cur = decoded.filterNot { it.profileId == scopedProfile && it.itemKey == normalized.itemKey }
            val updated = listOf(normalized) + cur
            replaceVodWatchlistAllLocked(prefs, updated, commit = commit, change = normalized, alreadyValidatedHealthy = true)
            val active = updated.filter { it.profileId == scopedProfile && !it.deleted }
                .sortedByDescending { it.addedAtEpochMs }
                .take(MAX_ACTIVE_WATCHLIST_ITEMS)
            true to active
        }
    }

    fun removeProfilePersonalization(prefs: PreferencesStore, profileId: String) = synchronized(lock) {
        tryDecodeVodWatchlistLocked(prefs)?.let { items ->
            if (items.any { it.profileId == profileId }) {
                replaceVodWatchlistAllLocked(prefs, items.filterNot { it.profileId == profileId }, commit = true, alreadyValidatedHealthy = true)
            }
        }
        tryDecodeFollowedProgrammesLocked(prefs)?.let { rules ->
            if (rules.any { it.profileId == profileId }) {
                replaceFollowedProgrammesAllLocked(prefs, rules.filterNot { it.profileId == profileId }, alreadyValidatedHealthy = true)
            }
        }
        Unit
    }

    fun replaceVodWatchlistAll(prefs: PreferencesStore, items: List<VodWatchlistItem>) = synchronized(lock) {
        replaceVodWatchlistAllLocked(prefs, items)
    }

    /** Explicitly repairs a damaged VOD watchlist store, preserving any one-time recovery snapshot until cleared (S01). */
    fun repairVodWatchlistStore(
        prefs: PreferencesStore,
        keepRecoverableBase: Boolean,
        commit: Boolean = true,
    ): List<VodWatchlistItem> = synchronized(lock) {
        val current = watchJournal.readResult(prefs, captureRecoverySnapshot = true)
        if (keepRecoverableBase && current.isDamaged && !current.canKeepRecoverableBase) {
            throw CorruptPersonalizationStoreException(
                storeKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON,
                message = "VOD watchlist store has no readable base items to keep.",
            )
        }
        val restored = when (current) {
            is PersonalizationReadResult.Valid -> current.items
            is PersonalizationReadResult.RecoverableBase -> if (keepRecoverableBase) current.baseItems else emptyList()
            PersonalizationReadResult.Absent,
            is PersonalizationReadResult.UnreadableBase,
            -> emptyList()
        }
        val prepared = prepareWatchlistForWrite(restored)
        watchJournal.write(prefs, prepared, commit = commit, change = null)
        prepared.filterNot { it.deleted }.sortedByDescending { it.addedAtEpochMs }
    }

    fun isVodWatchlistRecoveryTruncated(prefs: PreferencesStore): Boolean = synchronized(lock) {
        watchJournal.isRecoveryTruncated(prefs)
    }

    fun clearVodWatchlistRecoverySnapshot(prefs: PreferencesStore) = synchronized(lock) {
        watchJournal.clearRecoverySnapshot(prefs)
    }

    /** Returns `null` when persisted JSON is non-blank and corrupt so callers never silently overwrite stored data (`P2-29`). */
    private fun tryDecodeFollowedProgrammesLocked(prefs: PreferencesStore): List<FollowedProgrammeRule>? = followJournal.read(prefs)

    private fun readFollowedProgrammesLocked(
        prefs: PreferencesStore,
        profileId: String?,
        includeDeleted: Boolean,
    ): List<FollowedProgrammeRule> {
        // S01: Display recoverable base rows alongside a UI warning rather than pretending the list is empty.
        val all = followJournal.readResult(prefs, captureRecoverySnapshot = false).readableItems
        return all.filter { rule ->
            (profileId == null || rule.profileId == profileId) &&
                (includeDeleted || !rule.deleted)
        }.sortedByDescending { it.createdAtEpochMs }
    }

    private fun normalizeFollowedForStorage(rule: FollowedProgrammeRule): FollowedProgrammeRule =
        if (rule.titleQuery.length <= MAX_FOLLOWED_TEXT_CHARS &&
            (rule.channelName?.length ?: 0) <= MAX_FOLLOWED_TEXT_CHARS
        ) {
            rule
        } else {
            rule.copy(
                titleQuery = rule.titleQuery.take(MAX_FOLLOWED_TEXT_CHARS),
                channelName = rule.channelName?.take(MAX_FOLLOWED_TEXT_CHARS),
            )
        }

    private fun prepareFollowedForWrite(rules: List<FollowedProgrammeRule>): List<FollowedProgrammeRule> {
        val active = rules.filterNot { it.deleted }
            .map(::normalizeFollowedForStorage)
            .sortedByDescending { it.createdAtEpochMs }
        require(active.size <= MAX_ACTIVE_FOLLOWED_RULES) { "Household FollowedProgrammes limit exceeded" }
        val tombstones = rules.filter { it.deleted }
            .map(::normalizeFollowedForStorage)
            .sortedByDescending { it.updatedAtEpochMs }
            .take(MAX_FOLLOWED_TOMBSTONES)
        return active + tombstones
    }

    private fun replaceFollowedProgrammesAllLocked(
        prefs: PreferencesStore,
        rules: List<FollowedProgrammeRule>,
        commit: Boolean = true,
        change: FollowedProgrammeRule? = null,
        alreadyValidatedHealthy: Boolean = false,
    ) {
        if (!alreadyValidatedHealthy) {
            val current = followJournal.readResult(prefs, captureRecoverySnapshot = true)
            if (current.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON,
                    message = "Followed programmes store is damaged and cannot be overwritten until repaired.",
                )
            }
        }
        val prepared = prepareFollowedForWrite(rules)
        followJournal.write(prefs, prepared, commit, change)
    }

    fun activeFollowAlertOwnersOrNull(prefs: PreferencesStore): Map<String, String>? = synchronized(lock) {
        tryDecodeFollowedProgrammesLocked(prefs)?.asSequence()
            ?.filter { !it.deleted && it.notifyEnabled }
            ?.associate { it.id to it.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } }
    }

    /** Never treat a corrupt preferences snapshot as permission to delete every pending alarm. */
    fun activeFollowAlertIdsOrNull(prefs: PreferencesStore): Set<String>? = synchronized(lock) {
        tryDecodeFollowedProgrammesLocked(prefs)?.asSequence()
            ?.filter { !it.deleted && it.notifyEnabled }
            ?.map { it.id }
            ?.toSet()
    }

    internal fun remapFollowedChannels(prefs: PreferencesStore, mapping: Map<String, String>, nowMs: Long) = synchronized(lock) {
        val rules = tryDecodeFollowedProgrammesLocked(prefs) ?: return@synchronized
        val updated = rules.map { rule ->
            val target = rule.channelId?.let(mapping::get)
            if (rule.deleted || target == null || target == rule.channelId) rule
            else rule.copy(channelId = target, updatedAtEpochMs = maxOf(nowMs, rule.updatedAtEpochMs.coerceAtMost(Long.MAX_VALUE - 1) + 1))
        }
        if (rules != updated) replaceFollowedProgrammesAllLocked(prefs, updated, alreadyValidatedHealthy = true)
    }

    fun readFollowedProgrammes(
        prefs: PreferencesStore,
        profileId: String? = null,
        includeDeleted: Boolean = false,
    ): List<FollowedProgrammeRule> = synchronized(lock) {
        readFollowedProgrammesLocked(prefs, profileId, includeDeleted)
    }

    fun removeFollowedProgramme(
        prefs: PreferencesStore,
        profileId: String,
        ruleId: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        commit: Boolean = true,
    ): List<FollowedProgrammeRule> = synchronized(lock) {
        val decoded = tryDecodeFollowedProgrammesLocked(prefs) ?: return emptyList()
        val scopedProfile = profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
        val existing = decoded.firstOrNull { it.profileId == scopedProfile && it.id == ruleId }
        // P1-41: Strictly advance updatedAtEpochMs past existing timestamp to prevent clock-skew deletion resurrection.
        val deleteTs = maxOf((existing?.updatedAtEpochMs ?: 0L) + 1L, nowMs)
        val tombstone = (existing ?: FollowedProgrammeRule(
            id = ruleId,
            profileId = scopedProfile,
            titleQuery = "",
        )).copy(deleted = true, updatedAtEpochMs = deleteTs)
        val updated = listOf(tombstone) + decoded.filterNot { it.profileId == scopedProfile && it.id == ruleId }
        replaceFollowedProgrammesAllLocked(prefs, updated, commit = commit, alreadyValidatedHealthy = true)
        updated.filter { it.profileId == scopedProfile && !it.deleted }
            .sortedByDescending { it.createdAtEpochMs }
    }

    fun toggleFollowedProgramme(
        prefs: PreferencesStore,
        profileId: String,
        titleQuery: String,
        channelId: String?,
        createRule: () -> FollowedProgrammeRule,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        commit: Boolean = false,
    ): Pair<FollowedProgrammeRule?, List<FollowedProgrammeRule>> = synchronized(lock) {
        val decoded = tryDecodeFollowedProgrammesLocked(prefs) ?: return null to emptyList()
        val scopedProfile = profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
        val cleanTitle = titleQuery.trim()
        val cleanChannelId = channelId?.trim().orEmpty()
        val existing = decoded.firstOrNull { rule ->
            rule.profileId == scopedProfile && !rule.deleted &&
                rule.titleQuery.equals(cleanTitle, ignoreCase = true) &&
                rule.channelId?.trim().orEmpty() == cleanChannelId
        }
        return if (existing != null) {
            val deleteTs = maxOf(existing.updatedAtEpochMs + 1L, nowMs)
            val tombstone = existing.copy(deleted = true, updatedAtEpochMs = deleteTs)
            val updated = listOf(tombstone) + decoded.filterNot {
                it.profileId == scopedProfile && it.id == existing.id
            }
            replaceFollowedProgrammesAllLocked(prefs, updated, commit = commit, change = tombstone, alreadyValidatedHealthy = true)
            val active = updated.filter { it.profileId == scopedProfile && !it.deleted }
                .sortedByDescending { it.createdAtEpochMs }
            null to active
        } else {
            if (decoded.count { !it.deleted } >= MAX_ACTIVE_FOLLOWED_RULES) {
                return null to readFollowedProgrammesLocked(prefs, scopedProfile, false)
            }
            val rawRule = createRule()
            val normalized = rawRule.copy(
                profileId = scopedProfile,
                titleQuery = rawRule.titleQuery.trim(),
                notifyBeforeMinutes = rawRule.notifyBeforeMinutes.coerceIn(0, 120),
                createdAtEpochMs = if (rawRule.createdAtEpochMs > 0L) rawRule.createdAtEpochMs else nowMs,
                updatedAtEpochMs = maxOf(rawRule.updatedAtEpochMs, nowMs),
                deleted = false,
            )
            val cur = decoded.filterNot { it.profileId == scopedProfile && it.id == normalized.id }
            val updated = listOf(normalized) + cur
            replaceFollowedProgrammesAllLocked(prefs, updated, commit = commit, change = normalized, alreadyValidatedHealthy = true)
            val active = updated.filter { it.profileId == scopedProfile && !it.deleted }
                .sortedByDescending { it.createdAtEpochMs }
                .take(MAX_ACTIVE_FOLLOWED_RULES)
            normalized to active
        }
    }

    fun replaceFollowedProgrammesAll(prefs: PreferencesStore, rules: List<FollowedProgrammeRule>) = synchronized(lock) {
        replaceFollowedProgrammesAllLocked(prefs, rules)
    }

    /** Explicitly repairs a damaged followed-programmes store, preserving any one-time recovery snapshot until cleared (S01). */
    fun repairFollowedProgrammesStore(
        prefs: PreferencesStore,
        keepRecoverableBase: Boolean,
        commit: Boolean = true,
    ): List<FollowedProgrammeRule> = synchronized(lock) {
        val current = followJournal.readResult(prefs, captureRecoverySnapshot = true)
        if (keepRecoverableBase && current.isDamaged && !current.canKeepRecoverableBase) {
            throw CorruptPersonalizationStoreException(
                storeKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON,
                message = "Followed programmes store has no readable base items to keep.",
            )
        }
        val restored = when (current) {
            is PersonalizationReadResult.Valid -> current.items
            is PersonalizationReadResult.RecoverableBase -> if (keepRecoverableBase) current.baseItems else emptyList()
            PersonalizationReadResult.Absent,
            is PersonalizationReadResult.UnreadableBase,
            -> emptyList()
        }
        val prepared = prepareFollowedForWrite(restored)
        followJournal.write(prefs, prepared, commit = commit, change = null)
        prepared.filterNot { it.deleted }.sortedByDescending { it.createdAtEpochMs }
    }

    fun isFollowedProgrammesRecoveryTruncated(prefs: PreferencesStore): Boolean = synchronized(lock) {
        followJournal.isRecoveryTruncated(prefs)
    }

    fun clearFollowedProgrammesRecoverySnapshot(prefs: PreferencesStore) = synchronized(lock) {
        followJournal.clearRecoverySnapshot(prefs)
    }

    /**
     * Validates personalization store health and household limits (`<= MAX_VOD_WATCHLIST_ITEMS`,
     * `<= MAX_FOLLOWED_PROGRAMMES`) before opening a single atomic `prefs.edit(commit = true)` block
     * for sync/restore commits (S01, S02).
     */
    fun commitAtomicPersonalizationBatch(
        prefs: PreferencesStore,
        watchlist: List<VodWatchlistItem>? = null,
        followedProgrammes: List<FollowedProgrammeRule>? = null,
        uxSettings: SyncedUxSettings? = null,
        speedTestEntries: List<SpeedTestHistoryEntry>? = null,
        speedTestRemoteClear: Long = 0L,
        extraWrites: (PreferencesEditor.() -> Unit)? = null,
    ) = synchronized(lock) {
        if (watchlist != null) {
            val health = watchJournal.readResult(prefs, captureRecoverySnapshot = true)
            if (health.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON,
                    message = "VOD watchlist store is damaged and cannot be overwritten until repaired.",
                )
            }
        }
        if (followedProgrammes != null) {
            val health = followJournal.readResult(prefs, captureRecoverySnapshot = true)
            if (health.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON,
                    message = "Followed programmes store is damaged and cannot be overwritten until repaired.",
                )
            }
        }
        val encodedWatchlist = watchlist?.let { watchJournal.encodeRows(prepareWatchlistForWrite(it)) }
        val encodedFollowed = followedProgrammes?.let { followJournal.encodeRows(prepareFollowedForWrite(it)) }
        val normalizedUx = uxSettings?.normalized()
        val speedTestPayload = if (speedTestEntries != null || speedTestRemoteClear > 0L) {
            val cleared = maxOf(speedTestRemoteClear, prefs.getLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED))
            val kept = (readSpeedTestHistoryLocked(prefs) + speedTestEntries.orEmpty())
                .filter { it.testedAtEpochMs > cleared }
                .sortedByDescending { it.testedAtEpochMs }
                .distinctBy { it.id }
                .take(DEFAULT_MAX_SPEED_TEST_ENTRIES)
            cleared to json.encodeToString(kept)
        } else {
            null
        }
        check(
            prefs.edit(commit = true) {
                if (encodedWatchlist != null) {
                    putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, encodedWatchlist)
                    remove(watchJournal.editsKey)
                }
                if (encodedFollowed != null) {
                    putString(UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON, encodedFollowed)
                    remove(followJournal.editsKey)
                }
                if (normalizedUx != null) {
                    putBoolean(UxPreferenceKeys.KEY_SHOW_FORMAT_BADGES, normalizedUx.showFormatBadges)
                    putBoolean(UxPreferenceKeys.KEY_SUB_USE_MARGINS, normalizedUx.subUseMargins)
                    putBoolean(UxPreferenceKeys.KEY_SIMPLE_TV_MODE, normalizedUx.simpleTvMode)
                    putInt(UxPreferenceKeys.KEY_REWIND_ON_RESUME_SEC, normalizedUx.rewindOnResumeSec)
                    putInt(UxPreferenceKeys.KEY_WATCHED_THRESHOLD_PERCENT, normalizedUx.watchedThresholdPercent)
                    putBoolean(UxPreferenceKeys.KEY_DOH_ENABLED, normalizedUx.dohEnabled)
                    putString(UxPreferenceKeys.KEY_DOH_PROVIDER, normalizedUx.dohProvider)
                    putLong(UxPreferenceKeys.KEY_UX_SETTINGS_UPDATED_AT_MS, normalizedUx.updatedAtEpochMs)
                }
                if (speedTestPayload != null) {
                    putLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED, speedTestPayload.first)
                    putString(UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON, speedTestPayload.second)
                }
                bumpPersonalizationRevisionLocked(prefs, this)
                extraWrites?.invoke(this)
            },
        )
        if (encodedWatchlist != null) watchJournal.markReplacedLocked(encodedWatchlist)
        if (encodedFollowed != null) followJournal.markReplacedLocked(encodedFollowed)
    }

    fun matchesFollowedProgramme(
        rule: FollowedProgrammeRule,
        programmeTitle: String,
        channelId: String? = null,
    ): Boolean {
        if (rule.deleted) return false
        val q = rule.titleQuery.trim()
        if (q.isEmpty()) return false
        val ruleChan = rule.channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (ruleChan != null && !ruleChan.equals(channelId?.trim(), ignoreCase = true)) {
            return false
        }
        return matchesFollowedTitle(q, programmeTitle)
    }

    fun matchesFollowedTitle(query: String, programmeTitle: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val title = programmeTitle.trim()
        if (!title.startsWith(q, ignoreCase = true)) return false
        val next = title.getOrNull(q.length) ?: return true
        return next.isWhitespace() || next in ":–—-|"
    }

    private fun readSpeedTestHistoryLocked(prefs: PreferencesStore): List<SpeedTestHistoryEntry> {
        val raw = prefs.getString(UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON, null)
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching { json.decodeFromString<List<SpeedTestHistoryEntry>>(raw) }
            .getOrDefault(emptyList())
            .sortedByDescending { it.testedAtEpochMs }
    }

    private fun replaceSpeedTestHistoryLocked(
        prefs: PreferencesStore,
        entries: List<SpeedTestHistoryEntry>,
        maxEntries: Int,
    ) {
        val trimmed = entries
            .distinctBy { it.id }
            .sortedByDescending { it.testedAtEpochMs }
            .take(maxEntries.coerceAtLeast(1))
        val encoded = json.encodeToString(trimmed)
        prefs.edit(commit = false) {
            putString(UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON, encoded)
        }
    }

    fun readSpeedTestHistory(prefs: PreferencesStore): List<SpeedTestHistoryEntry> = synchronized(lock) {
        readSpeedTestHistoryLocked(prefs)
    }

    fun appendSpeedTestHistory(
        prefs: PreferencesStore,
        entry: SpeedTestHistoryEntry,
        maxEntries: Int = DEFAULT_MAX_SPEED_TEST_ENTRIES,
    ): List<SpeedTestHistoryEntry> = synchronized(lock) {
        val updated = (listOf(entry) + readSpeedTestHistoryLocked(prefs).filterNot { it.id == entry.id })
            .sortedByDescending { it.testedAtEpochMs }
            .take(maxEntries.coerceAtLeast(1))
        replaceSpeedTestHistoryLocked(prefs, updated, maxEntries)
        updated
    }

    fun mergeSpeedTests(prefs: PreferencesStore, entries: List<SpeedTestHistoryEntry>, remoteClear: Long) = synchronized(lock) {
        val cleared = maxOf(remoteClear, prefs.getLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED))
        val kept = (readSpeedTestHistoryLocked(prefs) + entries)
            .filter { it.testedAtEpochMs > cleared }
            .sortedByDescending { it.testedAtEpochMs }.distinctBy { it.id }
            .take(DEFAULT_MAX_SPEED_TEST_ENTRIES)
        prefs.edit(commit = false) {
            putLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED, cleared)
            putString(UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON, json.encodeToString(kept))
        }
        Unit
    }

    fun clearSpeedTestHistory(prefs: PreferencesStore) = synchronized(lock) {
        val cleared = maxOf(Clock.System.now().toEpochMilliseconds(),
            prefs.getLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED),
            readSpeedTestHistoryLocked(prefs).maxOfOrNull { it.testedAtEpochMs } ?: 0L)
        prefs.edit(commit = false) {
            putLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED, cleared)
            remove(UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON)
        }
        Unit
    }
}
