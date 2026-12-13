package com.dialbird.app.data.db

import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.recording.ProviderQuota

val PlaylistSourceEntity.hasServerManagedConnections: Boolean
    get() = sourceType == SourceType.DISPATCHARR.name && maxConnections == DispatcharrConnectionBudget.SERVER_MANAGED

/** A server-managed source still shares the device's finite playback and recording capacity. */
val PlaylistSourceEntity.deviceConnectionBudget: Int
    get() = if (hasServerManagedConnections) ProviderQuota.DEVICE_LIMIT else maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
