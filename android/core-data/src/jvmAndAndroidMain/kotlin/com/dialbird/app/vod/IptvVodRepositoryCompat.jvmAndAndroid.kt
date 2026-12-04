package com.dialbird.app.vod

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.runBlocking
import okio.buffer
import okio.source
import java.io.InputStream

fun IptvVodRepository(
    localStreamOpener: ((String) -> InputStream?)?,
    httpClient: IptvHttpClient = IptvHttpClient(),
): IptvVodRepository = IptvVodRepository.withLocalSourceOpener(
    httpClient = httpClient,
    localSourceOpener = localStreamOpener?.let { fn ->
        { uriString -> fn(uriString)?.source()?.buffer() }
    },
)

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class IptvVodRepositoryBase actual constructor() {
    private val selfRepo: IptvVodRepository get() = this as IptvVodRepository

    internal actual fun resolveVodPortalBlocking(
        sourceId: String,
        secrets: SourceSecrets,
        ua: String,
        cmd: String,
        seriesEp: String,
    ): ResolvedPlaybackRequest = runBlocking {
        selfRepo.stalkerSessionAsync(sourceId, secrets, ua, forceReconnect = false)
            .tuneAsync(cmd, replay = true, seriesEpisode = seriesEp)
    }

    fun getCategories(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): List<VodCategory> = runBlocking {
        selfRepo.getCategoriesAsync(source, secrets, kind, globalDefaultUserAgent, forceRefresh)
    }

    fun getItems(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        page: Int = 1,
        searchQuery: String = "",
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): VodCategoryPageResult = runBlocking {
        selfRepo.getItemsAsync(source, secrets, kind, categoryId, categoryName, page, searchQuery, globalDefaultUserAgent, forceRefresh)
    }

    fun getDetail(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        item: VodCatalogItem,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): VodDetailInfo = runBlocking {
        selfRepo.getDetailAsync(source, secrets, item, globalDefaultUserAgent, forceRefresh)
    }
}
