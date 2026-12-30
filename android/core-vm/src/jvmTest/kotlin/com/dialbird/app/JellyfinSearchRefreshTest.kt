package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class JellyfinSearchRefreshTest {
    @Test
    fun refreshReplacesTheVisibleGlobalSearch() = refreshSearch(null)

    @Test
    fun refreshKeepsTheSelectedLibraryAndClearsStaleDetails() = refreshSearch("movies")

    private fun refreshSearch(viewId: String?) {
        val account = JellyfinConfig(
            enabled = true, serverUrl = "http://192.168.1.20:8096", serverName = "Den",
            userId = "u1", username = "viewer", accessToken = "test", deviceId = "device",
        )
        val calls = CopyOnWriteArrayList<HttpUrl>()
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url
                calls += url
                val reply = when (url.encodedPath) {
                    "/Users/u1/Items/old" ->
                        """{"Id":"old","Name":"Detail ${calls.size}","Type":"Movie","Overview":"Cached detail"}"""
                    "/Users/u1/Items" ->
                        """{"Items":[{"Id":"new","Name":"New result","Type":"Movie"}],"TotalRecordCount":1}"""
                    else -> """{"Items":[],"TotalRecordCount":0}"""
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(reply.toResponseBody("application/json".toMediaType())).build()
            }.build()
        val secrets = InMemorySecretStore().apply { setJellyfinConfig(account) }
        try {
            runIsolatedStoreTest(secrets = secrets, httpClient = IptvHttpClient(http)) { store, _, _, _, _, _ ->
                val query = "  Night + day  "
                store.uiStateHolder.update {
                    it.copy(
                        activeSection = NavSection.VOD_LIBRARY, modulesConfigured = true,
                        enabledModules = EnabledAppModules(iptvLive = false, jellyfin = true),
                        selectedOnDemandSourceKey = "jellyfin",
                        jellyfin = store.jellyfin.jellyfinConfigToUiState(account).copy(
                            views = listOf(JellyfinLibraryView("movies", "Movies"), JellyfinLibraryView("tv", "TV")),
                            selectedViewId = viewId, searchQuery = query, homeError = "Previous failure",
                            browseItems = listOf(JellyfinItem("old", "Old result", "Movie")),
                            browseNextStartIndex = 60, browseHasMore = true,
                        ),
                    )
                }
                val client = store.jellyfin.getOrCreateJellyfinClient()
                // Two reads before the refresh must hit the server only once.
                repeat(2) { assertEquals("Detail 1", client.fetchItemDetailAsync(account, "old").name) }
                store.refreshActiveOnDemand()
                assertTrue(awaitCondition { !store.uiState.value.jellyfin.isLoadingItems })
                val result = store.uiState.value.jellyfin
                assertNull(result.homeError)
                assertEquals(listOf("new"), result.browseItems.map { it.id })
                assertEquals(1, result.browseNextStartIndex)
                assertFalse(result.browseHasMore)
                assertEquals(query, result.searchQuery)
                assertEquals(viewId, result.selectedViewId)
                assertEquals(2, calls.size)
                val request = calls.last()
                assertEquals("/Users/u1/Items", request.encodedPath)
                assertEquals(query.trim(), request.queryParameter("SearchTerm"))
                assertEquals(viewId, request.queryParameter("ParentId"))
                assertEquals("0", request.queryParameter("StartIndex"))
                assertEquals("Detail 3", client.fetchItemDetailAsync(account, "old").name)
            }
        } finally {
            http.shutdownForTest()
        }
    }
}
