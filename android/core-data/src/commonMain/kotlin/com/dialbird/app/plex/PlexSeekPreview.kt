package com.dialbird.app.plex

/** A server-relative preview. Never follow a media file path or embed credentials. */
fun PlexMediaVersion.seekPreviewPath(positionMs: Long): String? {
    if (positionMs < 0L) return null
    var remaining = positionMs
    for (part in parts) {
        val duration = part.durationMs
        if (duration <= 0 && parts.size > 1) return null
        if (duration > 0 && remaining >= duration) {
            remaining -= duration
            continue
        }
        if (!part.hasPreviewIndex || part.id <= 0 || !part.accessible || !part.exists) return null
        // Most standard definition indexes have a frame every two seconds.
        val frame = remaining - remaining % 2_000L
        return "/library/parts/" + part.id + "/indexes/sd/" + frame
    }
    return null
}
