package com.dialbird.app.ui.theme

enum class AppThemeMode(val prefValue: String) {
    LIGHT("LIGHT"),
    DARK_OLED("DARK_OLED"),
    DARK_CHARCOAL("DARK_CHARCOAL"),
    SYSTEM("SYSTEM"),
    SCHEDULED("SCHEDULED"),
    ;

    companion object {
        fun fromPref(raw: String?, isTvDefault: Boolean): AppThemeMode {
            val clean = raw?.trim()
            return entries.firstOrNull { it.prefValue.equals(clean, ignoreCase = true) }
                ?: if (isTvDefault) DARK_OLED else SYSTEM
        }
    }
}
