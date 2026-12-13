package com.dialbird.app.data.ingest

import kotlin.time.TimeSource

private val appleBootMark = TimeSource.Monotonic.markNow()

internal actual fun platformUptimeMs(): Long =
    appleBootMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L) + 1L
