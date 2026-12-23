package com.dialbird.app

import androidx.room.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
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
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PureJsonReader
import com.dialbird.app.data.ingest.PureJsonToken
import com.dialbird.app.data.ingest.PureXmltvPullParser
import com.dialbird.app.data.ingest.PureXzSource
import com.dialbird.app.data.ingest.StreamingXmlCharReader
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XmlDecodedEncoding
import com.dialbird.app.data.ingest.XmltvPullCallbacks
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.ingest.platformResolveSingleByteCharsetTable
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZ
import org.tukaani.xz.XZOutputStream

class V340RemediationCoreDataTest {

    @Test
    fun streamCredentialsFollowConfiguredOriginsAndLiteralCdnGrantsSurviveEncryptedStorage() {
        val secrets = SourceSecrets(
            playlistUrl = "https://playlist.example/list?token=playlist-grant",
            epgUrl = "https://guide.example/epg?token=guide-grant",
            xtreamBackupBaseUrl = "https://backup.example:8443",
            xtreamUsername = "sample-user",
            xtreamPassword = "sample-pass",
            streamStorageKey = StreamFieldCipher.newKey(),
        )
        val ctx = StreamUrlResolver.buildRedactionContext("fixture", secrets)
        val cipher = StreamFieldCipher(secrets.streamStorageKey)
        fun play(url: String): String {
            val reference = StreamUrlResolver.tokenizeUrlForStorage(url, ctx)
            return StreamUrlResolver.resolveStreamRef(cipher.seal(reference), secrets, useBackupDns = false)
        }

        val token = StreamUrlResolver.PLACEHOLDER_TOKEN
        assertEquals("https://playlist.example:443/live?token=playlist-grant", play("https://playlist.example:443/live?token=$token"))
        assertEquals("https://guide.example/epg?token=guide-grant", play("https://guide.example/epg?token=$token"))
        assertEquals("https://backup.example:8443/live/sample-user/sample-pass/7.ts", play("https://backup.example:8443/live/{XU}/{XP}/7.ts"))
        for (origin in listOf("https://other.example", "https://playlist.example:444", "http://playlist.example")) {
            val reference = "$origin/live/{XU}/{XP}/7.ts?token=$token"
            assertEquals(reference, play(reference))
        }
        val foreignBasic = "https://{BASIC_AUTH}@other.example/live.ts"
        assertEquals(foreignBasic, play(foreignBasic))
        val epgOnly = secrets.copy(playlistUrl = "https://playlist.example/list")
        val playlistRef = "https://playlist.example/live?token=$token"
        assertEquals(playlistRef, StreamUrlResolver.resolveStreamRef(cipher.seal(playlistRef), epgOnly, false))
        // P1-07: Unsealed plaintext streamRef with a non-blank streamStorageKey fails closed.
        assertFailsWith<okio.IOException> { StreamUrlResolver.resolveStreamRef(playlistRef, epgOnly, false) }
        val signedCdnUrl = "https://cdn.example/live/sample-user/sample-pass/7.ts?token=playlist-grant"
        assertEquals(signedCdnUrl, play(signedCdnUrl))
    }

    @Test
    fun syncPreservesUnsupportedRemoteDocumentsAndStillUpgradesLegacyPayloads() = runTest {
        val directory = Files.createTempDirectory("dialbird-sync-version-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(directory.resolve("db"))
        val config = UserSyncConfig(
            enabled = true,
            backend = UserSyncBackend.WEBDAV,
            webDavBaseUrl = "https://dav.example/sync",
            syncPassphrase = "test-sync-passphrase",
        )
        var envelope = ""
        var puts = 0
        var missingOnNextGet = false
        var advertiseEtag = true
        val writeConditions = mutableListOf<Pair<String?, String?>>()
        val transport = WebDavSyncTransport(rawExecutor = { request ->
            when (request.method) {
                "GET" -> if (missingOnNextGet) {
                    missingOnNextGet = false
                    HttpRawResponse(404, request.url, ByteArray(0), "")
                } else {
                    val headers = if (advertiseEtag) mapOf("ETag" to listOf("\"stored\"")) else emptyMap()
                    HttpRawResponse(200, request.url, envelope.encodeToByteArray(), envelope, headers = headers)
                }
                "PUT" -> {
                    val create = request.headers["If-None-Match"]
                    writeConditions += create to request.headers["If-Match"]
                    if (create == "*" && envelope.isNotEmpty()) {
                        HttpRawResponse(412, request.url, ByteArray(0), "")
                    } else {
                        puts++
                        envelope = request.rawBody!!.decodeToString()
                        HttpRawResponse(200, request.url, ByteArray(0), "")
                    }
                }
                else -> error("Unexpected method ${request.method}")
            }
        })
        try {
            val store = InMemorySecretStore().apply { setUserSyncConfig(config) }
            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), store, webDavTransport = transport)
            val legacy = """{"app":"Dialbird","schemaVersion":1,"deviceId":"legacy","exportedAtEpochMs":1000}"""
            val future = """{"app":"Dialbird","schemaVersion":4,"deviceId":"future","exportedAtEpochMs":2000,"newField":"retain"}"""
            for (document in listOf(future, legacy.replace("Dialbird", "OtherApp"), """{"app":"Dialbird","schemaVersion":1}""", "")) {
                envelope = if (document.isEmpty()) "" else ConfigBackupCodec.encryptBackupJson(document, config.syncPassphrase)
                val original = envelope
                assertTrue(repo.syncNow(deviceId = "local") is UserSyncResult.Failed)
                assertEquals(0, puts)
                assertEquals(original, envelope)
            }
            // A newer device creates the remote between our 404 and our first PUT.
            envelope = ConfigBackupCodec.encryptBackupJson(future, config.syncPassphrase)
            val concurrentEnvelope = envelope
            missingOnNextGet = true
            assertTrue(repo.syncNow(deviceId = "local") is UserSyncResult.Failed)
            assertEquals(listOf<Pair<String?, String?>>("*" to null), writeConditions)
            assertEquals(0, puts)
            assertEquals(concurrentEnvelope, envelope)

            // A present document on a server without ETags is an update, even with no validator.
            advertiseEtag = false
            envelope = ConfigBackupCodec.encryptBackupJson(legacy, config.syncPassphrase)
            assertTrue(repo.syncNow(deviceId = "local") is UserSyncResult.Success)
            assertEquals(1, puts)
            assertEquals(null to null, writeConditions.last())
            val upgraded = ConfigBackupCodec.decryptBackupJson(envelope, config.syncPassphrase)
            assertTrue(""""schemaVersion":3""" in upgraded)
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }

