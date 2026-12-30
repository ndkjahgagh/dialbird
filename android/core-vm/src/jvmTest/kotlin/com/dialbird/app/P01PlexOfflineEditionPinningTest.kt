package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vm.plex.PlexOfflineAlternateAvailableException
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P01 regression tests converted from the `DialbirdReviewPlex` fixture:
 * explicitly pinning Plex version 2 when the server endpoint is absent and only version 1 is
 * downloaded offline must NEVER silently play version 1; instead it surfaces an explicit
 * alternate-version prompt and keeps the user's explicit pin on version 2 even after confirming.
 */
class P01PlexOfflineEditionPinningTest {
    private val base = "http://192.168.1.50:32400"
    private val config = PlexConfig(
        enabled = true,
        accountToken = "tok-123",
        clientIdentifier = "cid",
        serverName = "Home",
        serverMachineId = "m1",
        serverAccessToken = "srv-tok",
        lanBaseUrls = listOf(base),
    )

    private val twoVersions = PlexMediaItem(
        ratingKey = "42",
        key = "/library/metadata/42",
        type = "movie",
        title = "Director Edition Film",
        media = listOf(
            PlexMediaVersion(
                id = 1L,
                container = "mp4",
                parts = listOf(PlexMediaPart(id = 1L, key = "/library/parts/1/file.mp4", container = "mp4")),
            ),
            PlexMediaVersion(
                id = 2L,
                container = "mp4",
                parts = listOf(PlexMediaPart(id = 2L, key = "/library/parts/2/file.mp4", container = "mp4")),
            ),
        ),
    )

    private class Env(
        val store: DialbirdStore,
        val db: DialbirdDatabase,
        val engine: StoreTestPlaybackEngine,
        val dir: File,
        val requests: List<String>,
    )

    private fun plexTest(
        respond: (HttpUrl) -> String? = { null },
        block: suspend (Env) -> Unit,
    ) {
        val dir = Files.createTempDirectory("dialbird-p01-plex-").toFile()
        val requests = CopyOnWriteArrayList<String>()
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val onServer = chain.request().url.host == "192.168.1.50"
                val path = chain.request().url.encodedPath
                requests += path
                val body = respond(chain.request().url) ?: when {
                    path == "/identity" -> """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                    path.startsWith("/library/parts/") -> "PAYLOAD"
                    else -> """{"MediaContainer":{}}"""
                }
                val type = if (body == "PAYLOAD") "video/mp4" else "application/json"
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (onServer) 200 else 404)
                    .message("OK")
                    .header("Content-Length", body.length.toString())
                    .body(body.toResponseBody(type.toMediaType()))
                    .build()
            }.build()
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(http),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, engine, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(
                        enabledModules = EnabledAppModules(iptvLive = true, plex = true),
                        modulesConfigured = true,
                    )
                }
                store.plexController.initializeFromStore()
                assertTrue(store.uiState.value.plex.isConfigured)
                assertNotNull(store.plexController.currentEndpoint)
                block(Env(store, db, engine, dir, requests))
            }
        } finally {
            http.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    private fun finishedDownload(id: String, path: String) = VodDownloadEntity(
        downloadId = id,
        profileId = UserProfileEntity.DEFAULT_ID,
        sourceId = "plex",
        itemKind = "plex_movie",
        itemId = "42",
        title = "Director Edition Film",
        streamRef = "$base/library/parts/1/file.mp4",
        localPath = path,
        downloadMode = PlexDownloadMode.ORIGINAL.name,
        plexServerMachineId = "m1",
        status = VodDownloadEntity.STATUS_COMPLETED,
        updatedAtEpochMs = 10L,
    )

    @Test
    fun offlinePinNeverSilentlySubstitutesDifferentDownloadedVersionAndPromptAllowsExplicitConfirmation() = plexTest { env ->
        val firstFile = env.dir.resolve("first.mp4").apply { writeText("first-version-payload") }
        env.db.vodDownloadDao().upsert(finishedDownload("dl-part-1", firstFile.absolutePath))

        val controller = env.store.plexController
        assertTrue(controller.selectPlaybackPart(twoVersions, 2L))
        assertEquals(2L, controller.selectedPartIdFor("42"))

        // Drop the active server endpoint to simulate going offline.
        val router = controller.javaClass.getDeclaredField("endpointRouter")
            .apply { isAccessible = true }
            .get(controller) as com.dialbird.app.vm.plex.PlexEndpointRouter
        assertTrue(router.invalidateEndpointIfMatches(assertNotNull(controller.currentEndpoint).baseUrl))
        assertNull(controller.currentEndpoint)

        // 1. Direct planPlayback throws PlexOfflineAlternateAvailableException instead of silently playing version 1.
        val ex = assertFailsWith<PlexOfflineAlternateAvailableException> {
            controller.planPlayback(
                item = twoVersions,
                part = twoVersions.primaryPart,
                modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                registerActiveSession = false,
            )
        }
        assertEquals("dl-part-1", ex.prompt.downloadedDownloadId)
        assertEquals(2L, ex.prompt.requestedPartId)
        assertEquals(2L, controller.selectedPartIdFor("42"))

        // 2. Store openPlexPlayback catches the exception, publishes pendingPlexOfflineAlternatePrompt,
        //    and NEVER opens slot 0 silently.
        env.store.openPlexPlayback(
            item = twoVersions,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
        )
        assertTrue(awaitCondition { env.store.uiState.value.pendingPlexOfflineAlternatePrompt != null })
        val prompt = assertNotNull(env.store.uiState.value.pendingPlexOfflineAlternatePrompt)
        assertEquals("dl-part-1", prompt.downloadedDownloadId)
        assertEquals(0, env.engine.openCalls.size)
        assertEquals(2L, controller.selectedPartIdFor("42"))

        // 3. Explicit confirmation plays the downloaded alternate version while keeping the pin on version 2.
        env.store.confirmPlayPlexOfflineAlternate()
        assertTrue(awaitCondition { env.engine.openCalls.isNotEmpty() })
        assertNull(env.store.uiState.value.pendingPlexOfflineAlternatePrompt)
        val opened = env.engine.openCalls.last()
        assertTrue(opened.request.url.endsWith("first.mp4"), "Expected confirmed alternate offline file, got ${opened.request.url}")
        assertEquals(2L, controller.selectedPartIdFor("42"), "Confirming alternate offline playback must NOT mutate explicit version pin")
    }
}
