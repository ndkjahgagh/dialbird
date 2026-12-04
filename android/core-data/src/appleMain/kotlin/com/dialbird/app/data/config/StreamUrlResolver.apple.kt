package com.dialbird.app.data.config

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverPlatformBase

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StreamUrlResolverBase : StreamUrlResolverPlatformBase() {
    internal actual fun tuneStalker(
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest =
        throw UnsupportedOperationException("StalkerPortal not yet moved to commonMain")
}
