package com.dialbird.app

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.SyncedProfile
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.data.config.JellyfinConfig
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class V330CoreDataJvmTest {

    @Test
    fun desktopPlatformPathsResolveCrossOsLayoutsDeterministically() {
        val fakeHome = File("C:/Users/TestUser")
        val winPaths = DesktopPlatformPaths.detect(
            osOverride = DesktopOs.WINDOWS,
            homeDirOverride = fakeHome,
            envOverride = mapOf("LOCALAPPDATA" to "C:/Users/TestUser/AppData/Local"),
        )
        assertTrue(winPaths.rootDir.path.replace('\\', '/').endsWith("AppData/Local/Dialbird/LocalState/Dialbird"))
        assertEquals("secrets.dpapi.json", winPaths.secretsFile.name)

        val macPaths = DesktopPlatformPaths.detect(
            osOverride = DesktopOs.MACOS,
            homeDirOverride = fakeHome,
            envOverride = emptyMap(),
        )
        assertTrue(macPaths.rootDir.path.replace('\\', '/').endsWith("Library/Application Support/Dialbird"))
        assertEquals("secrets.vault.json", macPaths.secretsFile.name)

        val linuxPaths = DesktopPlatformPaths.detect(
            osOverride = DesktopOs.LINUX,
            homeDirOverride = fakeHome,
            envOverride = mapOf("XDG_DATA_HOME" to "/tmp/xdg-data"),
        )
        assertEquals("Dialbird", linuxPaths.rootDir.name)
        assertEquals("secrets.vault.json", linuxPaths.secretsFile.name)
    }

    @Test
    fun desktopCredentialStoreAesGcmVaultRoundtripAndTamperRejection() {
        val tempDir = Files.createTempDirectory("dialbird-desktop-vault-").toFile()
        try {
            val secretsFile = File(tempDir, "secrets.vault.json")
            val fixedKey = ByteArray(32) { (it * 7 + 3).toByte() }
            val keyProvider = object : DesktopCredentialStore.AesVaultKeyProvider {
                override fun getOrCreateKey(): ByteArray = fixedKey.copyOf()
            }
            val writer = DesktopCredentialStore(secretsFile, DesktopOs.LINUX, keyProvider)
            writer.setSecrets("src-1", SourceSecrets(xtreamUsername = "u1", xtreamPassword = "vault-password-123"))
            writer.setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-user-token-xyz"))
            writer.setUserSyncConfig(
                UserSyncConfig(
                    enabled = true,
                    backend = UserSyncBackend.WEBDAV,
                    webDavBaseUrl = "https://nas.example.com/dav",
                    webDavUsername = "davuser",
                    webDavPassword = "dav-secret-password",
                    syncPassphrase = "sync-passphrase-abc",
                ),
            )

            val raw = secretsFile.readText(Charsets.UTF_8)
            assertFalse(raw.contains("vault-password-123"))
            assertFalse(raw.contains("tmdb-user-token-xyz"))
            assertFalse(raw.contains("dav-secret-password"))
            assertFalse(raw.contains("sync-passphrase-abc"))

            val reader = DesktopCredentialStore(secretsFile, DesktopOs.LINUX, keyProvider)
            assertEquals("vault-password-123", reader.getSecrets("src-1").xtreamPassword)
            assertEquals("tmdb-user-token-xyz", reader.getTmdbConfig().apiReadAccessToken)
            assertEquals("dav-secret-password", reader.getUserSyncConfig().webDavPassword)

            // Flip a byte in ciphertext -> AES-256-GCM auth tag verification must fail closed!
            val marker = "\"ciphertextBase64\":\""
            val start = raw.indexOf(marker) + marker.length
            val end = raw.indexOf('"', start)
            val chars = raw.toCharArray()
            val flipIdx = (start + end) / 2
            chars[flipIdx] = if (chars[flipIdx] == 'A') 'B' else 'A'
            secretsFile.writeText(String(chars), Charsets.UTF_8)

            assertFailsWith<IllegalStateException> {
                DesktopCredentialStore(secretsFile, DesktopOs.LINUX, keyProvider).getTmdbConfig()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun databaseV9ProfileScopingAndMigration8To9WorkOnRealSqlite() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-mig-8-9-").toFile()
        try {
            val dbFile = File(tempDir, "dialbird.db")
            // Seed a v8 SQLite database manually with legacy rows
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.execSQL("CREATE TABLE IF NOT EXISTS `playlist_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `classificationMode` TEXT NOT NULL, `priority` INTEGER NOT NULL, `maxConnections` INTEGER NOT NULL, `includeUnmatchedGroups` INTEGER NOT NULL, `includeSportsReplayVod` INTEGER NOT NULL, `userAgent` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `lastSyncEpochSec` INTEGER NOT NULL, `lastSyncChannelCount` INTEGER NOT NULL, `lastSyncEpgCount` INTEGER NOT NULL, `lastSyncError` TEXT NOT NULL, `accountExpiryEpochSec` INTEGER, `playlistEtag` TEXT NOT NULL, `playlistLastModified` TEXT NOT NULL, `epgEtag` TEXT NOT NULL, `epgLastModified` TEXT NOT NULL, `serverTimezone` TEXT NOT NULL, `lastSyncReadCount` INTEGER NOT NULL DEFAULT -1, `providerConnectionLimit` INTEGER, `includedGroupsJson` TEXT, `manualExpiryEpochSec` INTEGER, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `channels` (`channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `tvgId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `tvgName` TEXT NOT NULL, `title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `visibility` TEXT NOT NULL, `channelNumber` INTEGER, `logoUrl` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `canonicalKey` TEXT NOT NULL, `secondaryNetworkKey` TEXT NOT NULL, `fpsTier` INTEGER NOT NULL, `heightPx` INTEGER NOT NULL, `hasCatchup` INTEGER NOT NULL, `catchupType` TEXT NOT NULL, `catchupDays` INTEGER NOT NULL, `catchupSource` TEXT NOT NULL, `streamUserAgent` TEXT NOT NULL, `streamReferer` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `paddedBlob` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_sourceId_visibility_bucket` ON `channels` (`sourceId`, `visibility`, `bucket`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_canonicalKey` ON `channels` (`canonicalKey`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_secondaryNetworkKey` ON `channels` (`secondaryNetworkKey`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_tvgIdLower` ON `channels` (`tvgIdLower`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_callSign` ON `channels` (`callSign`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_network` ON `channels` (`network`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_visibility_sortOrder` ON `channels` (`visibility`, `sortOrder`)")
                conn.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `channels_fts` USING FTS4(`title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `normBlob` TEXT NOT NULL, content=`channels`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `epg_programs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourceId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `startEpochSec` INTEGER NOT NULL, `endEpochSec` INTEGER NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, `isLive` INTEGER NOT NULL, `isNew` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `isSpecificMatchup` INTEGER NOT NULL)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId` ON `epg_programs` (`sourceId`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_endEpochSec_startEpochSec` ON `epg_programs` (`endEpochSec`, `startEpochSec`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_tvgIdLower_startEpochSec_endEpochSec` ON `epg_programs` (`tvgIdLower`, `startEpochSec`, `endEpochSec`)")
                conn.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `epg_programs_fts` USING FTS4(`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, tokenize=unicode61, content=`epg_programs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `sports_replays` (`replayId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `categoryName` TEXT NOT NULL, `title` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `containerExt` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, PRIMARY KEY(`replayId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_sports_replays_sourceId_addedEpochSec` ON `sports_replays` (`sourceId`, `addedEpochSec`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `group_prefs` (`groupKey` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`groupKey`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `favorite_channels` (`channelId` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `recent_channels` (`channelId` TEXT NOT NULL, `lastWatchedEpochSec` INTEGER NOT NULL, PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `channel_prefs` (`channelId` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `customEpgTvgId` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `preferredVideoDecoder` TEXT NOT NULL, `preferredAudioMode` TEXT NOT NULL, `audioOffsetMs` INTEGER NOT NULL, `customSortOrder` INTEGER NOT NULL, `customTitle` TEXT, `customGroup` TEXT, `backupChannelId` TEXT, PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `reminders` (`reminderId` TEXT NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `channelId` TEXT NOT NULL, `gameId` TEXT NOT NULL, `triggerEpochSec` INTEGER NOT NULL, `fired` INTEGER NOT NULL, PRIMARY KEY(`reminderId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_reminders_triggerEpochSec_fired` ON `reminders` (`triggerEpochSec`, `fired`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `my_teams` (`teamKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, `shortName` TEXT NOT NULL, `badgeCode` TEXT NOT NULL, `primaryColor` TEXT NOT NULL, `accentColor` TEXT NOT NULL, `aliasesJson` TEXT NOT NULL, `homeDmaCitiesJson` TEXT NOT NULL, `homeDmaCallSignsJson` TEXT NOT NULL, `rsnKeywordsJson` TEXT NOT NULL, `leaguesJson` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`teamKey`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `recordings` (`id` TEXT NOT NULL, `channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `channelTitle` TEXT NOT NULL, `groupKey` TEXT NOT NULL, `feedKey` TEXT NOT NULL, `title` TEXT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `detail` TEXT NOT NULL, `safDocumentUri` TEXT, `prePaddingMinutes` INTEGER NOT NULL DEFAULT 0, `postPaddingMinutes` INTEGER NOT NULL DEFAULT 0, `detailCode` TEXT, `smbRelativePath` TEXT, `adMarkersJson` TEXT, `failoverCount` INTEGER NOT NULL DEFAULT 0, `originDevice` TEXT, `smbTargetId` TEXT, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_recordings_channelId_startMs` ON `recordings` (`channelId`, `startMs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `playback_progress` (`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, `title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `partIndex` INTEGER NOT NULL DEFAULT 0, `partPositionMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`itemKey`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_updatedAtEpochMs` ON `playback_progress` (`updatedAtEpochMs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `multiview_presets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `layoutMode` TEXT NOT NULL, `channelIdsJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `extra_epg_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `epgUrl` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `etag` TEXT, `lastSyncEpochSec` INTEGER NOT NULL, `programCount` INTEGER NOT NULL, `lastError` TEXT, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `auto_dvr_rules` (`id` TEXT NOT NULL, `label` TEXT NOT NULL, `ruleType` TEXT NOT NULL, `matchQuery` TEXT NOT NULL, `channelId` TEXT, `prePaddingMinutes` INTEGER NOT NULL, `postPaddingMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                conn.execSQL("INSERT INTO `favorite_channels` VALUES ('ch-legacy', 100, 0)")
                conn.execSQL("INSERT INTO `recent_channels` VALUES ('ch-legacy', 200)")
                conn.execSQL("INSERT INTO `playback_progress` VALUES ('vod:v1', 'vod', 'v1', 'Legacy Movie', NULL, 5000, 10000, 300, 0, 0)")
                conn.execSQL("PRAGMA user_version = 8")
            }

            // Open with Room v10 -> runs MIGRATION_8_9 and MIGRATION_9_10 with Room schema validation
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertNotNull(db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID))
                assertEquals(listOf("ch-legacy"), db.favoriteDao().getAllIds())
                assertEquals(listOf("ch-legacy"), db.recentChannelDao().getRecents().map { it.channelId })
                assertEquals(5000L, db.playbackProgressDao().getByKey("vod:v1")?.positionMs)

                // Profile isolation test
                db.userProfileDao().upsert(UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true))
                db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-kids", addedEpochSec = 10L, profileId = "kids"))
                assertEquals(listOf("ch-legacy"), db.favoriteDao().getAllIds(UserProfileEntity.DEFAULT_ID))
                assertEquals(listOf("ch-kids"), db.favoriteDao().getAllIds("kids"))

                // New v9 DAOs CRUD
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "dl-1",
                        profileId = "kids",
                        sourceId = "src-1",
                        itemKind = "movie",
                        itemId = "m1",
                        title = "Cartoon",
                        streamRef = "https://cdn.example.com/c.mp4",
                        localPath = "/tmp/c.mp4",
                        status = VodDownloadEntity.STATUS_QUEUED,
                    ),
                )
                assertEquals("Cartoon", db.vodDownloadDao().getForProfile("kids").single().title)
                db.vodMetadataCacheDao().upsert(VodMetadataCacheEntity(cacheKey = "movie:cartoon:2024", title = "Cartoon", ratingVoteAvg = 7.5))
                assertEquals(7.5, db.vodMetadataCacheDao().getByKey("movie:cartoon:2024")?.ratingVoteAvg)
            } finally {
                db.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun inspectCatchupReadinessRedactsSecretsAndHandles405Fallback() = runTest {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.50"))
        }
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.method == "HEAD") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(405)
                        .message("Method Not Allowed")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .body("TS".toResponseBody("video/mp2t".toMediaType()))
                        .build()
                }
            }
            .build()
        val http = IptvHttpClient(okClient)

        val source = PlaylistSourceEntity(
            id = "src-cu",
            name = "CU",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://stream.example.com",
            xtreamUsername = "secretUser99",
            xtreamPassword = "superSecretPassword",
        )
        val ch = ChannelEntity(
            channelId = "ch-cu",
            sourceId = source.id,
            streamRef = "xtream:live:77.ts",
            title = "News",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 5,
        )
        val report = StreamUrlResolver.inspectCatchupReadiness(
            channel = ch,
            source = source,
            secrets = secrets,
            httpClient = http,
            nowEpochSec = 1_700_500_000L,
        )
        assertTrue(report.urlConstructed)
        assertTrue(report.probeAttempted)
        assertTrue(report.probeReachable)
        assertEquals(206, report.httpStatusCode)
        assertFalse(report.resolvedSampleUrlRedacted.contains("secretUser99"))
        assertFalse(report.resolvedSampleUrlRedacted.contains("superSecretPassword"))
    }

    @Test
    fun jellyfinFetchMediaSegmentsReturnsEmptyOn404And501() = runTest {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.60"))
        }
        var nextStatus = 404
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextStatus)
                    .message("Err")
                    .body("".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val jf = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            userId = "u1",
            accessToken = "tok1",
        )
        assertTrue(jf.fetchMediaSegments(cfg, "item-1").isEmpty())
        nextStatus = 501
        assertTrue(jf.fetchMediaSegments(cfg, "item-1").isEmpty())
    }

    @Test
    fun userSyncRepositoryWebDavEncryptedRoundtripAndMerge() = runTest {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val webDavStore = ConcurrentHashMap<String, String>()
            val transport = WebDavSyncTransport(
                rawExecutor = { spec ->
                    when (spec.method) {
                        "MKCOL" -> HttpRawResponse(201, spec.url, ByteArray(0), "")
                        "GET" -> {
                            val body = webDavStore[spec.url]
                            if (body == null) HttpRawResponse(404, spec.url, ByteArray(0), "")
                            else HttpRawResponse(200, spec.url, body.encodeToByteArray(), body, headers = mapOf("ETag" to listOf("\"fixture-version\"")))
                        }
                        "PUT" -> {
                            webDavStore[spec.url] = spec.rawBody?.decodeToString().orEmpty()
                            HttpRawResponse(204, spec.url, ByteArray(0), "")
                        }
                        else -> HttpRawResponse(405, spec.url, ByteArray(0), "")
                    }
                },
            )
            val syncCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/dialbird",
                webDavUsername = "u",
                webDavPassword = "p",
                syncPassphrase = "very-strong-user-passphrase",
            )
            val secrets = InMemorySecretStore().apply { setUserSyncConfig(syncCfg) }
            val prefs = InMemoryPreferencesStore()
            val repo = UserSyncRepository(
                db = db,
                prefs = prefs,
                secretProvider = secrets,
                webDavTransport = transport,
                nowMs = { 1_700_000_000_000L },
            )

            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-sync-1", addedEpochSec = 10L, sortOrder = 0))
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-sync-1", preferredEngine = "COMPATIBILITY", audioGainPercent = 150))

            assertTrue(webDavStore.isEmpty())
            val res1 = repo.syncNow(deviceId = "dev-a")
            assertTrue(res1 is UserSyncResult.Success)
            assertEquals("dev-a", res1.mergedPayload.deviceId)

            val storedEnvelope = webDavStore["https://dav.example.com/dialbird/${UserSyncRepository.DEFAULT_WEBDAV_SYNC_FILE}"]
            assertNotNull(storedEnvelope)
            assertTrue(ConfigBackupCodec.isEncryptedEnvelope(storedEnvelope))
            assertFalse(storedEnvelope.contains("ch-sync-1"))

            // Second device with empty DB syncs from WebDAV and hydrates everything
            val db2 = DialbirdDatabase.buildJvmInMemoryDatabase()
            try {
                val repo2 = UserSyncRepository(
                    db = db2,
                    prefs = InMemoryPreferencesStore(),
                    secretProvider = secrets,
                    webDavTransport = transport,
                    nowMs = { 1_700_000_005_000L },
                )
                val res2 = repo2.syncNow(deviceId = "dev-b")
                assertTrue(res2 is UserSyncResult.Success)
                assertEquals(listOf("ch-sync-1"), res2.mergedPayload.favorites.map { it.channelId })
                assertEquals(listOf("ch-sync-1"), db2.favoriteDao().getAllIds())
                val cp2 = db2.channelPrefDao().getById("ch-sync-1")
                assertEquals("COMPATIBILITY", cp2?.preferredEngine)
                assertEquals(150, cp2?.audioGainPercent)
            } finally {
                db2.close()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun simpleInlineNamePlaylistParsesValidEntriesAndRejectsNonPlaylists() {
        val secrets = SourceSecrets(streamStorageKey = StreamFieldCipher.newKey())
        val redactionCtx = StreamUrlResolver.buildRedactionContext("src-simple", secrets)
        val simplePayload = "\uFEFF" + """
            https://cdn.example.com/live/101.m3u8 #Name: News Live HD

            https://cdn.example.com/live/102.ts|User-Agent=DialbirdPlayer/3.3 #Name: Sports Main (60fps)
            https://cdn.example.com/live/103.ts
            # Just a comment line
            https://cdn.example.com/movie/film.mp4 #Name: VOD Movie Ignored For Live
        """.trimIndent()

        val result = M3uStreamParser.parse(simplePayload, redactionCtx)
        val cipher = StreamFieldCipher(secrets.streamStorageKey)
        assertEquals(2, result.candidates.size)
        assertEquals("News Live HD", result.candidates[0].title)
        val sealed0 = cipher.seal(result.candidates[0].streamRef)
        assertTrue(sealed0.startsWith(StreamFieldCipher.PREFIX))
        assertEquals("https://cdn.example.com/live/101.m3u8", StreamFieldCipher.open(sealed0, secrets))
        assertEquals("https://cdn.example.com/live/101.m3u8", StreamUrlResolver.resolveStreamRef(sealed0, secrets, useBackupDns = false))
        assertFailsWith<okio.IOException> { StreamUrlResolver.resolveStreamRef(result.candidates[0].streamRef, secrets, useBackupDns = false) }

        assertEquals("Sports Main (60fps)", result.candidates[1].title)
        assertEquals("DialbirdPlayer/3.3", result.candidates[1].streamUserAgent)
        val sealed1 = cipher.seal(result.candidates[1].streamRef)
        assertEquals("https://cdn.example.com/live/102.ts", StreamUrlResolver.resolveStreamRef(sealed1, secrets, useBackupDns = false))

        val htmlPayload = "<!DOCTYPE html><html><body><h1>403 Forbidden</h1></body></html>"
        val jsonPayload = """{"error":"unauthorized","status":401}"""
        val orphanUrlPayload = "https://cdn.example.com/live/no_title.ts"
        val htmlStats = M3uStreamParser.parseStreaming(htmlPayload, redactionCtx) { }
        val jsonStats = M3uStreamParser.parseStreaming(jsonPayload, redactionCtx) { }
        val orphanStats = M3uStreamParser.parseStreaming(orphanUrlPayload, redactionCtx) { }
        assertEquals(0, htmlStats.parsedCount)
        assertFalse(htmlStats.validHeader)
        assertEquals(0, jsonStats.parsedCount)
        assertFalse(jsonStats.validHeader)
        assertEquals(0, orphanStats.parsedCount)
        assertFalse(orphanStats.validHeader)
    }

    @Test
    fun userSyncPreservesPlexHomeUuidAndInFlightFavoriteChanges() = runTest {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val db2 = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val webDavStore = ConcurrentHashMap<String, String>()
            var injectInFlightFavorite = false
            val transport = WebDavSyncTransport(
                rawExecutor = { spec ->
                    when (spec.method) {
                        "MKCOL" -> HttpRawResponse(201, spec.url, ByteArray(0), "")
                        "GET" -> {
                            if (injectInFlightFavorite) {
                                injectInFlightFavorite = false
                                db.favoriteDao().upsert(
                                    FavoriteChannelEntity(
                                        channelId = "ch-inflight",
                                        addedEpochSec = 99L,
                                        sortOrder = 1,
                                        profileId = UserProfileEntity.DEFAULT_ID,
                                    ),
                                )
                            }
                            val body = webDavStore[spec.url]
                            if (body == null) HttpRawResponse(404, spec.url, ByteArray(0), "")
                            else HttpRawResponse(200, spec.url, body.encodeToByteArray(), body, headers = mapOf("ETag" to listOf("\"fixture-version\"")))
                        }
                        "PUT" -> {
                            webDavStore[spec.url] = spec.rawBody?.decodeToString().orEmpty()
                            HttpRawResponse(204, spec.url, ByteArray(0), "")
                        }
                        else -> HttpRawResponse(405, spec.url, ByteArray(0), "")
                    }
                },
            )
            val syncCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/dialbird",
                webDavUsername = "u",
                webDavPassword = "p",
                syncPassphrase = "very-strong-user-passphrase",
            )
            val secrets = InMemorySecretStore().apply { setUserSyncConfig(syncCfg) }
            val repo1 = UserSyncRepository(
                db = db,
                prefs = InMemoryPreferencesStore(),
                secretProvider = secrets,
                webDavTransport = transport,
                nowMs = { 1_700_000_000_000L },
            )

            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Default",
                    plexHomeUserUuid = "u-owner-1",
                ),
            )
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = "prof-kids",
                    name = "Kids",
                    isKidsProfile = true,
                    plexHomeUserUuid = "u-kids-2",
                ),
            )
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-initial", addedEpochSec = 10L, sortOrder = 0))

            injectInFlightFavorite = true
            val res1 = repo1.syncNow(deviceId = "dev-a")
            assertTrue(res1 is UserSyncResult.Success)
            // Favorite added while GET was in flight MUST survive applyMergedPayload!
            val favsAfterSync = db.favoriteDao().getAllIds(UserProfileEntity.DEFAULT_ID)
            assertTrue("ch-initial" in favsAfterSync)
            assertTrue("ch-inflight" in favsAfterSync)

            // Sync to second device and verify plexHomeUserUuid is preserved
            val repo2 = UserSyncRepository(
                db = db2,
                prefs = InMemoryPreferencesStore(),
                secretProvider = secrets,
                webDavTransport = transport,
                nowMs = { 1_700_000_010_000L },
            )
            val res2 = repo2.syncNow(deviceId = "dev-b")
            assertTrue(res2 is UserSyncResult.Success)
            assertEquals("u-owner-1", db2.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)?.plexHomeUserUuid)
            assertEquals("u-kids-2", db2.userProfileDao().getById("prof-kids")?.plexHomeUserUuid)

            // Applying a legacy payload with null plexHomeUserUuid preserves existing plexHomeUserUuid!
            repo2.applyMergedPayload(
                UserSyncPayload(
                    profiles = listOf(
                        SyncedProfile(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = null),
                        SyncedProfile(id = "prof-kids", name = "Kids", isKidsProfile = true, plexHomeUserUuid = null),
                    ),
                ),
            )
            assertEquals("u-owner-1", db2.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)?.plexHomeUserUuid)
            assertEquals("u-kids-2", db2.userProfileDao().getById("prof-kids")?.plexHomeUserUuid)
        } finally {
            db.close()
            db2.close()
        }
    }

    @Test
    fun remapChannelIdsLockedRemapsMoreThan1000RecentsAcrossProfiles() = runTest {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val syncRepo = SyncRepository(db = db, secretProvider = InMemorySecretStore())
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.userProfileDao().upsert(UserProfileEntity(id = "prof-2", name = "Living Room"))

            val oldToNew = LinkedHashMap<String, String>(1_250)
            val recents = ArrayList<RecentChannelEntity>(1_250)
            for (i in 0 until 1_250) {
                val oldId = "old_ch_$i"
                val newId = "new_ch_$i"
                oldToNew[oldId] = newId
                val profileId = if (i % 2 == 0) UserProfileEntity.DEFAULT_ID else "prof-2"
                recents.add(
                    RecentChannelEntity(
                        channelId = oldId,
                        lastWatchedEpochSec = 10_000L + i,
                        profileId = profileId,
                    ),
                )
            }
            db.recentChannelDao().upsertAll(recents)

            syncRepo.remapChannelIdsLocked(oldToNew)

            val defaultRecents = db.recentChannelDao().getRecents(limit = 2_000, profileId = UserProfileEntity.DEFAULT_ID)
            val prof2Recents = db.recentChannelDao().getRecents(limit = 2_000, profileId = "prof-2")
            assertEquals(625, defaultRecents.size)
            assertEquals(625, prof2Recents.size)
            assertTrue(defaultRecents.all { it.channelId.startsWith("new_ch_") })
            assertTrue(prof2Recents.all { it.channelId.startsWith("new_ch_") })
            assertEquals(0, db.recentChannelDao().getByChannelIdsAllProfiles(listOf("old_ch_0", "old_ch_1249")).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun dialbirdDatabaseIntegrityQuickCheckPassesOnHealthyDb() = runTest {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val res = db.runIntegrityQuickCheck()
            assertTrue(res.ok)
            assertEquals(listOf("ok"), res.messages)
        } finally {
            db.close()
        }
    }
}
