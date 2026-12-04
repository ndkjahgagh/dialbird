package com.dialbird.app.data

import kotlin.time.TimeSource

private val appleElapsedMark = TimeSource.Monotonic.markNow()

internal actual fun platformElapsedRealtimeMs(): Long =
    appleElapsedMark.elapsedNow().inWholeMilliseconds
