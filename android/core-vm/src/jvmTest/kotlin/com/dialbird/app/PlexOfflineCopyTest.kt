package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Finished Plex downloads against the live server route, and downloads against the live account. */
class PlexOfflineCopyTest {
    private val base = "http://192.168.1.50:32400"
    private val config = PlexConfig(
        enabled = true, accountToken = "acct", clientIdentifier = "cid", serverName = "Home",
        serverMachineId = "m1", serverAccessToken = "srv", lanBaseUrls = listOf(base),
    )
    private val movie = PlexMediaItem(
        ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Movie",
        media = listOf(
            PlexMediaVersion(
                id = 1L, container = "mp4",
                parts = listOf(PlexMediaPart(id = 1L, key = "/library/parts/1/file.mp4", container = "mp4")),
            ),
        ),
    )

    private val twoVersions = movie.copy(
        media = movie.media + PlexMediaVersion(
            id = 2L, container = "mp4",
            parts = listOf(PlexMediaPart(id = 2L, key = "/library/parts/2/file.mp4", container = "mp4")),
        ),
    )

    private class Env(val store: DialbirdStore, val db: DialbirdDatabase, val dir: File, val requests: List<String>)

    private fun plexTest(
        onPart: (String) -> Unit = {},
        respond: (HttpUrl) -> String? = { null },
        block: suspend (Env) -> Unit,
    ) {
        val dir = Files.createTempDirectory("dialbird-plex-offline-").toFile()
        val requests = CopyOnWriteArrayList<String>()
        val episodes = (1..3).joinToString(",") {
            """{"ratingKey":"10$it","key":"/library/metadata/10$it","type":"episode","title":"Episode $it","grandparentRatingKey":"100","grandparentTitle":"Show","parentIndex":1,"index":$it,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":1$it,"key":"/library/parts/1$it/file.mp4","container":"mp4","size":7}]}]}"""
        }
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val onServer = chain.request().url.host == "192.168.1.50"
                val path = chain.request().url.encodedPath
                requests += path
                val body = respond(chain.request().url) ?: when {
                    path == "/identity" -> """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                    path == "/library/metadata/100/allLeaves" -> """{"MediaContainer":{"Metadata":[$episodes]}}"""
                    path.startsWith("/library/parts/") -> {
                        onPart(path)
                        "PAYLOAD"
                    }
                    else -> """{"MediaContainer":{}}"""
                }
                val type = if (body == "PAYLOAD") "video/mp4" else "application/json"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (onServer) 200 else 404).message("OK")
                    .header("Content-Length", body.length.toString())
                    .body(body.toResponseBody(type.toMediaType())).build()
            }.build()
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(http),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, _, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(enabledModules = EnabledAppModules(iptvLive = true, plex = true), modulesConfigured = true)
                }
                store.plexController.initializeFromStore()
                assertTrue(store.uiState.value.plex.isConfigured)
                assertNotNull(store.plexController.currentEndpoint)
                block(Env(store, db, dir, requests))
            }
        } finally {
            http.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    private fun finished(id: String, path: String, updatedAt: Long = 1L) = VodDownloadEntity(
        downloadId = id, profileId = UserProfileEntity.DEFAULT_ID, sourceId = "plex", itemKind = "plex_movie",
        itemId = "42", title = "Movie", streamRef = "$base/library/parts/1/file.mp4", localPath = path,
        downloadMode = PlexDownloadMode.TRANSCODED_720P_4M.name, plexServerMachineId = "m1",
        status = VodDownloadEntity.STATUS_COMPLETED, updatedAtEpochMs = updatedAt,
    )

    private suspend fun Env.plan() = store.plexController.planPlayback(
        movie, part = movie.primaryPart, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY, registerActiveSession = false,
    ).second

    @Test
    fun theOriginalCanBeDownloadedAfterATranscodedCopyFinished() = plexTest { env ->
        val copy = env.dir.resolve("copy.mp4").apply { writeText("copy") }
        val subtitle = env.dir.resolve("copy.srt").apply { writeText("subtitle") }
        env.db.vodDownloadDao().upsert(
            finished("copy", copy.absolutePath).copy(
                subtitleSidecarsJson = """[{"streamId":9,"url":"${subtitle.absolutePath.replace('\\', '/')}"}]""",
            ),
        )
        assertTrue(env.plan().isOffline)

        env.store.enqueuePlexDownload(movie, PlexDownloadMode.ORIGINAL)
        suspend fun original() = env.db.vodDownloadDao().getAll().firstOrNull { it.downloadId != "copy" }
        assertTrue(
            awaitCondition(10_000L) {
                original()?.status in setOf(VodDownloadEntity.STATUS_COMPLETED, VodDownloadEntity.STATUS_FAILED)
            },
        )
        val row = assertNotNull(original())
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, row.status, row.errorDetail)
        assertTrue(row.streamRef.startsWith("$base/library/parts/1/file.mp4"), row.streamRef)
        assertFalse("copy.srt" in row.subtitleSidecarsJson)
        assertTrue("/library/parts/1/file.mp4" in env.requests)
        assertTrue(env.plan().isOffline, "playback still prefers a finished copy")
    }

    @Test
    fun aChosenVersionIsNotReplacedByADownloadOfAnotherVersion() = plexTest { env ->
        val title = twoVersions
        suspend fun plan() = env.store.plexController.planPlayback(
            title, part = title.primaryPart, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY, registerActiveSession = false,
        ).second
        val first = env.dir.resolve("first.mp4").apply { writeText("first") }
        env.db.vodDownloadDao().upsert(finished("first", first.absolutePath).copy(downloadMode = PlexDownloadMode.ORIGINAL.name))
        assertTrue(plan().isOffline)

        assertTrue(env.store.plexController.selectPlaybackPart(title, 2L))
        val streamed = plan()
        assertFalse(streamed.isOffline)
        assertTrue(streamed.primaryUrl.startsWith("$base/library/parts/2/file.mp4"), streamed.primaryUrl)

        // Downloading follows the choice and keeps both files.
        env.store.enqueuePlexDownload(title, PlexDownloadMode.ORIGINAL)
        suspend fun second() = env.db.vodDownloadDao().getAll().firstOrNull { it.downloadId != "first" }
        assertTrue(
            awaitCondition(10_000L) {
                second()?.status in setOf(VodDownloadEntity.STATUS_COMPLETED, VodDownloadEntity.STATUS_FAILED)
            },
        )
        val row = assertNotNull(second())
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, row.status, row.errorDetail)
        assertTrue(row.streamRef.startsWith("$base/library/parts/2/file.mp4"), row.streamRef)
        assertEquals(File(row.localPath).absoluteFile, File(plan().primaryUrl).absoluteFile)

        assertTrue(env.store.plexController.selectPlaybackPart(title, 1L))
        assertEquals(first.absoluteFile, File(plan().primaryUrl).absoluteFile)
    }

    private val transcode = PlexDownloadMode.TRANSCODED_720P_4M

    private fun transcodeId(item: PlexMediaItem) = VodDownloadManager.plexDownloadId(
        item, transcode, UserProfileEntity.DEFAULT_ID, serverMachineId = "m1", plexUserUuid = "",
    )

    @Test
    fun aChosenVersionIsNotReplacedByATranscodedCopyOfAnotherVersion() = plexTest { env ->
        suspend fun plan() = env.store.plexController.planPlayback(
            twoVersions, part = twoVersions.primaryPart, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY, registerActiveSession = false,
        ).second
        val first = env.dir.resolve("first.ts").apply { writeText("first") }
        val second = env.dir.resolve("second.ts").apply { writeText("second") }
        env.db.vodDownloadDao().upsert(finished(transcodeId(twoVersions), first.absolutePath, updatedAt = 5L))
        assertTrue(plan().isOffline)

        assertTrue(env.store.plexController.selectPlaybackPart(twoVersions, 2L))
        val streamed = plan()
        assertFalse(streamed.isOffline)
        assertTrue(streamed.primaryUrl.startsWith("$base/library/parts/2/file.mp4"), streamed.primaryUrl)

        // An older ID does not say which version it holds.
        env.db.vodDownloadDao().upsert(finished("unnamed", first.absolutePath, updatedAt = 6L))
        assertFalse(plan().isOffline)

        env.db.vodDownloadDao().upsert(finished(transcodeId(twoVersions.withSelectedVersion(2L)), second.absolutePath, updatedAt = 1L))
        assertEquals(second.absoluteFile, File(plan().primaryUrl).absoluteFile)
        assertTrue(env.store.plexController.selectPlaybackPart(twoVersions, 1L))
        assertEquals(first.absoluteFile, File(plan().primaryUrl).absoluteFile)
    }

    /** Answers metadata with [media] and records the version each transcode request asks for. */
    private class TranscodeServer(private val media: String?) {
        val refuse = AtomicBoolean(false)
        val asked = CopyOnWriteArrayList<Pair<String, String?>>()

        fun respond(url: HttpUrl): String? {
            val path = url.encodedPath
            return when {
                path == "/library/metadata/42" && media != null ->
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"42","key":"/library/metadata/42","type":"movie","title":"Movie","Media":[$media]}]}}"""
                path.endsWith("/decision") -> {
                    asked += "decision" to url.queryParameter("mediaIndex")
                    if (refuse.get()) """{"MediaContainer":{"generalDecisionCode":2000,"generalDecisionText":"Busy"}}"""
                    else """{"MediaContainer":{"generalDecisionCode":1001}}"""
                }
                path.endsWith("/start.m3u8") -> {
                    asked += "start" to url.queryParameter("mediaIndex")
                    "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
                }
                path.endsWith("/seg0.ts") -> "PAYLOAD"
                else -> null
            }
        }
    }

    private val firstMedia = """{"id":1,"container":"mp4","Part":[{"id":1,"key":"/library/parts/1/file.mp4","container":"mp4"}]}"""
    private val secondMedia = """{"id":2,"container":"mp4","Part":[{"id":2,"key":"/library/parts/2/file.mp4","container":"mp4"}]}"""

    /** The second version marked as the server's own default. */
    private val secondMediaDefault = secondMedia.replaceFirst("{", """{"selected":true,""")

    private suspend fun Env.awaitStatus(id: String, status: String): VodDownloadEntity {
        val reached = awaitCondition(10_000L) { db.vodDownloadDao().getById(id)?.status == status }
        val row = assertNotNull(db.vodDownloadDao().getById(id))
        assertTrue(reached, "${row.status}: ${row.errorDetail}")
        return row
    }

    @Test
    fun aResumedTranscodeKeepsTheVersionItWasStartedFor() {
        val server = TranscodeServer("$firstMedia,$secondMedia").apply { refuse.set(true) }
        plexTest(respond = server::respond) { env ->
            val id = env.store.vodDownloadController.enqueuePlexDownload(twoVersions.withSelectedVersion(2L), transcode)
            assertEquals(transcodeId(twoVersions.withSelectedVersion(2L)), id)
            env.awaitStatus(id, VodDownloadEntity.STATUS_FAILED)
            assertEquals(listOf<Pair<String, String?>>("decision" to "1"), server.asked.toList())

            server.asked.clear()
            server.refuse.set(false)
            env.store.resumeVodDownload(id)
            env.awaitStatus(id, VodDownloadEntity.STATUS_COMPLETED)
            assertEquals(listOf<Pair<String, String?>>("decision" to "1", "start" to "1"), server.asked.toList())
        }
    }

    @Test
    fun aResumedTranscodeOfTheFirstVersionIgnoresTheServersDefault() {
        val server = TranscodeServer("$firstMedia,$secondMediaDefault")
        plexTest(respond = server::respond) { env ->
            val id = transcodeId(twoVersions)
            env.db.vodDownloadDao().upsert(paused(id, env))
            env.store.resumeVodDownload(id)
            env.awaitStatus(id, VodDownloadEntity.STATUS_COMPLETED)
            assertEquals(listOf<Pair<String, String?>>("decision" to "0", "start" to "0"), server.asked.toList())
        }
    }

    @Test
    fun aTranscodeIsNotResumedAsAnotherVersionWhenItsOwnIsGone() {
        val server = TranscodeServer(firstMedia)
        plexTest(respond = server::respond) { env ->
            val id = transcodeId(twoVersions.withSelectedVersion(2L))
            env.db.vodDownloadDao().upsert(paused(id, env))
            env.store.resumeVodDownload(id)
            val row = env.awaitStatus(id, VodDownloadEntity.STATUS_FAILED)
            assertEquals(VodDownloadManager.ERR_PLEX_VERSION_MISSING, row.errorDetail)
            assertTrue(server.asked.isEmpty(), server.asked.toString())
        }
    }

    @Test
    fun withoutMetadataVersionSpecificJobsStayPausedUntilTheirSourceCanBeMatched() {
        val server = TranscodeServer(media = null)
        plexTest(respond = server::respond) { env ->
            val second = transcodeId(twoVersions.withSelectedVersion(2L))
            env.db.vodDownloadDao().upsert(paused(second, env))
            env.store.resumeVodDownload(second)
            env.awaitStatus(second, VodDownloadEntity.STATUS_FAILED)
            assertTrue(server.asked.isEmpty(), server.asked.toString())

            val first = transcodeId(twoVersions)
            env.db.vodDownloadDao().upsert(paused(first, env))
            env.store.resumeVodDownload(first)
            env.awaitStatus(first, VodDownloadEntity.STATUS_FAILED)
            assertTrue(server.asked.isEmpty())

            env.db.vodDownloadDao().upsert(paused("older_id", env))
            env.store.resumeVodDownload("older_id")
            env.awaitStatus("older_id", VodDownloadEntity.STATUS_COMPLETED)
            assertEquals(listOf<Pair<String, String?>>("decision" to "0", "start" to "0"), server.asked.toList())
        }
    }

    @Test
    fun aLibraryRescanCanReverseTheOrderOfMediaWithoutReplacingTheDownload() {
        val server = TranscodeServer("$secondMedia,$firstMedia")
        plexTest(respond = server::respond) { env ->
            val id = transcodeId(twoVersions)
            env.db.vodDownloadDao().upsert(paused(id, env))
            env.store.resumeVodDownload(id)
            env.awaitStatus(id, VodDownloadEntity.STATUS_COMPLETED)
            assertEquals(listOf<Pair<String, String?>>("decision" to "1", "start" to "1"), server.asked.toList())
        }
    }

    private fun paused(id: String, env: Env) = finished(id, env.dir.resolve("$id.ts").absolutePath)
        .copy(status = VodDownloadEntity.STATUS_PAUSED, streamRef = "")

    @Test
    fun aCopyIsFoundAgainAfterTheDownloadsDirectoryMoved() = plexTest { env ->
        val media = env.dir.resolve("moved.mp4").apply { writeText("media") }
        val subtitle = env.dir.resolve("moved.srt").apply { writeText("subtitle") }
        env.db.vodDownloadDao().upsert(
            finished("moved", "/old-container/downloads/moved.mp4").copy(
                subtitleSidecarsJson = """[{"streamId":9,"url":"/old-container/downloads/moved.srt"}]""",
            ),
        )
        val plan = env.plan()
        assertTrue(plan.isOffline)
        assertEquals(media.absoluteFile, File(plan.primaryUrl))
        assertEquals(listOf(subtitle.absoluteFile), plan.externalSubtitles.map { File(it.url) })
    }

    @Test
    fun aMissingCopyFallsBackToAnotherCopyAndThenToTheServer() = plexTest { env ->
        val older = env.dir.resolve("older.mp4").apply { writeText("older") }
        env.db.vodDownloadDao().upsert(finished("older", older.absolutePath, updatedAt = 1L))
        env.db.vodDownloadDao().upsert(finished("newer", env.dir.resolve("newer.mp4").absolutePath, updatedAt = 2L))
        // An unfinished file does not make a finished copy.
        env.dir.resolve("newer.mp4.part").writeText("partial")
        assertEquals(older.absoluteFile, File(env.plan().primaryUrl))

        assertTrue(older.delete())
        val plan = env.plan()
        assertFalse(plan.isOffline)
        assertTrue(plan.primaryUrl.startsWith("$base/library/parts/1/file.mp4"), plan.primaryUrl)
    }

    @Test
    fun disconnectingPlexStopsADirectSmartDownloadRun() = disconnectDuringSmartRun { env ->
        env.store.vodDownloadController.evaluatePlexSmartRules(config, base, PlexRouteTier.LAN_HTTP)
    }

    @Test
    fun disconnectingPlexStopsATriggeredSmartDownloadRun() = disconnectDuringSmartRun { env ->
        env.store.vodDownloadController.triggerPlexSmartRulesEvaluationAsync()
    }

    private fun disconnectDuringSmartRun(evaluate: suspend (Env) -> Unit) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        plexTest(onPart = {
            started.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }) { env ->
            env.db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID, serverMachineId = "m1", seriesRatingKey = "100",
                    seriesTitle = "Show", keepNextUnwatchedCount = 3, wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name, enabled = true,
                ),
            )
            coroutineScope {
                val evaluation = async(Dispatchers.IO) { runCatching { evaluate(env) } }
                try {
                    assertTrue(awaitCondition(10_000L) { started.count == 0L })
                    env.store.disconnectPlex()
                    assertTrue(awaitCondition(10_000L) { !env.store.uiState.value.plex.isConfigured })
                } finally {
                    release.countDown()
                }
                evaluation.await()
            }
            fun parts() = env.requests.filter { it.startsWith("/library/parts/") }.distinct().size
            assertFalse(awaitCondition(1_500L) { parts() > 1 }, "episodes kept downloading for the disconnected account")
            val row = env.db.vodDownloadDao().getAll().single()
            assertNotEquals(VodDownloadEntity.STATUS_COMPLETED, row.status)

            // A caller that still holds the old configuration cannot start a new run either.
            fun listings() = env.requests.count { it == "/library/metadata/100/allLeaves" }
            val before = listings()
            assertTrue(before > 0)
            env.store.vodDownloadController.evaluatePlexSmartRules(config, base, PlexRouteTier.LAN_HTTP)
            assertEquals(before, listings())
        }
    }
}
