package com.dialbird.app

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class GuideHealthAndShortGuideTest {
    private fun source(id: String, enabled: Boolean = true, type: SourceType = SourceType.M3U_PLAYLIST) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = type.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        enabled = enabled,
    )

    @Test
    fun programsOfADisabledSourceDoNotHideAMissingGuide() {
        val health = GuideHealthStore(storagePath = null)
        val platform = object : ControllableStorePlatformHost() {
            override fun createSyncRepository(
                db: DialbirdDatabase,
                secretProvider: SourceSecretProvider,
                httpClient: IptvHttpClient,
            ): SyncRepository = SyncRepository(
                db = db,
                secretProvider = secretProvider,
                httpClient = httpClient,
                guideHealthStore = health,
            )
        }
        fun record(id: String, configured: Boolean, parsed: Int, kept: Int) = health.recordGuideResult(
            sourceId = id,
            sourceName = id,
            attemptEpochSec = System.currentTimeMillis() / 1000L,
            succeeded = true,
            epgConfigured = configured,
            programsParsedRaw = parsed,
            programsUnmatchedChannel = parsed - kept,
            programsKept = kept,
            emptyFeedReturned = false,
            errorMessage = "",
        )
        runIsolatedStoreTest(platform = platform) { store, db, _, _, _, _ ->
            val channel = ChannelEntity(channelId = "b1", sourceId = "b", streamRef = "https://example.com/b1.ts", title = "B1")
            suspend fun statusBecomes(sources: List<PlaylistSourceEntity>, expected: GuideHealthStatus, banner: Boolean) {
                db.playlistSourceDao().upsertAll(sources)
                store.uiStateHolder.update { it.copy(sources = sources, visibleChannels = listOf(channel)) }
                store.epgGuide.refreshGuideHealth()
                awaitCondition { store.uiState.value.guideHealth.status == expected }
                assertEquals(expected, store.uiState.value.guideHealth.status)
                assertEquals(banner, store.uiState.value.guideHealth.shouldShowBanner)
            }
            db.channelDao().insertBatch(listOf(channel))
            record("a", configured = true, parsed = 5_000, kept = 5_000)
            record("b", configured = false, parsed = 0, kept = 0)
            val withoutA = listOf(source("a", enabled = false), source("b"))
            statusBecomes(withoutA, GuideHealthStatus.NO_GUIDE_CONFIGURED, banner = true)
            statusBecomes(listOf(source("a"), source("b")), GuideHealthStatus.HEALTHY, banner = false)

            record("b", configured = true, parsed = 100, kept = 0)
            statusBecomes(withoutA, GuideHealthStatus.NO_CHANNELS_MATCHED, banner = true)
        }
    }

    @Test
    fun shortGuideTimesWithoutAZoneUseThePanelsOwnZone() {
        val http = IptvHttpClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(
                        """{"epg_listings":[{"title":"Evening Show","start":"2026-07-01 20:00:00","end":"2026-07-01 21:00:00"}]}"""
                            .toResponseBody(),
                    ).build()
            }.build(),
        )
        val secrets = InMemorySecretStore().apply {
            setSecrets(
                "xt",
                SourceSecrets(xtreamBaseUrl = "https://panel.example.com", xtreamUsername = "demo", xtreamPassword = "demo"),
            )
        }
        runIsolatedStoreTest(secrets = secrets, httpClient = http) { store, db, _, _, _, _ ->
            val panel = source("xt", type = SourceType.XTREAM).copy(serverTimezone = "Europe/Berlin")
            val channel = ChannelEntity(
                channelId = "xt-1",
                sourceId = "xt",
                streamRef = "xtream:live:9001.ts",
                tvgId = "one",
                tvgIdLower = "one",
                title = "One",
            )
            db.playlistSourceDao().upsert(panel)
            db.channelDao().insertBatch(listOf(channel))
            store.uiStateHolder.update { it.copy(sources = listOf(panel)) }
            store.singlePlayback.maybeFetchXtreamShortEpg(channel, preferredDnsIndex = 0)

            val expected = Instant.parse("2026-07-01T18:00:00Z").epochSeconds
            suspend fun rows() = db.epgProgramDao()
                .getProgramsForTvgsInWindow(listOf("one"), expected - 86_400L, expected + 86_400L)
            assertTrue(awaitCondition { rows().isNotEmpty() })
            assertEquals(listOf(expected to expected + 3_600L), rows().map { it.startEpochSec to it.endEpochSec })
        }
    }
}
