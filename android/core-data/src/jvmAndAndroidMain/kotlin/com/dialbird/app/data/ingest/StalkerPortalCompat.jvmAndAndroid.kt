package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import kotlinx.coroutines.runBlocking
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
actual open class StalkerPortalBase actual constructor() {
    private val selfPortal: StalkerPortal get() = this as StalkerPortal

    fun connect(): StalkerPortal = runBlocking { selfPortal.connectAsync() }

    fun ensureConnected(): StalkerPortal = runBlocking { selfPortal.ensureConnectedAsync() }

    fun channels(accept: (MappedChannelCandidate, String) -> Unit) = runBlocking {
        selfPortal.channelsAsync(accept)
    }

    fun guide(sourceId: String, channelIds: Map<String, String>): List<EpgProgramEntity> = runBlocking {
        selfPortal.guideAsync(sourceId, channelIds)
    }

    fun sportsReplays(sourceId: String, seal: (String) -> String): List<SportsReplayEntity> = runBlocking {
        selfPortal.sportsReplaysAsync(sourceId, seal)
    }

    fun vodCategories(): List<VodCategory> = runBlocking {
        selfPortal.vodCategoriesAsync()
    }

    fun vodItemsPage(
        sourceId: String,
        categoryId: String,
        categoryName: String,
        page: Int = 1,
        searchQuery: String = "",
    ): VodCategoryPageResult = runBlocking {
        selfPortal.vodItemsPageAsync(sourceId, categoryId, categoryName, page, searchQuery)
    }

    fun vodSeriesEpisodes(item: VodCatalogItem): VodDetailInfo = runBlocking {
        selfPortal.vodSeriesEpisodesAsync(item)
    }

    fun tune(command: String, replay: Boolean = false, seriesEpisode: String = ""): ResolvedPlaybackRequest = runBlocking {
        selfPortal.tuneAsync(command, replay, seriesEpisode)
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StalkerPortalCompanionBase actual constructor() {
    fun endpoints(raw: String): List<HttpUrl> =
        StalkerPortal.endpointsParsed(raw).map { it.toString().toHttpUrl() }
}
