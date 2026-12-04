package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** null if secrets.dispatcharrUrl is blank/invalid. Takes user/pass from xtreamUsername/xtreamPassword. */
fun DispatcharrConfig.Companion.fromSecrets(secrets: SourceSecrets): DispatcharrConfig? {
    val raw = secrets.dispatcharrUrl.trim()
    if (raw.isEmpty()) return null
    val normalized = DispatcharrUrls.normalizeBaseUrl(raw) ?: return null
    return DispatcharrConfig(
        baseUrl = normalized.baseUrl,
        profile = secrets.dispatcharrProfile.trim().ifEmpty { normalized.profileFromPath },
        username = secrets.xtreamUsername.trim(),
        password = secrets.xtreamPassword.trim(),
    )
}

/**
 * Pure URL helpers for Dispatcharr (https://github.com/Dispatcharr/Dispatcharr).
 *
 * Output endpoints used (from Dispatcharr apps/output; none of the optional query params are sent, so
 * Dispatcharr's defaults apply: tvg-id = channel number, cached logos on the Dispatcharr host,
 * `/proxy/ts/stream/<uuid>` stream URLs):
 * - no auth: `{base}/output/m3u[/{profile}]`, `{base}/output/epg[/{profile}]`
 * - XC user: `{base}/get.php?username=U&password=P`, `{base}/xmltv.php?username=U&password=P`
 *   (streams become `{base}/live/U/P/{channelId}`; the profile comes from the Dispatcharr user)
 * - `{base}/api/core/version/` (no auth), `{base}/hdhr[/{profile}]/discover.json` (TunerCount)
 */
object DispatcharrUrls {
    data class NormalizedInput(val baseUrl: String, val profileFromPath: String)

    const val DEFAULT_PORT: Int = 9191

    private val SCHEME_RE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*://""")
    private val UUID_RE = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")
    private val XC_STREAM_ID_RE = Regex("""^\d{1,12}$""")
    private val CHANNEL_KEY_RE = Regex("""^[A-Za-z0-9\-]{1,64}$""")
    private val XC_ENDPOINTS = setOf("get.php", "player_api.php", "xmltv.php")

