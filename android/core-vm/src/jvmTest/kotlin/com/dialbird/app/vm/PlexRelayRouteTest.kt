package com.dialbird.app.vm

import com.dialbird.app.ControllableStorePlatformHost
import com.dialbird.app.DialbirdStore
import com.dialbird.app.awaitCondition
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.runIsolatedStoreTest
import com.dialbird.app.shutdownForTest
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What happens when none of the stored addresses of a Plex server answers. */
class PlexRelayRouteTest {
    private class Call(val host: String, val path: String, val token: String?)

    private class Net {
        val calls = CopyOnWriteArrayList<Call>()

        /** Hosts that answer, with the server ID they give. Every other host is dead. */
        @Volatile var servers = mapOf<String, String>()
        @Volatile var directory = listOf(STORED_WAN to false, FRESH_WAN to false, RELAY to true)
        @Volatile var onLookup: () -> Unit = {}
        val smbHosts = CopyOnWriteArrayList<String>()
        val artworkHosts = CopyOnWriteArrayList<String>()
        val clock = ControllableStorePlatformHost()
        val platform = object : PlexPlatform {
            override suspend fun probeSmbShare(config: PlexConfig, host: String, shareName: String, relativePath: String): Boolean {
                smbHosts += host
                return true
            }
            override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {
                artworkHosts += origin.host
            }
        }

        val lookups get() = calls.count { it.host == "plex.tv" }
        fun paths(base: String) = calls.filter { it.host == host(base) }.map { it.path }

        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            calls += Call(req.url.host, path, req.header("X-Plex-Token"))
            val body = when {
                req.url.host == "plex.tv" -> {
                    onLookup()
                    directory.joinToString(",", """[{"name":"Den","clientIdentifier":"srv-1","provides":"server","connections":[""", "]}]") {
                        """{"uri":"${it.first}","local":false,"relay":${it.second}}"""
                    }
                }
                path == "/identity" -> {
                    val id = servers[req.url.host] ?: throw IOException("unreachable")
                    """{"MediaContainer":{"machineIdentifier":"$id"}}"""
                }
                req.url.host !in servers -> throw IOException("unreachable")
                path == "/library/sections" -> """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
                path == "/video/:/transcode/universal/decision" -> """{"MediaContainer":{"generalDecisionCode":1001}}"""
                else -> """{"MediaContainer":{"size":0}}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = IptvHttpClient(okClient)
    }

    private val config = PlexConfig(
        enabled = true,
        accountToken = "account-token",
        serverAccessToken = "server-token",
        clientIdentifier = "client-1",
        serverName = "Den",
        serverMachineId = "srv-1",
        lanBaseUrls = listOf(STORED_LAN),
        wanBaseUrls = listOf(STORED_WAN),
    )

    private val movie = PlexMediaItem(
        ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Film", durationMs = 600_000L,
        librarySectionTitle = "Movies",
        media = listOf(PlexMediaVersion(bitrateKbps = 20_000, parts = listOf(PlexMediaPart(id = 7L, key = "/library/parts/7/file.mkv", container = "mkv")))),
    )

