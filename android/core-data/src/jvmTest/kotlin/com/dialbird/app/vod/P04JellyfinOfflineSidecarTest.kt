package com.dialbird.app.vod

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinExternalSubtitle
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath

/**
 * Permanent regression suite for P04 & P03-data:
 * - Jellyfin downloads acquire external subtitles + markers + poster locally under the same auth/LAN policy.
 * - Provider-independent sidecar metadata tracks language, role, forced/default, localFileName, and acquisitionState.
 * - Failed mandatory subtitles are persisted and discoverable before disconnect.
 * - Cancellation/deletion removes all sibling subtitle and poster files.
 * - Existing Plex sidecar download parity is preserved.
 */
class P04JellyfinOfflineSidecarTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val createdClients = mutableListOf<OkHttpClient>()

    @AfterTest
    fun cleanup() {
        createdClients.forEach { it.closeForTest() }
        createdClients.clear()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("203.0.113.42"))
    }

    private fun createVault(baseUrl: String, token: String): SourceSecretProvider =
        object : SourceSecretProvider, JellyfinSecretStore {
            override fun getSecrets(sourceId: String) = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {}
            override fun deleteSecrets(sourceId: String) {}
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
            override fun getJellyfinConfig() = JellyfinConfig(
                enabled = true,
                serverUrl = baseUrl,
                serverId = "jf-srv-uuid-1",
                userId = "user-1",
                accessToken = token,
                deviceId = "dev-p04",
            )
            override fun setJellyfinConfig(config: JellyfinConfig) {}
            override fun clearJellyfinConfig() {}
        }

    @Test
    fun jellyfinDownloadAcquiresExternalSubtitlesMarkersPosterAndCleansUpOnDelete() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-p04-jf-").toFile()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val baseUrl = "https://jf.example.com"
        val secretToken = "tok-123"
        val videoBytes = "JELLYFIN-OFFLINE-VIDEO-PAYLOAD-0123456789".encodeToByteArray()
        val frSrt = "1\n00:00:01,000 --> 00:00:04,000\nBonjour hors ligne\n"
        val forcedSrt = "1\n00:00:05,000 --> 00:00:08,000\n[Sign: Paris]\n"
        val posterBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 9, 8, 7, 6)
        val seenHeaders = CopyOnWriteArrayList<Pair<String, String?>>()

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                seenHeaders += path to req.header("Authorization")
                when {
                    path.endsWith("/Items/film-1/Download") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Length", videoBytes.size.toString())
                        .body(videoBytes.toResponseBody("video/x-matroska".toMediaType())).build()
                    path.endsWith("/Subtitles/2/Stream.srt") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(frSrt.toResponseBody("text/plain".toMediaType())).build()
                    path.endsWith("/Subtitles/3/Stream.srt") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(forcedSrt.toResponseBody("text/plain".toMediaType())).build()
                    path.endsWith("/Items/film-1/Images/Primary") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(posterBytes.toResponseBody("image/jpeg".toMediaType())).build()
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body(ByteArray(0).toResponseBody(null)).build()
                }
            }
            .build()
        createdClients += okClient

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
                secretProvider = createVault(baseUrl, secretToken),
            )
            val externalSubs = listOf(
                JellyfinExternalSubtitle(
                    index = 2,
                    language = "fre",
                    displayTitle = "French",
                    codec = "srt",
                    mimeType = "application/x-subrip",
                    deliveryUrl = "$baseUrl/Videos/film-1/ms-1/Subtitles/2/Stream.srt?api_key=$secretToken",
                    isDefault = false,
                    isForced = false,
                ),
                JellyfinExternalSubtitle(
                    index = 3,
                    language = "eng",
                    displayTitle = "English Forced",
                    codec = "srt",
                    mimeType = "application/x-subrip",
                    deliveryUrl = "$baseUrl/Videos/film-1/ms-1/Subtitles/3/Stream.srt?api_key=$secretToken",
                    isDefault = false,
                    isForced = true,
                ),
            )
            val segments = listOf(
                JellyfinMediaSegment(id = "seg-intro", type = MediaSegmentType.INTRO, startMs = 10_000L, endMs = 45_000L),
                JellyfinMediaSegment(id = "seg-outro", type = MediaSegmentType.OUTRO, startMs = 6_000_000L, endMs = 6_200_000L),
            )

            val enqueued = mgr.enqueueJellyfinDownload(
                downloadId = "jf_film_1",
                item = JellyfinItem(id = "film-1", name = "Amelie", type = "Movie", officialRating = "R"),
                serverUrl = baseUrl,
                userId = "user-1",
                containerExt = "mkv",
                posterUrl = "$baseUrl/Items/film-1/Images/Primary?tag=t1&api_key=$secretToken",
                subtitleSidecarsJson = OfflineSidecarCodec.encodeJellyfinSubtitles(externalSubs),
                markersJson = OfflineSidecarCodec.encodeJellyfinMarkers(segments),
                jellyfinServerId = "jf-srv-uuid-1",
            )
            // Persisted row never stores plaintext token in streamRef, posterUrl, or subtitleSidecarsJson.
            assertFalse(secretToken in enqueued.streamRef)
            assertFalse(secretToken in enqueued.posterUrl)
            assertFalse(secretToken in enqueued.subtitleSidecarsJson)

            val done = mgr.download(enqueued.downloadId, request = null)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(videoBytes.decodeToString(), File(done.localPath).readBytes().decodeToString())

            // Both external subtitle sidecars were acquired locally with durable localFileName identity.
            val decoded = OfflineSidecarCodec.decode(done.subtitleSidecarsJson)
            assertEquals(2, decoded.size)
            assertTrue(decoded.all { it.isAcquired })
            assertTrue(decoded.none { it.url.startsWith("http") })
            assertTrue(decoded.all { it.localFileName.isNotBlank() })
            assertEquals(OfflineSubtitleSidecar.ROLE_REGULAR, decoded[0].role)
            assertEquals(OfflineSubtitleSidecar.ROLE_FORCED, decoded[1].role)
            assertTrue(decoded[1].isForced)
            assertTrue(decoded[1].isMandatory)
            assertEquals("jellyfin", decoded[0].providerKind)
            assertEquals(frSrt, File(decoded[0].url).readText())
            assertEquals(forcedSrt, File(decoded[1].url).readText())

            // Backward-compatible PlexExternalSubtitle decoder still reads Jellyfin sidecars seamlessly.
            val legacyDecoded = json.decodeFromString<List<PlexExternalSubtitle>>(done.subtitleSidecarsJson)
            assertEquals(2, legacyDecoded.size)
            assertEquals(decoded.map { it.url }, legacyDecoded.map { it.url })

            // Poster acquired locally and authenticated with Jellyfin Authorization header.
            assertFalse(done.posterUrl.startsWith("http"))
            val posterFile = File(done.posterUrl)
            assertTrue(posterFile.exists())
            assertEquals(posterBytes.size, posterFile.readBytes().size)
            assertTrue(seenHeaders.any { "/Subtitles/2/Stream.srt" in it.first && it.second?.contains(secretToken) == true })
            assertTrue(seenHeaders.any { "/Images/Primary" in it.first && it.second?.contains(secretToken) == true })

            // Markers & jellyfinServerId persisted cleanly in envelope.
            val env = OfflineDownloadMetadataCodec.decode(done.markersJson)
            assertEquals("jf-srv-uuid-1", env.jellyfinServerId)
            assertEquals("R", env.contentRating)
            assertEquals(2, env.markers.size)
            assertEquals("intro", env.markers[0].type)
            assertEquals("credits", env.markers[1].type)
            assertFalse(env.hasFailedMandatorySidecars)
            assertEquals(0, env.failedSidecarCount)

            // Deleting the download cleans up video + both subtitle sidecars + poster.
            val sub0File = File(decoded[0].url)
            val sub1File = File(decoded[1].url)
            assertTrue(mgr.cancel(done.downloadId, deleteRecord = true))
            assertFalse(File(done.localPath).exists())
            assertFalse(sub0File.exists())
            assertFalse(sub1File.exists())
            assertFalse(posterFile.exists())
            assertNull(db.vodDownloadDao().getById(done.downloadId))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedMandatoryJellyfinSidecarIsRecordedForPreDisconnectWarning() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-p04-fail-").toFile()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val baseUrl = "https://jf.example.com"
        val secretToken = "tok-123"
        val videoBytes = "JELLYFIN-VIDEO-DATA-0123456789ABCDEF".encodeToByteArray()
        val enSrt = "1\n00:00:01,000 --> 00:00:03,000\nEnglish OK\n"

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/Items/film-2/Download") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Length", videoBytes.size.toString())
                        .body(videoBytes.toResponseBody("video/mp4".toMediaType())).build()
                    path.endsWith("/Subtitles/2/Stream.srt") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(enSrt.toResponseBody("text/plain".toMediaType())).build()
                    path.endsWith("/Subtitles/3/Stream.srt") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                        .body(ByteArray(0).toResponseBody(null)).build()
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body(ByteArray(0).toResponseBody(null)).build()
                }
            }
            .build()
        createdClients += okClient

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
                secretProvider = createVault(baseUrl, secretToken),
            )
            val subs = listOf(
                JellyfinExternalSubtitle(
                    index = 2, language = "eng", displayTitle = "English", codec = "srt",
                    mimeType = "application/x-subrip",
                    deliveryUrl = "$baseUrl/Videos/film-2/ms-1/Subtitles/2/Stream.srt",
                ),
                JellyfinExternalSubtitle(
                    index = 3, language = "fre", displayTitle = "French Forced", codec = "srt",
                    mimeType = "application/x-subrip",
                    deliveryUrl = "$baseUrl/Videos/film-2/ms-1/Subtitles/3/Stream.srt?api_key=$secretToken",
                    isForced = true,
                ),
            )
            val enqueued = mgr.enqueueJellyfinDownload(
                downloadId = "jf_film_2",
                item = JellyfinItem(id = "film-2", name = "Foreign Film", type = "Movie"),
                serverUrl = baseUrl,
                userId = "user-1",
                subtitleSidecarsJson = OfflineSidecarCodec.encodeJellyfinSubtitles(subs),
                jellyfinServerId = "jf-srv-uuid-1",
            )
            val done = mgr.download(enqueued.downloadId, request = null)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)

            val allSidecars = OfflineSidecarCodec.decode(done.subtitleSidecarsJson)
            assertEquals(2, allSidecars.size)
            assertEquals(OfflineSubtitleSidecar.STATE_ACQUIRED, allSidecars[0].acquisitionState)
            assertEquals(OfflineSubtitleSidecar.STATE_FAILED, allSidecars[1].acquisitionState)
            assertTrue(allSidecars[1].isMandatory)
            assertEquals("", allSidecars[1].localFileName)
            assertFalse(secretToken in allSidecars[1].url)

            assertTrue(OfflineSidecarCodec.hasFailedMandatorySidecars(done.subtitleSidecarsJson))
            assertEquals(1, OfflineSidecarCodec.failedMandatorySidecars(done.subtitleSidecarsJson).size)
            assertEquals(1, OfflineSidecarCodec.acquiredSidecars(done.subtitleSidecarsJson).size)
            assertEquals(enSrt, File(OfflineSidecarCodec.acquiredSidecars(done.subtitleSidecarsJson).single().url).readText())

            val env = OfflineDownloadMetadataCodec.decode(done.markersJson)
            assertTrue(env.hasFailedMandatorySidecars)
            assertEquals(1, env.failedSidecarCount)
            assertEquals("jf-srv-uuid-1", env.jellyfinServerId)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun plexDownloadPreservesSidecarAcquisitionAndCleanupParity() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-p04-plex-").toFile()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val baseUrl = "https://plex.example.com:32400"
        val videoBytes = "PLEX-VIDEO-BYTES-0123456789ABCDEF".encodeToByteArray()
        val subPayload = "1\n00:00:01,000 --> 00:00:03,000\nPlex Parity\n"
        val posterBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    "/library/parts/42/file.mkv" in path -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Length", videoBytes.size.toString())
                        .body(videoBytes.toResponseBody("video/x-matroska".toMediaType())).build()
                    "/library/streams/77" in path -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(subPayload.toResponseBody("text/plain".toMediaType())).build()
                    "/photo/:/transcode" in path -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(posterBytes.toResponseBody("image/jpeg".toMediaType())).build()
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body(ByteArray(0).toResponseBody(null)).build()
                }
            }
            .build()
        createdClients += okClient

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
            )
            val item = PlexMediaItem(
                ratingKey = "42",
                key = "/library/metadata/42",
                type = "movie",
                title = "Plex Film",
                thumb = "/library/metadata/42/thumb/1",
                markers = listOf(PlexMarker(id = 1L, type = "intro", startTimeOffsetMs = 5_000L, endTimeOffsetMs = 20_000L)),
                media = listOf(
                    PlexMediaVersion(
                        container = "mkv",
                        parts = listOf(
                            PlexMediaPart(
                                id = 42L,
                                key = "/library/parts/42/file.mkv",
                                container = "mkv",
                                streams = listOf(
                                    PlexMediaStream(id = 77L, streamType = 3, codec = "srt", languageCode = "eng", key = "/library/streams/77"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val enqueued = mgr.enqueuePlexOriginal(
                downloadId = "plex_42",
                item = item,
                baseUrl = baseUrl,
                token = "tok-123",
                plexServerMachineId = "mach-1",
                plexUserUuid = "u-1",
            )
            val done = mgr.download(
                downloadId = enqueued.downloadId,
                request = ResolvedPlaybackRequest(
                    url = enqueued.streamRef,
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                    headers = mapOf("X-Plex-Token" to "tok-123"),
                ),
                posterDownloadUrl = PlexClient.buildImageUrl(baseUrl, item.thumb, "tok-123"),
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            val sidecars = OfflineSidecarCodec.decode(done.subtitleSidecarsJson)
            assertEquals(1, sidecars.size)
            assertTrue(sidecars[0].isAcquired)
            assertTrue(sidecars[0].localFileName.isNotBlank())
            assertEquals(subPayload, File(sidecars[0].url).readText())
            assertFalse(done.posterUrl.startsWith("http"))
            assertTrue(File(done.posterUrl).exists())

            val subFile = File(sidecars[0].url)
            val posterFile = File(done.posterUrl)
            assertTrue(mgr.cancel(done.downloadId, deleteRecord = true))
            assertFalse(subFile.exists())
            assertFalse(posterFile.exists())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
