package com.dialbird.app.data.config

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext

fun ParentalControls(
    context: Context,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    wall: () -> Long = System::currentTimeMillis,
    bootCount: () -> Int = {
        Settings.Global.getInt(
            (context.applicationContext ?: context).contentResolver,
            Settings.Global.BOOT_COUNT,
            -1,
        )
    },
): ParentalControls {
    val appContext = context.applicationContext ?: context
    // Read SharedPreferences from the passed context so ContextWrapper test harnesses stay isolated.
    val prefs = AndroidSharedPreferencesStore(context.getSharedPreferences("dialbird_parental", Context.MODE_PRIVATE))
    val resolver = object : ParentalControlsMessageResolver {
        private fun localized() = AppLocaleContext.wrap(appContext)
        override fun alreadyEnabled(): String = localized().getString(R.string.parental_already_enabled)
        override fun pinDigitRequirement(): String = localized().getString(R.string.parental_pin_digit_requirement)
        override fun tryAgainSeconds(seconds: Int): String =
            localized().resources.getQuantityString(R.plurals.parental_try_again_seconds, seconds, seconds)
    }
    return ParentalControls(
        prefs = prefs,
        elapsed = elapsed,
        wall = wall,
        bootCount = bootCount,
        messageResolver = resolver,
    )
}