    /**
     * Accepts "host:port", "http(s)://host[:port][/prefix]", and pasted ".../output/m3u[/<profile>]",
     * ".../output/epg[...]", ".../hdhr[/...][/discover.json|lineup.json]", ".../(get|player_api|xmltv).php",
     * ".../api/core/version/". Rejects userinfo, fragments, non-http(s), unsafe hosts
     * ([StreamUrlResolver.isSafeHostString]). Drops the query. Lowercases scheme/host. Returns null if invalid.
     */
    fun normalizeBaseUrl(raw: String): NormalizedInput? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048) return null
        if (trimmed.any { it.isWhitespace() || it == '\\' } || '#' in trimmed) return null
        val withScheme = if (SCHEME_RE.containsMatchIn(trimmed)) trimmed else "http://$trimmed"
        val low = withScheme.lowercase(Locale.US)
        if (!low.startsWith("http://") && !low.startsWith("https://")) return null
        // Reject userinfo before parsing (also catches "user@host" without a scheme).
        val authority = withScheme.substringAfter("://").substringBefore('/').substringBefore('?')
        if ('@' in authority) return null
        val parsed = withScheme.toHttpUrlOrNull() ?: return null
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return null
        if (parsed.fragment != null) return null
        if (!StreamUrlResolver.isSafeHostString(parsed.host)) return null

        val segs = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        var profile = ""
        var changed = true
        while (changed && segs.isNotEmpty()) {
            changed = false
            val n = segs.size
            val last = segs[n - 1].lowercase(Locale.US)
            // /output/(m3u|epg)
            if (n >= 2 && segs[n - 2].equals("output", true) && (last == "m3u" || last == "epg")) {
                segs.subList(n - 2, n).clear()
                changed = true
                continue
            }
            // /output/(m3u|epg)/<profile>
            if (n >= 3 && segs[n - 3].equals("output", true) &&
                (segs[n - 2].equals("m3u", true) || segs[n - 2].equals("epg", true))
            ) {
                if (profile.isEmpty()) profile = segs[n - 1].trim()
                segs.subList(n - 3, n).clear()
                changed = true
                continue
            }
            // /hdhr(/.*)?
            val hdhrIdx = segs.indexOfFirst { it.equals("hdhr", true) }
            if (hdhrIdx >= 0) {
                segs.subList(hdhrIdx, segs.size).clear()
                changed = true
                continue
            }
            // /(get|player_api|xmltv).php
            if (last in XC_ENDPOINTS) {
                segs.removeAt(n - 1)
                changed = true
                continue
            }
            // /api/core/version
            if (n >= 3 && segs[n - 3].equals("api", true) && segs[n - 2].equals("core", true) && last == "version") {
                segs.subList(n - 3, n).clear()
                changed = true
                continue
            }
        }
        if (segs.any { it == "." || it == ".." }) return null
        val builder = HttpUrl.Builder()
            .scheme(parsed.scheme)
            .host(parsed.host)
            .port(parsed.port)
        for (s in segs) builder.addPathSegment(s)
        val base = builder.build().toString().trimEnd('/')
        if (profile.length > 128 || profile.any { it.isISOControl() }) profile = ""
        return NormalizedInput(baseUrl = base, profileFromPath = profile)
    }

    private fun baseBuilder(cfg: DispatcharrConfig): HttpUrl.Builder {
        val parsed = (cfg.baseUrl.trim().trimEnd('/') + "/").toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid Dispatcharr base URL")
        return parsed.newBuilder().query(null).fragment(null)
    }

    private fun effectiveProfile(cfg: DispatcharrConfig): String =
        if (cfg.usesXcAuth) "" else cfg.profile.trim()

    /** `{base}/api/core/version/` */
    fun versionUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/core/version/").build().toString()

    /** `{base}/api/accounts/token/` */
    fun tokenUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/accounts/token/").build().toString()

    /** `{base}/api/accounts/token/refresh/` */
    fun tokenRefreshUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/accounts/token/refresh/").build().toString()

    /** `{base}/api/accounts/users/me/` */
    fun meUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/accounts/users/me/").build().toString()

    /** `{base}/api/channels/channels/` */
    fun channelsApiUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/channels/channels/").build().toString()

    /** `{base}/api/channels/recordings/` */
    fun recordingsApiUrl(cfg: DispatcharrConfig): String =
        baseBuilder(cfg).addPathSegments("api/channels/recordings/").build().toString()

    /** `{base}/api/channels/recordings/{id}/` */
    fun recordingDetailUrl(cfg: DispatcharrConfig, recordingId: Long): String =
        baseBuilder(cfg).addPathSegments("api/channels/recordings").addPathSegment(recordingId.toString()).addPathSegment("").build().toString()

    /** `{base}/api/channels/recordings/{id}/stop/` */
    fun recordingStopUrl(cfg: DispatcharrConfig, recordingId: Long): String =
        baseBuilder(cfg).addPathSegments("api/channels/recordings").addPathSegment(recordingId.toString()).addPathSegment("stop").addPathSegment("").build().toString()

    /** `{base}/api/channels/recordings/{id}/file/` */
    fun recordingFileUrl(cfg: DispatcharrConfig, recordingId: Long): String =
        baseBuilder(cfg).addPathSegments("api/channels/recordings").addPathSegment(recordingId.toString()).addPathSegment("file").addPathSegment("").build().toString()

    /**
     * Exact scheme + normalized host + effective port equality check for attaching Bearer/API tokens.
     * Prevents cross-scheme downgrade or cross-port credential forwarding on the same host.
     */
    fun isExactTokenOrigin(baseUrl: String, candidateUrl: String): Boolean {
        val base = normalizeBaseUrl(baseUrl)?.baseUrl?.toHttpUrlOrNull() ?: return false
        val target = candidateUrl.trim().toHttpUrlOrNull() ?: return false
        return base.scheme == target.scheme &&
            base.host.equals(target.host, ignoreCase = true) &&
            base.port == target.port
    }

    /** `{base}/hdhr/discover.json` or `{base}/hdhr/{profile}/discover.json` (profile only without XC auth). */
    fun discoverUrl(cfg: DispatcharrConfig): String {
        val b = baseBuilder(cfg).addPathSegment("hdhr")
        val profile = effectiveProfile(cfg)
        if (profile.isNotEmpty()) b.addPathSegment(profile)
        return b.addPathSegment("discover.json").build().toString()
    }

    /** no XC: `{base}/output/m3u[/{profile}]`; XC: `{base}/get.php?username=..&password=..` */
    fun playlistUrl(cfg: DispatcharrConfig): String {
        val b = baseBuilder(cfg)
        if (cfg.usesXcAuth) {
            return b.addPathSegment("get.php")
                .addQueryParameter("username", cfg.username)
                .addQueryParameter("password", cfg.password)
                .build().toString()
        }
        b.addPathSegments("output/m3u")
        val profile = effectiveProfile(cfg)
        if (profile.isNotEmpty()) b.addPathSegment(profile)
        return b.build().toString()
    }

    /** no XC: `{base}/output/epg[/{profile}]`; XC: `{base}/xmltv.php?username=..&password=..` */
    fun epgUrl(cfg: DispatcharrConfig): String {
        val b = baseBuilder(cfg)
        if (cfg.usesXcAuth) {
            return b.addPathSegment("xmltv.php")
                .addQueryParameter("username", cfg.username)
                .addQueryParameter("password", cfg.password)
                .build().toString()
        }
        b.addPathSegments("output/epg")
        val profile = effectiveProfile(cfg)
        if (profile.isNotEmpty()) b.addPathSegment(profile)
        return b.build().toString()
    }

    /** Credential-free scope mixed into the change fingerprint: "base|profile|authMode". */
    fun fingerprintScope(cfg: DispatcharrConfig): String {
        val mode = if (cfg.usesXcAuth) DispatcharrAuthMode.XC else DispatcharrAuthMode.NONE
        return "${cfg.baseUrl.trim().trimEnd('/').lowercase(Locale.US)}|${effectiveProfile(cfg)}|${mode.name}"
    }

    fun originPin(cfg: DispatcharrConfig): LanArtworkOriginPolicy.Pin {
        val parsed = baseBuilder(cfg).build()
        return LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port)
    }

    /** Origin pin of a stored (possibly un-normalized) base URL, or null when it is blank/invalid. */
    fun originPinOfBaseUrl(raw: String): LanArtworkOriginPolicy.Pin? {
        if (raw.isBlank()) return null
        val n = normalizeBaseUrl(raw) ?: return null
        return runCatching { originPin(DispatcharrConfig(baseUrl = n.baseUrl)) }.getOrNull()
    }

    /**
     * True when strict HTTPS mode ([strictHttpsCredentials]) is on and XC credentials would be sent over plain
     * http (get.php/xmltv.php query and /live/U/P/ stream paths). Credential-free no-auth mode is exempt.
     */
    fun requiresHttpsForCredentials(cfg: DispatcharrConfig, strictHttpsCredentials: Boolean): Boolean {
        if (!strictHttpsCredentials || !cfg.usesXcAuth) return false
        val scheme = runCatching { baseBuilder(cfg).build().scheme }.getOrNull() ?: return false
        return scheme != "https"
    }

    /**
     * When the configured base is https, a same-origin `http://` URL that Dispatcharr emitted (e.g. behind a
     * reverse proxy that does not forward X-Forwarded-Proto) is upgraded to https, so XC credentials in
     * `/live/U/P/<id>` paths never travel in cleartext although the user configured https. A default-port (80)
     * URL takes the base's port. Any other URL is returned unchanged.
     */
    fun upgradeToBaseScheme(cfg: DispatcharrConfig, rawUrl: String): String {
        val base = runCatching { baseBuilder(cfg).build() }.getOrNull() ?: return rawUrl
        if (!base.isHttps) return rawUrl
        val u = rawUrl.trim().toHttpUrlOrNull() ?: return rawUrl
        if (u.isHttps || !isSameOrigin(cfg, u)) return rawUrl
        val port = if (u.port == 80) base.port else u.port
        return u.newBuilder().scheme("https").port(port).build().toString()
    }

    /** Host equal (normalized) and [LanArtworkOriginPolicy.portKey] equal (80 and 443 are one web origin). */
    fun isSameOrigin(cfg: DispatcharrConfig, url: HttpUrl): Boolean =
        runCatching { originPin(cfg) }.getOrNull() == LanArtworkOriginPolicy.pinOf(url.host, url.port)

    /**
     * "/[prefix/]proxy/ts/stream/<uuid>" -> uuid (lowercase); "/[prefix/]live/<u>/<p>/<id>[.ext]" -> "xc:<id>";
     * else null. Works on tokenized URLs (credential placeholders in the path).
     */
    fun channelKeyFromStreamUrl(streamUrl: String): String? {
        val raw = streamUrl.trim()
        if (raw.isEmpty()) return null
        val afterScheme = if ("://" in raw) raw.substringAfter("://") else raw
        val path = afterScheme.substringAfter('/', "").substringBefore('?').substringBefore('#')
        val segs = path.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return null
        for (i in segs.size - 4 downTo 0) {
            if (segs[i].equals("proxy", true) && segs[i + 1].equals("ts", true) && segs[i + 2].equals("stream", true)) {
                val key = segs[i + 3]
                return if (CHANNEL_KEY_RE.matches(key)) key.lowercase(Locale.US) else null
            }
        }
        if (segs.size >= 4) {
            val i = segs.size - 4
            if (segs[i].equals("live", true)) {
                val id = segs[i + 3].substringBefore('.')
                if (XC_STREAM_ID_RE.matches(id)) return "xc:$id"
            }
        }
        return null
    }

    /** Index (in [HttpUrl.pathSegments]) of the UUID of a `.../proxy/ts/stream/<uuid>` path, else -1. */
    fun proxyStreamUuidSegmentIndex(url: HttpUrl): Int {
        val segs = url.pathSegments
        var last = segs.size - 1
        while (last >= 0 && segs[last].isEmpty()) last--
        if (last < 3) return -1
        return if (UUID_RE.matches(segs[last]) &&
            segs[last - 1].equals("stream", true) &&
            segs[last - 2].equals("ts", true) &&
            segs[last - 3].equals("proxy", true)
        ) {
            last
        } else {
            -1
        }
    }

    /** The last 4 path segments are `proxy/ts/stream/<uuid>` (36-char RFC 4122 form). */
    fun isDispatcharrProxyStreamPath(url: HttpUrl): Boolean = proxyStreamUuidSegmentIndex(url) >= 0

    fun looksLikeDispatcharr(friendlyName: String): Boolean =
        friendlyName.contains("dispatcharr", ignoreCase = true)
}
