package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * DRM license URL & ClearKey configuration resolver extracted from [StreamUrlResolver]
 * (`P0-08` unconditional LAN check on HTTPS license URLs, `P2-31` safe DRM pipe header splitting, `P3-1`).
 */
object DrmConfigResolver {
    private const val MANIFEST_TYPE_PREFIX = "__db_manifest="
    private val DRM_PIPE_HEADER_SPLIT_RE = Regex(
        """&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|cookies|origin|authorization|content-type|accept|accept-language|x-[!#$%&'*+\-.^_`|~0-9a-z]+)=)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * `M123`: Normalizes `#KODIPROP:inputstream.adaptive.manifest_type` values to canonical tokens
     * (`"mpd"`, `"hls"`, `"ism"`), or `""` when unrecognized.
     */
    fun normalizeManifestType(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "mpd", "dash", "mpeg-dash" -> "mpd"
        "hls", "m3u8" -> "hls"
        "ism", "smoothstreaming", "mss" -> "ism"
        else -> ""
    }

    /**
     * `M123`: Encodes a normalized manifest type inside the existing encrypted `drmLicenseRef`
     * payload without requiring a Room schema migration. When [manifestType] is blank/unknown,
     * returns [licenseRef] untouched for backwards compatibility.
     */
    fun encodeLicenseRefWithManifestType(licenseRef: String, manifestType: String?): String {
        val cleanLicense = licenseRef.trim()
        if (cleanLicense.isEmpty()) return ""
        val normType = normalizeManifestType(manifestType)
        if (normType.isEmpty()) return cleanLicense
        return "$MANIFEST_TYPE_PREFIX$normType\n$cleanLicense"
    }

    /** `M123`: Extracts `(rawLicense, manifestType)` from a decrypted `drmLicenseRef` payload. */
    fun decodeLicenseRefAndManifestType(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(MANIFEST_TYPE_PREFIX)) return trimmed to ""
        val nl = trimmed.indexOf('\n')
        if (nl <= MANIFEST_TYPE_PREFIX.length) return trimmed to ""
        val type = normalizeManifestType(trimmed.substring(MANIFEST_TYPE_PREFIX.length, nl))
        val license = trimmed.substring(nl + 1).trim()
        return license to type
    }

    fun resolveDrmConfig(
        channel: ChannelEntity,
        secrets: SourceSecrets,
        allowPrivateLan: Boolean,
        expandTokens: (String, SourceSecrets) -> String,
        isStrictHttpsCredentialsEnabled: () -> Boolean = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
    ): DrmPlaybackConfig? {
        val scheme = when (channel.drmScheme.trim().uppercase()) {
            "WIDEVINE" -> DrmScheme.WIDEVINE
            "CLEARKEY" -> DrmScheme.CLEARKEY
            else -> DrmScheme.NONE
        }
        if (scheme == DrmScheme.NONE || channel.drmLicenseRef.isBlank()) return null
        val decryptedRef = runCatching { StreamFieldCipher.open(channel.drmLicenseRef, secrets).trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val (rawLicense, manifestType) = decodeLicenseRefAndManifestType(decryptedRef)
        if (rawLicense.isEmpty()) return null

        if (rawLicense.startsWith("http://", ignoreCase = true) || rawLicense.startsWith("https://", ignoreCase = true)) {
            val pipeIdx = rawLicense.indexOf('|')
            val urlPart = if (pipeIdx > 0) rawLicense.substring(0, pipeIdx).trim() else rawLicense
            val expandedUrl = expandTokens(urlPart, secrets)
            val parsed = expandedUrl.toParsedHttpUrlOrNull() ?: return null
            if (!UrlSecurityPolicy.isSafeHostString(parsed.host) || StreamUrlResolver.containsCredentialPlaceholder(expandedUrl)) {
                return null
            }
            val isLan = UrlSecurityPolicy.isPrivateLanHostString(parsed.host)
            // P0-08: Unconditionally block private-LAN DRM license endpoints (both HTTP and HTTPS)
            // whenever the parent source does not permit private-LAN access.
            if (isLan && !allowPrivateLan) return null
            if (!parsed.isHttps && (!allowPrivateLan || !isLan || isStrictHttpsCredentialsEnabled())) {
                return null
            }
            val drmHeaders = LinkedHashMap<String, String>()
            if (pipeIdx > 0) {
                val pipeParts = rawLicense.substring(pipeIdx + 1).split('|')
                if (pipeParts.size >= 2) {
                    val postData = pipeParts[1].trim()
                    if (postData.isNotEmpty() && postData != "R{SSM}") {
                        return null
                    }
                }
                val headerSection = pipeParts[0].trim()
                if (headerSection.isNotEmpty()) {
                    for (part in headerSection.split(DRM_PIPE_HEADER_SPLIT_RE)) {
                        val eq = part.indexOf('=')
                        if (eq <= 0) continue
                        val k = part.substring(0, eq).trim()
                        val v = UrlSecurityPolicy.sanitizeHeaderValue(
                            UrlSecurityPolicy.decodePercentPreservingPlus(part.substring(eq + 1).trim()),
                        )
                        if (UrlSecurityPolicy.isValidCustomHeaderName(k) && v.isNotEmpty()) {
                            drmHeaders[k] = v
                        }
                    }
                }
            }
            return DrmPlaybackConfig(
                scheme = scheme,
                licenseUrl = expandedUrl,
                headers = drmHeaders,
                manifestType = manifestType,
            )
        }

        if (scheme != DrmScheme.CLEARKEY) return null
        val pairs = parseClearKeyMap(rawLicense)
        if (pairs.isEmpty()) return null
        return DrmPlaybackConfig(
            scheme = DrmScheme.CLEARKEY,
            clearKeyPairs = pairs,
            manifestType = manifestType,
        )
    }

    internal fun parseClearKeyMap(rawLicense: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val trimmed = rawLicense.trim()
        if (trimmed.startsWith("{")) {
            val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            val keys = root?.get("keys") as? JsonArray
            if (keys != null) {
                for (el in keys) {
                    val obj = el as? JsonObject ?: continue
                    val kid = (obj["kid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val key = (obj["k"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (kid.isNotEmpty() && key.isNotEmpty()) {
                        out[kid] = key
                    }
                }
            }
            return out
        }
        for (entry in trimmed.split(',', ';', ' ', '\t')) {
            val clean = entry.trim()
            if (clean.isEmpty()) continue
            val colon = clean.indexOf(':')
            if (colon <= 0 || colon >= clean.length - 1) continue
            val kid = clean.substring(0, colon).trim().replace("-", "")
            val key = clean.substring(colon + 1).trim().replace("-", "")
            if (isHexOrKeyToken(kid) && isHexOrKeyToken(key)) {
                out[kid.lowercase()] = key.lowercase()
            }
        }
        return out
    }

    private fun isHexOrKeyToken(token: String): Boolean =
        token.length >= 16 && token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '_' || it == '-' }
}
