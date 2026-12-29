package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class JellyfinQueuedProgressStartTest {
    private val server = "http://192.168.1.20:8096"

    @Test
    fun queuedProgressIsSentAtStartupAndWhenTheNetworkReturnsWithoutPlex() {
        val stops = CopyOnWriteArrayList<String>()
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                if (path.endsWith("/Stopped")) stops += path
                val body = if ("/Items/m" in path) """{"Id":"m1","Name":"Film","Type":"Movie","UserData":{}}""" else "{}"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()
        val prefs = InMemoryPreferencesStore()
        ModuleGatingPolicy.persistModules(
            prefs, EnabledAppModules(iptvLive = false, sportsHub = false, dvrRecordings = false, plex = false, jellyfin = true),
        )
        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(enabled = true, serverUrl = server, userId = "u1", username = "sam", accessToken = "tok", deviceId = "dev-1"),
            )
        }
        val queued = CompletableDeferred<Unit>()
        try {
            runIsolatedStoreTest(
                prefs = prefs, secrets = secrets, httpClient = IptvHttpClient(http), autoStartStartupLoads = true,
                initialCustomSeedPresent = true,
                runCustomSeedBootstrap = {
                    queued.await()
                    CustomSeedBootstrapResult(state = CustomSeedBootstrapState.NONE_OR_DONE, seedPresent = true)
                },
            ) { store, db, _, _, _, _ ->
                val dao = db.plexOfflineProgressOutboxDao()
                suspend fun queue(itemId: String) = dao.queueNewProgress(
                    PlexOfflineProgressOutboxEntity(
                        profileId = "p", plexUserUuid = "u1", serverMachineId = PlexOfflineOutboxSyncer.jellyfinServerId(server),
                        ratingKey = itemId, positionMs = 600_000L, durationMs = 0L, markedWatched = false,
                        updatedAtEpochMs = System.currentTimeMillis(),
                    ),
                )
                queue("m1")
                store.onForegroundStart()
                queued.complete(Unit)
                assertTrue(awaitCondition(10_000L) { stops.size == 1 }, "sent once the server is known")

                queue("m2")
                store.onNetworkConnectivityChanged()
                assertTrue(awaitCondition(5_000L) { stops.size == 2 }, "sent when the network returns")
            }
        } finally {
            http.shutdownForTest()
        }
    }
}
