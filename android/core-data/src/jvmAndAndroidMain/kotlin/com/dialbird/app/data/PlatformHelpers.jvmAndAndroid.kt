package com.dialbird.app.data

import java.util.Locale

internal expect fun platformBestDateTimePattern(locale: Locale, skeleton: String): String?

internal expect fun platformDeviceLabel(): String
