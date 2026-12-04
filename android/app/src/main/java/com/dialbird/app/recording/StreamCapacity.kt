package com.dialbird.app.recording

import com.dialbird.app.data.db.PlaylistSourceEntity

fun ProviderQuota.Companion.forSource(
    id: String,
    sources: List<PlaylistSourceEntity>,
    groups: Map<String, String>,
): ProviderQuota {
    val account = groups[id] ?: id
    val limit = sources.asSequence().filter { it.enabled && (groups[it.id] ?: it.id) == account }
        .minOfOrNull { it.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT) } ?: 1
    return ProviderQuota(account, limit)
}
