package com.dialbird.app.sports

import android.content.Context
import android.util.Log
import com.dialbird.app.BuildConfig
import com.dialbird.app.data.config.AndroidSharedPreferencesStore

fun SportsConfigLoader(context: Context): SportsConfigLoader {
    val appCtx = context.applicationContext ?: context
    return SportsConfigLoader(
        rawConfigProvider = {
            appCtx.assets.open("default_sports_config.json").bufferedReader().use { it.readText() }
        },
        prefs = AndroidSharedPreferencesStore(appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)),
        seedVersion = BuildConfig.VERSION_CODE,
        onDecodeFailure = { exc ->
            runCatching { Log.e("SportsConfigLoader", "Failed to decode default_sports_config.json", exc) }
        },
    )
}
