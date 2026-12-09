package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import okio.buffer
import okio.source
import java.io.InputStream

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XtreamClientBase actual constructor()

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

    fun parseSeriesInfo(stream: InputStream, item: VodCatalogItem): VodDetailInfo =
        XtreamClient.parseSeriesInfo(stream.source().buffer(), item)
}
