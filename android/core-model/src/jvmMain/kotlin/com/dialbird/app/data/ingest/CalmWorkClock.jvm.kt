package com.dialbird.app.data.ingest

internal actual fun platformUptimeMs(): Long = System.nanoTime() / 1_000_000L
