package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.runBlocking
import okio.buffer
import okio.source
import java.io.InputStream

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XtreamClientBase actual constructor() {
    private val selfClient: XtreamClient get() = this as XtreamClient

    fun fetchXtreamSource(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
    ): XtreamFetchResult = runBlocking {
        selfClient.fetchXtreamSourceAsync(
            sourceId = sourceId,
            secrets = secrets,
            userAgent = userAgent,
            includeSportsReplayVod = includeSportsReplayVod,
            useBackupDns = useBackupDns,
        )
    }

    fun fetchXtreamSourceStreaming(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onAuthenticated: (XtreamAccountInfo) -> Unit = {},
        onLiveCandidate: (MappedChannelCandidate) -> Unit,
    ): XtreamStreamingStats = runBlocking {
        selfClient.fetchXtreamSourceStreamingAsync(
            sourceId = sourceId,
            secrets = secrets,
            userAgent = userAgent,
            includeSportsReplayVod = includeSportsReplayVod,
            useBackupDns = useBackupDns,
            maxEntries = maxEntries,
            onAuthenticated = onAuthenticated,
            onLiveCandidate = onLiveCandidate,
        )
    }

    fun fetchVodCategories(
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        useBackupDns: Boolean = false,
    ): List<VodCategory> = runBlocking {
        selfClient.fetchVodCategoriesAsync(
            secrets = secrets,
            userAgent = userAgent,
            kind = kind,
            useBackupDns = useBackupDns,
        )
    }

    fun fetchVodItemsByCategory(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        maxItems: Int = XtreamClient.DEFAULT_MAX_VOD_PER_CATEGORY,
        useBackupDns: Boolean = false,
    ): VodCategoryPageResult = runBlocking {
        selfClient.fetchVodItemsByCategoryAsync(
            sourceId = sourceId,
            secrets = secrets,
            userAgent = userAgent,
            kind = kind,
            categoryId = categoryId,
            categoryName = categoryName,
            maxItems = maxItems,
            useBackupDns = useBackupDns,
        )
    }

    fun fetchMovieInfo(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo = runBlocking {
        selfClient.fetchMovieInfoAsync(
            item = item,
            secrets = secrets,
            userAgent = userAgent,
            useBackupDns = useBackupDns,
        )
    }

    fun fetchSeriesInfo(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo = runBlocking {
        selfClient.fetchSeriesInfoAsync(
            item = item,
            secrets = secrets,
            userAgent = userAgent,
            useBackupDns = useBackupDns,
        )
    }

    fun fetchShortEpg(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        useBackupDns: Boolean = false,
    ): List<EpgProgramEntity> = runBlocking {
        selfClient.fetchShortEpgAsync(
            sourceId = sourceId,
            secrets = secrets,
            streamId = streamId,
            userAgent = userAgent,
            limit = limit,
            useBackupDns = useBackupDns,
        )
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XtreamClientCompanionBase actual constructor() {
    fun parseAccountInfo(stream: InputStream): XtreamAccountInfo =
        XtreamClient.parseAccountInfo(stream.source().buffer())

    fun parseShortEpg(
        stream: InputStream,
        sourceId: String,
        fallbackTvgIdLower: String,
    ): List<EpgProgramEntity> = XtreamClient.parseShortEpg(stream.source().buffer(), sourceId, fallbackTvgIdLower)

    fun parseCategoriesMap(stream: InputStream): Map<String, String> =
        XtreamClient.parseCategoriesMap(stream.source().buffer())

    fun parseLiveStreams(
        stream: InputStream,
        categoriesById: Map<String, String>,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
    ): List<MappedChannelCandidate> = XtreamClient.parseLiveStreams(stream.source().buffer(), categoriesById, maxEntries)

    fun parseLiveStreamsStreaming(
        stream: InputStream,
        categoriesById: Map<String, String>,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        liveExtension: String = "ts",
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): Int = XtreamClient.parseLiveStreamsStreaming(
        source = stream.source().buffer(),
        categoriesById = categoriesById,
        maxEntries = maxEntries,
        liveExtension = liveExtension,
        onCandidate = onCandidate,
    )

    fun parseReplayVodStreams(
        stream: InputStream,
        sourceId: String,
        categoryName: String,
        out: MutableList<SportsReplayEntity>,
        seenIds: MutableSet<String>,
        maxItems: Int = M3uStreamParser.MAX_REPLAYS,
    ) = XtreamClient.parseReplayVodStreams(
        source = stream.source().buffer(),
        sourceId = sourceId,
        categoryName = categoryName,
        out = out,
        seenIds = seenIds,
        maxItems = maxItems,
    )

    fun parseVodStreams(
        stream: InputStream,
        sourceId: String,
        categoryId: String,
        categoryName: String,
        maxItems: Int = XtreamClient.DEFAULT_MAX_VOD_PER_CATEGORY,
    ): VodCategoryPageResult = XtreamClient.parseVodStreams(
        source = stream.source().buffer(),
        sourceId = sourceId,
        categoryId = categoryId,
        categoryName = categoryName,
        maxItems = maxItems,
    )

    fun parseSeriesList(
        stream: InputStream,
        sourceId: String,
        categoryId: String,
        categoryName: String,
        maxItems: Int = XtreamClient.DEFAULT_MAX_VOD_PER_CATEGORY,
    ): VodCategoryPageResult = XtreamClient.parseSeriesList(
        source = stream.source().buffer(),
        sourceId = sourceId,
        categoryId = categoryId,
        categoryName = categoryName,
        maxItems = maxItems,
    )

    fun parseMovieInfo(stream: InputStream, item: VodCatalogItem): VodDetailInfo =
        XtreamClient.parseMovieInfo(stream.source().buffer(), item)

    fun parseSeriesInfo(stream: InputStream, item: VodCatalogItem): VodDetailInfo =
        XtreamClient.parseSeriesInfo(stream.source().buffer(), item)
}
