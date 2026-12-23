package com.dialbird.app.data.config

import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.recording.ProviderQuota

data class ResolvedPlaybackRequest(
    val url: String,
    val userAgent: String,
    val headers: Map<String, String> = emptyMap(),
    val resolvePortalLink: (() -> ResolvedPlaybackRequest)? = null,
    val quota: ProviderQuota? = null,
    val allowPrivateLan: Boolean = false,
    val resolvePortalLinkSuspend: (suspend () -> ResolvedPlaybackRequest)? = null,
    val drmConfig: DrmPlaybackConfig? = null,
    val preferredEngine: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
) {
    override fun toString(): String = "ResolvedPlaybackRequest([redacted])"

    /** Call on an IO dispatcher for providers that issue a fresh URL for each tune. */
    fun materialize(): ResolvedPlaybackRequest = resolvePortalLink?.invoke()?.onSameAccount() ?: this

    /** Cooperative coroutine variant preserving non-blocking Ktor execution on Apple targets. */
    suspend fun materializeAsync(): ResolvedPlaybackRequest =
        (resolvePortalLinkSuspend?.invoke() ?: resolvePortalLink?.invoke())?.onSameAccount() ?: this

    /** Portals return a bare address, which still counts against the connection limit of this request. */
    private fun ResolvedPlaybackRequest.onSameAccount(): ResolvedPlaybackRequest =
        if (quota == null) copy(quota = this@ResolvedPlaybackRequest.quota) else this
}