    private fun withServer(
        config: PlexConfig = this.config,
        block: suspend Net.(store: DialbirdStore, db: DialbirdDatabase, secrets: InMemorySecretStore) -> Unit,
    ) {
        val net = Net()
        val dir = Files.createTempDirectory("dialbird-plex-relay-").toFile()
        val downloads = object : VodDownloadPlatformHost {
            override fun downloadsDirPath(): String = dir.absolutePath
            override fun isWifiConnected(): Boolean = true
            override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
        }
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                platform = net.clock,
                httpClient = net.client,
                vodDownloadPlatform = downloads,
                plexPlatform = net.platform,
            ) { store, db, _, _, secrets, _ ->
                store.uiStateHolder.update {
                    it.copy(
                        enabledModules = it.enabledModules.copy(plex = true),
                        plex = it.plex.copy(isConfigured = true, serverMachineId = "srv-1"),
                    )
                }
                net.block(store, db, secrets)
            }
        } finally {
            net.okClient.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    private suspend fun DialbirdStore.race(force: Boolean = true) = plexController.raceEndpoints(forceRefresh = force)

    @Test
    fun aFreshDirectAddressIsUsedBeforeRelay() = withServer { store, _, secrets ->
        servers = mapOf(host(FRESH_WAN) to "srv-1", host(RELAY) to "srv-1")
        val route = store.race()
        assertEquals(FRESH_WAN, route?.baseUrl)
        assertEquals(PlexRouteTier.WAN, route?.tier)
        assertTrue("Relay is not touched while a direct address works", paths(RELAY).isEmpty())
        assertEquals("The stored address was already tried", 1, paths(STORED_WAN).size)
        assertEquals("The address must be usable without a new race", route, store.race(force = false))
        assertEquals(config, secrets.getPlexConfig())
    }

    @Test
    fun aStoredAddressThatAnswersNeverAsksPlex() = withServer { store, _, _ ->
        servers = mapOf(host(STORED_WAN) to "srv-1", host(RELAY) to "srv-1")
        assertEquals(STORED_WAN, store.race()?.baseUrl)
        assertEquals(0, lookups)
    }

    @Test
    fun relayIsLastServesTheLibraryAndIsNeverStored() = withServer { store, _, secrets ->
        servers = mapOf(host(RELAY) to "srv-1")
        assertEquals(PlexRouteTier.RELAY, store.race()?.tier)
        assertEquals(RELAY, store.uiState.value.plex.activeBaseUrl)
        assertEquals(PlexRouteTier.RELAY, store.uiState.value.plex.activeRouteTier)

        assertTrue("Posters load over relay too", awaitCondition { host(RELAY) in artworkHosts })

        store.plexController.loadHomeHubs(forceRefresh = true)
        assertTrue(awaitCondition { store.uiState.value.plex.sections.isNotEmpty() })
        val (_, plan) = store.plexController.planPlayback(movie, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY)
        assertTrue(plan.isTranscode)
        assertEquals(RELAY, plan.apiBaseUrl)
        assertFalse(plan.allowPrivateLan)
        store.plexController.reportTimelineTransition(movie, "session", "paused", 30_000L, 600_000L, owner = null)
        assertTrue(awaitCondition { "/:/timeline" in paths(RELAY) })

        val relayCalls = calls.filter { it.host == host(RELAY) }
        assertEquals("The server proves its identity first", "/identity", relayCalls.first().path)
        assertTrue(calls.filter { it.path == "/identity" }.all { it.token.isNullOrEmpty() })
        assertTrue(relayCalls.none { it.token == "account-token" })
        assertEquals(config, secrets.getPlexConfig())

        servers = mapOf(host(STORED_LAN) to "srv-1", host(RELAY) to "srv-1")
        assertEquals("The next race returns to a direct address", STORED_LAN, store.race()?.baseUrl)
    }

    @Test
    fun relayGivesWayToADirectAddressThatAnswersAgain() = withServer { store, _, _ ->
        suspend fun plannedBase() = store.plexController.planPlayback(movie).second.apiBaseUrl
        fun probes() = calls.count { it.path == "/identity" }
        servers = mapOf(host(RELAY) to "srv-1")
        assertEquals(RELAY, store.race()?.baseUrl)

        clock.nowMs += 61_000L
        assertEquals("Relay stays while nothing else answers", RELAY, plannedBase())
        directory = emptyList()
        clock.nowMs += 61_000L
        assertEquals("Relay stays when Plex lists nothing", RELAY, plannedBase())

        servers = mapOf(host(STORED_LAN) to "srv-1", host(RELAY) to "srv-1")
        val before = probes()
        assertEquals("A recent check is not repeated", RELAY, plannedBase())
        assertEquals(before, probes())

        clock.nowMs += 61_000L
        assertEquals(STORED_LAN, plannedBase())
    }

    @Test
    fun theLibraryLeavesRelayForADirectAddressThatAnswersAgain() = withServer { store, _, _ ->
        servers = mapOf(host(RELAY) to "srv-1")
        assertEquals(RELAY, store.race()?.baseUrl)
        servers = mapOf(host(STORED_LAN) to "srv-1", host(RELAY) to "srv-1")
        clock.nowMs += 61_000L
        store.plexController.loadHomeHubs(forceRefresh = true)
        assertTrue(awaitCondition { store.uiState.value.plex.activeBaseUrl == STORED_LAN })
    }

    @Test
    fun aRelayThatIsAnotherServerGetsNoToken() = withServer { store, _, _ ->
        servers = mapOf(host(FRESH_WAN) to "srv-other", host(RELAY) to "srv-other")
        assertNull(store.race())
        assertEquals(listOf("/identity"), paths(RELAY))
        assertTrue(calls.filter { it.host != "plex.tv" }.all { it.token.isNullOrEmpty() })

        assertNull(store.race())
        assertEquals("A failed lookup is not repeated at once", 1, lookups)
        store.plexController.onNetworkConnectivityChanged()
        assertTrue("A new network asks again", awaitCondition { lookups == 2 })
    }

    @Test
    fun theShareLoginStaysWithTheStoredAddress() = withServer(
        config.copy(
            allowSmbDirectPath = true, smbUsername = "mediauser", smbPassword = "secret",
            smbPathMappings = listOf(PlexSmbPathMapping("/volume/media", "media")),
        ),
    ) { store, _, _ ->
        val version = movie.media.single()
        val onShare = movie.copy(media = listOf(version.copy(parts = version.parts.map { it.copy(file = "/volume/media/Film.mkv") })))
        directory = listOf(FRESH_LAN to false)
        servers = mapOf(host(FRESH_LAN) to "srv-1")
        assertEquals(PlexRouteTier.LAN_HTTP, store.race()?.tier)
        assertEquals(FRESH_LAN, store.plexController.planPlayback(onShare).second.apiBaseUrl)
        assertTrue(smbHosts.isEmpty())

        servers = mapOf(host(STORED_LAN) to "srv-1")
        store.race()
        store.plexController.planPlayback(onShare)
        assertEquals(setOf("192.168.0.50"), smbHosts.toSet())
    }

    @Test
    fun relayBelongsToTheServerItWasFoundFor() = withServer { store, _, secrets ->
        servers = mapOf(host(RELAY) to "srv-1")
        assertEquals(RELAY, store.race()?.baseUrl)
        secrets.setPlexConfig(config.copy(serverMachineId = "srv-2"))
        calls.clear()
        store.plexController.loadHomeHubs(forceRefresh = true)
        assertTrue(awaitCondition { !store.uiState.value.plex.isLoadingHome })
        assertNull(store.race(force = false))
        assertTrue(calls.filter { it.host != "plex.tv" }.all { it.token.isNullOrEmpty() })
    }

    @Test
    fun aNewNetworkProfileOrAccountEndsTheLookup() {
        val endings = mapOf<String, suspend (PlexController) -> Unit>(
            "network" to { it.onNetworkConnectivityChanged() },
            "profile" to { it.onAppProfileSwitched(UserProfileEntity(id = "kid", name = "Kid", plexHomeUserUuid = "u-kid")) },
            "account" to { it.onRestoredAccountSaved(identityChanged = true) },
        )
        for ((name, end) in endings) withServer { store, _, _ ->
            servers = mapOf(host(RELAY) to "srv-1")
            val asked = CountDownLatch(1)
            val answer = CountDownLatch(1)
            onLookup = {
                if (asked.count > 0L) {
                    asked.countDown()
                    answer.await(10, TimeUnit.SECONDS)
                }
            }
            try {
                coroutineScope {
                    val race = async { store.race() }
                    assertTrue(withContext(Dispatchers.IO) { asked.await(5, TimeUnit.SECONDS) })
                    end(store.plexController)
                    assertNull(name, withTimeout(3_000L) { race.await() })
                }
            } finally {
                answer.countDown()
            }
        }
    }

    @Test
    fun relayRefusesNewResumedAndAutomaticDownloads() = withServer { store, db, _ ->
        servers = mapOf(host(RELAY) to "srv-1")
        assertEquals(PlexRouteTier.RELAY, store.race()?.tier)
        val refused = store.str(VmStringKey.PLEX_DOWNLOAD_RELAY)
        suspend fun assertRefused(what: String) {
            assertTrue(what, awaitCondition { store.toastState.value?.message == refused })
            store.toasts.dismissToast()
        }

        store.enqueuePlexDownload(movie)
        assertRefused("new download")
        store.enqueuePlexDownload(movie, PlexDownloadMode.TRANSCODED_1080P_8M)
        assertRefused("new converted download")
        assertTrue(db.vodDownloadDao().findAllByItem("plex_movie", "42", store.uiState.value.activeProfile.id).isEmpty())

        val paused = VodDownloadEntity(
            downloadId = "relay-row", profileId = store.uiState.value.activeProfile.id, sourceId = "plex", itemKind = "plex_movie",
            itemId = "42", title = "Film", localPath = "", plexServerMachineId = "srv-1",
            streamRef = "$STORED_WAN/library/parts/7/file.mkv", status = VodDownloadEntity.STATUS_PAUSED,
        )
        db.vodDownloadDao().upsert(paused)
        store.vodDownloadController.resumeVodDownload(paused.downloadId)
        assertRefused("resumed download")
        assertEquals(VodDownloadEntity.STATUS_PAUSED, db.vodDownloadDao().getById(paused.downloadId)?.status)

        // An address that is neither stored nor in use is still no reachable server.
        store.vodDownloadController.enqueuePlexDownload(movie, PlexDownloadMode.ORIGINAL, plexConfig = config, plexBaseUrl = FRESH_WAN)
        assertTrue("other address", awaitCondition { store.toastState.value?.message == store.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE) })

        calls.clear()
        store.vodDownloadController.evaluatePlexSmartRules(config, RELAY, PlexRouteTier.RELAY)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aFreshDirectAddressServesNewResumedAndAutomaticDownloads() = withServer { store, db, _ ->
        servers = mapOf(host(FRESH_WAN) to "srv-1")
        assertEquals(FRESH_WAN, store.race()?.baseUrl)
        val profile = store.uiState.value.activeProfile.id
        val file = "/library/parts/7/file.mkv"

        store.enqueuePlexDownload(movie)
        assertTrue("new download", awaitCondition { file in paths(FRESH_WAN) })
        val row = db.vodDownloadDao().findAllByItem("plex_movie", "42", profile).single()
        assertFalse("The token is not stored", "server-token" in row.streamRef)

        // The address the row was made with is gone, so the file must be asked for at the one in use.
        val paused = VodDownloadEntity(
            downloadId = "moved-row", profileId = profile, sourceId = "plex", itemKind = "plex_movie",
            itemId = "43", title = "Film", localPath = File(row.localPath).resolveSibling("moved.mkv").path, plexServerMachineId = "srv-1",
            streamRef = "$STORED_WAN/library/parts/8/file.mkv", status = VodDownloadEntity.STATUS_PAUSED,
        )
        db.vodDownloadDao().upsert(paused)
        store.vodDownloadController.resumeVodDownload(paused.downloadId)
        assertTrue("resumed download", awaitCondition { "/library/parts/8/file.mkv" in paths(FRESH_WAN) })
        assertTrue(calls.filter { it.path.startsWith("/library/parts/") }.all { it.host == host(FRESH_WAN) && it.token == "server-token" })

        db.plexDownloadRuleDao().upsert(
            PlexDownloadRuleEntity(profileId = profile, serverMachineId = "srv-1", seriesRatingKey = "90", seriesTitle = "Show"),
        )
        store.vodDownloadController.evaluatePlexSmartRules(config, FRESH_WAN, PlexRouteTier.WAN)
        assertTrue("automatic download", paths(FRESH_WAN).any { it.startsWith("/library/metadata/90") })
    }

    private companion object {
        const val STORED_LAN = "https://192-168-0-50.abc.plex.direct:32400"
        const val STORED_WAN = "https://203-0-113-20.abc.plex.direct:32400"
        const val FRESH_LAN = "https://192-168-0-60.abc.plex.direct:32400"
        const val FRESH_WAN = "https://203-0-113-77.abc.plex.direct:32400"
        const val RELAY = "https://198-51-100-9.abc.plex.direct:8443"
        fun host(base: String) = base.removePrefix("https://").substringBefore(':')
    }
}
