package com.dialbird.app

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramDepthRow
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.storedProgramsInWindow
import com.dialbird.app.data.ingest.GuideDepthMetrics
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LogoDiagnosticsSummary
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.OfflineSubtitleReadiness
import com.dialbird.app.vod.OfflineSubtitleSidecar
import com.dialbird.app.vod.VodDownloadManager
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath

/**
 * Permanent Round 2 asserting JVM regression suite converting all v90 diagnostic probes and
 * Live Dispatcharr findings:
 * - RecheckArchiveRefresh (T02): archive-only catchup-days="0" updates DB without title/URL change.
 * - RecheckConversion (G03): opaque TranscodingUrl keeps confirmedVideoTranscode=false & ConversionEvidence.UNKNOWN.
 * - RecheckGuide (T01): disjoint 1-station guides (`news1` vs `news2`) never confirm each other.
 * - RecheckSyncCheckpoint P02/P04: inner MediaSourceId mismatch rejected; unavailable forced external
 *   subtitle preserved with missingMandatorySubtitleWarning distinct from optional defaults.
 * - Live Dispatcharr: Ch 181 equal start/stop (`23:00–23:00`) + 2h gap sets isEndTimeInferred without stretching;
 *   Ch 35/313 60-second seams bridged cleanly in GuideDepthMetrics; single-block stations counted;
 *   horizon shrink held; LogoDiagnosticsSummary distinguishes missing URLs vs runtime load failures.
 */
class Round2JellyfinGuideAndArchiveRegressionTest {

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

