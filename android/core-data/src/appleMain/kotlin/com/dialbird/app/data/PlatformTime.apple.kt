package com.dialbird.app.data

import platform.Foundation.NSProcessInfo

/**
 * Monotonic device uptime since boot (`NSProcessInfo.systemUptime`), matching
 * `CoreVmPlatform.apple.kt` so lockouts and monotonic deadlines survive app relaunch
 * within the same boot without shifting on wall-clock changes.
 */
internal actual fun platformElapsedRealtimeMs(): Long =
    (NSProcessInfo.processInfo.systemUptime * 1000.0).toLong().coerceAtLeast(0L)
