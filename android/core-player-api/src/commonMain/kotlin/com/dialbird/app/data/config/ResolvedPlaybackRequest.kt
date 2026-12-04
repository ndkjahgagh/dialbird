package com.dialbird.app.data.config

import com.dialbird.app.recording.ProviderQuota

data class ResolvedPlaybackRequest(
    val url: String,
    val userAgent: String,
    val headers: Map<String, String> = emptyMap(),
    val resolvePortalLink: (() -> ResolvedPlaybackRequest)? = null,
    val quota: ProviderQuota? = null,
    val allowPrivateLan: Boolean = true,
) {
    /** Call on an IO dispatcher for providers that issue a fresh URL for each tune. */
    fun materialize(): ResolvedPlaybackRequest = resolvePortalLink?.invoke() ?: this
}
