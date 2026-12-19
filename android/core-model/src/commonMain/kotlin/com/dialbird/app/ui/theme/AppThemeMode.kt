package com.dialbird.app.ui.theme

enum class AppThemeMode(val prefValue: String) {
    LIGHT("LIGHT"),
    DARK_OLED("DARK_OLED"),
    SYSTEM("SYSTEM"),
    SCHEDULED("SCHEDULED"),
    ;

    companion object {
        private const val LEGACY_DARK_CHARCOAL = "DARK_CHARCOAL"

        /**
         * Resolves a persisted preference string into an [AppThemeMode].
         * Legacy `DARK_CHARCOAL` migrates seamlessly to [DARK_OLED]; missing or invalid
         * preferences default to [SYSTEM] (Auto Light/Dark) on every platform.
         */
        @Suppress("UNUSED_PARAMETER")
        fun fromPref(raw: String?, isTvDefault: Boolean): AppThemeMode {
            val clean = raw?.trim()
            if (LEGACY_DARK_CHARCOAL.equals(clean, ignoreCase = true)) {
                return DARK_OLED
            }
            return entries.firstOrNull { it.prefValue.equals(clean, ignoreCase = true) }
                ?: SYSTEM
        }
    }
}
