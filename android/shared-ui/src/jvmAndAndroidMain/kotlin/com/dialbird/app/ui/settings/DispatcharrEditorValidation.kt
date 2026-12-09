package com.dialbird.app.ui.settings

import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.DispatcharrUrls
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure (JVM-testable) helpers behind the Dispatcharr section of the source editor. Dispatcharr is the single
 * source of truth for the channel lineup, so the editor only collects the server URL, an optional channel
 * profile, optional XC credentials (both or neither) and the simultaneous-stream override.
 */
object DispatcharrEditorValidation {
    enum class Error { INVALID_URL, CREDS_PAIR, HTTPS_REQUIRED }

    /** Rule check without Android resources. */
    fun validateError(
        url: String,
        user: String,
        pass: String,
        strictHttpsCredentials: Boolean = false,
        apiUser: String = "",
        apiPass: String = "",
        apiToken: String = "",
    ): Error? {
        val normalized = DispatcharrUrls.normalizeBaseUrl(url) ?: return Error.INVALID_URL
        if (user.trim().isEmpty() != pass.trim().isEmpty()) return Error.CREDS_PAIR
        val hasApiUser = apiUser.trim().isNotEmpty()
        val hasApiPass = apiPass.trim().isNotEmpty()
        if (hasApiUser != hasApiPass) return Error.CREDS_PAIR
        // Same rule as the LAN phone setup (errHttpsRequired): with strict HTTPS on, XC or API credentials need https.
        val cfg = DispatcharrConfig(baseUrl = normalized.baseUrl, username = user.trim(), password = pass.trim())
        if (DispatcharrUrls.requiresHttpsForCredentials(cfg, strictHttpsCredentials)) return Error.HTTPS_REQUIRED
        val hasAnyApiCreds = apiToken.trim().isNotEmpty() || (hasApiUser && hasApiPass)
        if (strictHttpsCredentials && hasAnyApiCreds && !normalized.baseUrl.startsWith("https://", ignoreCase = true)) {
            return Error.HTTPS_REQUIRED
        }
        return null
    }

    /** @return an error string resource, or null when the input can be saved. */
    fun validate(
        url: String,
        user: String,
        pass: String,
        strictHttpsCredentials: Boolean = false,
        apiUser: String = "",
        apiPass: String = "",
        apiToken: String = "",
    ): StringResource? =
        when (validateError(url, user, pass, strictHttpsCredentials, apiUser, apiPass, apiToken)) {
            Error.INVALID_URL -> Res.string.source_dispatcharr_err_url
            Error.CREDS_PAIR -> Res.string.source_dispatcharr_err_creds_pair
            Error.HTTPS_REQUIRED -> Res.string.source_dispatcharr_err_https_required
            null -> null
        }

