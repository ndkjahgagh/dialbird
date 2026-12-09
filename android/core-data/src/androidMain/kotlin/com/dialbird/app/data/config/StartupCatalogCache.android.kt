package com.dialbird.app.data.config

import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.DialbirdDatabase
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

    private suspend fun eligibleProfileId(context: Context): String? {
        val sharedPrefs = context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val prefs = AndroidSharedPreferencesStore(sharedPrefs)
        val id = sharedPrefs.getString("active_profile_id", null)?.trim()?.ifEmpty { null }
            ?: UserProfileEntity.DEFAULT_ID
        val parentalPrefs = AndroidSharedPreferencesStore(context.getSharedPreferences("dialbird_parental", Context.MODE_PRIVATE))
        val rawRules = ParentalControls(parentalPrefs).rules()
        if (rawRules.enabled) return null

        val cachedOwner = prefs.getString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, null)
            ?.trim()?.ifEmpty { null }
        if (prefs.contains(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED) && cachedOwner == id) {
            return if (prefs.getBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, true)) null else id
        }

        val dbProfile = DialbirdDatabase.getInstance(context).userProfileDao().getById(id)
        val profile = when {
            dbProfile != null -> dbProfile
            id == UserProfileEntity.DEFAULT_ID -> UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default")
            else -> return null
        }
        val restricted = profile.isKidsProfile ||
            !profile.allowedGroupsJson.isNullOrBlank() ||
            !profile.countryFilterJson.isNullOrBlank()
        prefs.edit(commit = true) {
            putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, restricted)
            putString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, profile.id)
        }
        val rules = ParentalGate.effectiveRules(rawRules, profile)
        return profile.takeUnless { rules.enabled || restricted }?.id
    }

    suspend fun save(context: Context, snapshot: StartupCatalogSnapshot): Boolean =
        saveWithStats(context, snapshot).first

    suspend fun saveWithStats(context: Context, snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        StartupCatalogCache.saveWithStats(
            enabled = isEnabled(context),
            parentalEnabled = eligibleProfileId(context) != snapshot.profileId,
            target = cacheFile(context),
            snapshot = snapshot,
        )

    suspend fun read(context: Context): StartupCatalogSnapshot? = readWithStats(context).first

    suspend fun readWithStats(context: Context): Pair<StartupCatalogSnapshot?, StartupCacheStats> {
        val eligibleId = eligibleProfileId(context)
        val cached = StartupCatalogCache.readWithStats(
            enabled = isEnabled(context),
            parentalEnabled = eligibleId == null,
            file = cacheFile(context),
        )
        if (cached.first?.profileId != null && cached.first?.profileId != eligibleId) {
            clear(context)
            return null to StartupCacheStats()
        }
        return cached
    }

    fun clear(context: Context, requireSuccess: Boolean = false) {
        StartupCatalogCache.clear(cacheFile(context), requireSuccess = requireSuccess)
    }

    fun stats(context: Context): StartupCacheStats =
        StartupCatalogCache.stats(cacheFile(context))
}
