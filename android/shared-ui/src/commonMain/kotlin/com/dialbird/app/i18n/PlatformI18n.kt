package com.dialbird.app.i18n

expect object PlatformI18n {
    fun isRtlLocale(languageTag: String): Boolean
    fun bestDateTimePattern(languageTag: String, skeleton: String, fallbackPattern: String): String
    fun bidiWrap(text: String, isRtl: Boolean): String
}