    private fun xmltvUtc(epochSec: Long): String =
        DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))

    // =========================================================================
    // Probe 1: Converted RecheckArchiveRefresh (T02)
    // =========================================================================

    @Test
    fun recheckArchiveRefresh_providerDisablesReplayWithoutChangingChannel() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "recheck-archive",
                name = "TV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            }
            var body = ""
            var reads = 0
            val http = OkHttpClient.Builder()
                .dns(fakePublicDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    val playlist = req.url.encodedPath == "/list.m3u"
                    if (playlist) reads++
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .message("fixture")
                        .code(if (playlist) 200 else 503)
                        .body((if (playlist) body else "").toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()
            createdClients += http
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(http))

            suspend fun refresh(attrs: String, name: String): ChannelEntity {
                body = "#EXTM3U\n" +
                    "#EXTINF:-1 tvg-id=\"a\" group-title=\"Local\" $attrs,$name\nhttps://cdn.example.com/1.ts\n" +
                    "#EXTINF:-1 tvg-id=\"b\" group-title=\"Local\" catchup=\"shift\" catchup-days=\"7\",Sports\nhttps://cdn.example.com/2.ts\n"
                val previousReads = reads
                assertEquals(1, repo.syncAllEnabledSources().syncedSources)
                assertTrue(reads > previousReads)
                val rows = db.channelDao().getAllEnabledChannels()
                assertEquals(2, rows.size)
                assertTrue(rows.single { it.tvgId == "b" }.hasCatchup)
                return rows.single { it.tvgId == "a" }
            }

            val initial = refresh("", "News")
            assertFalse(initial.catchupDisabled)

            val changed = refresh("""catchup-days="0"""", "News")
            assertTrue(changed.catchupDisabled, "Zero-only archive refresh must update catchupDisabled immediately")
            assertEquals(initial.channelId, changed.channelId)

            val renamed = refresh("""catchup-days="0"""", "News HD")
            assertTrue(renamed.catchupDisabled)
            assertEquals(initial.channelId, renamed.channelId)
        } finally {
            db.close()
        }
    }

    // =========================================================================
    // Probe 2: Converted RecheckConversion (G03)
    // =========================================================================

    @Test
    fun recheckConversion_opaqueTranscodeRouteNeverFalselyConfirmsVideoConversion() {
        fun parseForQuery(q: String) = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "movie",
            rawJson = """{"PlaySessionId":"s","MediaSources":[{"Id":"sat","Container":"mkv","TranscodingUrl":"/Videos/movie/master.m3u8$q","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}""",
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = true,
            preferredMediaSourceId = "sat",
        )

        // 1) Explicit copy is rejected on forced transcode.
        assertFailsWith<IOException> { parseForQuery("?VideoCodec=copy") }

        // 2) Opaque HLS route (no VideoCodec param) stays TRANSCODE with UNKNOWN evidence and confirmed=false.
        val opaque = parseForQuery("")
        assertEquals(JellyfinPlayMethod.TRANSCODE, opaque.playMethod)
        assertFalse(opaque.confirmedVideoTranscode, "Opaque TranscodingUrl must NEVER claim confirmedVideoTranscode=true")
        assertEquals(ConversionEvidence.UNKNOWN, opaque.conversionEvidence)

        // 3) Explicit non-copy VideoCodec=h264 reports SERVER_DECLARED_TRANSCODE and confirmed=true.
        val declared = parseForQuery("?VideoCodec=h264")
        assertEquals(JellyfinPlayMethod.TRANSCODE, declared.playMethod)
        assertTrue(declared.confirmedVideoTranscode)
        assertEquals(ConversionEvidence.SERVER_DECLARED_TRANSCODE, declared.conversionEvidence)
    }

    // =========================================================================
    // Probe 3: Converted RecheckGuide (T01)
    // =========================================================================

    @Test
    fun recheckGuide_twoDisjointPartialPublicationsWithSameStationCountRemainHeld() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "recheck-guide",
                name = "TV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            }
            val now = System.currentTimeMillis() / 1000L
            val lineup = "#EXTM3U x-tvg-url=\"https://guide.example.com/a.xml\"\n" +
                (1..100).joinToString("") { i ->
                    "#EXTINF:-1 tvg-id=\"news$i\" group-title=\"Local\",News $i\nhttps://cdn.example.com/news$i.ts\n"
                }
            var publication = ""
            var guide = ""
            val reads = mutableListOf<String>()
            val http = OkHttpClient.Builder()
                .dns(fakePublicDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    val answer = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
                    val body = when (req.url.encodedPath) {
                        "/list.m3u" -> lineup
                        "/a.xml" -> {
                            reads.add(publication)
                            answer.header("ETag", "\"$publication\"")
                            guide
                        }
                        else -> null
                    }
                    answer.code(if (body != null) 200 else 503)
                        .body(body.orEmpty().toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()
            createdClients += http
            val health = GuideHealthStore(storagePath = null)
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = IptvHttpClient(http),
                guideHealthStore = health,
            ).apply { clockNowMs = { now * 1000L } }

            suspend fun publish(label: String, ids: IntRange): Pair<Set<String>, Boolean> {
                publication = label
                guide = ids.joinToString("", "<tv>", "</tv>") { i ->
                    "<programme channel=\"news$i\" start=\"${xmltvUtc(now)}\" stop=\"${xmltvUtc(now + 3600)}\"><title>$label $i</title></programme>"
                }
                if (label == "baseline") repo.syncAllEnabledSources() else repo.syncEpgOnlyEnabledSources()
                assertEquals(label, reads.last())
                assertEquals(100, db.channelDao().countForSource(source.id))
                val rows = db.storedProgramsInWindow(now - 86_400, now + 86_400)
                return rows.map { it.tvgIdLower }.toSet() to (health.snapshot()[source.id]?.hasHeldGuideFeed == true)
            }

            val (baseStations, baseHeld) = publish("baseline", 1..100)
            assertEquals(100, baseStations.size)
            assertFalse(baseHeld)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            val (aStations, aHeld) = publish("A", 1..1)
            assertEquals(100, aStations.size)
            assertTrue(aHeld)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Publication B serves only news2 (0% overlap with A's news1): MUST remain HELD with all 100 live!
            val (bStations, bHeld) = publish("B", 2..2)
            assertEquals(100, bStations.size, "Disjoint publication B must NOT replace 100 live stations with news2")
            assertTrue(bHeld, "Feed must remain HELD after disjoint publication B")
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Recovery: 1..100 restores cleanly and updates validator.
            val (restoredStations, restoredHeld) = publish("restored", 1..100)
            assertEquals(100, restoredStations.size)
            assertFalse(restoredHeld)
            assertEquals("\"restored\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
        } finally {
            db.close()
        }
    }

    // =========================================================================
    // Probe 4: Converted RecheckSyncCheckpoint P02 + P04
    // =========================================================================

    @Test
    fun recheckP02AndP04_rejectsConflictingInnerUrlAndPreservesUnavailableForcedSubtitle() = runBlocking {
        // P02: Conflicting inner MediaSourceId=A when pinned to B on forced transcode must throw IOException subclass.
        val conflictingJson = """{"PlaySessionId":"s","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=A","DefaultSubtitleStreamIndex":4,"MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"},{"Index":4,"Type":"Subtitle","IsExternal":true,"DeliveryUrl":"/subs/4.srt","IsDefault":true,"Codec":"srt"},{"Index":5,"Type":"Subtitle","IsExternal":true,"IsForced":true,"Codec":"srt"}]}]}"""
        val conflictErr = assertFailsWith<JellyfinClient.ConflictingMediaSourceIdException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = conflictingJson,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = true,
                preferredMediaSourceId = "B",
            )
        }
        assertTrue(conflictErr is IOException)

        // P04: External default track 4 (with DeliveryUrl) + forced track 5 (missing DeliveryUrl)
        val validSourceJson = """{"PlaySessionId":"s","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=B&VideoCodec=h264","DefaultSubtitleStreamIndex":4,"MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"},{"Index":4,"Type":"Subtitle","IsExternal":true,"DeliveryUrl":"/subs/4.srt","IsDefault":true,"Language":"eng","DisplayTitle":"English Default","Codec":"srt"},{"Index":5,"Type":"Subtitle","IsExternal":true,"IsForced":true,"Language":"eng","DisplayTitle":"English Forced","Codec":"srt"}]}]}"""
        val plan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = validSourceJson,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = false,
            preferredMediaSourceId = "B",
        )
        assertEquals(2, plan.externalSubtitles.size)
        val sub4 = plan.externalSubtitles.single { it.index == 4 }
        val sub5 = plan.externalSubtitles.single { it.index == 5 }
        assertTrue(sub4.isAvailableForDownload)
        assertEquals("", sub4.unavailableReason)
        assertFalse(sub5.isAvailableForDownload)
        assertEquals("missing_delivery_url", sub5.unavailableReason)
        assertEquals("", sub5.deliveryUrl)

        val encoded = OfflineSidecarCodec.encodeJellyfinSubtitles(plan.externalSubtitles)
        val sidecars = OfflineSidecarCodec.decode(encoded)
        assertEquals(listOf(4L to false, 5L to true), sidecars.map { it.streamId to it.isMandatory })
        val sidecar5 = sidecars.single { it.streamId == 5L }
        assertEquals(OfflineSubtitleSidecar.STATE_MISSING, sidecar5.acquisitionState)
        assertEquals("missing_delivery_url", sidecar5.unavailableReason)
        assertEquals(OfflineSubtitleReadiness.INCOMPLETE_MANDATORY, OfflineSidecarCodec.evaluateReadiness(sidecars))

        val warning = VodDownloadManager.missingMandatorySubtitleWarning(sidecars)
        assertNotNull(warning)
        assertTrue("English Forced" in warning && "forced" in warning && "server provided no download URL" in warning, "Unexpected warning: $warning")
        assertFalse("English Default" in warning, "Optional default track must not appear in warning: $warning")

        // Distinct readiness policy: an optional default track failing alone does NOT emit a mandatory warning,
        // whereas explicitly selecting that same track DOES trigger a mandatory warning.
        val optionalDefaultOnly = OfflineSidecarCodec.decode(
            OfflineSidecarCodec.encodeJellyfinSubtitles(listOf(sub4.copy(deliveryUrl = "", isAvailableForDownload = false, unavailableReason = "missing_delivery_url"))),
        )
        assertNull(VodDownloadManager.missingMandatorySubtitleWarning(optionalDefaultOnly))
        assertEquals(OfflineSubtitleReadiness.READY, OfflineSidecarCodec.evaluateReadiness(optionalDefaultOnly))

        val explicitlySelected = OfflineSidecarCodec.decode(
            OfflineSidecarCodec.encodeJellyfinSubtitles(
                listOf(sub4.copy(deliveryUrl = "", isAvailableForDownload = false, unavailableReason = "missing_delivery_url")),
                selectedStreamIndices = setOf(4),
            ),
        )
        val selectedWarning = VodDownloadManager.missingMandatorySubtitleWarning(explicitlySelected)
        assertNotNull(selectedWarning)
        assertTrue("selected" in selectedWarning)
        assertEquals(OfflineSubtitleReadiness.INCOMPLETE_MANDATORY, OfflineSidecarCodec.evaluateReadiness(explicitlySelected))

        // End-to-end VodDownloadManager: download completes media + track 4, yet reports missing mandatory track 5.
        val dir = Files.createTempDirectory("dialbird-r2-p04-").toFile()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val videoBytes = "OFFLINE-VIDEO-BYTES-0123456789".encodeToByteArray()
        val srt4 = "1\n00:00:01,000 --> 00:00:03,000\nDefault sub\n"
        val ok = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/Items/film/Download") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Length", videoBytes.size.toString())
                        .body(videoBytes.toResponseBody("video/x-matroska".toMediaType())).build()
                    path.endsWith("/subs/4.srt") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(srt4.toResponseBody("text/plain".toMediaType())).build()
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body(ByteArray(0).toResponseBody(null)).build()
                }
            }
            .build()
        createdClients += ok
        val vault = object : SourceSecretProvider, JellyfinSecretStore {
            override fun getSecrets(sourceId: String) = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {}
            override fun deleteSecrets(sourceId: String) {}
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
            override fun getJellyfinConfig() = JellyfinConfig(
                enabled = true, serverUrl = "https://jf.example.com", serverId = "srv-p04",
                userId = "u1", accessToken = "tok-123", deviceId = "dev-p04",
            )
            override fun setJellyfinConfig(config: JellyfinConfig) {}
            override fun clearJellyfinConfig() {}
        }
        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(ok),
                secretProvider = vault,
            )
            val enqueued = mgr.enqueueJellyfinDownload(
                downloadId = "jf_film_p04",
                item = JellyfinItem(id = "film", name = "Film", type = "Movie"),
                serverUrl = "https://jf.example.com",
                userId = "u1",
                subtitleSidecarsJson = encoded,
                jellyfinServerId = "srv-p04",
            )
            assertTrue(OfflineDownloadMetadataCodec.decode(enqueued.markersJson).hasFailedMandatorySidecars)

            val done = mgr.download(enqueued.downloadId, request = null)
            assertEquals(com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(1, OfflineSidecarCodec.acquiredSidecars(done.subtitleSidecarsJson).size)
            assertFalse(VodDownloadManager.isOfflineDownloadReadyWithMandatorySubtitles(done))
            assertNotNull(VodDownloadManager.missingMandatorySubtitleWarning(done))
            val env = OfflineDownloadMetadataCodec.decode(done.markersJson)
            assertTrue(env.hasFailedMandatorySidecars)
            assertEquals(1, env.failedSidecarCount)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // Live Dispatcharr: Ch 181 equal start/stop + 2h gap, Ch 35/313 60s seam,
    // GuideDepthMetrics, horizon shrink, and LogoDiagnosticsSummary
    // =========================================================================

    @Test
    fun liveDispatcharr_ch181EqualStartStopAndMissingStopMarkInferredWithoutStretchingIntoGap() {
        val base = 1_798_671_600L // 2026-12-30 23:00:00 UTC
        val xml = """
            <tv>
              <channel id="ch181clip"><display-name>Clip Alias</display-name></channel>
              <programme channel="ch181" start="${xmltvUtc(base)}" stop="${xmltvUtc(base)}"><title>Zero Duration Show</title></programme>
              <programme channel="ch181" start="${xmltvUtc(base + 7_200L)}" stop="${xmltvUtc(base + 10_800L)}"><title>After Two Hour Gap</title></programme>
              <programme channel="ch181clip" start="${xmltvUtc(base)}" stop="${xmltvUtc(base)}"><title>Clipped Zero Duration</title></programme>
              <programme channel="Clip Alias" start="${xmltvUtc(base + 1_800L)}" stop="${xmltvUtc(base + 5_400L)}"><title>Thirty Min Later Alias</title></programme>
              <programme channel="chinverted" start="${xmltvUtc(base)}" stop="${xmltvUtc(base - 1_800L)}"><title>Inverted Stop Show</title></programme>
              <programme channel="chmissing" start="${xmltvUtc(base)}"><title>Missing Stop Before Gap</title></programme>
              <programme channel="chmissing" start="${xmltvUtc(base + 7_200L)}" stop="${xmltvUtc(base + 10_800L)}"><title>Next After Gap</title></programme>
            </tv>
        """.trimIndent()
        val rows = ArrayList<EpgProgramEntity>()
        XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml),
            sourceId = "dsp",
            activeTvgIdsLower = setOf("ch181", "ch181clip", "chinverted", "chmissing"),
            windowStartEpochSec = base - 3_600L,
            windowEndEpochSec = base + 86_400L,
            displayNameToTvgIdLower = mapOf("clip alias" to "ch181clip"),
        ) { rows.addAll(it) }

        // Ch 181: 23:00..23:00 -> inferred 1h (23:00..00:00), NOT stretched to 01:00; 01:00..02:00 is explicit.
        val ch181First = rows.single { it.tvgIdLower == "ch181" && it.title == "Zero Duration Show" }
        val ch181Second = rows.single { it.tvgIdLower == "ch181" && it.title == "After Two Hour Gap" }
        assertEquals(base, ch181First.startEpochSec)
        assertEquals(base + 3_600L, ch181First.endEpochSec)
        assertTrue(ch181First.isEndTimeInferred)
        assertEquals(base + 7_200L, ch181Second.startEpochSec)
        assertEquals(base + 10_800L, ch181Second.endEpochSec)
        assertFalse(ch181Second.isEndTimeInferred)

        // B-M11: Equal start/stop followed 30m later by an alias-spelled successor clips to 30m and keeps successor!
        val clipped = rows.single { it.tvgIdLower == "ch181clip" && it.title == "Clipped Zero Duration" }
        val aliasSuccessor = rows.single { it.tvgIdLower == "ch181clip" && it.title == "Thirty Min Later Alias" }
        assertEquals(base + 1_800L, clipped.endEpochSec)
        assertTrue(clipped.isEndTimeInferred)
        assertEquals(base + 1_800L, aliasSuccessor.startEpochSec)
        assertFalse(aliasSuccessor.isEndTimeInferred)

        // Inverted stop (< start) is marked inferred with 1h fallback.
        val inverted = rows.single { it.tvgIdLower == "chinverted" }
        assertEquals(base + 3_600L, inverted.endEpochSec)
        assertTrue(inverted.isEndTimeInferred)

        // Missing stop followed by 2h gap: capped at 1h fallback without stretching across the gap.
        val missing = rows.single { it.tvgIdLower == "chmissing" && it.title == "Missing Stop Before Gap" }
        assertEquals(base + 3_600L, missing.endEpochSec)
        assertTrue(missing.isEndTimeInferred)
    }

    @Test
    fun liveDispatcharr_computeGuideDepthMetricsHandles60sSeamsCh181GapSingleBlockAndShortHorizon() {
        val now = 1_798_671_600L
        val rows = ArrayList<EpgProgramDepthRow>()

        // 1) Normal 24h station (24 x 1h shows).
        for (h in 0 until 24) {
            rows += EpgProgramDepthRow("normal", now + h * 3_600L, now + (h + 1) * 3_600L, false)
        }
        // 2) Ch 35 / 313: 24h schedule with a 60-second seam between hour 0 (ends +3540) and hour 1 (starts +3600).
        rows += EpgProgramDepthRow("ch35", now, now + 3_540L, false)
        for (h in 1 until 24) {
            rows += EpgProgramDepthRow("ch35", now + h * 3_600L, now + (h + 1) * 3_600L, false)
        }
        // 3) Ch 181: inferred 1h block (0..+3600) followed by 1h gap, then +7200..+10800.
        rows += EpgProgramDepthRow("ch181", now, now + 3_600L, true)
        rows += EpgProgramDepthRow("ch181", now + 7_200L, now + 10_800L, false)
        // 4) Ch 68: single 33-hour placeholder block in the 7-day window.
        rows += EpgProgramDepthRow("ch68", now, now + 33L * 3_600L, false)
        // 5) Short horizon station: 18h continuous (ends before 24h).
        for (h in 0 until 18) {
            rows += EpgProgramDepthRow("short18", now + h * 3_600L, now + (h + 1) * 3_600L, false)
        }
        // 6) 61s gap MUST NOT bridge seam.
        rows += EpgProgramDepthRow("gap61", now, now + 3_539L, false)
        rows += EpgProgramDepthRow("gap61", now + 3_600L, now + 7_200L, false)
        // 7) B-M12: Single 1h show, 12h Daytime/Overnight multi-row station, and 12h marathon on a 7-day station
        //    must NOT be miscounted as singleBlockStationCount.
        rows += EpgProgramDepthRow("onehour", now, now + 3_600L, false)
        rows += EpgProgramDepthRow("daynight", now, now + 12L * 3_600L, false)
        rows += EpgProgramDepthRow("daynight", now + 12L * 3_600L, now + 24L * 3_600L, false)
        rows += EpgProgramDepthRow("marathon", now, now + 12L * 3_600L, false)
        rows += EpgProgramDepthRow("marathon", now + 12L * 3_600L, now + 13L * 3_600L, false)

        val metrics = SyncRepository.computeGuideDepthMetrics(rows, now)
        assertEquals(
            GuideDepthMetrics(
                onNowCount = 9, // normal, ch35, ch181, ch68, short18, gap61, onehour, daynight, marathon
                hasImmediateNextCount = 5, // normal, ch35, short18, daynight, marathon (NOT ch181, ch68, gap61, onehour)
                continuous24hCount = 4, // normal, ch35, ch68, daynight
                singleBlockStationCount = 1, // ch68 ONLY
                inferredEndCount = 1, // ch181 inferred row
            ),
            metrics,
        )
    }

    @Test
    fun liveDispatcharr_syncPersistsDepthMetricsLogoDiagnosticsAndHoldsHorizonShrink() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val now = System.currentTimeMillis() / 1000L
            val source = PlaylistSourceEntity(
                id = "dsp-live-diag",
                name = "Home Dispatcharr",
                sourceType = SourceType.DISPATCHARR.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(dispatcharrUrl = "https://dsp.example.com"))
            }

            // 10 stations: 6 with logos, 4 missing logoUrl (analogous to 181 present / 112 blank).
            fun buildM3u(logoMaxIdx: Int): String = buildString {
                appendLine("#EXTM3U")
                for (i in 1..10) {
                    val logoAttr = if (i <= logoMaxIdx) """ tvg-logo="https://dsp.example.com/logo/$i.png"""" else ""
                    appendLine("""#EXTINF:-1 tvg-id="st$i" tvg-chno="$i"$logoAttr group-title="Main",Station $i""")
                    appendLine("https://dsp.example.com/proxy/ts/stream/uuid-$i")
                }
            }
            var m3uBody = buildM3u(logoMaxIdx = 6)
            // Full 48h guide for st1..st8, single 33h block for st9, Ch 181 zero-duration + 2h gap for st10.
            var epgEtag = "\"full-48h\""
            var epgBody = buildString {
                append("<tv>")
                for (i in 1..8) {
                    for (h in 0 until 48) {
                        val endDelta = if (i == 2 && h == 0) 3_540L else 3_600L // 60s seam on st2
                        append("""<programme channel="st$i" start="${xmltvUtc(now + h * 3_600L)}" stop="${xmltvUtc(now + h * 3_600L + endDelta)}"><title>Show $i-$h</title></programme>""")
                    }
                }
                append("""<programme channel="st9" start="${xmltvUtc(now)}" stop="${xmltvUtc(now + 33L * 3_600L)}"><title>Event Block</title></programme>""")
                append("""<programme channel="st10" start="${xmltvUtc(now)}" stop="${xmltvUtc(now)}"><title>Zero Dur 181</title></programme>""")
                append("""<programme channel="st10" start="${xmltvUtc(now + 7_200L)}" stop="${xmltvUtc(now + 10_800L)}"><title>After Gap 181</title></programme>""")
                append("</tv>")
            }

            val ok = OkHttpClient.Builder()
                .dns(fakePublicDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val isM3u = path.endsWith("/output/m3u")
                    val builder = Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                    if (!isM3u) builder.header("ETag", epgEtag)
                    builder.body((if (isM3u) m3uBody else epgBody).toResponseBody("text/plain".toMediaType())).build()
                }
                .build()
            createdClients += ok

            val health = GuideHealthStore(storagePath = null)
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = IptvHttpClient(ok),
                guideHealthStore = health,
            ).apply { clockNowMs = { now * 1000L } }

            assertEquals(1, repo.syncAllEnabledSources().syncedSources)

            // Verify persisted LogoDiagnosticsSummary (10 visible, 4 blank URLs, 0 runtime load failures).
            val entry1 = assertNotNull(health.snapshot()[source.id])
            assertEquals(LogoDiagnosticsSummary(10, 4, 0), entry1.logoDiagnostics)

            // Verify persisted GuideDepthMetrics (including st2 60s seam, st9 single-block, st10 inferred end).
            assertEquals(
                GuideDepthMetrics(
                    onNowCount = 10,
                    hasImmediateNextCount = 8, // st1..st8 (st2 60s seam bridged; st9 single-block & st10 1h gap excluded)
                    continuous24hCount = 9, // st1..st9 (st10 broken by gap after inferred 1h end)
                    singleBlockStationCount = 1, // st9
                    inferredEndCount = 1, // st10
                ),
                entry1.depthMetrics,
            )

            // Verify GuideHealthPolicy.evaluate surfaces both depthMetrics and logoDiagnostics.
            val summary = GuideHealthPolicy.evaluate(
                enabledSources = listOf(assertNotNull(db.playlistSourceDao().getById(source.id))),
                entriesBySourceId = health.snapshot(),
                extraEpgSources = emptyList(),
                totalVisibleChannels = 10,
                totalGuidePrograms = db.epgProgramDao().countForSource(source.id),
                isSyncing = false,
                nowEpochSec = now,
            )
            assertEquals(entry1.depthMetrics, summary.depthMetrics)
            assertEquals(entry1.logoDiagnostics, summary.logoDiagnostics)

            // Preserve runtime artwork load failure count when upstream playlist fixes 1 missing logo.
            health.recordLogoDiagnostics(
                source.id,
                source.name,
                entry1.logoDiagnostics.copy(logoLoadFailureCount = 2),
                nowMs = now * 1000L,
            )
            m3uBody = buildM3u(logoMaxIdx = 7)
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertEquals(
                LogoDiagnosticsSummary(totalVisibleChannels = 10, missingLogoUrlCount = 3, logoLoadFailureCount = 2),
                health.snapshot()[source.id]?.logoDiagnostics,
            )

            // Horizon shrink: all 10 stations stay present, but future rows collapse to 1h -> MUST BE HELD!
            val rowsBeforeShrink = db.epgProgramDao().countForSource(source.id)
            val depthBeforeShrink = health.snapshot()[source.id]?.depthMetrics
            val etagBeforeShrink = db.playlistSourceDao().getById(source.id)?.epgEtag
            epgEtag = "\"shrunk-1h\""
            epgBody = buildString {
                append("<tv>")
                for (i in 1..10) {
                    append("""<programme channel="st$i" start="${xmltvUtc(now)}" stop="${xmltvUtc(now + 3_600L)}"><title>Short $i</title></programme>""")
                }
                append("</tv>")
            }
            val shrinkSummary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, shrinkSummary.failedSources)
            assertTrue(health.snapshot()[source.id]?.hasHeldGuideFeed == true)
            assertEquals(rowsBeforeShrink, db.epgProgramDao().countForSource(source.id))
            assertEquals(etagBeforeShrink, db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertEquals(depthBeforeShrink, health.snapshot()[source.id]?.depthMetrics)
        } finally {
            db.close()
        }
    }

    @Test
    fun p04_crossOriginAndUnsupportedSubtitlesPreservedAndDecodeRejectsTraversalOrRelativeUrls() {
        // B-H7: Cross-origin forced subtitle and unsupported external codec must be preserved as unavailable.
        val raw = """{"PlaySessionId":"s","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"MediaStreams":[
            {"Index":0,"Type":"Video","Codec":"hevc"},
            {"Index":4,"Type":"Subtitle","IsExternal":true,"IsForced":true,"Language":"eng","DisplayTitle":"Cross Origin Forced","Codec":"srt","DeliveryUrl":"https://evil.cdn.example/forced.srt"},
            {"Index":5,"Type":"Subtitle","IsExternal":true,"IsForced":true,"Language":"eng","DisplayTitle":"PGS Forced","Codec":"pgssub","DeliveryUrl":"/subs/5.sup"},
            {"Index":6,"Type":"Subtitle","IsExternal":true,"IsForced":true,"Language":"eng","DisplayTitle":"Missing URL Forced","Codec":"srt"}
        ]}]}"""
        val plan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = raw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            preferredMediaSourceId = "B",
        )
        assertEquals(3, plan.externalSubtitles.size)
        assertEquals("unsafe_or_cross_origin_delivery_url", plan.externalSubtitles.single { it.index == 4 }.unavailableReason)
        assertEquals("unsupported_subtitle_codec", plan.externalSubtitles.single { it.index == 5 }.unavailableReason)
        assertEquals("missing_delivery_url", plan.externalSubtitles.single { it.index == 6 }.unavailableReason)

        val sidecars = OfflineSidecarCodec.decode(OfflineSidecarCodec.encodeJellyfinSubtitles(plan.externalSubtitles))
        assertEquals(OfflineSubtitleReadiness.INCOMPLETE_MANDATORY, OfflineSidecarCodec.evaluateReadiness(sidecars))
        val warning = assertNotNull(OfflineSidecarCodec.missingMandatorySubtitleWarning(sidecars))
        assertTrue("Cross Origin Forced (forced) — server download URL blocked" in warning, warning)
        assertTrue("PGS Forced (forced) — unsupported subtitle format" in warning, warning)
        assertTrue("Missing URL Forced (forced) — server provided no download URL" in warning, warning)

        // B-M10: Relative server path, non-HTTP scheme, and traversal path must never promote to STATE_ACQUIRED.
        val suspiciousJson = """[
            {"streamId":1,"url":"/subs/4.srt","acquisitionState":"PENDING","isMandatory":true},
            {"streamId":2,"url":"ftp://host/sub.srt","acquisitionState":"PENDING","isMandatory":true},
            {"streamId":3,"url":"../../secret.srt","acquisitionState":"PENDING","isMandatory":true},
            {"streamId":4,"url":"sub_ok.srt","acquisitionState":"PENDING","isMandatory":true}
        ]"""
        val decoded = OfflineSidecarCodec.decode(suspiciousJson)
        assertEquals(OfflineSubtitleSidecar.STATE_MISSING, decoded.single { it.streamId == 1L }.acquisitionState)
        assertEquals(OfflineSubtitleSidecar.STATE_MISSING, decoded.single { it.streamId == 2L }.acquisitionState)
        assertEquals(OfflineSubtitleSidecar.STATE_MISSING, decoded.single { it.streamId == 3L }.acquisitionState)
        assertEquals(OfflineSubtitleSidecar.STATE_ACQUIRED, decoded.single { it.streamId == 4L }.acquisitionState)
        assertEquals(1, OfflineSidecarCodec.acquiredSidecars(suspiciousJson).size)

        // Corrupted envelope JSON starting with '{' must be preserved verbatim by withSidecarStatus.
        val corruptEnvelope = "{broken-json-keep-me"
        assertEquals(
            corruptEnvelope,
            OfflineDownloadMetadataCodec.withSidecarStatus(corruptEnvelope, hasFailedMandatorySidecars = true, failedSidecarCount = 1),
        )
    }
}
