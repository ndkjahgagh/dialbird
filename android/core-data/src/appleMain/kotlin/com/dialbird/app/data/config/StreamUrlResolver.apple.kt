package com.dialbird.app.data.config

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverPlatformBase

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverBase : StreamUrlResolverPlatformBase() {
    internal actual fun resolveStalkerBlocking(
        cacheKey: String,
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest =
        throw UnsupportedOperationException("Use ResolvedPlaybackRequest.materializeAsync() on Apple targets")
}
