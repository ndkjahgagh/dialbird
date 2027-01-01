package com.dialbird.app

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.SyncedChannelPref
import com.dialbird.app.data.config.SyncedFavorite
import com.dialbird.app.data.config.SyncedGroupPref
import com.dialbird.app.data.config.SyncedProfile
import com.dialbird.app.data.config.SyncedWatchProgress
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.M3uChannelStorage
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeVodDownloadDao : VodDownloadDao {
    private val rows = MutableStateFlow<Map<String, VodDownloadEntity>>(emptyMap())

    override fun observeForProfile(profileId: String): Flow<List<VodDownloadEntity>> =
        rows.map { it.values.filter { e -> e.profileId == profileId }.sortedByDescending { e -> e.updatedAtEpochMs } }

    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        rows.value.values.filter { it.profileId == profileId }.sortedByDescending { it.updatedAtEpochMs }

    override suspend fun completedPlexEpisodes(
        profileId: String, server: String, series: String?, user: String?,
    ): List<VodDownloadEntity> = getForProfile(profileId).filter {
        it.sourceId == "plex" && it.itemKind == "plex_episode" && it.status == VodDownloadEntity.STATUS_COMPLETED &&
            it.plexServerMachineId == server && (series == null || it.seriesId == series) &&
            (user == null || it.plexUserUuid == user)
    }

    override suspend fun getAll(): List<VodDownloadEntity> =
        rows.value.values.sortedByDescending { it.updatedAtEpochMs }

    override suspend fun getById(downloadId: String): VodDownloadEntity? = rows.value[downloadId]

    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        rows.value.values
            .filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId }
            .sortedByDescending { it.updatedAtEpochMs }

    override suspend fun upsert(entity: VodDownloadEntity) {
        rows.value = rows.value + (entity.downloadId to entity)
    }

    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        val cur = rows.value[downloadId] ?: return
        rows.value = rows.value + (
            downloadId to cur.copy(
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                status = status,
                errorDetail = errorDetail,
                updatedAtEpochMs = updatedAtEpochMs,
            )
            )
    }

    override suspend fun deleteById(downloadId: String) {
        rows.value = rows.value - downloadId
    }

    override suspend fun deleteForProfile(profileId: String) {
        rows.value = rows.value.filterValues { it.profileId != profileId }
    }
}

private class FakeVodMetadataCacheDao : VodMetadataCacheDao {
    private val map = LinkedHashMap<String, VodMetadataCacheEntity>()

    override suspend fun getByKey(cacheKey: String): VodMetadataCacheEntity? = map[cacheKey]

    override suspend fun upsert(entity: VodMetadataCacheEntity) {
        map[entity.cacheKey] = entity
    }

    override suspend fun pruneOlderThan(cutoffSec: Long) {
        map.entries.removeAll { it.value.fetchedAtEpochSec < cutoffSec }
    }
}

class V330CoreDataFeaturesCommonTest {

