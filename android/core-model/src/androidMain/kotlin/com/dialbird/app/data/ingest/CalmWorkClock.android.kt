package com.dialbird.app.data.ingest

import android.os.SystemClock

internal actual fun platformUptimeMs(): Long = SystemClock.uptimeMillis()
