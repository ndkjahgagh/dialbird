package com.dialbird.app.vod

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IptvVodCacheClearRaceTest {
    private val source = PlaylistSourceEntity(
        id = "s1",
        name = "Provider",
        sourceType = SourceType.XTREAM.name,
        classificationMode = "RAW_PROVIDER_SMART_FILTER",
    )

    private fun account(host: String) =
        SourceSecrets(xtreamBaseUrl = "https://$host", xtreamUsername = "u", xtreamPassword = "p")

    private fun checkLateResultIsNotCached(
        clear: (IptvVodRepository) -> Unit,
        load: suspend (IptvVodRepository, SourceSecrets) -> Unit,
    ) = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hosts = CopyOnWriteArrayList<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            hosts += url.host
            if (url.host == OLD_HOST) {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val body = when (url.queryParameter("action")) {
                "get_vod_categories" -> """[{"category_id":"c1","category_name":"Films","parent_id":0}]"""
                "get_vod_streams" ->
                    """[{"stream_id":1,"name":"Film","container_extension":"mp4","category_id":"c1"}]"""
                else -> """{"info":{"plot":"Plot"},"movie_data":{"stream_id":1,"name":"Film"}}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = IptvVodRepository(IptvHttpClient(http))
        try {
            val stale = async(Dispatchers.IO) { load(repo, account(OLD_HOST)) }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            clear(repo)
            release.countDown()
            stale.await()

            load(repo, account(NEW_HOST))
            assertTrue(NEW_HOST in hosts, "the cleared cache was refilled by the old account's request")

            val requests = hosts.size
            load(repo, account(NEW_HOST))
            assertEquals(requests, hosts.size, "a result fetched after the clear is still cached")
        } finally {
            release.countDown()
            http.dispatcher.executorService.shutdownNow()
        }
    }

    private val loads = listOf<suspend (IptvVodRepository, SourceSecrets) -> Unit>(
        { repo, secrets -> repo.getCategoriesAsync(source, secrets, VodKind.MOVIE, "ua") },
        { repo, secrets ->
            repo.getItemsAsync(source, secrets, VodKind.MOVIE, "c1", "Films", globalDefaultUserAgent = "ua")
        },
        { repo, secrets ->
            val item = VodCatalogItem("1", "s1", VodKind.MOVIE, "Film", "c1", "Films", providerItemId = "1")
            repo.getDetailAsync(source, secrets, item, "ua")
        },
    )

    @Test
    fun aRequestStartedBeforeItsSourceWasClearedIsNotCached() {
        for (load in loads) checkLateResultIsNotCached({ it.clearSource("s1") }, load)
    }

    @Test
    fun aRequestStartedBeforeEverythingWasClearedIsNotCached() {
        for (load in loads) checkLateResultIsNotCached({ it.clearAll() }, load)
    }

    private companion object {
        const val OLD_HOST = "old.example.com"
        const val NEW_HOST = "new.example.com"
    }
}
