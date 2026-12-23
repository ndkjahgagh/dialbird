package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

fun StalkerPortal(
    secrets: SourceSecrets,
    agent: String,
    http: OkHttpClient,
): StalkerPortal = StalkerPortal(
    secrets = secrets,
    agent = agent,
    httpClient = IptvHttpClient(http),
)

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StalkerPortalCompanionBase actual constructor() {
    fun endpoints(raw: String): List<HttpUrl> =
        StalkerPortal.endpointsParsed(raw).map { it.toString().toHttpUrl() }
}