    @Test
    fun kodiPropDrmParsingSealingAndResolveRoundtrip() {
        val key = StreamFieldCipher.newKey()
        val source = PlaylistSourceEntity(
            id = "src-drm",
            name = "DRM Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val secrets = SourceSecrets(
            playlistUrl = "https://cdn.example.com/list.m3u",
            streamStorageKey = key,
        )
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Sports",ClearKey Channel
            #KODIPROP:inputstream.adaptive.license_type=org.w3.clearkey
            #KODIPROP:inputstream.adaptive.license_key=0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210
            https://cdn.example.com/ck.mpd
            #EXTINF:-1 group-title="Movies",Widevine Channel
            #KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha
            #KODIPROP:inputstream.adaptive.license_key=https://drm.example.com/widevine|X-Custom-Drm=abc123
            https://cdn.example.com/wv.mpd
            #EXTINF:-1 group-title="News",Plain Channel
            https://cdn.example.com/plain.m3u8
        """.trimIndent()

        val parsed = M3uStreamParser.parse(m3u, StreamUrlResolver.buildRedactionContext(source.id, secrets))
        assertEquals(3, parsed.candidates.size)

        val ckCand = parsed.candidates[0]
        assertEquals("CLEARKEY", ckCand.drmScheme)
        assertTrue(ckCand.drmLicenseRef.contains("0123456789abcdef"))

        val wvCand = parsed.candidates[1]
        assertEquals("WIDEVINE", wvCand.drmScheme)
        assertTrue(wvCand.drmLicenseRef.startsWith("https://drm.example.com/widevine"))

        // State must reset cleanly between entries
        val plainCand = parsed.candidates[2]
        assertEquals("", plainCand.drmScheme)
        assertEquals("", plainCand.drmLicenseRef)

        val storage = M3uChannelStorage(emptyList(), secrets)
        val mapper = SmartChannelMapper.streamingMapper(source, 1_750_000_000L, UserMarketPrefs())
        val ckEntity = storage.prepare(mapper(ckCand)!!)
        val wvEntity = storage.prepare(mapper(wvCand)!!)
        val plainEntity = storage.prepare(mapper(plainCand)!!)

        assertTrue(ckEntity.drmLicenseRef.startsWith(StreamFieldCipher.PREFIX))
        assertTrue(wvEntity.drmLicenseRef.startsWith(StreamFieldCipher.PREFIX))
        assertFalse(ckEntity.drmLicenseRef.contains("fedcba98"))
        assertFalse(wvEntity.drmLicenseRef.contains("drm.example.com"))

        val ckResolved = StreamUrlResolver.resolveLivePlayback(ckEntity, source, secrets)
        assertEquals(DrmScheme.CLEARKEY, ckResolved.drmConfig?.scheme)
        assertEquals(
            "fedcba9876543210fedcba9876543210",
            ckResolved.drmConfig?.clearKeyPairs?.get("0123456789abcdef0123456789abcdef"),
        )

        val wvResolved = StreamUrlResolver.resolveLivePlayback(wvEntity, source, secrets)
        assertEquals(DrmScheme.WIDEVINE, wvResolved.drmConfig?.scheme)
        assertEquals("https://drm.example.com/widevine", wvResolved.drmConfig?.licenseUrl)
        assertEquals("abc123", wvResolved.drmConfig?.headers?.get("X-Custom-Drm"))

        val plainResolved = StreamUrlResolver.resolveLivePlayback(plainEntity, source, secrets)
        assertNull(plainResolved.drmConfig)

        // Unsafe cleartext HTTP public Widevine license URL must fail closed
        val cipher = StreamFieldCipher(key)
        val unsafeWv = wvEntity.copy(drmLicenseRef = cipher.seal("http://drm.example.com/widevine"))
        assertNull(StreamUrlResolver.resolveLivePlayback(unsafeWv, source, secrets).drmConfig)
    }

    @Test
    fun manualArchivePlaybackClampsWindowAndEnforcesUrlSafety() {
        val source = PlaylistSourceEntity(
            id = "src-xc",
            name = "XC",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://tv.example.com",
            xtreamUsername = "demoUser",
            xtreamPassword = "demoPassword",
        )
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = source.id,
            streamRef = "xtream:live:42.ts",
            title = "Sports One",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 3,
        )
        val nowSec = 1_700_500_000L
        // Start requested 10 days ago should clamp to 3 days ago (nowSec - 3 * 86400)
        val req = StreamUrlResolver.resolveManualArchivePlayback(
            channel = ch,
            source = source,
            secrets = secrets,
            startEpochSec = nowSec - 10L * 86_400L,
            durationMinutes = 90,
            nowEpochSec = nowSec,
        )
        assertNotNull(req)
        // Expected clamped start = nowSec - 3 * 86400 = 1_700_240_800L (2023-11-17T17:06:40Z -> 2023-11-17:17-06)
        assertEquals(
            "https://tv.example.com/timeshift/demoUser/demoPassword/90/2023-11-17:17-06/42.ts",
            req.url,
        )

        // Channel without catchup returns null
        assertNull(
            StreamUrlResolver.resolveManualArchivePlayback(
                channel = ch.copy(hasCatchup = false),
                source = source,
                secrets = secrets,
                startEpochSec = nowSec - 3600L,
                nowEpochSec = nowSec,
            ),
        )

        // Private LAN catchup URL is rejected when source is public
        val lanCh = ch.copy(
            streamRef = "http://192.168.1.50:8080/live/42.ts",
            catchupType = "default",
        )
        assertNull(
            StreamUrlResolver.resolveManualArchivePlayback(
                channel = lanCh,
                source = source,
                secrets = secrets,
                startEpochSec = nowSec - 3600L,
                nowEpochSec = nowSec,
            ),
        )
    }

    @Test
    fun jellyfinMediaSegmentsConvertsTicksToMsAndHandlesInvalidPayload() {
        val payload = """
            {
              "Items": [
                {"Id": "seg-2", "Type": "Outro", "StartTicks": 12000000000, "EndTicks": 12500000000},
                {"Id": "seg-1", "Type": "Intro", "StartTicks": 100000000, "EndTicks": 450000000},
                {"Id": "seg-bad", "Type": "Recap", "StartTicks": 500000000, "EndTicks": 500000000}
              ]
            }
        """.trimIndent()
        val segments = JellyfinClient.parseMediaSegmentsResponse(payload)
        assertEquals(2, segments.size)
        assertEquals(MediaSegmentType.INTRO, segments[0].type)
        assertEquals(10_000L, segments[0].startMs)
        assertEquals(45_000L, segments[0].endMs)
        assertEquals(MediaSegmentType.OUTRO, segments[1].type)
        assertEquals(1_200_000L, segments[1].startMs)
        assertEquals(1_250_000L, segments[1].endMs)

        assertTrue(JellyfinClient.parseMediaSegmentsResponse("not-json").isEmpty())
    }

    @Test
    fun vodDownloadManagerResumesWithHttp206AndHandlesHttp200Overwrite() = runTest {
        val fs = FakeFileSystem()
        val dir = "/downloads".toPath()
        fs.createDirectories(dir)
        val dao = FakeVodDownloadDao()
        val fullData = "0123456789ABCDEFGHIJ".encodeToByteArray()

        var requestedRangeHeader: String? = null
        val mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            streamOpener = { _, _, headers, _ ->
                requestedRangeHeader = headers["Range"]
                val start = requestedRangeHeader?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                if (start > 0) {
                    val slice = fullData.copyOfRange(start, fullData.size)
                    HttpBufferedResponse(
                        source = Buffer().write(slice),
                        code = 206,
                        finalUrl = "https://cdn.example.com/movie.mp4",
                        contentLength = slice.size.toLong(),
                        contentRangeHeader = "bytes $start-${fullData.size - 1}/${fullData.size}",
                        etagHeader = "\"test-movie\"",
                    )
                } else {
                    HttpBufferedResponse(
                        source = Buffer().write(fullData),
                        code = 200,
                        finalUrl = "https://cdn.example.com/movie.mp4",
                        contentLength = fullData.size.toLong(),
                    )
                }
            },
        )

        val item = mgr.enqueue(
            downloadId = "dl-1",
            sourceId = "src-1",
            itemKind = "movie",
            itemId = "m-1",
            title = "Test Movie",
            streamRef = "https://cdn.example.com/movie.mp4",
        )
        // Seed partial .part file (first 10 bytes)
        val partPath = mgr.partPathFor(item.localPath.toPath())
        fs.write(partPath) { write(fullData, 0, 10) }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            mgr.checkpointPathFor(item.localPath.toPath()),
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"test-movie\"", totalBytes = 20L),
        )

        val req = ResolvedPlaybackRequest(url = "https://cdn.example.com/movie.mp4", userAgent = "Dialbird/3.3")
        val done = mgr.resume("dl-1", req)

        assertEquals("bytes=10-", requestedRangeHeader)
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
        assertEquals(20L, done.bytesDownloaded)
        assertFalse(fs.exists(partPath))
        val finalBytes = fs.read(item.localPath.toPath()) { readByteArray() }
        assertEquals(fullData.decodeToString(), finalBytes.decodeToString())

        // HTTP 200 (server ignores Range header) overwrites stale .part bytes from offset 0 cleanly
        val overwriteItem = mgr.enqueue(
            downloadId = "dl-200",
            sourceId = "src-1",
            itemKind = "movie",
            itemId = "m-200",
            title = "Overwrite Movie",
            streamRef = "https://cdn.example.com/overwrite.mp4",
        )
        val overwritePart = mgr.partPathFor(overwriteItem.localPath.toPath())
        fs.write(overwritePart) { writeUtf8("STALE-PART") }
        val overwriteMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            streamOpener = { _, _, headers, _ ->
                requestedRangeHeader = headers["Range"]
                HttpBufferedResponse(
                    source = Buffer().write(fullData),
                    code = 200,
                    finalUrl = "https://cdn.example.com/overwrite.mp4",
                    contentLength = fullData.size.toLong(),
                )
            },
        )
        val done200 = overwriteMgr.resume(
            "dl-200",
            ResolvedPlaybackRequest(url = "https://cdn.example.com/overwrite.mp4", userAgent = "Dialbird/3.3"),
        )
        assertEquals("bytes=10-", requestedRangeHeader)
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, done200.status)
        assertEquals(fullData.size.toLong(), done200.bytesDownloaded)
        assertFalse(fs.exists(overwritePart))
        assertEquals(
            fullData.decodeToString(),
            fs.read(done200.localPath.toPath()) { readByteArray() }.decodeToString(),
        )

        // Cancel deletes local partial file & marks CANCELLED
        val cancelItem = mgr.enqueue(
            downloadId = "dl-2",
            sourceId = "src-1",
            itemKind = "movie",
            itemId = "m-2",
            title = "Cancel Movie",
            streamRef = "https://cdn.example.com/movie2.mp4",
        )
        val cancelPart = mgr.partPathFor(cancelItem.localPath.toPath())
        fs.write(cancelPart) { writeUtf8("partial") }
        mgr.cancel("dl-2")
        assertEquals(VodDownloadEntity.STATUS_CANCELLED, dao.getById("dl-2")?.status)
        assertFalse(fs.exists(cancelPart))
        assertFalse(fs.exists(cancelItem.localPath.toPath()))
    }

    @Test
    fun vodMetadataEnricherZeroNetworkWhenUnconfiguredAndPersonMatches() = runTest {
        val cacheDao = FakeVodMetadataCacheDao()
        var networkCalls = 0
        var nowSec = 1_700_000_000L
        val secretStore = InMemorySecretStore()

        val enricher = VodMetadataEnricher(
            cacheDao = cacheDao,
            secretProvider = secretStore,
            nowEpochSec = { nowSec },
            rawExecutor = { spec ->
                networkCalls++
                if ("/search/movie" in spec.url) {
                    HttpRawResponse(
                        code = 200,
                        finalUrl = spec.url,
                        bodyBytes = ByteArray(0),
                        bodyText = """
                            {
                              "results": [{
                                "id": 550,
                                "title": "Sample Film",
                                "release_date": "2024-05-01",
                                "overview": "Great story",
                                "poster_path": "/poster.jpg",
                                "backdrop_path": "/backdrop.jpg",
                                "vote_average": 8.4,
                                "genre_ids": [28, 18]
                              }]
                            }
                        """.trimIndent(),
                    )
                } else {
                    HttpRawResponse(
                        code = 200,
                        finalUrl = spec.url,
                        bodyBytes = ByteArray(0),
                        bodyText = """
                            {
                              "cast": [{"name": "Alice Actor", "order": 0}, {"name": "Bob CoStar", "order": 1}],
                              "crew": [{"name": "Cara Director", "job": "Director"}]
                            }
                        """.trimIndent(),
                    )
                }
            },
        )

        // 1. No TMDB key configured -> strictly zero network calls
        assertNull(enricher.enrichOrGetCached(VodKind.MOVIE, "Sample Film", "2024"))
        assertEquals(0, networkCalls)

        // 2. Configure user TMDB Read Access Token -> searches + fetches credits + caches
        secretStore.setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "user-tmdb-read-token"))
        val entry = enricher.enrichOrGetCached(VodKind.MOVIE, "Sample Film (2024)", "2024")
        assertNotNull(entry)
        assertEquals(2, networkCalls)
        assertEquals(550, entry.tmdbId)
        assertTrue(VodMetadataEnricher.matchesPerson(entry, "alice"))
        assertTrue(VodMetadataEnricher.matchesPerson(entry, "Cara Director"))
        assertFalse(VodMetadataEnricher.matchesPerson(entry, "Nobody"))
        assertEquals(listOf("Action", "Drama"), VodMetadataEnricher.genreNames(entry))

        // 3. Within 30-day TTL -> served from cache with zero additional network calls
        nowSec += 10 * 86_400L
        val cached = enricher.enrichOrGetCached(VodKind.MOVIE, "Sample Film", "2024")
        assertNotNull(cached)
        assertEquals(2, networkCalls)
    }

    @Test
    fun webDavValidationAndDeterministicTimestampMergeWithTombstones() = runTest {
        val transport = WebDavSyncTransport()
        // Reject public cleartext HTTP WebDAV
        assertFailsWith<IllegalArgumentException> {
            transport.validateEndpoint(
                UserSyncConfig(
                    enabled = true,
                    backend = UserSyncBackend.WEBDAV,
                    webDavBaseUrl = "http://dav.example.com/remote.php/dav",
                    syncPassphrase = "strong-passphrase",
                ),
            )
        }
        // Allow private-LAN HTTP only when explicitly opted-in
        val lan = transport.validateEndpoint(
            UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "http://192.168.1.40:8080/dav",
                webDavAllowPrivateLanHttp = true,
                syncPassphrase = "strong-passphrase",
            ),
        )
        assertTrue(lan.allowPrivateLan)

        val local = UserSyncPayload(
            exportedAtEpochMs = 2000L,
            deviceId = "dev-local",
            profiles = listOf(SyncedProfile(id = "kids", name = "Kids Old", updatedAtEpochMs = 100L)),
            favorites = listOf(
                SyncedFavorite(profileId = "default", channelId = "ch-1", updatedAtEpochMs = 500L, deleted = false),
                SyncedFavorite(profileId = "default", channelId = "ch-2", updatedAtEpochMs = 900L, deleted = true),
            ),
            watchProgress = listOf(
                SyncedWatchProgress("default", "vod:1", "vod", "1", "Movie 1", null, 30_000L, 60_000L, updatedAtEpochMs = 400L),
            ),
            channelPrefs = listOf(SyncedChannelPref("ch-1", hidden = false, updatedAtEpochMs = 300L)),
            groupPrefs = listOf(SyncedGroupPref("Sports", hidden = false, sortOrder = 1, updatedAtEpochMs = 300L)),
        )
        val remote = UserSyncPayload(
            exportedAtEpochMs = 2500L,
            deviceId = "dev-remote",
            profiles = listOf(SyncedProfile(id = "kids", name = "Kids Renamed", isKidsProfile = true, updatedAtEpochMs = 200L)),
            favorites = listOf(
                SyncedFavorite(profileId = "default", channelId = "ch-1", updatedAtEpochMs = 800L, deleted = true),
                SyncedFavorite(profileId = "default", channelId = "ch-2", updatedAtEpochMs = 700L, deleted = false),
            ),
            watchProgress = listOf(
                SyncedWatchProgress("default", "vod:1", "vod", "1", "Movie 1", null, 45_000L, 60_000L, updatedAtEpochMs = 900L),
            ),
            channelPrefs = listOf(SyncedChannelPref("ch-1", hidden = true, updatedAtEpochMs = 250L)),
            groupPrefs = listOf(SyncedGroupPref("Sports", hidden = true, sortOrder = 2, updatedAtEpochMs = 600L)),
        )

        val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
        assertEquals("Kids Renamed", merged.profiles.single { it.id == "kids" }.name)
        assertTrue(merged.favorites.single { it.channelId == "ch-1" }.deleted) // remote 800 > local 500
        assertTrue(merged.favorites.single { it.channelId == "ch-2" }.deleted) // local 900 > remote 700
        assertEquals(45_000L, merged.watchProgress.single { it.itemKey == "vod:1" }.positionMs)
        assertFalse(merged.channelPrefs.single { it.channelId == "ch-1" }.hidden) // local 300 > remote 250
        assertTrue(merged.groupPrefs.single { it.groupKey == "Sports" }.hidden) // remote 600 > local 300
    }

    @Test
    fun unregisteredXtreamPathCredentialsAreRedacted() {
        assertEquals(
            "http://tv.example.com/***/***/42.ts: refused, https://tv.example.com:8080/movie/***/***/7.mkv and https://a.example.com/one/two/three",
            StreamUrlResolver.redactSecretsForLog(
                "http://tv.example.com/someone/hunter2/42.ts: refused, " +
                    "https://tv.example.com:8080/movie/someone/hunter2/7.mkv and https://a.example.com/one/two/three",
                SourceSecrets(),
            ),
        )
    }
}
