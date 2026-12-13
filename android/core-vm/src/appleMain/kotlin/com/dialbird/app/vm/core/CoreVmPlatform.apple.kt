package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.Foundation.NSLocale
import platform.Foundation.NSProcessInfo
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier

internal actual val vmIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformActiveLocaleTag(): String =
    NSLocale.currentLocale.localeIdentifier
        .substringBefore('@')
        .replace('_', '-')
        .trim()
        .ifEmpty { "en" }

/**
 * Monotonic device uptime since boot (`NSProcessInfo.systemUptime`), surviving app force-close/reopen
 * within the same boot without shifting when the user changes wall-clock time.
 */
internal actual fun platformOsElapsedRealtimeMs(): Long =
    (NSProcessInfo.processInfo.systemUptime * 1000.0).toLong().coerceAtLeast(0L)

/**
 * iOS/tvOS App Sandbox denies `kern.bootsessionuuid` (`EPERM`) and `kern.boottime` shifts with
 * wall-clock edits; returning `-1` pairs safely with `systemUptime` in `ParentalLockoutPolicy`
 * so lockouts survive force-close/reopen without resurrecting after a real reboot.
 */
internal actual fun platformOsBootCount(): Int = -1
