package com.dialbird.app

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.plex.PlexMediaItem

/** Length prefixes keep user- and server-provided identifiers unambiguous. Never use tokens. */
object PlexOwnership {
    private fun digest(vararg ids: String): String {
        val bytes = ids.joinToString("") { "${it.length}:$it" }.encodeToByteArray()
        return PlatformCrypto.sha256(bytes).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    fun account(cfg: PlexConfig): String? {
        if (cfg.homeSessionLocked || cfg.ownerUserUuid.isBlank() || cfg.serverMachineId.isBlank() ||
            cfg.activeHomeUserUuid.isBlank()) return null
        return digest(cfg.ownerUserUuid, cfg.activeHomeUserUuid, cfg.serverMachineId)
    }

    fun tracks(profileId: String, plex: PlexUiState, item: PlexMediaItem): String? {
        val account = plex.accountScope ?: return null
        if (profileId.isBlank() || plex.homeSessionLocked) return null
        val series = item.grandparentRatingKey.trim()
        val key = series.ifBlank { item.ratingKey.trim() }.takeIf { it.isNotEmpty() } ?: return null
        val kind = if (series.isNotEmpty()) "series" else item.type.lowercase()
        return "plex:v2:" + digest(profileId, account, plex.activeHomeUserUuid, plex.serverMachineId, kind, key)
    }

    fun artwork(plex: PlexUiState, item: PlexMediaItem, path: String, rendition: String): String =
        "plex-art:v2:" + digest(plex.artworkScope, plex.artworkProfileId, plex.activeHomeUserUuid, plex.serverMachineId,
            if (plex.accountScope == null) plex.sessionRevision.toString() else "",
            item.ratingKey, path, rendition)
}
