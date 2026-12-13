package com.dialbird.app.data.ingest

private val jvmBootNs: Long = System.nanoTime()

internal actual fun platformUptimeMs(): Long =
    ((System.nanoTime() - jvmBootNs) / 1_000_000L).coerceAtLeast(0L) + 1L
