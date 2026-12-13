package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.clear
import com.dialbird.app.data.config.readWithStats
import com.dialbird.app.data.config.saveWithStats
import java.io.File

/**
 * Desktop backing for the secret-free startup catalog snapshot (D-35), so cold launches show the channel list
 * and guide rows immediately instead of waiting for the full Room catalog projection (parity with Android/Apple).
 *
 * Reuses the shared [StartupCatalogCache] serializer and its atomic, size-capped, lock-guarded file I/O. The
 * store-level callers (DialbirdStore startup load, SourceSyncController save) already refuse to read or write the
 * snapshot while Parental Controls are on or a restricted (Kids / group / country filtered) profile is active and
 * verify the snapshot's owning profile; the `parentalEnabled` flag passed here additionally deletes the file.
 */
class DesktopStartupCatalogStore(
    val file: File,
    private val prefs: PreferencesStore,
) {
    private fun isEnabled(): Boolean =
        runCatching { prefs.getBoolean(StartupCatalogCache.PREF_ENABLED, true) }.getOrDefault(true)

    fun load(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        runCatching { StartupCatalogCache.readWithStats(enabled, parentalEnabled, file) }
            .getOrElse { null to StartupCacheStats() }

    fun save(snapshot: StartupCatalogSnapshot, parentalEnabled: Boolean = false): Pair<Boolean, StartupCacheStats> =
        runCatching {
            StartupCatalogCache.saveWithStats(
                enabled = isEnabled(),
                parentalEnabled = parentalEnabled,
                target = file,
                snapshot = snapshot,
            )
        }.getOrElse { false to StartupCacheStats() }

    fun clear() {
        runCatching { StartupCatalogCache.clear(file) }
    }
}
