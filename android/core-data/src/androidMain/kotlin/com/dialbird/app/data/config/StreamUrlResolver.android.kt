package com.dialbird.app.data.config

import android.content.Context

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverPlatformBase {
    fun hydrateStrictHttpsPref(context: Context): Boolean =
        StreamUrlResolver.hydrateStrictHttpsPref(
            AndroidSharedPreferencesStore(
                context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE),
            ),
        )
}
