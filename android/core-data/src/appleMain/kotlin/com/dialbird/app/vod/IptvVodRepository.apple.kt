package com.dialbird.app.vod

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class IptvVodRepositoryBase actual constructor() {
    internal actual fun resolveVodPortalBlocking(
        sourceId: String,
        secrets: SourceSecrets,
        ua: String,
        cmd: String,
        seriesEp: String,
    ): ResolvedPlaybackRequest =
        throw UnsupportedOperationException("Use ResolvedPlaybackRequest.materializeAsync() on Apple targets")
}
