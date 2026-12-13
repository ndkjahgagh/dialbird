package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.net.toParsedHttpUrlOrNull

/** Source-scoped identity of the configured endpoint, independent of a retry mirror or cache day. */
internal object GuideFeedKeys {
    private val authentication = setOf(
        "username", "user", "password", "pass", "pwd", "key", "token", "access_token",
        "apikey", "api_key", "auth", "signature", "sig", "expires", "expiry",
    )

    private fun endpoint(raw: String): String {
        val url = raw.toParsedHttpUrlOrNull() ?: return raw
        val path = url.pathSegments.mapIndexed { i, segment ->
            if (i > 0 && url.pathSegments[i - 1].lowercase() in authentication) "*" else segment
        }
        val args = url.queryParameterNames.filterNot { it.lowercase() in authentication }.sorted()
        return buildString {
            append(url.host.lowercase()).append(':').append(url.port)
            path.forEach { append('/').append(it.length).append(':').append(it) }
            for (name in args) {
                append('?').append(name.length).append(':').append(name)
                for (value in url.queryParameterValues(name)) append('=').append(value?.length).append(':').append(value)
            }
        }
    }

    fun forSource(sourceId: String, urls: List<String>): Map<String, Long> {
        val endpoints = urls.distinct().associateWith(::endpoint)
        val counts = endpoints.values.groupingBy { it }.eachCount()
        return endpoints.mapValues { (raw, name) ->
            // Feeds distinguishable only by credentials cannot safely inherit each other's rows.
            val key = if (counts[name] == 1) name else raw
            val digest = PlatformCrypto.sha256(("$sourceId\u0000$key").encodeToByteArray())
            var id = 0L
            for (i in 0..7) id = (id shl 8) or (digest[i].toLong() and 255)
            if (id == 0L) 1L else id
        }
    }
}
