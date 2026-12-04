package com.dialbird.app.ui.theme

enum class AppThemeMode(val prefValue: String) {
    LIGHT("LIGHT"),
    DARK_OLED("DARK_OLED"),
    DARK_CHARCOAL("DARK_CHARCOAL"),
    SYSTEM("SYSTEM"),
    SCHEDULED("SCHEDULED"),
    ;

    companion object {
        fun fromPref(raw: String?, isTvDefault: Boolean): AppThemeMode =
            entries.firstOrNull { it.prefValue.equals(raw, ignoreCase = true) }
                ?: if (isTvDefault) DARK_OLED else SYSTEM
    }
}
