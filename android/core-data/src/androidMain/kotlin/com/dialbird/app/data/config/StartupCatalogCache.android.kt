package com.dialbird.app.data.config

import android.content.Context
import java.io.File

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StartupCatalogCacheBase {
    fun isEnabled(context: Context): Boolean = runCatching {
        AndroidSharedPreferencesStore(
            context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE),
        ).getBoolean(StartupCatalogCache.PREF_ENABLED, true)
    }.getOrDefault(true)

    fun cacheFile(context: Context): File =
        File(File(context.applicationContext.noBackupFilesDir, "cache"), StartupCatalogCache.FILE_NAME)

    private fun isParentalEnabled(context: Context): Boolean =
        ParentalControls(
            AndroidSharedPreferencesStore(
                context.getSharedPreferences("dialbird_parental", Context.MODE_PRIVATE),
            ),
        ).rules().enabled

    fun save(context: Context, snapshot: StartupCatalogSnapshot): Boolean =
        saveWithStats(context, snapshot).first

    fun saveWithStats(context: Context, snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        StartupCatalogCache.saveWithStats(
            enabled = isEnabled(context),
            parentalEnabled = isParentalEnabled(context),
            target = cacheFile(context),
            snapshot = snapshot,
        )

    fun read(context: Context): StartupCatalogSnapshot? = readWithStats(context).first

    fun readWithStats(context: Context): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        StartupCatalogCache.readWithStats(
            enabled = isEnabled(context),
            parentalEnabled = isParentalEnabled(context),
            file = cacheFile(context),
        )

    fun clear(context: Context) {
        StartupCatalogCache.clear(cacheFile(context))
    }

    fun stats(context: Context): StartupCacheStats =
        StartupCatalogCache.stats(cacheFile(context))
}
