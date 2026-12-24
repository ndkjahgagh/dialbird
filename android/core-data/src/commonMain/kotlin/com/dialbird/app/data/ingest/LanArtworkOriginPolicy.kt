package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.atomicfu.atomic

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class LanArtworkOriginPolicyBase()

/**
 * Private-LAN artwork policy for shared image loaders (channel logos, VOD posters).
 */
object LanArtworkOriginPolicy : LanArtworkOriginPolicyBase() {
    data class Pin(val host: String, val port: Int)

    const val DEFAULT_WEB_PORT_KEY = 0

    private val lanOriginsRef = atomic<Set<Pin>>(emptySet())
    private val plexLanOriginsRef = atomic<Set<Pin>>(emptySet())
    private val jellyfinLanOriginsRef = atomic<Set<Pin>>(emptySet())

    fun configuredLanOrigins(): Set<Pin> = lanOriginsRef.value + plexLanOriginsRef.value + jellyfinLanOriginsRef.value

    fun updateFromSecrets(allSecrets: Collection<SourceSecrets>) {
        lanOriginsRef.value = lanSourceOrigins(allSecrets)
    }

    fun updateFromPlexConfig(plexConfig: PlexConfig?) {
        plexLanOriginsRef.value = if (plexConfig == null || !plexConfig.enabled) {
            emptySet()
        } else {
            plexLanOrigins(plexConfig)
        }
    }

    fun updateFromJellyfinConfig(jellyfinConfig: JellyfinConfig) {
        jellyfinLanOriginsRef.value =
            if (jellyfinConfig.isConfigured) privateLanOrigins(listOf(jellyfinConfig.serverUrl)) else emptySet()
    }

    fun clear() {
        lanOriginsRef.value = emptySet()
        plexLanOriginsRef.value = emptySet()
        jellyfinLanOriginsRef.value = emptySet()
    }

    fun plexLanOrigins(plexConfig: PlexConfig): Set<Pin> =
        privateLanOrigins(plexConfig.lanBaseUrls + plexConfig.tailscaleBaseUrls + plexConfig.wanBaseUrls)

    private fun privateLanOrigins(baseUrls: List<String>): Set<Pin> {
        val out = LinkedHashSet<Pin>()
        for (raw in baseUrls) {
            val origin = configuredOriginOf(raw) ?: continue
            if (StreamUrlResolver.isSafeHostString(origin.host) && StreamUrlResolver.isPrivateLanHostString(origin.host)) {
                out.add(origin)
            }
        }
        return out
    }

    fun portKey(port: Int): Int = if (port == 80 || port == 443) DEFAULT_WEB_PORT_KEY else port

    fun lanSourceOrigins(allSecrets: Collection<SourceSecrets>): Set<Pin> {
        val out = LinkedHashSet<Pin>()
        for (s in allSecrets) {
            val endpoints = listOf(
                s.playlistUrl,
                s.xtreamBaseUrl,
                s.xtreamBackupBaseUrl,
                s.portalUrl,
                s.epgUrl,
                s.hdhomerunHost,
                s.dispatcharrUrl,
            ) + s.xtreamFallbackBaseUrls
            for (raw in endpoints) {
                val origin = configuredOriginOf(raw) ?: continue
                if (StreamUrlResolver.isSafeHostString(origin.host) && StreamUrlResolver.isPrivateLanHostString(origin.host)) {
                    out.add(origin)
                }
            }
        }
        return out
    }

    fun pinnedLanOriginFor(requestHost: String, requestPort: Int, configuredLanOrigins: Set<Pin>): Pin? {
        if (configuredLanOrigins.isEmpty()) return null
        val host = normalizeHost(requestHost)
        if (host.isEmpty()) return null
        val candidate = Pin(host, portKey(requestPort))
        return candidate.takeIf { it in configuredLanOrigins && StreamUrlResolver.isPrivateLanHostString(host) }
    }

    /**
     * M237: Returns `true` iff [rawUrl] is an HTTP(S) URL whose host+port matches a user-configured
     * private-LAN source origin (e.g. Dispatcharr, TVHeadend, Jellyfin Live TV, LAN M3U), while
     * strictly rejecting loopback and link-local/metadata hosts.
     */
    fun isConfiguredLanArtworkUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return false
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = normalizeHost(parsed.host)
        if (host.isEmpty() || !StreamUrlResolver.isSafeHostString(host)) return false
        return pinnedLanOriginFor(host, parsed.port, configuredLanOrigins()) != null
    }

    fun isHopAllowed(pin: Pin, hopHost: String, hopPort: Int, peerIsPrivateLan: Boolean): Boolean =
        !peerIsPrivateLan || (normalizeHost(hopHost) == pin.host && portKey(hopPort) == pin.port)

    fun pinOf(host: String, port: Int): Pin = Pin(normalizeHost(host), portKey(port))

    private fun configuredOriginOf(raw: String): Pin? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || LocalPlaylistReference.isLocal(trimmed)) return null
        val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
        val parsed = withScheme.toParsedHttpUrlOrNull() ?: return null
        val host = normalizeHost(parsed.host)
        if (host.isEmpty()) return null
        return Pin(host, portKey(parsed.port))
    }

    internal fun normalizeHost(rawHost: String): String {
        var host = rawHost.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) host = host.substring(1, host.length - 1)
        return host
    }
}
