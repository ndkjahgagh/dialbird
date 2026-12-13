package com.dialbird.app.data.net

internal actual fun loadPlatformTlsTrust(): PlatformTlsTrust? = DesktopSystemTrust.platformTlsTrust()