    /**
     * Cleartext warning: plain http to a private-LAN Dispatcharr is the normal setup and gets no warning.
     * Plain http to a non-LAN host warns (XC credentials, and the stream URLs themselves, travel in the clear).
     */
    @Suppress("UNUSED_PARAMETER")
    fun shouldWarnCleartext(url: String, user: String, pass: String): Boolean {
        val normalized = DispatcharrUrls.normalizeBaseUrl(url) ?: return false
        val parsed = normalized.baseUrl.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "http") return false
        // Public cleartext always warns (stream URLs, and XC credentials when [user]/[pass] are set, are readable).
        return !StreamUrlResolver.isPrivateLanHostString(parsed.host)
    }

    /** null = Auto (follow Dispatcharr's TunerCount); otherwise the user override in 1..5. */
    fun connectionsOverride(auto: Boolean, selected: Int): Int? = if (auto) null else selected.coerceIn(1, 5)

    /** The profile the user typed wins; otherwise one pasted in an `/output/m3u/<profile>` URL. */
    fun resolveProfile(url: String, profile: String): String {
        val typed = profile.trim()
        if (typed.isNotEmpty()) return typed
        return DispatcharrUrls.normalizeBaseUrl(url)?.profileFromPath.orEmpty()
    }

    /**
     * Secrets for a DISPATCHARR source, or null when [validateError] fails. Every field that other source types
     * use is left blank (SyncRepository/StreamUrlResolver sanitize again anyway).
     */
    fun buildSecrets(
        url: String,
        profile: String,
        user: String,
        pass: String,
        autoConnections: Boolean,
        selectedConnections: Int,
        sharedConnectionAccount: String = "",
        apiUser: String = "",
        apiPass: String = "",
        apiToken: String = "",
        strictHttpsCredentials: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
    ): SourceSecrets? {
        if (validateError(url, user, pass, strictHttpsCredentials = strictHttpsCredentials, apiUser = apiUser, apiPass = apiPass, apiToken = apiToken) != null) return null
        val normalized = DispatcharrUrls.normalizeBaseUrl(url) ?: return null
        return SourceSecrets(
            dispatcharrUrl = normalized.baseUrl,
            dispatcharrProfile = profile.trim().ifBlank { normalized.profileFromPath },
            xtreamUsername = user.trim(),
            // DispatcharrConfig.fromSecrets trims both credentials, so store them trimmed.
            xtreamPassword = pass.trim(),
            sharedConnectionAccount = sharedConnectionAccount.trim(),
            configuredMaxConnections = connectionsOverride(autoConnections, selectedConnections),
            dispatcharrApiUsername = apiUser.trim(),
            dispatcharrApiPassword = apiPass.trim(),
            dispatcharrApiToken = apiToken.trim(),
        )
    }

    /**
     * Whether Save on an HDHomeRun source should first probe discover.json to spot Dispatcharr's /hdhr emulation.
     * Skipped when the address is unchanged from the saved source, and for a plain host on port 80 with no path
     * (a real SiliconDust tuner; Dispatcharr's emulation always lives under a port such as 9191 and/or /hdhr).
     */
    fun shouldProbeHdhrOnSave(cleanBase: String, existingBase: String?): Boolean {
        if (cleanBase.isEmpty()) return false
        if (existingBase != null && HdHomeRunClient.normalizeBase(existingBase) == cleanBase) return false
        if ('/' in cleanBase) return true
        val port = "http://$cleanBase/".toHttpUrlOrNull()?.port ?: return false
        return port != 80
    }

    /** Normalized Dispatcharr base for an HDHomeRun "host[:port][/hdhr]" value (the "Use Dispatcharr" action). */
    fun baseUrlFromHdhrBase(hdhrBase: String): String {
        val trimmed = hdhrBase.trim()
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        return DispatcharrUrls.normalizeBaseUrl(withScheme)?.baseUrl.orEmpty()
    }

    fun probeErrorRes(error: DispatcharrProbeError?): StringResource = when (error) {
        DispatcharrProbeError.INVALID_URL, null -> Res.string.source_dispatcharr_err_url
        DispatcharrProbeError.UNREACHABLE -> Res.string.source_dispatcharr_err_unreachable
        DispatcharrProbeError.TIMEOUT -> Res.string.source_dispatcharr_err_timeout
        DispatcharrProbeError.NOT_DISPATCHARR -> Res.string.source_dispatcharr_err_not_dispatcharr
        DispatcharrProbeError.AUTH_REQUIRED -> Res.string.source_dispatcharr_err_auth
        DispatcharrProbeError.FORBIDDEN -> Res.string.source_dispatcharr_err_forbidden
        DispatcharrProbeError.PROFILE_NOT_FOUND -> Res.string.source_dispatcharr_err_profile
        DispatcharrProbeError.EMPTY_PLAYLIST -> Res.string.source_dispatcharr_err_empty
        DispatcharrProbeError.HTTPS_REQUIRED -> Res.string.source_dispatcharr_err_https_required
        DispatcharrProbeError.LAN_ADDRESS_BLOCKED -> Res.string.source_dispatcharr_err_lan_blocked
    }

    /** Short "host:port[/prefix]" label for a discovered server pill. */
    fun displayAuthority(baseUrl: String): String {
        val parsed = baseUrl.toHttpUrlOrNull() ?: return baseUrl
        val path = parsed.encodedPath.trimEnd('/')
        val defaultPort = okhttp3.HttpUrl.defaultPort(parsed.scheme)
        val port = if (parsed.port == defaultPort) "" else ":${parsed.port}"
        return "${parsed.host}$port$path"
    }
}
