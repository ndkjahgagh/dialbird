package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import okio.buffer
import okio.source
import java.io.InputStream

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DispatcharrIngestBase actual constructor() {
    fun parsePlaylist(
        stream: InputStream,
        cfg: DispatcharrConfig,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): DispatcharrIngest.Stats = DispatcharrIngest.parsePlaylist(
        source = stream.source().buffer(),
        cfg = cfg,
        redactionCtx = redactionCtx,
        allowPrivateLan = allowPrivateLan,
        maxEntries = maxEntries,
        onCandidate = onCandidate,
    )
}