    @AfterTest
    fun resetStaticResolvers() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.clearProgrammeCatchupIds()
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when {
            hostname.startsWith("192-168-0-50.") || hostname == "192.168.0.50" || hostname == "192.168.1.50" ->
                listOf(InetAddress.getByName("192.168.0.50"))
            else -> listOf(InetAddress.getByName("203.0.113.20"))
        }
    }

    // -------------------------------------------------------------------------
    // 1. Room MIGRATION_9_10 non-destructive schema & PRAGMA / FTS verification
    // -------------------------------------------------------------------------
    @Test
    fun roomMigration9To10PreservesDataAndAppliesPragmasAndScopedFtsTriggers() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-mig910-").toFile()
        val dbFile = tempDir.resolve("dialbird-v9.db")
        val driver = BundledSQLiteDriver()
        val rawConn = driver.open(dbFile.absolutePath)
        try {
            // Exact v9 schema from schemas/com.dialbird.app.data.db.DialbirdDatabase/9.json
            val v9Statements = listOf(
                "CREATE TABLE IF NOT EXISTS `playlist_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `classificationMode` TEXT NOT NULL, `priority` INTEGER NOT NULL, `maxConnections` INTEGER NOT NULL, `includeUnmatchedGroups` INTEGER NOT NULL, `includeSportsReplayVod` INTEGER NOT NULL, `userAgent` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `lastSyncEpochSec` INTEGER NOT NULL, `lastSyncChannelCount` INTEGER NOT NULL, `lastSyncEpgCount` INTEGER NOT NULL, `lastSyncError` TEXT NOT NULL, `accountExpiryEpochSec` INTEGER, `playlistEtag` TEXT NOT NULL, `playlistLastModified` TEXT NOT NULL, `epgEtag` TEXT NOT NULL, `epgLastModified` TEXT NOT NULL, `serverTimezone` TEXT NOT NULL, `lastSyncReadCount` INTEGER NOT NULL DEFAULT -1, `providerConnectionLimit` INTEGER, `includedGroupsJson` TEXT, `manualExpiryEpochSec` INTEGER, PRIMARY KEY(`id`))",
                "CREATE TABLE IF NOT EXISTS `channels` (`channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `tvgId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `tvgName` TEXT NOT NULL, `title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `visibility` TEXT NOT NULL, `channelNumber` INTEGER, `logoUrl` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `canonicalKey` TEXT NOT NULL, `secondaryNetworkKey` TEXT NOT NULL, `fpsTier` INTEGER NOT NULL, `heightPx` INTEGER NOT NULL, `hasCatchup` INTEGER NOT NULL, `catchupType` TEXT NOT NULL, `catchupDays` INTEGER NOT NULL, `catchupSource` TEXT NOT NULL, `streamUserAgent` TEXT NOT NULL, `streamReferer` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `paddedBlob` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `drmScheme` TEXT NOT NULL DEFAULT '', `drmLicenseRef` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`channelId`))",
                "CREATE INDEX IF NOT EXISTS `index_channels_sourceId_visibility_bucket` ON `channels` (`sourceId`, `visibility`, `bucket`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_canonicalKey` ON `channels` (`canonicalKey`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_secondaryNetworkKey` ON `channels` (`secondaryNetworkKey`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_tvgIdLower` ON `channels` (`tvgIdLower`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_callSign` ON `channels` (`callSign`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_network` ON `channels` (`network`)",
                "CREATE INDEX IF NOT EXISTS `index_channels_visibility_sortOrder` ON `channels` (`visibility`, `sortOrder`)",
                "CREATE VIRTUAL TABLE IF NOT EXISTS `channels_fts` USING FTS4(`title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `normBlob` TEXT NOT NULL, content=`channels`)",
                "CREATE TABLE IF NOT EXISTS `epg_programs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourceId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `startEpochSec` INTEGER NOT NULL, `endEpochSec` INTEGER NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, `isLive` INTEGER NOT NULL, `isNew` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `isSpecificMatchup` INTEGER NOT NULL)",
                "CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId` ON `epg_programs` (`sourceId`)",
                "CREATE INDEX IF NOT EXISTS `index_epg_programs_endEpochSec_startEpochSec` ON `epg_programs` (`endEpochSec`, `startEpochSec`)",
                "CREATE INDEX IF NOT EXISTS `index_epg_programs_tvgIdLower_startEpochSec_endEpochSec` ON `epg_programs` (`tvgIdLower`, `startEpochSec`, `endEpochSec`)",
                "CREATE VIRTUAL TABLE IF NOT EXISTS `epg_programs_fts` USING FTS4(`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, tokenize=unicode61, content=`epg_programs`)",
                "CREATE TABLE IF NOT EXISTS `sports_replays` (`replayId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `categoryName` TEXT NOT NULL, `title` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `containerExt` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, PRIMARY KEY(`replayId`))",
                "CREATE INDEX IF NOT EXISTS `index_sports_replays_sourceId_addedEpochSec` ON `sports_replays` (`sourceId`, `addedEpochSec`)",
                "CREATE TABLE IF NOT EXISTS `group_prefs` (`groupKey` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`groupKey`))",
                "CREATE TABLE IF NOT EXISTS `favorite_channels` (`channelId` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))",
                "CREATE TABLE IF NOT EXISTS `recent_channels` (`channelId` TEXT NOT NULL, `lastWatchedEpochSec` INTEGER NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))",
                "CREATE TABLE IF NOT EXISTS `channel_prefs` (`channelId` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `customEpgTvgId` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `preferredVideoDecoder` TEXT NOT NULL, `preferredAudioMode` TEXT NOT NULL, `audioOffsetMs` INTEGER NOT NULL, `customSortOrder` INTEGER NOT NULL, `customTitle` TEXT, `customGroup` TEXT, `backupChannelId` TEXT, `preferredEngine` TEXT NOT NULL DEFAULT 'AUTO', `audioGainPercent` INTEGER NOT NULL DEFAULT 100, PRIMARY KEY(`channelId`))",
                "CREATE TABLE IF NOT EXISTS `reminders` (`reminderId` TEXT NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `channelId` TEXT NOT NULL, `gameId` TEXT NOT NULL, `triggerEpochSec` INTEGER NOT NULL, `fired` INTEGER NOT NULL, PRIMARY KEY(`reminderId`))",
                "CREATE INDEX IF NOT EXISTS `index_reminders_triggerEpochSec_fired` ON `reminders` (`triggerEpochSec`, `fired`)",
                "CREATE TABLE IF NOT EXISTS `my_teams` (`teamKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, `shortName` TEXT NOT NULL, `badgeCode` TEXT NOT NULL, `primaryColor` TEXT NOT NULL, `accentColor` TEXT NOT NULL, `aliasesJson` TEXT NOT NULL, `homeDmaCitiesJson` TEXT NOT NULL, `homeDmaCallSignsJson` TEXT NOT NULL, `rsnKeywordsJson` TEXT NOT NULL, `leaguesJson` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`teamKey`))",
                "CREATE TABLE IF NOT EXISTS `recordings` (`id` TEXT NOT NULL, `channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `channelTitle` TEXT NOT NULL, `groupKey` TEXT NOT NULL, `feedKey` TEXT NOT NULL, `title` TEXT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `detail` TEXT NOT NULL, `safDocumentUri` TEXT, `prePaddingMinutes` INTEGER NOT NULL DEFAULT 0, `postPaddingMinutes` INTEGER NOT NULL DEFAULT 0, `detailCode` TEXT, `smbRelativePath` TEXT, `adMarkersJson` TEXT, `failoverCount` INTEGER NOT NULL DEFAULT 0, `originDevice` TEXT, `smbTargetId` TEXT, PRIMARY KEY(`id`))",
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_recordings_channelId_startMs` ON `recordings` (`channelId`, `startMs`)",
                "CREATE TABLE IF NOT EXISTS `playback_progress` (`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, `title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `partIndex` INTEGER NOT NULL DEFAULT 0, `partPositionMs` INTEGER NOT NULL DEFAULT 0, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `itemKey`))",
                "CREATE INDEX IF NOT EXISTS `index_playback_progress_profileId_updatedAtEpochMs` ON `playback_progress` (`profileId`, `updatedAtEpochMs`)",
                "CREATE TABLE IF NOT EXISTS `multiview_presets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `layoutMode` TEXT NOT NULL, `channelIdsJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                "CREATE TABLE IF NOT EXISTS `extra_epg_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `epgUrl` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `etag` TEXT, `lastSyncEpochSec` INTEGER NOT NULL, `programCount` INTEGER NOT NULL, `lastError` TEXT, PRIMARY KEY(`id`))",
                "CREATE TABLE IF NOT EXISTS `auto_dvr_rules` (`id` TEXT NOT NULL, `label` TEXT NOT NULL, `ruleType` TEXT NOT NULL, `matchQuery` TEXT NOT NULL, `channelId` TEXT, `prePaddingMinutes` INTEGER NOT NULL, `postPaddingMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                "CREATE TABLE IF NOT EXISTS `user_profiles` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `avatarColor` TEXT NOT NULL DEFAULT '#38BDF8', `isKidsProfile` INTEGER NOT NULL DEFAULT 0, `pinHash` TEXT NOT NULL DEFAULT '', `allowedGroupsJson` TEXT, `countryFilterJson` TEXT, `createdAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
                "CREATE TABLE IF NOT EXISTS `vod_downloads` (`downloadId` TEXT NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', `sourceId` TEXT NOT NULL, `itemKind` TEXT NOT NULL, `itemId` TEXT NOT NULL, `seriesId` TEXT, `seasonNumber` INTEGER NOT NULL, `episodeNumber` INTEGER NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `posterUrl` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `localPath` TEXT NOT NULL, `bytesDownloaded` INTEGER NOT NULL DEFAULT 0, `totalBytes` INTEGER NOT NULL DEFAULT -1, `status` TEXT NOT NULL, `errorDetail` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`downloadId`))",
                "CREATE INDEX IF NOT EXISTS `index_vod_downloads_profileId_updatedAtEpochMs` ON `vod_downloads` (`profileId`, `updatedAtEpochMs`)",
                "CREATE TABLE IF NOT EXISTS `vod_metadata_cache` (`cacheKey` TEXT NOT NULL, `tmdbId` INTEGER, `imdbId` TEXT, `title` TEXT NOT NULL, `year` TEXT NOT NULL, `overview` TEXT NOT NULL, `posterUrl` TEXT NOT NULL, `backdropUrl` TEXT NOT NULL, `ratingVoteAvg` REAL NOT NULL, `castJson` TEXT NOT NULL, `directorsJson` TEXT NOT NULL, `genresJson` TEXT NOT NULL, `fetchedAtEpochSec` INTEGER NOT NULL, PRIMARY KEY(`cacheKey`))",
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '25717fbac680fdae860ac03a6920f906')",
            )
            v9Statements.forEach { rawConn.execSQL(it) }
            rawConn.execSQL("INSERT INTO `user_profiles` (`id`, `name`, `avatarColor`, `isKidsProfile`, `pinHash`, `createdAtEpochMs`) VALUES ('prof_v9', 'V9 User', '#F59E0B', 0, '', 12345)")
            rawConn.execSQL("INSERT INTO `vod_downloads` (`downloadId`, `profileId`, `sourceId`, `itemKind`, `itemId`, `seasonNumber`, `episodeNumber`, `title`, `subtitle`, `posterUrl`, `streamRef`, `localPath`, `bytesDownloaded`, `totalBytes`, `status`, `errorDetail`, `updatedAtEpochMs`) VALUES ('dl_v9', 'prof_v9', 'plex', 'plex_movie', '999', 0, 0, 'Pre-Migration Movie', 'Movies', '', 'https://example.invalid/m.mp4', '/tmp/m.mp4', 100, 100, 'COMPLETED', '', 9999)")
            rawConn.execSQL(
                "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, " +
                    "description, category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup) " +
                    "VALUES ('old-guide','station',123,456,'Kept legacy show','','','',0,0,'','',0)"
            )
            rawConn.execSQL("PRAGMA user_version = 9")
        } finally {
            rawConn.close()
        }

        // Open via the current Room builder to exercise the entire migration chain.
        val db = DialbirdDatabase.buildJvmDatabase(dbFile, cacheSizeKb = -4_000)
        try {
            val migratedProfile = db.userProfileDao().getById("prof_v9")
            assertNotNull(migratedProfile)
            assertEquals("V9 User", migratedProfile.name)
            assertNull(migratedProfile.plexHomeUserUuid)

            val migratedDl = db.vodDownloadDao().getById("dl_v9")
            assertNotNull(migratedDl)
            assertEquals("Pre-Migration Movie", migratedDl.title)
            assertEquals(PlexDownloadMode.ORIGINAL.name, migratedDl.downloadMode)
            assertEquals("[]", migratedDl.subtitleSidecarsJson)
            assertEquals("[]", migratedDl.markersJson)
            assertEquals("", migratedDl.plexServerMachineId)
            assertEquals("", migratedDl.plexUserUuid)

            // Verify v10 tables & PRAGMAs work
            var userVersion = 0
            var journalMode = ""
            var cacheSize = 0
            var busyTimeout = 0
            db.useReaderConnection { conn ->
                conn.usePrepared("PRAGMA user_version") { stmt -> if (stmt.step()) userVersion = stmt.getInt(0) }
                conn.usePrepared("PRAGMA journal_mode") { stmt -> if (stmt.step()) journalMode = stmt.getText(0).lowercase() }
                conn.usePrepared("PRAGMA cache_size") { stmt -> if (stmt.step()) cacheSize = stmt.getInt(0) }
                conn.usePrepared("PRAGMA busy_timeout") { stmt -> if (stmt.step()) busyTimeout = stmt.getInt(0) }
                conn.usePrepared("SELECT title, feedKey FROM epg_programs WHERE sourceId = 'old-guide'") { stmt ->
                    assertTrue(stmt.step())
                    assertEquals("Kept legacy show", stmt.getText(0))
                    assertEquals(0L, stmt.getLong(1))
                }
            }
            assertEquals(17, userVersion) // 9 -> ... -> 16 -> 17 (recording guide rating; v16: XMLTV metadata, backup chain, artwork paths, auto-DVR, drop P136 index)
            assertEquals("wal", journalMode)
            assertEquals(-4_000, cacheSize)
            assertEquals(10_000, busyTimeout)

            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof_v9",
                    plexUserUuid = "u1",
                    serverMachineId = "m1",
                    ratingKey = "rk1",
                    positionMs = 1_000L,
                    durationMs = 2_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 5_000L,
                ),
            )
            assertEquals(1, db.plexOfflineProgressOutboxDao().getPending().size)

            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "prof_v9",
                    serverMachineId = "m1",
                    seriesRatingKey = "show1",
                ),
            )
            assertEquals(1, db.plexDownloadRuleDao().getForProfile("prof_v9").size)

            // Verify shared PRAGMA + scoped FTS trigger helper (used by both Android moveToFirst() and JVM)
            val executedPragmas = ArrayList<String>()
            val executedDdl = ArrayList<String>()
            DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggersImpl(
                cacheSizeKb = -6_000,
                runPragma = { sql -> executedPragmas.add(sql) },
                hasTable = { true },
                hasScopedUpdateTrigger = { false },
                runInTx = { block -> block { sql -> executedDdl.add(sql) } },
            )
            assertTrue("PRAGMA synchronous = NORMAL" in executedPragmas)
            assertTrue("PRAGMA temp_store = MEMORY" in executedPragmas)
            assertTrue("PRAGMA busy_timeout = 5000" in executedPragmas)
            assertTrue("PRAGMA cache_size = -6000" in executedPragmas)
            assertTrue(executedDdl.any { "room_fts_content_sync_channels_fts_BEFORE_UPDATE" in it && "UPDATE OF" in it })
            assertTrue(executedDdl.any { "room_fts_content_sync_epg_programs_fts_AFTER_UPDATE" in it && "UPDATE OF" in it })
            // P3-16: Verify the real live SQLite database has scoped UPDATE OF FTS triggers in sqlite_master.
            val liveTriggerSqls = ArrayList<String>()
            db.useReaderConnection { conn ->
                conn.usePrepared(
                    "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'room_fts_content_sync_%UPDATE%'",
                ) { stmt ->
                    while (stmt.step()) {
                        liveTriggerSqls.add(stmt.getText(0))
                    }
                }
            }
            assertTrue(liveTriggerSqls.any { "channels_fts" in it && "UPDATE OF" in it }, "Missing scoped channels_fts trigger: $liveTriggerSqls")
            assertTrue(liveTriggerSqls.any { "epg_programs_fts" in it && "UPDATE OF" in it }, "Missing scoped epg_programs_fts trigger: $liveTriggerSqls")
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. SyncRepository: catchup-id staging strip, >1000 ID chunking, staging cleanup
    // -------------------------------------------------------------------------
    @Test
    fun syncRepositoryStripsStagingSuffixFromCatchupIdChunksOver1000IdsAndCleansStagingOnCancel() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-sync-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            // A) {catchup-id} staging key strip across __staging_feed and __staging
            val nowSec = Clock.System.now().epochSeconds
            val startStr = "20261205000000 +0000"
            val stopStr = "20261205010000 +0000"
            val xmltvBody = """
                <?xml version="1.0" encoding="UTF-8"?>
                <tv>
                  <channel id="espn.us"><display-name>ESPN</display-name></channel>
                  <programme channel="espn.us" start="$startStr" stop="$stopStr" catchup-id="cu-778899">
                    <title>SportsCenter</title>
                  </programme>
                </tv>
            """.trimIndent()
            val startEpoch = XmltvStreamParser.parseXmltvTimestamp(startStr)
            val parsedPrograms = ArrayList<EpgProgramEntity>()
            val stats = XmltvStreamParser.parseAndStreamBatchesAsync(
                source = Buffer().writeUtf8(xmltvBody),
                sourceId = "src-cu__staging_feed",
                activeTvgIdsLower = setOf("espn.us"),
                windowStartEpochSec = startEpoch - 3600L,
                windowEndEpochSec = startEpoch + 7200L,
            ) { batch ->
                parsedPrograms.addAll(batch)
            }
            assertEquals(1, parsedPrograms.size)
            assertEquals("cu-778899", stats.catchupIdsByProgramKey["src-cu|espn.us|$startEpoch"])
            assertFalse(stats.catchupIdsByProgramKey.keys.any { "__staging" in it })

            val liveProgram = parsedPrograms.single().copy(sourceId = "src-cu")
            assertEquals("cu-778899", StreamUrlResolver.resolveProgrammeCatchupId(liveProgram))
            assertNull(StreamUrlResolver.resolveProgrammeCatchupId(parsedPrograms.single()))

            // B) >1000 ID chunking in remapChannelIdsLocked & ChannelDao.getByIds
            val count = 1205
            val remap = LinkedHashMap<String, String>(count)
            val favs = ArrayList<FavoriteChannelEntity>(count)
            val recents = ArrayList<RecentChannelEntity>(count)
            val prefs = ArrayList<ChannelPrefEntity>(count)
            val channels = ArrayList<ChannelEntity>(count)
            for (i in 1..count) {
                val oldId = "old-ch-$i"
                val newId = "new-ch-$i"
                remap[oldId] = newId
                favs.add(FavoriteChannelEntity(channelId = oldId, addedEpochSec = nowSec, sortOrder = i, profileId = "default"))
                recents.add(RecentChannelEntity(channelId = oldId, lastWatchedEpochSec = nowSec + i, profileId = "default"))
                prefs.add(ChannelPrefEntity(channelId = oldId, customTitle = "Custom $i"))
                channels.add(
                    ChannelEntity(
                        channelId = newId,
                        sourceId = "src-cu",
                        streamRef = "https://cdn.example.com/$i.ts",
                        title = "Channel $i",
                        visibility = "visible",
                    ),
                )
            }
            db.channelDao().insertBatch(channels)
            db.favoriteDao().upsertAll(favs)
            db.recentChannelDao().upsertAll(recents)
            db.channelPrefDao().upsertAll(prefs)

            assertEquals(count, db.channelDao().getByIds(remap.values.toList()).size)

            val secrets = InMemorySecretStore()
            val repo = SyncRepository(db = db, secretProvider = secrets)
            repo.remapChannelIdsLocked(remap)

            val remappedFavIds = db.favoriteDao().getAllIds("default").toSet()
            assertEquals(count, remappedFavIds.size)
            assertTrue("new-ch-1205" in remappedFavIds)
            assertFalse("old-ch-1205" in remappedFavIds)
            assertEquals(count, db.recentChannelDao().getRecents(limit = 2000, profileId = "default").size)
            assertEquals("Custom 1205", db.channelPrefDao().getById("new-ch-1205")?.customTitle)
            assertNull(db.channelPrefDao().getById("old-ch-1205"))

            // C) Staging cleanup on cancellation during multi-feed EPG sync
            val playlistBody = """
                #EXTM3U x-tvg-url="https://epg.example.com/feed1.xml,https://epg.example.com/feed2.xml"
                #EXTINF:-1 tvg-id="espn.us" group-title="Sports",ESPN HD
                https://cdn.example.com/live/espn.ts
            """.trimIndent()
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-epg-cancel",
                    name = "Cancel EPG Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            secrets.setSecrets(
                "src-epg-cancel",
                SourceSecrets(
                    playlistUrl = "https://cdn.example.com/list.m3u",
                    epgUrl = "",
                ),
            )
            // Seed an existing live program to verify it is preserved when EPG sync is cancelled mid-feed2
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-epg-cancel",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec - 600L,
                        endEpochSec = nowSec + 3600L,
                        title = "Existing Live Guide",
                    ),
                ),
            )

            val feed2Started = CountDownLatch(1)
            val feed2Cancelled = CountDownLatch(1)
            val cancellationSeen = java.util.concurrent.CompletableFuture<Boolean>()
            // Build dynamic relative timestamps inside the sync window so feed1 keeps a row in __staging before feed2 cancels
            val calFmt = java.text.SimpleDateFormat("yyyyMMddHHmmss '+0000'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val dynamicStart = calFmt.format(java.util.Date((nowSec - 300L) * 1000L))
            val dynamicStop = calFmt.format(java.util.Date((nowSec + 3600L) * 1000L))
            val dynamicFeed1Xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <tv>
                  <channel id="espn.us"><display-name>ESPN</display-name></channel>
                  <programme channel="espn.us" start="$dynamicStart" stop="$dynamicStop"><title>Staged Show Dynamic</title></programme>
                </tv>
            """.trimIndent()

            val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
                .newBuilder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            if ("feed2.xml" in call.request().url.toString()) {
                                feed2Cancelled.countDown()
                            }
                        }
                    },
                )
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    when {
                        "list.m3u" in url -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(playlistBody.toResponseBody("audio/x-mpegurl".toMediaType()))
                            .build()
                        "feed1.xml" in url -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(dynamicFeed1Xml.toResponseBody("application/xml".toMediaType()))
                            .build()
                        "feed2.xml" in url -> {
                            feed2Started.countDown()
                            cancellationSeen.complete(feed2Cancelled.await(5, TimeUnit.SECONDS))
                            throw java.io.IOException("Canceled feed2")
                        }
                        else -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("Not Found")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    }
                }
                .build()
            val cancelRepo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = IptvHttpClient(okClient),
            )
            val syncJob = async(Dispatchers.Default) {
                cancelRepo.syncAllEnabledSources()
            }
            assertTrue(feed2Started.await(5, TimeUnit.SECONDS))
            assertTrue(db.epgProgramDao().countStagingForSource("src-epg-cancel__staging") > 0)
            syncJob.cancel()
            assertFailsWith<CancellationException> { syncJob.await() }

            assertTrue(cancellationSeen.get(6, TimeUnit.SECONDS))
            // Staging rows must be completely cleaned up and live EPG preserved
            assertEquals(0, db.epgProgramDao().countStagingForSource("src-epg-cancel__staging"))
            assertEquals(0, db.epgProgramDao().countStagingForSource("src-epg-cancel__staging_feed"))
            assertEquals(0, db.channelDao().countStagingForSource("src-epg-cancel__staging"))
            assertEquals(1, db.epgProgramDao().countForSource("src-epg-cancel"))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. PureXmltvPullParser: split multi-byte UTF-8 + truncated UTF-8/16/32
    // -------------------------------------------------------------------------
    @Test
    fun pureXmltvPullParserHandlesSplitUtf8AndTruncatedUtf8Utf16Utf32WithoutSpin() {
        class TrickleSource(private val bytes: ByteArray, private val chunkSize: Long) : Source {
            private var pos = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (pos >= bytes.size) return -1L
                val n = minOf(byteCount, chunkSize, (bytes.size - pos).toLong()).toInt()
                sink.write(bytes, pos, n)
                pos += n
                return n.toLong()
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }

        fun collectParsed(source: okio.BufferedSource, encoding: XmlDecodedEncoding): Pair<List<String>, String> {
            val tags = ArrayList<String>()
            val capturedText = StringBuilder()
            val reader = StreamingXmlCharReader(source, encoding)
            PureXmltvPullParser(reader).parse(
                object : XmltvPullCallbacks {
                    override fun onStartElement(
                        tagLower: String,
                        attrId: String?,
                        attrChannel: String?,
                        attrStart: String?,
                        attrStop: String?,
                        attrSrc: String?,
                        attrCatchupId: String?,
                        attrSystem: String?,
                    ) {
                        tags.add("<$tagLower>")
                    }

                    override fun onCharacters(text: String) {
                        capturedText.append(text)
                    }

                    override fun onEndElement(tagLower: String) {
                        tags.add("</$tagLower>")
                    }
                },
            )
            return tags to capturedText.toString()
        }

        // 1. Multi-byte UTF-8 (2B, 3B, 4B emoji) split 1 byte at a time across read() chunks
        val utf8Xml = "<tv><programme><title>Café €50 ⚽😀</title></programme></tv>"
        val (utf8Tags, utf8Text) = collectParsed(
            TrickleSource(utf8Xml.encodeToByteArray(), chunkSize = 1L).buffer(),
            XmlDecodedEncoding.Utf8,
        )
        assertEquals(listOf("<tv>", "<programme>", "<title>", "</title>", "</programme>", "</tv>"), utf8Tags)
        assertEquals("Café €50 ⚽😀", utf8Text)

        // 2. Truncated multi-byte UTF-8 inside valid closed XML replaces incomplete bytes with U+FFFD,
        // while truncated XML missing closing tags fails structurally with IOException (D06)
        val validClosedTruncUtf8 = "<tv><title>Start".encodeToByteArray() + byteArrayOf(0xF0.toByte(), 0x9F.toByte()) + "</title></tv>".encodeToByteArray()
        val (_, truncUtf8Text) = collectParsed(
            TrickleSource(validClosedTruncUtf8, chunkSize = 1L).buffer(),
            XmlDecodedEncoding.Utf8,
        )
        assertTrue(truncUtf8Text.startsWith("Start"))
        assertTrue('\uFFFD' in truncUtf8Text)

        val truncatedUnclosedUtf8 = "<tv><title>Start".encodeToByteArray() + byteArrayOf(0xF0.toByte(), 0x9F.toByte())
        assertFailsWith<okio.IOException> {
            collectParsed(
                TrickleSource(truncatedUnclosedUtf8, chunkSize = 1L).buffer(),
                XmlDecodedEncoding.Utf8,
            )
        }

        // 3. UTF-16BE and UTF-16LE with 1 trailing incomplete byte at EOF
        val sample = "<tv><title>OK</title></tv>"
        val utf16BeWithTrailing = sample.toByteArray(Charsets.UTF_16BE) + byteArrayOf(0x00)
        val (u16BeTags, u16BeText) = collectParsed(Buffer().write(utf16BeWithTrailing), XmlDecodedEncoding.Utf16Be)
        assertEquals(listOf("<tv>", "<title>", "</title>", "</tv>"), u16BeTags)
        assertEquals("OK\uFFFD", u16BeText)

        val utf16LeWithTrailing = sample.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0x41)
        val (u16LeTags, u16LeText) = collectParsed(Buffer().write(utf16LeWithTrailing), XmlDecodedEncoding.Utf16Le)
        assertEquals(listOf("<tv>", "<title>", "</title>", "</tv>"), u16LeTags)
        assertEquals("OK\uFFFD", u16LeText)

        // 4. UTF-32BE and UTF-32LE with 3 trailing incomplete bytes at EOF
        val utf32BeBytes = ByteArray(sample.length * 4 + 3).also { out ->
            sample.forEachIndexed { idx, ch ->
                out[idx * 4 + 3] = ch.code.toByte()
            }
            out[sample.length * 4] = 0x00
            out[sample.length * 4 + 1] = 0x00
            out[sample.length * 4 + 2] = 0x01
        }
        val (u32BeTags, u32BeText) = collectParsed(Buffer().write(utf32BeBytes), XmlDecodedEncoding.Utf32Be)
        assertEquals(listOf("<tv>", "<title>", "</title>", "</tv>"), u32BeTags)
        assertEquals("OK\uFFFD", u32BeText)

        val utf32LeBytes = ByteArray(sample.length * 4 + 2).also { out ->
            sample.forEachIndexed { idx, ch ->
                out[idx * 4] = ch.code.toByte()
            }
            out[sample.length * 4] = 0x41
            out[sample.length * 4 + 1] = 0x00
        }
        val (u32LeTags, u32LeText) = collectParsed(Buffer().write(utf32LeBytes), XmlDecodedEncoding.Utf32Le)
        assertEquals(listOf("<tv>", "<title>", "</title>", "</tv>"), u32LeTags)
        assertEquals("OK\uFFFD", u32LeText)
    }

    // -------------------------------------------------------------------------
    // 4. ParsedHttpUrl.parseOrNull: malformed % escape + userinfo delimiters
    // -------------------------------------------------------------------------
    @Test
    fun parsedHttpUrlReturnsNullOnMalformedPercentEscapeAndPreservesUserinfoEncoding() {
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/live?token=%ZZ"))
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/live?bad=%2G&ok=1"))
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/live?cut=%"))

        val parsed = ParsedHttpUrl.parseOrNull("https://user%40corp:p%3Ass%2F1@example.com:8443/stream/index.m3u8")
        assertNotNull(parsed)
        assertEquals("user%40corp", parsed.encodedUsername)
        assertEquals("p%3Ass%2F1", parsed.encodedPassword)
        assertEquals("user@corp", parsed.username)
        assertEquals("p:ss/1", parsed.password)
        assertTrue(parsed.toString().startsWith("https://user%40corp:p%3Ass%2F1@example.com:8443/"))

        val rebuilt = parsed.newBuilder()
            .username("a:b@c/d")
            .password("x?y#z")
            .build()
        assertEquals("a%3Ab%40c%2Fd", rebuilt.encodedUsername)
        assertEquals("x%3Fy%23z", rebuilt.encodedPassword)
        assertEquals("a:b@c/d", rebuilt.username)
        assertEquals("x?y#z", rebuilt.password)
    }

    // -------------------------------------------------------------------------
    // 5. PureXzSource: multi-chunk XZ payload across small read() sizes preserves totalPos
    // -------------------------------------------------------------------------
    @Test
    fun pureXzSourceMultiChunkSmallReadPreservesTotalPosAcrossChunks() {
        val part1 = buildString {
            repeat(300) { i -> append("chunk1-line-$i-alpha-beta-gamma\n") }
        }.encodeToByteArray()
        val part2 = buildString {
            repeat(300) { i -> append("chunk2-line-$i-delta-epsilon-zeta\n") }
        }.encodeToByteArray()
        val part3 = buildString {
            repeat(300) { i -> append("chunk3-line-$i-alpha-beta-gamma\n") }
        }.encodeToByteArray()
        val fullPayload = part1 + part2 + part3

        val out = ByteArrayOutputStream()
        XZOutputStream(out, LZMA2Options(3), XZ.CHECK_CRC64).use { xz ->
            xz.write(part1)
            xz.flush()
            xz.write(part2)
            xz.flush()
            xz.write(part3)
        }
        val compressed = out.toByteArray()

        // Feed upstream 11 bytes at a time AND drain PureXzSource 7 bytes at a time
        val trickleUpstream = object : Source {
            private var idx = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (idx >= compressed.size) return -1L
                val n = minOf(byteCount, 11L, (compressed.size - idx).toLong()).toInt()
                sink.write(compressed, idx, n)
                idx += n
                return n.toLong()
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()

        val xzSource = PureXzSource(trickleUpstream)
        val decoded = Buffer()
        val tmp = Buffer()
        while (true) {
            val read = xzSource.read(tmp, 7L)
            if (read < 0L) break
            decoded.write(tmp, read)
        }
        xzSource.close()
        assertTrue(fullPayload.contentEquals(decoded.readByteArray()))
    }

    // -------------------------------------------------------------------------
    // 6. VodDownloadManager & PlexTranscodeDownloader containment, cancelAndJoin, 206, HLS
    // -------------------------------------------------------------------------
    @Test
    fun vodDownloadAndTranscodeEnforcePathContainmentCancelCleanupAnd206AndHlsGuards() = runTest {
        val fs = FakeFileSystem()
        val downloadsDir = "/downloads".toPath()
        fs.createDirectories(downloadsDir)
        val dao = V340FakeVodDownloadDao()

        // A) Target path containment rejects ../ traversal
        val mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
        )
        val safePath = mgr.resolveSafeTargetPath("../../etc/passwd", "../evil", "mp4")
        assertEquals(downloadsDir, safePath.parent)

        dao.upsert(
            VodDownloadEntity(
                downloadId = "escape_1",
                profileId = "default",
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = "1",
                title = "Escape",
                streamRef = "https://example.com/movie.mp4",
                localPath = "/downloads/../escape.mp4",
                status = VodDownloadEntity.STATUS_QUEUED,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            mgr.download("escape_1")
        }

        val plexClient = PlexClient(IptvHttpClient())
        val transcoder = PlexTranscodeDownloader(
            dao = dao,
            downloadsDir = downloadsDir,
            plexClient = plexClient,
            fileSystem = fs,
        )
        dao.upsert(
            VodDownloadEntity(
                downloadId = "tx_escape",
                profileId = "default",
                sourceId = "plex",
                itemKind = "plex_movie",
                itemId = "2",
                title = "EscapeTx",
                streamRef = "",
                localPath = "/downloads/../escape_tx.mp4",
                status = VodDownloadEntity.STATUS_QUEUED,
                downloadMode = PlexDownloadMode.TRANSCODED_1080P_8M.name,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            transcoder.downloadTranscoded(
                downloadId = "tx_escape",
                item = PlexMediaItem(ratingKey = "2", key = "/library/metadata/2", type = "movie", title = "EscapeTx"),
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                config = PlexConfig(enabled = true, accountToken = "tok-1", clientIdentifier = "cid-1"),
                baseUrl = "https://203-0-113-20.abc.plex.direct:32400",
                routeTier = PlexRouteTier.WAN,
            )
        }

        // B) HTTP 206 Content-Range / ETag / Last-Modified mismatch triggers clean restart from byte 0
        val freshBytes = "FRESH_FULL_PAYLOAD_0123456789".encodeToByteArray()
        val seenRanges = CopyOnWriteArrayList<String?>()

        suspend fun run206MismatchCase(
            caseId: String,
            stalePartContent: String,
            staleCkpt: VodDownloadManager.Companion.VodDownloadCheckpoint?,
            mismatch206Response: (url: String) -> HttpBufferedResponse,
        ) {
            seenRanges.clear()
            val calls = AtomicInteger(0)
            val testMgr = VodDownloadManager(
                dao = dao,
                downloadsDir = downloadsDir,
                fileSystem = fs,
                streamOpener = { url, _, headers, _ ->
                    seenRanges.add(headers["Range"])
                    if (calls.getAndIncrement() == 0) {
                        mismatch206Response(url)
                    } else {
                        HttpBufferedResponse(
                            source = Buffer().write(freshBytes),
                            code = 200,
                            finalUrl = url,
                            contentLength = freshBytes.size.toLong(),
                            etagHeader = "\"etag-new\"",
                            lastModifiedHeader = "Tue, 02 Jan 2026 00:00:00 GMT",
                        )
                    }
                },
            )
            val entry = testMgr.enqueue(
                downloadId = caseId,
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = caseId,
                title = caseId,
                streamRef = "https://cdn.example.com/$caseId.mp4",
            )
            val targetPath = entry.localPath.toPath()
            val partPath = testMgr.partPathFor(targetPath)
            val ckptPath = testMgr.checkpointPathFor(targetPath)
            fs.write(partPath) { writeUtf8(stalePartContent) }
            if (staleCkpt != null) {
                VodDownloadManager.writeDownloadCheckpoint(fs, ckptPath, staleCkpt)
            }

            val done = testMgr.download(
                downloadId = caseId,
                request = ResolvedPlaybackRequest(
                    url = "https://cdn.example.com/$caseId.mp4",
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                ),
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(2, calls.get())
            assertEquals("bytes=${stalePartContent.length}-", seenRanges[0])
            assertNull(seenRanges[1])
            assertEquals(freshBytes.decodeToString(), fs.read(targetPath) { readUtf8() })
            assertFalse(fs.exists(partPath))
            assertFalse(fs.exists(ckptPath))
        }

        // Case 1: Content-Range start mismatch
        run206MismatchCase(
            caseId = "case_cr",
            stalePartContent = "STALE_10_B",
            staleCkpt = VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"etag-1\"", totalBytes = 100L),
        ) { url ->
            HttpBufferedResponse(
                source = Buffer().writeUtf8("BAD_SLICE"),
                code = 206,
                finalUrl = url,
                contentRangeHeader = "bytes 0-8/100",
                etagHeader = "\"etag-1\"",
            )
        }
        // Case 2: ETag mismatch
        run206MismatchCase(
            caseId = "case_etag",
            stalePartContent = "STALE_10_B",
            staleCkpt = VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"etag-old\"", totalBytes = 100L),
        ) { url ->
            HttpBufferedResponse(
                source = Buffer().writeUtf8("BAD_SLICE"),
                code = 206,
                finalUrl = url,
                contentRangeHeader = "bytes 10-18/100",
                etagHeader = "\"etag-new\"",
            )
        }
        // Case 3: Last-Modified mismatch
        run206MismatchCase(
            caseId = "case_lm",
            stalePartContent = "STALE_10_B",
            staleCkpt = VodDownloadManager.Companion.VodDownloadCheckpoint(lastModified = "Mon, 01 Jan 2026 00:00:00 GMT", totalBytes = 100L),
        ) { url ->
            HttpBufferedResponse(
                source = Buffer().writeUtf8("BAD_SLICE"),
                code = 206,
                finalUrl = url,
                contentRangeHeader = "bytes 10-18/100",
                lastModifiedHeader = "Tue, 02 Jan 2026 00:00:00 GMT",
            )
        }

        // C) cancelAndJoin cleanup removes .part / .ckpt / target and transitions DB row cleanly
        val streamStarted = CompletableDeferred<Unit>()
        val releaseSecondRead = CountDownLatch(1)
        val chunkedSlowSource = object : Source {
            private var emitted = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (emitted == 0) {
                    emitted++
                    sink.writeUtf8("PARTIAL_DATA_1")
                    streamStarted.complete(Unit)
                    return 14L
                }
                releaseSecondRead.await(5, TimeUnit.SECONDS)
                if (emitted++ > 2) return -1L
                sink.writeUtf8("MORE_")
                return 5L
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val cancelMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(source = chunkedSlowSource, code = 200, finalUrl = url)
            },
        )
        val cancelEntry = cancelMgr.enqueue(
            downloadId = "cancel_join_1",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "c1",
            title = "CancelJoin",
            streamRef = "https://cdn.example.com/cancel.mp4",
        )
        val dlJob = launch(Dispatchers.IO) {
            cancelMgr.download(
                downloadId = "cancel_join_1",
                request = ResolvedPlaybackRequest("https://cdn.example.com/cancel.mp4", StreamUrlResolver.DEFAULT_USER_AGENT),
            )
        }
        streamStarted.await()
        cancelMgr.cancel("cancel_join_1", deleteRecord = false)
        releaseSecondRead.countDown()
        dlJob.join()
        val afterCancel = dao.getById("cancel_join_1")
        assertNotNull(afterCancel)
        assertEquals(VodDownloadEntity.STATUS_CANCELLED, afterCancel.status)
        assertFalse(fs.exists(cancelEntry.localPath.toPath()))
        assertFalse(fs.exists(cancelMgr.partPathFor(cancelEntry.localPath.toPath())))
        assertFalse(fs.exists(cancelMgr.checkpointPathFor(cancelEntry.localPath.toPath())))

        // C2) PlexTranscodeDownloader cancelAndJoin cleanup removes .part / .ckpt / target and updates status
        val txStarted = CompletableDeferred<Unit>()
        val txCancelGate = CompletableDeferred<Unit>()
        val slowTranscoder = PlexTranscodeDownloader(
            dao = dao,
            downloadsDir = downloadsDir,
            plexClient = plexClient,
            fileSystem = fs,
            textFetcher = { url, _, _ ->
                when {
                    "/video/:/transcode/universal/start.m3u8" in url -> {
                        txStarted.complete(Unit)
                        txCancelGate.await()
                        "#EXTM3U\n"
                    }
                    else -> ""
                }
            },
        )
        val txItem = PlexMediaItem(
            ratingKey = "901",
            key = "/library/metadata/901",
            type = "movie",
            title = "CancelTx",
            media = listOf(PlexMediaVersion(container = "mkv", parts = listOf(PlexMediaPart(id = 91L, key = "/library/parts/91/file.mkv")))),
        )
        val txEntry = slowTranscoder.enqueue(
            downloadId = "tx_cancel_1",
            item = txItem,
            mode = PlexDownloadMode.TRANSCODED_1080P_8M,
            baseUrl = "https://203-0-113-20.abc.plex.direct:32400",
            token = "tok-1",
        )
        fs.write("${txEntry.localPath}.part".toPath()) { writeUtf8("stale-part") }
        fs.write("${txEntry.localPath}.ckpt".toPath()) { writeUtf8("1:10:id") }
        val txJob = launch(Dispatchers.IO) {
            slowTranscoder.downloadTranscoded(
                downloadId = "tx_cancel_1",
                item = txItem,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                config = PlexConfig(enabled = true, accountToken = "tok-1", clientIdentifier = "cid-1"),
                baseUrl = "https://203-0-113-20.abc.plex.direct:32400",
                routeTier = PlexRouteTier.WAN,
            )
        }
        txStarted.await()
        slowTranscoder.cancel("tx_cancel_1", deleteRecord = false)
        txJob.join()
        assertEquals(VodDownloadEntity.STATUS_CANCELLED, dao.getById("tx_cancel_1")?.status)
        assertFalse(fs.exists("${txEntry.localPath}.part".toPath()))
        assertFalse(fs.exists("${txEntry.localPath}.ckpt".toPath()))

        // D) PlexTranscodeDownloader rejects #EXT-X-BYTERANGE, #EXT-X-MAP BYTERANGE, and encrypted #EXT-X-KEY
        val basePlaylistUrl = "https://203-0-113-20.abc.plex.direct:32400/session/s1/base/index.m3u8"
        val byterangeErr = assertFailsWith<IOException> {
            PlexTranscodeDownloader.parseMediaPlaylist(
                basePlaylistUrl,
                """
                #EXTM3U
                #EXT-X-BYTERANGE:1024@0
                seg0.m4s
                """.trimIndent(),
            )
        }
        assertTrue("BYTERANGE" in byterangeErr.message.orEmpty())

        val mapByterangeErr = assertFailsWith<IOException> {
            PlexTranscodeDownloader.parseMediaPlaylist(
                basePlaylistUrl,
                """
                #EXTM3U
                #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
                seg0.m4s
                """.trimIndent(),
            )
        }
        assertTrue("BYTERANGE" in mapByterangeErr.message.orEmpty())

        val encErr = assertFailsWith<IOException> {
            PlexTranscodeDownloader.parseMediaPlaylist(
                basePlaylistUrl,
                """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
                seg0.m4s
                """.trimIndent(),
            )
        }
        assertTrue("AES-128" in encErr.message.orEmpty())

        val clearPlaylist = PlexTranscodeDownloader.parseMediaPlaylist(
            basePlaylistUrl,
            """
            #EXTM3U
            #EXT-X-KEY:METHOD=NONE
            seg0.m4s
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        assertEquals(1, clearPlaylist.segmentUris.size)
        assertTrue(clearPlaylist.hasEndList)
    }

    // -------------------------------------------------------------------------
    // 7. PlexSmartDownloadManager: corrupt manual-IDs fail-closed + smartOwnedMap
    // -------------------------------------------------------------------------
    @Test
    fun plexSmartDownloadManagerFailsClosedOnCorruptManualJsonAndEnforcesSmartOwnedMap() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-smart-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val fs = FakeFileSystem()
        val downloadsDir = "/smart_downloads".toPath()
        fs.createDirectories(downloadsDir)
        try {
            val rule = PlexDownloadRuleEntity(
                profileId = "default",
                serverMachineId = "mach-1",
                seriesRatingKey = "show-100",
                seriesTitle = "Show",
                keepNextUnwatchedCount = 2,
                autoDeleteWatchedAndSynced = true,
                enabled = true,
            )
            db.plexDownloadRuleDao().upsert(rule)

            val epFile = downloadsDir / "ep101.mp4"
            fs.write(epFile) { writeUtf8("video-bytes") }
            val dlId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-1", "u-1", "plex_episode", "101")
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = dlId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "101",
                    seriesId = "show-100",
                    title = "Ep 101",
                    streamRef = "https://example.com/101.mp4",
                    localPath = epFile.toString(),
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-1",
                    plexUserUuid = "u-1",
                ),
            )
            val smartMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = PlexClient(IptvHttpClient()),
                downloadsDir = downloadsDir,
                fileSystem = fs,
            )

            // 1. Positive smartOwnedMap requirement: download not in .plex_smart_owned.json is NOT pruned
            assertEquals(0, smartMgr.pruneWatchedAndSynced(profileId = "default", watchedRatingKeys = setOf("101")))
            assertTrue(fs.exists(epFile))

            // 2. Corrupt .plex_smart_manual.json fails closed (never overwritten, blocks pruning)
            smartMgr.markSmartOwnedDownload(dlId, PlexSmartDownloadManager.ruleOwnershipKey(rule))
            val corruptManual = "{corrupt-manual-json!!!"
            fs.write(downloadsDir / ".plex_smart_manual.json") { writeUtf8(corruptManual) }

            assertEquals(0, smartMgr.pruneWatchedAndSynced(profileId = "default", watchedRatingKeys = setOf("101")))
            assertTrue(fs.exists(epFile))
            assertNotNull(db.vodDownloadDao().getById(dlId))
            // Corrupt file must NOT be overwritten by markManualDownload or markSmartOwnedEpisodeIfNotManual
            PlexSmartDownloadManager.markManualDownload(downloadsDir, "other_dl", fs)
            PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(downloadsDir, "other_dl", rule, fs)
            assertEquals(corruptManual, fs.read(downloadsDir / ".plex_smart_manual.json") { readUtf8() })

            // 3. Valid manual JSON protects manual downloads via markSmartOwnedEpisodeIfNotManual, while allowing non-manual
            fs.delete(downloadsDir / ".plex_smart_manual.json")
            PlexSmartDownloadManager.markManualDownload(downloadsDir, "manual_ep", fs)
            PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(downloadsDir, "manual_ep", rule, fs)
            PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(downloadsDir, "smart_ep_2", rule, fs)

            val ownedRaw = fs.read(downloadsDir / ".plex_smart_owned.json") { readUtf8() }
            assertFalse("manual_ep" in ownedRaw)
            assertTrue("smart_ep_2" in ownedRaw)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 8. PlexOfflineOutboxSyncer: strict Home-user token isolation + error handling
    // -------------------------------------------------------------------------
    @Test
    fun plexOfflineOutboxSyncerEnforcesStrictHomeUserTokenAndDoesNotFlattenMetadataErrors() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-outbox-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val timelineCalls = CopyOnWriteArrayList<String>()
        var failMetadataWith500 = false

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    "/library/metadata/" in url -> {
                        if (failMetadataWith500) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(500)
                                .message("Internal Server Error")
                                .body("err".toResponseBody("text/plain".toMediaType()))
                                .build()
                        } else {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body("""{"MediaContainer":{"Metadata":[{"ratingKey":"55","type":"movie","title":"Test","viewOffset":0}]}}""".toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                    }
                    "/:/timeline" in url -> {
                        timelineCalls.add(req.header("X-Plex-Token").orEmpty())
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        try {
            val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "tok-admin",
                serverAccessToken = "tok-admin",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
                homeUserTokens = mapOf("u-admin" to "tok-admin", "u-kid" to "tok-kid"),
                clientIdentifier = "cid-outbox",
                serverMachineId = "mach-outbox",
                wanBaseUrls = listOf(baseUrl),
            )
            // Missing token for u-unmapped (must NOT fall back to tok-admin when hasTrackedHomeUsers is true!)
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof-unmapped",
                    plexUserUuid = "u-unmapped",
                    serverMachineId = "mach-outbox",
                    ratingKey = "55",
                    positionMs = 12_000L,
                    durationMs = 60_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            val plexClient = PlexClient(IptvHttpClient(okClient))
            val flushedIsolated = PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = plexClient,
                config = cfg,
                baseUrl = baseUrl,
                deviceName = "DialbirdTest",
                nowEpochMs = { 10_000L },
            )
            assertEquals(0, flushedIsolated)
            assertTrue(timelineCalls.isEmpty())
            val stillPending = db.plexOfflineProgressOutboxDao().getByKey("prof-unmapped", "u-unmapped", "mach-outbox", "55")
            assertNull(assertNotNull(stillPending).syncedAtEpochMs)

            // Valid Home user u-kid when metadata fetch returns HTTP 500: error is NOT flattened, row stays unsynced without burning retry budget (H07)
            failMetadataWith500 = true
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof-kid",
                    plexUserUuid = "u-kid",
                    serverMachineId = "mach-outbox",
                    ratingKey = "55",
                    positionMs = 15_000L,
                    durationMs = 60_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 2_000L,
                ),
            )
            val flushedOn500 = PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = plexClient,
                config = cfg,
                baseUrl = baseUrl,
                deviceName = "DialbirdTest",
                nowEpochMs = { 20_000L },
            )
            assertEquals(0, flushedOn500)
            assertTrue(timelineCalls.isEmpty())
            val kidRow = db.plexOfflineProgressOutboxDao().getByKey("prof-kid", "u-kid", "mach-outbox", "55")
            assertNotNull(kidRow)
            assertNull(kidRow.syncedAtEpochMs)
            assertEquals(0, kidRow.retryCount)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 9. UserSyncRepository / WebDavSyncTransport: blank password guard, ETag 412 merge, cleartext Basic auth
    // -------------------------------------------------------------------------
    @Test
    fun userSyncAndWebDavGuardBlankPasswordRedactionRetry412ConflictAndRejectNonLanBasicAuth() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-websync-v340-").toFile()
        val dbA = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("a.db"))
        val dbB = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("b.db"))
        val prefsA = InMemoryPreferencesStore()
        val prefsB = InMemoryPreferencesStore()
        try {
            // A) Non-LAN cleartext Basic auth rejection
            val nonLanTransport = WebDavSyncTransport(
                rawExecutor = { HttpRawResponse(200, it.url, ByteArray(0), "") },
            )
            val nonLanCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "http://public-dav.example.com/dav",
                webDavUsername = "alice",
                webDavPassword = "secret",
                webDavAllowPrivateLanHttp = true, // Even with LAN opt-in, public HTTP must fail!
                syncPassphrase = "passphrase-strong-1",
            )
            assertFailsWith<IllegalArgumentException> {
                nonLanTransport.readTextWithEtag(nonLanCfg, "dialbird-sync.enc.json")
            }

            // B) Blank webDavPassword must NOT replace "" with "***" in failure message
            val failingTransport = WebDavSyncTransport(
                rawExecutor = { throw IOException("Remote server offline") },
            )
            val blankPassCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/sync",
                webDavUsername = "",
                webDavPassword = "",
                syncPassphrase = "passphrase-strong-1",
            )
            val secretsA = InMemorySecretStore().apply { setUserSyncConfig(blankPassCfg) }
            val repoFail = UserSyncRepository(dbA, prefsA, secretsA, webDavTransport = failingTransport)
            val failResult = repoFail.syncNow(deviceId = "dev-a")
            assertTrue(failResult is UserSyncResult.Failed)
            assertEquals("Remote server offline", failResult.reason)
            assertFalse("***" in failResult.reason)

            // C) ETag If-Match + HTTP 412 conflict retry merges remote + local cleanly
            var remoteBlob: String? = null
            var remoteEtag = "\"etag-1\""
            val ifMatchHeadersSeen = ArrayList<String?>()
            var inject412OnFirstPut = true
            val conflictPass = "passphrase-conflict-412"

            // Pre-seed remote with Device B's state at etag-1
            val conflictCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/sync",
                webDavUsername = "u",
                webDavPassword = "p",
                syncPassphrase = conflictPass,
            )
            val transport412 = WebDavSyncTransport(
                rawExecutor = { spec ->
                    when (spec.method) {
                        "GET" -> {
                            val txt = remoteBlob
                            if (txt == null) {
                                HttpRawResponse(404, spec.url, ByteArray(0), "")
                            } else {
                                HttpRawResponse(
                                    code = 200,
                                    finalUrl = spec.url,
                                    bodyBytes = txt.encodeToByteArray(),
                                    bodyText = txt,
                                    headers = mapOf("ETag" to listOf(remoteEtag)),
                                )
                            }
                        }
                        "PUT" -> {
                            val ifMatch = spec.headers["If-Match"]
                            ifMatchHeadersSeen.add(ifMatch)
                            if (inject412OnFirstPut) {
                                inject412OnFirstPut = false
                                // Simulate Device B concurrently updating remote before A's PUT lands
                                val bPayload = UserSyncRepository(dbB, prefsB, InMemorySecretStore(), nowMs = { 2_000_000L })
                                    .exportLocalPayload(deviceId = "dev-b", exportedAtMs = 2_000_000L)
                                val bEnc = ConfigBackupCodec.encryptBackupJson(
                                    kotlinx.serialization.json.Json.encodeToString(
                                        com.dialbird.app.data.config.UserSyncPayload.serializer(),
                                        bPayload,
                                    ),
                                    conflictPass,
                                )
                                remoteBlob = bEnc
                                remoteEtag = "\"etag-2\""
                                HttpRawResponse(412, spec.url, ByteArray(0), "")
                            } else {
                                if (remoteBlob == null) {
                                    assertNull(ifMatch)
                                    remoteBlob = spec.rawBody!!.decodeToString()
                                    remoteEtag = "\"etag-1\""
                                } else {
                                    assertEquals(remoteEtag, ifMatch)
                                    remoteBlob = spec.rawBody!!.decodeToString()
                                    remoteEtag = "\"etag-3\""
                                }
                                HttpRawResponse(200, spec.url, ByteArray(0), "")
                            }
                        }
                        else -> HttpRawResponse(405, spec.url, ByteArray(0), "")
                    }
                },
            )
            // Initial remote snapshot from B
            dbB.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-b", addedEpochSec = 1_500L, sortOrder = 0))
            val repoB = UserSyncRepository(dbB, prefsB, InMemorySecretStore().apply { setUserSyncConfig(conflictCfg) }, webDavTransport = transport412, nowMs = { 1_500_000L })
            inject412OnFirstPut = false
            assertTrue(repoB.syncNow(deviceId = "dev-b") is UserSyncResult.Success)

            // Add another favorite on B for the concurrent update during 412
            dbB.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-b2", addedEpochSec = 2_000L, sortOrder = 1))

            // Device A has its own favorite ch-a and hits 412 on first PUT, retries with updated etag-2, merges ch-a + ch-b + ch-b2
            dbA.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-a", addedEpochSec = 2_100L, sortOrder = 0))
            inject412OnFirstPut = true
            ifMatchHeadersSeen.clear()
            val repoA = UserSyncRepository(dbA, prefsA, InMemorySecretStore().apply { setUserSyncConfig(conflictCfg) }, webDavTransport = transport412, nowMs = { 2_100_000L })
            val syncA = repoA.syncNow(deviceId = "dev-a")
            assertTrue(syncA is UserSyncResult.Success)
            assertEquals<List<String?>>(listOf("\"etag-1\"", "\"etag-2\""), ifMatchHeadersSeen.toList())
            val favsOnA = dbA.favoriteDao().getAllIds("default").toSet()
            assertTrue("ch-a" in favsOnA)
            assertTrue("ch-b" in favsOnA)
            assertTrue("ch-b2" in favsOnA)
            val remoteDoc = ConfigBackupCodec.decryptBackupJson(assertNotNull(remoteBlob), conflictPass)
            val published = kotlinx.serialization.json.Json.decodeFromString(
                com.dialbird.app.data.config.UserSyncPayload.serializer(), remoteDoc,
            )
            assertEquals(setOf("ch-a", "ch-b", "ch-b2"), published.favorites.filterNot { it.deleted }.map { it.channelId }.toSet())
        } finally {
            dbA.close()
            dbB.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 10. ConfigBackupCodec: preferredEngine, audioGainPercent, profileFavorites, oversized secret payload
    // -------------------------------------------------------------------------
    @Test
    fun configBackupCodecRoundTripsV340FieldsAndRejectsOversizedSecretPayload() {
        val prefs = listOf(
            ChannelPrefEntity(
                channelId = "ch-1",
                preferredEngine = "LIBMPV",
                audioGainPercent = 145,
            ),
        )
        val profileFavs = listOf(
            FavoriteChannelEntity(channelId = "ch-1", addedEpochSec = 100L, sortOrder = 0, profileId = "default"),
            FavoriteChannelEntity(channelId = "ch-kids", addedEpochSec = 200L, sortOrder = 1, profileId = "prof_kids"),
        )
        val raw = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = listOf("ch-1"),
            groupPrefs = emptyList(),
            channelPrefs = prefs,
            myTeams = emptyList(),
            settings = com.dialbird.app.data.config.BackupPlaybackSettings(),
            includeCredentials = false,
            profileFavorites = profileFavs,
            userSyncConfig = UserSyncConfig(webDavBaseUrl = "https://user:private-export-test@[invalid/old"),
        )
        assertFalse(raw.contains("private-export-test"))
        val decoded = ConfigBackupCodec.decodeJson(raw)
        assertEquals("", decoded.userSyncConfig?.webDavBaseUrl)
        assertEquals(1, decoded.channelPrefs.size)
        val cpEntity = decoded.channelPrefs.single().toEntity()
        assertEquals("LIBMPV", cpEntity.preferredEngine)
        assertEquals(145, cpEntity.audioGainPercent)

        val restoredFavs = decoded.resolvedFavoriteEntities()
        assertTrue(restoredFavs.any { it.profileId == "default" && it.channelId == "ch-1" })
        assertTrue(restoredFavs.any { it.profileId == "prof_kids" && it.channelId == "ch-kids" })

        // Oversized payload fails closed
        val over2Mib = "{" + "\"pad\":\"" + "A".repeat(ConfigBackupCodec.MAX_BACKUP_BYTES + 1024) + "\"}"
        val err = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(over2Mib)
        }
        assertEquals(BackupValidationError.TOO_LARGE, err.code)

        val over16Mib = "x".repeat(16 * 1024 * 1024 + 8)
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(over16Mib))
    }

    // -------------------------------------------------------------------------
    // 11. DesktopPlatformPaths: Darwin & Mac OS X -> MACOS before Windows substring check
    // -------------------------------------------------------------------------
    @Test
    fun desktopPlatformPathsDetectsDarwinAndMacOsXAsMacOs() {
        assertEquals(DesktopOs.MACOS, detectDesktopOs("Darwin"))
        assertEquals(DesktopOs.MACOS, detectDesktopOs("Mac OS X"))
        assertEquals(DesktopOs.WINDOWS, detectDesktopOs("Windows 11"))
        assertEquals(DesktopOs.LINUX, detectDesktopOs("Linux"))
    }

    // -------------------------------------------------------------------------
    // 12. Wave G Iteration 1: DoH fail-closed, Shift_JIS rejection, PureJsonReader skipValue,
    //     VodDownloadManager pause cancelAndJoin + quota .part preservation,
    //     LanOnboardingServer DRAFT_IDS secret exclusion, SmartChannelMapper callsign check,
    //     PlexOfflineOutboxSyncer blank UUID isolation, VodMetadataEnricher 24h miss cache,
    //     ChannelPrefDao.deleteByIdsChunked
    // -------------------------------------------------------------------------
    @Test
    fun dohFailClosedAndXmltvMultibyteRejectionAndPureJsonReaderSkipValue() {
        // A) DoH fail-closed when enabled with Dns.SYSTEM and DoH fails / returns 0 addresses
        try {
            IptvHttpClient.configureDoh(enabled = true, providerId = "cloudflare")
            var reply: ByteArray? = null
            var requests = 0
            val failDns = IptvHttpClient.CachedIpv4FirstDns(
                upstreamDns = Dns.SYSTEM,
                dohExecutor = { requests++; reply },
            )
            val err = assertFailsWith<UnknownHostException> {
                failDns.lookup("cdn.example.com")
            }
            assertTrue(err.message.orEmpty().contains("DoH lookup failed"))

            reply = """{"Status":0,"Answer":[{"type":1,"data":"8.8.8.8"}]}""".encodeToByteArray()
            assertTrue(failDns.lookup("cdn.example.com").any { it.hostAddress == "8.8.8.8" })
            reply = """{"Status":3}""".encodeToByteArray()
            assertFailsWith<UnknownHostException> { failDns.lookup("absent.example.com") }
            val negativeRequestCount = requests
            assertFailsWith<UnknownHostException> { failDns.lookup("absent.example.com") }
            assertEquals(negativeRequestCount, requests)

            // Bypass host (RFC1918 LAN IP) passes isSafeHostString and resolves without DoH
            assertTrue(failDns.lookup("192.168.1.50").isNotEmpty())
        } finally {
            IptvHttpClient.configureDoh(enabled = false, providerId = "cloudflare")
        }

        // B) XmltvStreamParserCompat rejects multibyte charsets (Shift_JIS, UTF-8) and accepts single-byte
        assertNull(platformResolveSingleByteCharsetTable("Shift_JIS"))
        assertNull(platformResolveSingleByteCharsetTable("UTF-8"))
        assertEquals(256, platformResolveSingleByteCharsetTable("ISO-8859-1")?.size)
        assertEquals(256, platformResolveSingleByteCharsetTable("windows-1252")?.size)

        // C) PureJsonReader.skipValue() at PEEKED_END_ARRAY / PEEKED_END_OBJECT preserves parent frame
        PureJsonReader(Buffer().writeUtf8("""[[1], 2]"""), lenient = true).use { reader ->
            reader.beginArray()
            reader.beginArray()
            assertEquals("1", reader.nextString())
            // Calling skipValue() at END_ARRAY (count == 0) must not corrupt parent array frame
            reader.skipValue()
            assertEquals(PureJsonToken.END_ARRAY, reader.peek())
            reader.endArray()
            assertEquals("2", reader.nextString())
            reader.endArray()
            assertEquals(PureJsonToken.END_DOCUMENT, reader.peek())
        }
        PureJsonReader(Buffer().writeUtf8("""{"a":{"b":1},"c":2}"""), lenient = true).use { reader ->
            reader.beginObject()
            assertEquals("a", reader.nextName())
            reader.beginObject()
            assertEquals("b", reader.nextName())
            assertEquals("1", reader.nextString())
            reader.skipValue()
            assertEquals(PureJsonToken.END_OBJECT, reader.peek())
            reader.endObject()
            assertEquals("c", reader.nextName())
            assertEquals("2", reader.nextString())
            reader.endObject()
            assertEquals(PureJsonToken.END_DOCUMENT, reader.peek())
        }
    }

    @Test
    fun vodDownloadQuotaPreservesPartFileAndPauseJoinsActiveJobAndLanDraftExcludesSecrets() = runTest {
        val fs = FakeFileSystem()
        val downloadsDir = "/dl_iter1".toPath()
        fs.createDirectories(downloadsDir)
        val dao = V340FakeVodDownloadDao()

        // A) Mid-stream quota exceeded preserves .part & .ckpt so user can resume later
        val payload = "0123456789ABCDEF0123456789ABCDEF".encodeToByteArray()
        val quotaMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            defaultMaxStorageBytes = 10L,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(
                    source = Buffer().write(payload),
                    code = 200,
                    finalUrl = url,
                    contentLength = -1L,
                    etagHeader = "\"etag-quota\"",
                )
            },
        )
        val quotaEntry = quotaMgr.enqueue(
            downloadId = "quota_keep_part",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m_quota",
            title = "QuotaFilm",
            streamRef = "https://example.com/quota.mp4",
        )
        val quotaResult = quotaMgr.download(quotaEntry.downloadId)
        assertEquals(VodDownloadEntity.STATUS_FAILED, quotaResult.status)
        assertEquals(VodDownloadManager.ERR_QUOTA_EXCEEDED, quotaResult.errorDetail)
        val partPath = quotaMgr.partPathFor(quotaEntry.localPath.toPath())
        val ckptPath = quotaMgr.checkpointPathFor(quotaEntry.localPath.toPath())
        assertTrue(fs.exists(partPath), "mid-stream quota must preserve .part file")
        assertTrue(fs.exists(ckptPath), "mid-stream quota must preserve .ckpt file")

        // B) pause() calls cancelAndJoin() before writing STATUS_PAUSED
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                started.complete(Unit)
                runBlocking { release.await() }
                return -1L
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                release.complete(Unit)
            }
        }
        val pauseMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            ioDispatcher = Dispatchers.IO,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(
                    source = slowSource.buffer(),
                    code = 200,
                    finalUrl = url,
                    contentLength = 1024L,
                )
            },
        )
        val pauseEntry = pauseMgr.enqueue(
            downloadId = "pause_join_item",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m_pause",
            title = "PauseFilm",
            streamRef = "https://example.com/pause.mp4",
        )
        val dlJob = async(Dispatchers.IO) { pauseMgr.download(pauseEntry.downloadId) }
        started.await()
        pauseMgr.pause(pauseEntry.downloadId)
        assertEquals(VodDownloadEntity.STATUS_PAUSED, dao.getById(pauseEntry.downloadId)?.status)
        // pause() joined VodDownloadManager's inner withContext(ioDispatcher) job; await the outer Dispatchers.IO async wrapper completion.
        withContext(Dispatchers.Default) { withTimeout(2_000L) { dlJob.join() } }
        assertTrue(dlJob.isCompleted, "pause() must cancelAndJoin active download job without blocking")

        // C) LanOnboardingServer DRAFT_IDS excludes secret fields
        val server = LanOnboardingServer(onAddSource = { _, _ -> "ok" }, onImportBackupJson = { "ok" })
        val html = server.buildSetupHtml("en")
        val draftIds = html.substringAfter("var DRAFT_IDS = [").substringBefore("];")
        for (secretField in listOf("'pin'", "'xPass'", "'portalPass'", "'hdrVal'", "'dspPass'", "'jfPass'", "'smbPass'", "'bakPass'")) {
            assertFalse(draftIds.contains(secretField), "DRAFT_IDS must exclude secret field $secretField")
        }
        assertTrue(draftIds.contains("'preset'"))
    }

    @Test
    fun smartChannelMapperEmptyCallsignAndOutboxBlankUuidAndTmdbNegativeCacheAndChunkedPrefDelete() = runTest {
        // A) SmartChannelMapper does not let empty callsign bypass allowedCs city regex check
        val dallasMetro = MetroRegionConfig(
            key = "DALLAS",
            displayName = "Dallas / Fort Worth",
            region = "South",
            cities = listOf("DALLAS"),
            callSigns = mapOf("FOX" to listOf("KDFW")),
        )
        val prefs = UserMarketPrefs(
            primaryMetroKeys = setOf("DALLAS"),
            regionalMetroKeys = emptySet(),
            enabledRegions = setOf("South"),
            allMetros = listOf(dallasMetro),
        )
        val rawSrc = PlaylistSourceEntity(
            id = "src-raw",
            name = "Raw",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            includeUnmatchedGroups = false,
        )
        val emptyCsLocal = MappedChannelCandidate(
            streamRef = "xtream:live:901.ts",
            tvgId = "",
            tvgName = "US| DALLAS WEATHER",
            title = "US| DALLAS WEATHER",
            rawGroup = "US| LOCALS",
            channelNumber = null,
            logoUrl = "",
        )
        val mapped = SmartChannelMapper.buildChannelEntitiesForSource(rawSrc, listOf(emptyCsLocal), 1_750_000_000L, prefs)
        assertTrue(mapped.none { it.bucket == "Local TV" || it.bucket == "Regional TV" })

        // B) VodMetadataEnricher persists 24h negative cache on 404/empty search
        var tmdbCalls = 0
        var nowSec = 1_700_000_000L
        val memCache = LinkedHashMap<String, VodMetadataCacheEntity>()
        val cacheDao = object : VodMetadataCacheDao {
            override suspend fun getByKey(cacheKey: String) = memCache[cacheKey]
            override suspend fun upsert(entity: VodMetadataCacheEntity) { memCache[entity.cacheKey] = entity }
            override suspend fun pruneOlderThan(cutoffSec: Long) { memCache.entries.removeAll { it.value.fetchedAtEpochSec < cutoffSec } }
            override suspend fun deleteAll() { memCache.clear() }
        }
        val enricher = VodMetadataEnricher(
            cacheDao = cacheDao,
            nowEpochSec = { nowSec },
            tmdbConfigProvider = { TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-tok") },
            rawExecutor = { spec ->
                tmdbCalls++
                HttpRawResponse(code = 404, finalUrl = spec.url, bodyBytes = ByteArray(0), bodyText = "{}")
            },
        )
        assertNull(enricher.enrichOrGetCached(VodKind.MOVIE, "Nonexistent Film", "2024"))
        assertEquals(1, tmdbCalls)
        // Within 24h negative cache TTL -> zero additional network calls
        nowSec += 3_600L
        assertNull(enricher.enrichOrGetCached(VodKind.MOVIE, "Nonexistent Film", "2024"))
        assertEquals(1, tmdbCalls)
        // After 24h TTL -> retries TMDB
        nowSec += VodMetadataEnricher.NEGATIVE_CACHE_TTL_SEC
        assertNull(enricher.enrichOrGetCached(VodKind.MOVIE, "Nonexistent Film", "2024"))
        assertEquals(2, tmdbCalls)

        // C) PlexOfflineOutboxSyncer never borrows active managed Home user's token for blank plexUserUuid
        val tempDir = Files.createTempDirectory("dialbird-iter1-db-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val seenTokens = CopyOnWriteArrayList<String>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                seenTokens.add(req.header("X-Plex-Token").orEmpty())
                val body = if ("/library/metadata/" in req.url.toString()) {
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"77","type":"movie","title":"T","viewOffset":0}]}}"""
                } else ""
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof-blank",
                    plexUserUuid = "",
                    serverMachineId = "mach-1",
                    ratingKey = "77",
                    positionMs = 10_000L,
                    durationMs = 60_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            val cfgNoOwner = PlexConfig(
                enabled = true,
                accountToken = "tok-acct",
                serverAccessToken = "tok-srv",
                ownerUserUuid = "",
                activeHomeUserUuid = "u-kid",
                homeUserTokens = mapOf("u-kid" to "tok-kid"),
                clientIdentifier = "cid-1",
                serverMachineId = "mach-1",
                wanBaseUrls = listOf(baseUrl),
            )
            assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, PlexClient(IptvHttpClient(okClient)), cfgNoOwner, baseUrl, "Test", { 5_000L }))
            assertTrue(seenTokens.isEmpty())

            val cfgWithOwner = cfgNoOwner.copy(
                ownerUserUuid = "u-owner",
                homeUserTokens = mapOf("u-owner" to "tok-owner", "u-kid" to "tok-kid"),
            )
            assertEquals(1, PlexOfflineOutboxSyncer.flushPending(db, PlexClient(IptvHttpClient(okClient)), cfgWithOwner, baseUrl, "Test", { 6_000L }))
            assertTrue(seenTokens.isNotEmpty())
            assertTrue(seenTokens.all { it == "tok-owner" }, "Must use owner token, never tok-kid: $seenTokens")

            // D) ChannelPrefDao.deleteByIdsChunked handles > 450 IDs without SQLite bind limit error
            val manyPrefs = (1..1_050).map { i -> ChannelPrefEntity(channelId = "ch_$i") }
            db.channelPrefDao().upsertAll(manyPrefs)
            assertEquals(1_050, db.channelPrefDao().getAll().size)
            db.channelPrefDao().deleteByIdsChunked(manyPrefs.map { it.channelId })
            assertTrue(db.channelPrefDao().getAll().isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun largeFavoriteAndRecentBatchesRespectProfileBoundariesAndDeduplicateQueryIds() = runTest {
        val dir = Files.createTempDirectory("dialbird-profile-batches-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val ids = (1..1050).map { "ch_" + it }
            val fav = db.favoriteDao()
            val recent = db.recentChannelDao()
            for (pid in listOf("a", "b")) {
                fav.upsertAll(ids.map { FavoriteChannelEntity(channelId = it, profileId = pid) })
                recent.upsertAll(ids.map { RecentChannelEntity(channelId = it, lastWatchedEpochSec = 1L, profileId = pid) })
            }
            assertEquals(2100, recent.getByChannelIdsAllProfiles(ids + ids).size)
            fav.deleteByIds(ids, "a")
            recent.deleteByIds(ids, "a")
            assertTrue(fav.getAll("a").isEmpty())
            assertTrue(recent.getRecents(1100, "a").isEmpty())
            assertEquals(1050, fav.getAll("b").size)
            assertEquals(1050, recent.getRecents(1100, "b").size)
            fav.deleteByIdsAllProfiles(ids)
            recent.deleteByIdsAllProfiles(ids)
            assertTrue(fav.getAll("b").isEmpty())
            assertTrue(recent.getByChannelIdsAllProfiles(ids).isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun parentalGateEffectiveRulesEnforcesKidsBaselineAndPreservesStricterAndAllowlistProfiles() {
        val unlockedOpen = ParentRules(enabled = false, unlocked = true, blockAdult = false, maxRating = null)
        val kidsEmpty = UserProfileEntity(
            id = "kids-empty",
            name = "Kids",
            isKidsProfile = true,
            allowedGroupsJson = "   ",
        )
        val effKids = ParentalGate.effectiveRules(unlockedOpen, kidsEmpty)
        assertTrue(effKids.enabled)
        assertFalse(effKids.unlocked)
        assertTrue(effKids.restricted)
        assertTrue(effKids.blockAdult)
        assertEquals(ParentalGate.KIDS_DEFAULT_MAX_RATING, effKids.maxRating)

        // Rating ceiling blocks TV-14 / R / Adult while allowing TV-PG / G
        assertTrue(ParentalGate.allowsVodCategory("Kids", effKids, contentRating = "TV-PG"))
        assertTrue(ParentalGate.allowsVodCategory("Family", effKids, contentRating = "G"))
        assertFalse(ParentalGate.allowsVodCategory("Drama", effKids, contentRating = "TV-14"))
        assertFalse(ParentalGate.allowsVodCategory("Movies", effKids, contentRating = "R"))
        assertFalse(ParentalGate.allowsVodCategory("Adult 18+", effKids, contentRating = "G"))
        assertFalse(ParentalGate.allowsVodCategory("Adult 18+", effKids))

        // Stricter explicit maxRating (TV-Y7) is preserved; looser rating (TV-14) tightens to TV-PG
        val stricterParent = ParentRules(enabled = true, unlocked = false, blockAdult = true, maxRating = "TV-Y7")
        assertEquals("TV-Y7", ParentalGate.effectiveRules(stricterParent, kidsEmpty).maxRating)
        val looserParent = ParentRules(enabled = true, unlocked = false, blockAdult = false, maxRating = "TV-14")
        assertEquals(ParentalGate.KIDS_DEFAULT_MAX_RATING, ParentalGate.effectiveRules(looserParent, kidsEmpty).maxRating)

        // A live group allowlist must preserve the Kids rating and handoff policy.
        val kidsWithAllowlist = kidsEmpty.copy(id = "kids-allow", allowedGroupsJson = "[\"Kids\",\"Animation\"]")
        val allowlistedRules = ParentalGate.effectiveRules(unlockedOpen, kidsWithAllowlist)
        assertEquals(effKids, allowlistedRules)
        assertFalse(ParentalGate.allowsExternalHandoff(allowlistedRules))
        assertFalse(ParentalGate.allowsRating("Adult 18+", allowlistedRules.copy(maxRating = null)))

        // Non-kids profile leaves rules unchanged
        val adultProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult", isKidsProfile = false)
        assertEquals(unlockedOpen, ParentalGate.effectiveRules(unlockedOpen, adultProfile))
    }

    @Test
    fun c03ParentalGateRatingCeilingFailsClosedForBlankAndForeignRatingSystems() {
        val kids = ParentalGate.effectiveRules(
            ParentRules(),
            UserProfileEntity(id = "kids-c03", name = "Kids", isKidsProfile = true),
        )
        assertTrue(ParentalGate.hasRatingCeiling(kids))

        // Blank or unmappable ratings fail closed under a ceiling.
        assertFalse(ParentalGate.allowsRating(null, kids))
        assertFalse(ParentalGate.allowsRating("", kids))
        assertFalse(ParentalGate.allowsRating("   ", kids))
        assertFalse(ParentalGate.allowsRating("Approved", kids))
        // IPTV providers put IMDb-style scores in the rating field; a bare score is not an age.
        assertFalse(ParentalGate.allowsRating("7", kids))
        assertFalse(ParentalGate.allowsRating("7.2", kids))

        // Country/board-prefixed and age-number systems above the Kids ceiling are blocked.
        listOf(
            "FSK-18", "FSK 16", "FSK18", "GB-18", "gb/15", "BBFC 18", "nz/R18", "NZ-R16", "ca/18A", "ca/14A",
            "au/MA15+", "au/R18+", "au/M", "de/16", "MPAA R", "Rated R", "TV-MA", "TV-14", "PG-13", "R", "-16",
        ).forEach { assertFalse(ParentalGate.allowsRating(it, kids), it) }

        // Ratings within the Kids ceiling stay allowed.
        listOf(
            "TV-PG", "PG", "G", "TV-Y7", "TV-G", "U", "gb/U", "GB-PG", "au/G", "ca/PG", "nz/G", "FSK-0", "FSK 6", "de/0",
        ).forEach { assertTrue(ParentalGate.allowsRating(it, kids), it) }

        // Category-only checks skip the rating; an explicit item rating of null/blank fails closed.
        assertTrue(ParentalGate.allowsVodCategory("Kids", kids))
        assertFalse(ParentalGate.allowsVodCategory("Kids", kids, contentRating = null))
        assertFalse(ParentalGate.allowsVodCategory("Kids", kids, contentRating = ""))
        assertFalse(ParentalGate.allowsVodCategory("Kids", kids, contentRating = "GB-18"))
        assertTrue(ParentalGate.allowsVodCategory("Kids", kids, contentRating = "gb/PG"))

        // A PG-13 ceiling maps foreign 12/14 tiers below it and 18 tiers above it.
        val pg13 = ParentRules(enabled = true, unlocked = false, maxRating = "PG-13")
        assertTrue(ParentalGate.allowsRating("gb/12A", pg13))
        assertTrue(ParentalGate.allowsRating("ca/14A", pg13))
        assertTrue(ParentalGate.allowsRating("NZ-R13", pg13))
        assertFalse(ParentalGate.allowsRating("ca/18A", pg13))
        assertFalse(ParentalGate.allowsRating("nz/R18", pg13))
        assertFalse(ParentalGate.allowsRating("FSK-18", pg13))

        // An unmappable ceiling cannot be compared, so it fails closed too.
        assertFalse(ParentalGate.allowsRating("PG", ParentRules(enabled = true, unlocked = false, maxRating = "???")))

        // Restricted rules without a ceiling still allow unrated items (adult filter still applies).
        val noCeiling = ParentRules(enabled = true, unlocked = false, blockAdult = true)
        assertFalse(ParentalGate.hasRatingCeiling(noCeiling))
        assertTrue(ParentalGate.allowsRating("", noCeiling))
        assertTrue(ParentalGate.allowsVodCategory("Movies", noCeiling, contentRating = null))
        assertFalse(ParentalGate.allowsRating("TV-MA", noCeiling))

        // Unrestricted profiles are unaffected.
        val open = ParentRules()
        assertTrue(ParentalGate.allowsRating(null, open))
        assertTrue(ParentalGate.allowsRating("FSK-18", open))
        assertTrue(ParentalGate.allowsVodCategory("Movies", open, contentRating = ""))
        val unlockedParent = ParentRules(enabled = true, unlocked = true, maxRating = "TV-PG")
        assertTrue(ParentalGate.allowsRating("", unlockedParent))

        // Episode -> series fallback.
        assertEquals("TV-PG", ParentalGate.effectiveItemRating("", "TV-PG"))
        assertEquals("TV-PG", ParentalGate.effectiveItemRating(null, " TV-PG "))
        assertEquals("TV-MA", ParentalGate.effectiveItemRating("TV-MA", "TV-PG"))
        assertEquals("", ParentalGate.effectiveItemRating(" ", null))
        assertTrue(ParentalGate.allowsRating(ParentalGate.effectiveItemRating(" ", "TV-Y"), kids))
        assertFalse(ParentalGate.allowsRating(ParentalGate.effectiveItemRating("", "au/MA15+"), kids))

        // Slash-formatted review scores fail closed under a rating ceiling while board/country slash codes still resolve.
        listOf("7.5/10", "8/10", "4/5", "85/100", "US/7.5/10").forEach { score ->
            assertFalse(ParentalGate.allowsRating(score, kids), "Review score must fail closed: $score")
        }
        assertTrue(ParentalGate.allowsRating("US/TV-PG", kids))
        assertFalse(ParentalGate.allowsRating("DE/FSK 12", kids))
        assertTrue(ParentalGate.allowsRating("DE/FSK 12", pg13))
        assertTrue(ParentalGate.allowsRating("UK/12A", pg13))
        assertTrue(ParentalGate.allowsRating("NZ/RP13", pg13))
        assertTrue(ParentalGate.allowsRating("BBFC 12A", pg13))
        assertTrue(ParentalGate.allowsRating("US: PG-13", pg13))
        // P0-02: BBFC 15 / FSK 16 belong above PG-13 (rank 4 = R/TV-MA tier).
        assertFalse(ParentalGate.allowsRating("UK: 15", pg13))
        assertTrue(ParentalGate.allowsRating("UK: 15", ParentRules(enabled = true, maxRating = "R")))
        assertTrue(ParentalGate.allowsRating("AU: G", kids))
        assertTrue(ParentalGate.allowsRating("CA: 14A", pg13))
        assertTrue(ParentalGate.allowsRating("DE: 12", pg13))
        assertTrue(ParentalGate.allowsRating("Rated PG", kids))

        // V-Chip content descriptors and Australian MA descriptor suffixes normalize without stripping rating tokens.
        listOf("MA-L", "AU/MA-L", "TV-MA-L", "TV-14-DLSV").forEach { blocked ->
            assertFalse(ParentalGate.allowsRating(blocked, kids), "Must block under Kids ceiling: $blocked")
        }
        assertFalse(ParentalGate.allowsRating("TV-MA-L", noCeiling))
        assertTrue(ParentalGate.allowsRating("TV-14-DLSV", pg13))
        listOf("TV-PG-L", "TV-PG-V", "TV-PG-DLSV", "TV-PG L", "TV-Y7 FV").forEach { allowed ->
            assertTrue(ParentalGate.allowsRating(allowed, kids), "Must allow under Kids TV-PG ceiling: $allowed")
        }
        val tvY7Ceiling = ParentRules(enabled = true, unlocked = false, maxRating = "TV-Y7")
        assertTrue(ParentalGate.allowsRating("TV-Y7 FV", tvY7Ceiling))
        assertFalse(ParentalGate.allowsRating("TV-PG-L", tvY7Ceiling))
        assertEquals("TV-PG", ParentalGate.stricterMaxRating("TV-MA-L", "TV-PG"))
        assertEquals("TV-PG", ParentalGate.effectiveRules(ParentRules(enabled = true, maxRating = "TV-MA-L"), UserProfileEntity(id = "kids-vchip", name = "Kids", isKidsProfile = true)).maxRating)
    }

    @Test
    fun vodDownloadManagerHttp200OverwritesStalePartInsteadOfSplicing() = runTest {
        val fs = FakeFileSystem()
        val downloadsDir = "/downloads".toPath().also { fs.createDirectories(it) }
        val dao = V340FakeVodDownloadDao()
        val freshBytes = "FRESH_COMPLETE_MP4_PAYLOAD".encodeToByteArray()
        val seenRanges = CopyOnWriteArrayList<String?>()

        val mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            streamOpener = { url, _, headers, _ ->
                seenRanges.add(headers["Range"])
                HttpBufferedResponse(
                    source = Buffer().write(freshBytes),
                    code = 200,
                    finalUrl = url,
                    contentLength = freshBytes.size.toLong(),
                    etagHeader = "\"etag-200\"",
                )
            },
        )
        val entry = mgr.enqueue(
            downloadId = "http200_overwrite",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m200",
            title = "Http200Movie",
            streamRef = "https://cdn.example.com/m200.mp4",
        )
        val targetPath = entry.localPath.toPath()
        val partPath = mgr.partPathFor(targetPath)
        val ckptPath = mgr.checkpointPathFor(targetPath)
        fs.write(partPath) { writeUtf8("CORRUPT_STALE_PREFIX") }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            ckptPath,
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"etag-200\"", totalBytes = 100L),
        )

        val done = mgr.download(
            downloadId = entry.downloadId,
            request = ResolvedPlaybackRequest("https://cdn.example.com/m200.mp4", StreamUrlResolver.DEFAULT_USER_AGENT),
        )
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
        assertEquals(listOf("bytes=20-"), seenRanges.toList())
        assertEquals(freshBytes.decodeToString(), fs.read(targetPath) { readUtf8() })
        assertEquals(freshBytes.size.toLong(), done.bytesDownloaded)
        assertFalse(fs.exists(partPath))
        assertFalse(fs.exists(ckptPath))
    }
}

private class V340FakeVodDownloadDao : VodDownloadDao {
    private val lock = Any()
    private val map = LinkedHashMap<String, VodDownloadEntity>()

    override fun observeForProfile(profileId: String) =
        kotlinx.coroutines.flow.flowOf(synchronized(lock) { map.values.filter { it.profileId == profileId } })

    override fun observeAll() =
        kotlinx.coroutines.flow.flowOf(synchronized(lock) { map.values.toList() })

    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        synchronized(lock) { map.values.filter { it.profileId == profileId } }

    override suspend fun getAll(): List<VodDownloadEntity> =
        synchronized(lock) { map.values.toList() }

    override suspend fun getById(downloadId: String): VodDownloadEntity? =
        synchronized(lock) { map[downloadId] }

    override suspend fun findByItem(itemKind: String, itemId: String, profileId: String): VodDownloadEntity? =
        synchronized(lock) { map.values.firstOrNull { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId } }

    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        synchronized(lock) { map.values.filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId } }

    override suspend fun upsert(entity: VodDownloadEntity) {
        synchronized(lock) { map[entity.downloadId] = entity }
    }

    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        synchronized(lock) {
            val cur = map[downloadId] ?: return
            map[downloadId] = cur.copy(
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                status = status,
                errorDetail = errorDetail,
                updatedAtEpochMs = updatedAtEpochMs,
            )
        }
    }

    override suspend fun deleteById(downloadId: String) {
        synchronized(lock) { map.remove(downloadId) }
    }

    override suspend fun deleteForProfile(profileId: String) {
        synchronized(lock) { map.entries.removeAll { it.value.profileId == profileId } }
    }
}
