package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** A profile switch cancels media-library loads; the screen that stays open must get its shelves back. */
class ProfileSwitchShelfReloadTest {

    @Test
    fun homeReloadsJellyfinAfterASwitchCancelsItsLoad() = switchDuringJellyfinLoad(NavSection.HOME)

    @Test
    fun onDemandReloadsJellyfinAfterASwitchCancelsItsLoad() = switchDuringJellyfinLoad(NavSection.VOD_LIBRARY)

    private fun switchDuringJellyfinLoad(section: NavSection) {
        val server = "http://192.168.1.20:8096"
        val firstLoadStarted = CountDownLatch(1)
        val releaseFirstLoad = CountDownLatch(1)
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val views = chain.request().url.encodedPath.endsWith("/Views")
                if (views && firstLoadStarted.count > 0L) {
                    firstLoadStarted.countDown()
                    releaseFirstLoad.await(5, TimeUnit.SECONDS)
                }
                val body = if (views) {
                    """{"Items":[{"Id":"v1","Name":"Movies","CollectionType":"movies"}]}"""
                } else {
                    """{"TotalRecordCount":0,"Items":[]}"""
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()
        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = server,
                    serverName = "Den",
                    userId = "u1",
                    username = "sam",
                    accessToken = "tok",
                    deviceId = "dev-1",
                ),
            )
        }
        try {
            runIsolatedStoreTest(secrets = secrets, httpClient = IptvHttpClient(http)) { store, _, _, _, _, _ ->
                store.profileController.initialize()
                store.uiStateHolder.update {
                    it.copy(
                        activeSection = section,
                        modulesConfigured = true,
                        enabledModules = EnabledAppModules(iptvLive = false, jellyfin = true),
                        selectedOnDemandSourceKey = "jellyfin",
                        jellyfin = JellyfinUiState(enabled = true, isConfigured = true, serverUrl = server, serverName = "Den"),
                    )
                }
                val guest = store.createProfile(name = "Guest")
                store.loadJellyfinHome()
                assertTrue(awaitCondition(5_000L) { firstLoadStarted.count == 0L }, "the first load reached the server")

                assertTrue(store.switchProfile(guest.id))
                releaseFirstLoad.countDown()

                assertTrue(
                    awaitCondition(5_000L) { store.uiState.value.jellyfin.views.isNotEmpty() },
                    "the open section reloads its libraries",
                )
                assertEquals(guest.id, store.uiState.value.activeProfile.id)
                assertEquals(section, store.uiState.value.activeSection)
            }
        } finally {
            releaseFirstLoad.countDown()
            http.dispatcher.executorService.shutdownNow()
        }
    }
}
