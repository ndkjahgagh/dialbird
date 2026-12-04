package com.dialbird.app.data.ingest

import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.HttpUrl

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DispatcharrUrlsBase {
    fun isSameOrigin(cfg: DispatcharrConfig, url: HttpUrl): Boolean =
        runCatching { DispatcharrUrls.originPin(cfg) }.getOrNull() == LanArtworkOriginPolicy.pinOf(url.host, url.port)

    fun proxyStreamUuidSegmentIndex(url: HttpUrl): Int =
        url.toString().toParsedHttpUrlOrNull()?.let { DispatcharrUrls.proxyStreamUuidSegmentIndex(it) } ?: -1

    fun isDispatcharrProxyStreamPath(url: HttpUrl): Boolean =
        proxyStreamUuidSegmentIndex(url) >= 0
}
