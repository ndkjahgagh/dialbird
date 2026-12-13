package com.dialbird.app.data.net

/** Android's default trust manager already uses the system (and configured user) CA store. */
internal actual fun loadPlatformTlsTrust(): PlatformTlsTrust? = null
