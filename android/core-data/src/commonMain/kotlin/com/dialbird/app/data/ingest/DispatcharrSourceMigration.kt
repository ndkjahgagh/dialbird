package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType

/**
 * Older rows and startup snapshots contain a derived tuner limit. Only the saved
 * override distinguishes an intentional two-stream limit from the former fallback.
 * Leave rows untouched while the credential store is unavailable.
 */
fun PlaylistSourceEntity.withDispatcharrConnectionPolicy(
    secretsFor: (String) -> SourceSecrets,
): PlaylistSourceEntity {
    if (sourceType != SourceType.DISPATCHARR.name) return this
    val saved = runCatching { secretsFor(id) }.getOrNull() ?: return this
    if (saved.dispatcharrUrl.isBlank()) return this
    val effective = DispatcharrConnectionBudget.effective(saved.configuredMaxConnections)
    if (maxConnections == effective && providerConnectionLimit == null) return this
    return copy(maxConnections = effective, providerConnectionLimit = null)
}
