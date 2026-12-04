package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets

/**
 * Resolved connection settings for one Dispatcharr source. Dispatcharr is the single source of truth for
 * channels, numbering, names, groups, logos, EPG mapping, failover and connection limits; Dialbird follows it.
 */
data class DispatcharrConfig(
    /** Normalized base URL, e.g. "http://192.168.1.50:9191" or "https://tv.example.com/dispatcharr" (no trailing '/'). */
    val baseUrl: String,
    /** Optional Dispatcharr channel profile (ignored in XC mode, where the Dispatcharr user selects it). */
    val profile: String = "",
    /** Optional Dispatcharr XC username (both or neither with [password]). */
    val username: String = "",
    /** Optional Dispatcharr XC password. */
    val password: String = "",
) {
    val usesXcAuth: Boolean get() = username.isNotEmpty() && password.isNotEmpty()

    override fun toString(): String =
        "DispatcharrConfig(profileSet=${profile.isNotEmpty()}, xc=$usesXcAuth)"

    companion object {
        /** null if secrets.dispatcharrUrl is blank/invalid. Takes user/pass from xtreamUsername/xtreamPassword. */
        fun fromSecrets(secrets: SourceSecrets): DispatcharrConfig? {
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
    }
}

enum class DispatcharrAuthMode { NONE, XC }

enum class DispatcharrProbeError {
    INVALID_URL,
    UNREACHABLE,
    TIMEOUT,
    NOT_DISPATCHARR,
    AUTH_REQUIRED,
    FORBIDDEN,
    PROFILE_NOT_FOUND,
    EMPTY_PLAYLIST,

    /** Dialbird refused the request: strict HTTPS mode is on and XC credentials would go over http. */
    HTTPS_REQUIRED,

    /** Dialbird refused the request: a non-private host name resolved to a private-LAN address (use the IP). */
    LAN_ADDRESS_BLOCKED,
}

data class DispatcharrProbeResult(
    val ok: Boolean,
    val version: String = "",
    val friendlyName: String = "",
    /** Raw (unclamped) TunerCount, null if discover.json failed. */
    val tunerCount: Int? = null,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    val authMode: DispatcharrAuthMode = DispatcharrAuthMode.NONE,
    val normalizedBaseUrl: String = "",
    val error: DispatcharrProbeError? = null,
    val dvrPrivilege: DispatcharrDvrPrivilege? = null,
    val dvrError: String? = null,
)

data class DiscoveredDispatcharr(
    val baseUrl: String,
    val friendlyName: String,
    val version: String,
    val tunerCount: Int?,
)

class DispatcharrHttpException(val code: Int) : java.io.IOException("HTTP $code")
