package com.dialbird.app.data.config

import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.HttpUrl
import java.net.InetAddress
import java.util.Locale
import java.util.TimeZone

private val NUMERIC_TZ_JVM_RE = Regex("""^(?:UTC|GMT)?\s*([+-])\s*(\d{1,2})(?::?(\d{2}))?$""", RegexOption.IGNORE_CASE)

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverBase : StreamUrlResolverPlatformBase() {
    internal actual fun resolveStalkerBlocking(
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest =
        com.dialbird.app.data.ingest.StalkerPortal(secrets, userAgent).connect().tune(command, replay = replay)

    fun isEmbeddedIpv4Address(addr: InetAddress): Boolean =
        DialbirdIpUtils.isEmbeddedIpv4AddressBytes(addr.address)

    fun isBlockedSpecialAddress(addr: InetAddress): Boolean =
        DialbirdIpUtils.isBlockedSpecialAddressBytes(addr.address)

    fun isPrivateLanAddress(addr: InetAddress): Boolean =
        DialbirdIpUtils.isPrivateLanAddressBytes(addr.address)

    fun containsKnownSecret(url: HttpUrl, knownSecrets: Collection<String>): Boolean {
        val parsed = url.toString().toParsedHttpUrlOrNull() ?: return false
        return StreamUrlResolver.containsKnownSecret(parsed, knownSecrets)
    }

    fun isCredentialSafeTransportParsed(
        url: HttpUrl,
        raw: String,
        credentialed: Boolean = false,
        knownSecrets: Collection<String> = emptyList(),
    ): Boolean {
        val parsed = url.toString().toParsedHttpUrlOrNull() ?: return false
        return StreamUrlResolver.isCredentialSafeTransportParsed(parsed, raw, credentialed, knownSecrets)
    }

    fun isConfiguredDispatcharrProxyUrl(url: HttpUrl): Boolean {
        val parsed = url.toString().toParsedHttpUrlOrNull() ?: return false
        return StreamUrlResolver.isConfiguredDispatcharrProxyUrl(parsed)
    }

    fun resolveServerTimeZone(rawTz: String?): TimeZone {
        val clean = rawTz?.trim().orEmpty()
        if (clean.isEmpty()) return TimeZone.getTimeZone("UTC")
        NUMERIC_TZ_JVM_RE.matchEntire(clean)?.let { m ->
            val sign = m.groupValues[1]
            val h = m.groupValues[2].toIntOrNull()?.coerceIn(0, 14) ?: 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val gmtId = String.format(Locale.US, "GMT%s%02d:%02d", sign, h, min)
            return TimeZone.getTimeZone(gmtId)
        }
        return TimeZone.getTimeZone(clean)
    }
}
