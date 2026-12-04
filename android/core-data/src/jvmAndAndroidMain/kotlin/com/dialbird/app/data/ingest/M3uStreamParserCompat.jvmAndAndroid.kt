package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.vod.M3uVodCatalog
import okio.buffer
import okio.source
import java.io.InputStream

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class M3uStreamParserBase actual constructor() {
    fun parse(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
    ): M3uParseResult = M3uStreamParser.parse(
        source = rawStream.source().buffer(),
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
    )

    fun parseStreaming(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
        logoSanitizer: (String?) -> String = StreamUrlResolver::sanitizePublicLogoUrl,
        channelNumberParser: (String?) -> Int? = M3uStreamParser::defaultChannelNumber,
        acceptStreamUrl: ((String) -> Boolean)? = null,
        rewriteStreamUrl: ((String) -> String)? = null,
        detectVodEntries: Boolean = true,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats = M3uStreamParser.parseStreaming(
        source = rawStream.source().buffer(),
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        logoSanitizer = logoSanitizer,
        channelNumberParser = channelNumberParser,
        acceptStreamUrl = acceptStreamUrl,
        rewriteStreamUrl = rewriteStreamUrl,
        detectVodEntries = detectVodEntries,
        onCandidate = onCandidate,
    )

    fun parseVodOnDemand(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean = true,
        maxItems: Int = M3uStreamParser.DEFAULT_MAX_M3U_VOD_ITEMS,
    ): M3uVodCatalog = M3uStreamParser.parseVodOnDemand(
        source = rawStream.source().buffer(),
        redactionCtx = redactionCtx,
        allowPrivateLan = allowPrivateLan,
        maxItems = maxItems,
    )
}
