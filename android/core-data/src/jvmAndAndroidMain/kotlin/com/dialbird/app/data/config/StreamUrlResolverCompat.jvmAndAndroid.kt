package com.dialbird.app.data.config

import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.HttpUrl
import java.net.InetAddress

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverBase : StreamUrlResolverPlatformBase() {
    internal actual fun resolveStalkerBlocking(
        cacheKey: String,
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest = kotlinx.coroutines.runBlocking {
        com.dialbird.app.data.ingest.StalkerPortal
            .acquireSharedSessionAsync(cacheKey, secrets, userAgent)
            .tuneAsync(command, replay = replay)
    }

    fun isEmbeddedIpv4Address(addr: InetAddress): Boolean =
        DialbirdIpUtils.isEmbeddedIpv4AddressBytes(addr.address)

    fun isNonNat64EmbeddedIpv4Address(addr: InetAddress): Boolean =
        DialbirdIpUtils.isNonNat64TransitionOrMappedIpv6Bytes(addr.address)

    fun isBlockedSpecialAddress(addr: InetAddress): Boolean =
        DialbirdIpUtils.isBlockedSpecialAddressBytes(addr.address)

    fun isPrivateLanAddress(addr: InetAddress): Boolean =
        DialbirdIpUtils.isPrivateLanAddressBytes(addr.address)

    fun isConfiguredDispatcharrProxyUrl(url: HttpUrl): Boolean {
        val parsed = url.toString().toParsedHttpUrlOrNull() ?: return false
        return StreamUrlResolver.isConfiguredDispatcharrProxyUrl(parsed)
    }
}
