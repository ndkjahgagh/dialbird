package com.dialbird.app.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.FileLocalDocumentOpener
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.sports.GuideSummaryCache
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class V343InMemorySecrets : SourceSecretProvider {
    private val secrets = ConcurrentHashMap<String, SourceSecrets>()
    private val pending = ConcurrentHashMap.newKeySet<String>()

    override fun getSecrets(sourceId: String): SourceSecrets = secrets[sourceId] ?: SourceSecrets()
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        this.secrets[sourceId] = secrets
    }
    override fun deleteSecrets(sourceId: String) {
        secrets.remove(sourceId)
    }
    override fun allSecrets(): Map<String, SourceSecrets> = secrets.toMap()
    override fun markPendingDeletion(id: String) {
        pending.add(id)
    }
    override fun pendingDeletions(): Set<String> = pending.toSet()
    override fun clearPendingDeletion(id: String) {
        pending.remove(id)
    }
}

/** v3.4.3 regressions for D-03 (local playlist files on Desktop), D-30 (M3U extensions) and D-55 (header EPG). */
class V343SyncM3uLocalAndExtensionsTest {

    private val extensionPlaylist = """
        #EXTM3U tvg-shift="-5"
        #EXTINF:-1 tvg-id="news.us" group-title="News",News One
        https://cdn.example.invalid/live/news.m3u8|Cookie=sid=abc123&Origin=https://site.example.invalid
        #EXTVLCOPT:http-cookie=token=xyz
        #EXTINF:-1 tvg-id="sports.us" tvg-shift="2" catchup="default" catchup-days="3" catchup-source="https://archive.example.invalid/sports?utc={utc}" catchup-correction="-0.5" group-title="Sports",Sports Two
        https://cdn.example.invalid/live/sports.m3u8
    """.trimIndent()

    // ---- D-55 ----

    // D-03 review: references naming another machine must be recognised without touching the file system.
    @Test
    fun remoteShareReferencesAreDetectedWithoutResolving() {
        val remote = listOf(
            "\\\\192.168.1.50\\share\\x.m3u",
            "  \\\\192.168.1.50\\share\\x.m3u  ",
            "\\\\?\\UNC\\192.168.1.50\\share\\x.m3u",
            "//192.168.1.50/share/x.m3u",
            "/\\192.168.1.50\\share\\x.m3u",
            "file://192.168.1.50/share/x.m3u",
            "FILE://nas.example.invalid/share/x.m3u",
            "file://user@192.168.1.50/share/x.m3u",
            "file:////192.168.1.50/share/x.m3u",
            "file:\\\\192.168.1.50\\share\\x.m3u",
        )
        for (raw in remote) assertTrue(LocalPlaylistReference.isRemoteShare(raw), raw)
        val local = listOf(
            "C:\\Users\\me\\list.m3u",
            "C:/Users/me/list.m3u",
            "/home/me/list.m3u",
            "file:/C:/Users/me/list.m3u",
            "file:///C:/Users/me/list.m3u",
            "file:///home/me/list.m3u",
            "file://localhost/C:/Users/me/list.m3u",
            "content://com.android.providers/document/1",
            "https://example.invalid/list.m3u",
            "",
        )
        for (raw in local) assertFalse(LocalPlaylistReference.isRemoteShare(raw), raw)
    }

    @Test
    fun declaredStationBeatsDurationOnlyVodHeuristic() {
        val ctx = StreamUrlResolver.buildRedactionContext("src", SourceSecrets())
        val parsed = M3uStreamParser.parse(
            """#EXTM3U
                |#EXTINF:60 radio="true",Station
                |https://cdn.example.invalid/live
                |#EXTINF:60 radio="false",Archive
                |https://cdn.example.invalid/archive
            """.trimMargin(),
            ctx,
        )
        assertEquals("Station", parsed.candidates.single().title)
        assertTrue(parsed.entryExtensionsByStreamRef.values.single().declaredRadio)
    }

    @Test
    fun headerTvgUrlAloneIsDiscovered() {
        val ctx = StreamUrlResolver.buildRedactionContext("src", SourceSecrets())
        val parsed = M3uStreamParser.parse(
            "#EXTM3U tvg-url=\"https://epg.example.invalid/guide.xml\"\n#EXTINF:-1,Ch\nhttps://cdn.example.invalid/a.m3u8",
            ctx,
        )
        assertEquals(listOf("https://epg.example.invalid/guide.xml"), parsed.discoveredEpgUrls)
    }

    @Test
    fun headerEpgAttributesAreUnionedDeduplicatedAndCapped() {
        val ctx = StreamUrlResolver.buildRedactionContext("src", SourceSecrets())
        val header = "#EXTM3U x-tvg-url=\"https://a.example.invalid/1.xml,https://b.example.invalid/2.xml\" " +
            "url-tvg=\"https://c.example.invalid/3.xml,https://a.example.invalid/1.xml\" " +
            "tvg-url=\"https://d.example.invalid/4.xml,https://e.example.invalid/5.xml\""
        val stats = M3uStreamParser.parseStreaming("$header\n#EXTINF:-1,Ch\nhttps://cdn.example.invalid/a.m3u8", ctx) { }
        assertEquals(
            listOf(
                "https://a.example.invalid/1.xml",
                "https://b.example.invalid/2.xml",
                "https://c.example.invalid/3.xml",
                "https://d.example.invalid/4.xml",
            ),
            stats.discoveredEpgUrls,
        )
    }

    // ---- D-30 (parser -> candidate) ----

    @Test
    fun streamingParserCarriesShiftCorrectionCookieAndOriginOnCandidates() {
        val ctx = StreamUrlResolver.buildRedactionContext("src", SourceSecrets())
        val out = ArrayList<MappedChannelCandidate>()
        val stats = M3uStreamParser.parseStreaming(extensionPlaylist, ctx) { out += it }
        assertEquals(-300, stats.playlistTvgShiftMinutes)
        assertEquals(2, out.size)
        val news = out[0]
        assertEquals(-300, news.tvgShiftMinutes, "header tvg-shift is the per-channel default")
        assertEquals(0, news.catchupCorrectionMinutes)
        assertEquals(mapOf("Cookie" to "sid=abc123", "Origin" to "https://site.example.invalid"), news.streamHeaders)
        assertEquals("https://cdn.example.invalid/live/news.m3u8", news.streamRef)
        val sports = out[1]
        assertEquals(120, sports.tvgShiftMinutes)
        assertEquals(-30, sports.catchupCorrectionMinutes)
        assertEquals(mapOf("Cookie" to "token=xyz"), sports.streamHeaders)
    }

    @Test
    fun storedStreamHeadersRoundTripOnlyAllowListedNames() {
        val encoded = StoredStreamHeaders.encode(
            mapOf("cookie" to "a=1; b=2", "ORIGIN" to "https://o.example.invalid", "Authorization" to "Bearer x", "X-Evil" to "1"),
        )
        assertEquals("Cookie: a=1; b=2\nOrigin: https://o.example.invalid", encoded)
        assertEquals(mapOf("Cookie" to "a=1; b=2", "Origin" to "https://o.example.invalid"), StoredStreamHeaders.decode(encoded))
        assertEquals("", StoredStreamHeaders.encode(mapOf("Cookie" to "\r\n")))
        assertEquals(emptyMap(), StoredStreamHeaders.decode("Authorization: Bearer x"))
    }

    // ---- D-03 ----

    @Test
    fun localPlaylistReferencesAreClassified() {
        assertTrue(LocalPlaylistReference.isLocal("content://media/1"))
        assertTrue(LocalPlaylistReference.isLocal("file:/C:/Users/me/list.m3u"))
        assertTrue(LocalPlaylistReference.isLocal("C:\\Users\\me\\list.m3u"))
        assertTrue(LocalPlaylistReference.isLocal("D:/lists/list.m3u"))
        assertTrue(LocalPlaylistReference.isLocal("\\\\nas\\share\\list.m3u"))
        assertTrue(LocalPlaylistReference.isLocal("/home/me/list.m3u"))
        assertFalse(LocalPlaylistReference.isLocal("https://example.invalid/list.m3u"))
        assertFalse(LocalPlaylistReference.isLocal("http://192.168.1.50/list.m3u"))
        assertFalse(LocalPlaylistReference.isLocal(""))
        assertFalse(
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceType.M3U_PLAYLIST,
                SourceSecrets(playlistUrl = "C:\\lists\\local.m3u"),
            ),
            "P0-08: local playlists must NOT receive automatic private-LAN trust without explicit user opt-in",
        )
        assertTrue(
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceType.M3U_PLAYLIST,
                SourceSecrets(playlistUrl = "C:\\lists\\local.m3u", allowPrivateLanForLocalPlaylist = true),
            ),
            "P0-08: local playlists allow LAN streams when user explicitly opts in",
        )
    }

    @Test
    fun fileOpenerResolvesPickerUrisAndTypedPathsButRejectsDirectoriesAndMissingFiles() {
        val dir = Files.createTempDirectory("dialbird v343 local ").toFile()
        try {
            val file = File(dir, "my list.m3u").apply { writeText("#EXTM3U\n") }
            val opener = FileLocalDocumentOpener()
            val pickerUri = file.toURI().toString() // what the desktop file picker stores (file:/...%20...)
            assertTrue(opener.handles(pickerUri))
            assertTrue(opener.hasPersistedReadPermission(pickerUri))
            assertTrue(opener.hasPersistedReadPermission(file.absolutePath))
            assertEquals("#EXTM3U", opener.openBufferedSource(file.absolutePath)!!.use { it.readUtf8Line() })
            assertEquals(file.canonicalFile, FileLocalDocumentOpener.resolveReadableFile(pickerUri))
            assertFalse(opener.hasPersistedReadPermission(dir.absolutePath), "directories are not playlists")
            assertFalse(opener.hasPersistedReadPermission(File(dir, "missing.m3u").absolutePath))
            assertNull(opener.openBufferedSource(File(dir, "missing.m3u").absolutePath))
            assertFalse(opener.handles("content://media/1"))
            assertFalse(opener.handles("https://example.invalid/list.m3u"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- D-03 + D-30 end to end through the real sync path ----

    @Test
    fun localFilePlaylistSyncsAndPersistsShiftCorrectionAndHeadersThatReachPlayback() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v343-sync-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val playlist = File(dir, "local list.m3u").apply { writeText(extensionPlaylist) }
            val secrets = V343InMemorySecrets()
            secrets.setSecrets("src-local", SourceSecrets(playlistUrl = playlist.toURI().toString()))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-local",
                    name = "Local",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )
            val repo = SyncRepository(db = db, secretProvider = secrets, localDocumentOpener = FileLocalDocumentOpener())
            val summary = repo.syncAllEnabledSources()
            assertEquals(0, summary.failedSources, summary.errorMessages.joinToString())
            assertEquals(1, summary.syncedSources)
            assertEquals("", db.playlistSourceDao().getById("src-local")!!.lastSyncError)

            val rows = db.channelDao().getBySource("src-local").associateBy { it.tvgId }
            val news = assertNotNull(rows["news.us"])
            val sports = assertNotNull(rows["sports.us"])
            assertEquals(-300, news.tvgShiftMinutes)
            assertEquals(120, sports.tvgShiftMinutes)
            assertEquals(-30, sports.catchupCorrectionMinutes)
            assertTrue(StreamFieldCipher.isSealed(news.streamHeadersRef), "cookies are sealed at rest")
            assertFalse("sid=abc123" in news.streamHeadersRef)

            val stored = secrets.getSecrets("src-local")
            val source = db.playlistSourceDao().getById("src-local")
            val live = StreamUrlResolver.resolveLivePlayback(news, source, stored)
            assertEquals("https://cdn.example.invalid/live/news.m3u8", live.url)
            assertEquals("sid=abc123", live.headers["Cookie"])
            assertEquals("https://site.example.invalid", live.headers["Origin"])
            assertEquals("token=xyz", StreamUrlResolver.resolveLivePlayback(sports, source, stored).headers["Cookie"])

            // catchup-correction (-30 min, negated per M63 to +30 min) shifts the archive start used in the catch-up URL.
            val start = 1_796_428_800L
            val program = EpgProgramEntity(sourceId = "src-local", tvgIdLower = "sports.us", startEpochSec = start, endEpochSec = start + 3600L, title = "Game")
            val catchup = assertNotNull(
                StreamUrlResolver.resolveCatchupPlayback(sports, program, source, stored, nowEpochSec = start + 7200L),
            )
            assertTrue(catchup.url.contains("utc=${start + 1800L}"), catchup.url)
            // AND-PARITY-4: the catch-up archive is on another host than the live entry, so its cookie stays home.
            assertTrue(catchup.url.startsWith("https://archive.example.invalid/"), catchup.url)
            assertNull(catchup.headers["Cookie"])

            // tvg-shift is applied as a per-channel guide display offset.
            val shifted = GuideSummaryCache.resolveProgramsByChannel(
                channels = listOf(sports),
                programs = listOf(program),
                channelPrefs = emptyMap(),
                sourcesById = mapOf("src-local" to source!!),
            )[sports.channelId].orEmpty().single()
            assertEquals(start + 7200L, shifted.startEpochSec)
            assertEquals(start, shifted.providerStartEpochSec())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun unreadableLocalPlaylistFailsWithLocalizedLocalDocumentErrorInsteadOfHttpSchemeError() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v343-missing-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val secrets = V343InMemorySecrets()
            secrets.setSecrets("src-missing", SourceSecrets(playlistUrl = File(dir, "gone.m3u").absolutePath))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-missing",
                    name = "Missing",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )
            // No opener at all (e.g. a host that never wired one): still a local-document error, not OkHttp's.
            val summary = SyncRepository(db = db, secretProvider = secrets).syncAllEnabledSources()
            assertEquals(1, summary.failedSources)
            val err = db.playlistSourceDao().getById("src-missing")!!.lastSyncError
            assertFalse("scheme" in err.lowercase(), err)
            assertTrue(err.isNotBlank())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // ---- D-30 schema migration ----

    @Test
    fun migration10To11AddsExtensionColumnsAndForcesM3uRefetch() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v343-mig-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            val schema = Json.parseToJsonElement(
                File("schemas/com.dialbird.app.data.db.DialbirdDatabase/10.json").readText(),
            ).jsonObject["database"]!!.jsonObject
            val conn = BundledSQLiteDriver().open(dbFile.absolutePath)
            try {
                for (entity in schema["entities"]!!.jsonArray) {
                    val obj = entity.jsonObject
                    val table = obj["tableName"]!!.jsonPrimitive.content
                    conn.execSQL(obj["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    obj["indices"]?.jsonArray?.forEach { idx ->
                        conn.execSQL(idx.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    }
                }
                for (q in schema["setupQueries"]!!.jsonArray) conn.execSQL(q.jsonPrimitive.content)
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES ('m3u', 'M3U', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 0, 0, '', " +
                        "'\"etag-1\"', 'Mon, 01 Jan 2024 00:00:00 GMT', 'e', 'l', '')",
                )
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES ('xt', 'XT', 'XTREAM', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 0, 0, '', " +
                        "'keep', 'keep-lm', 'e', 'l', '')",
                )
                conn.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) " +
                        "VALUES ('ch1', 'm3u', 'ref', '', '', '', 'Kept', '', '', 'visible', '', '', '', '', '', 1, 720, 0, '', 0, '', '', '', '', ' ', 0)",
                )
                conn.execSQL("PRAGMA user_version = 10")
            } finally {
                conn.close()
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val ch: ChannelEntity = assertNotNull(db.channelDao().getById("ch1"))
                assertEquals("Kept", ch.title)
                assertEquals(0, ch.tvgShiftMinutes)
                assertEquals(0, ch.catchupCorrectionMinutes)
                assertEquals("", ch.streamHeadersRef)
                val m3u = db.playlistSourceDao().getById("m3u")!!
                assertEquals("", m3u.playlistEtag)
                assertEquals("", m3u.playlistLastModified)
                assertEquals("keep", db.playlistSourceDao().getById("xt")!!.playlistEtag)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v11AndV12SchemasAreExported() {
        val v11 = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/11.json")
        assertTrue(v11.isFile, "Room schema 11.json must be exported for migration testing")
        val text11 = v11.readText()
        assertTrue("`tvgShiftMinutes` INTEGER NOT NULL DEFAULT 0" in text11)
        assertTrue("`catchupCorrectionMinutes` INTEGER NOT NULL DEFAULT 0" in text11)
        assertTrue("`streamHeadersRef` TEXT NOT NULL DEFAULT ''" in text11)

        val v12 = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/12.json")
        assertTrue(v12.isFile, "Room schema 12.json must be exported for migration testing")
        val text12 = v12.readText()
        assertTrue("`feedKey` INTEGER NOT NULL DEFAULT 0" in text12)
    }

    @Test
    fun insecureLiveEntryWarningOnlyAppearsWhenStrictHttpsCredentialsIsEnabled() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v344-strict-https-").toFile()
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val m3u = dir.resolve("http_cred.m3u")
            m3u.writeText(
                """
                #EXTM3U
                #EXTINF:-1 tvg-id="ch1.us" group-title="News",News HTTP
                http://cdn.example.invalid/live/ch1.ts?token=abc1234567890123
                """.trimIndent(),
            )
            val secrets = V343InMemorySecrets()
            secrets.setSecrets("src-strict", SourceSecrets(playlistUrl = m3u.toURI().toString()))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-strict",
                    name = "StrictTest",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
            val repo = SyncRepository(db = db, secretProvider = secrets, localDocumentOpener = FileLocalDocumentOpener())
            val offSummary = repo.syncAllEnabledSources()
            assertEquals(0, offSummary.failedSources, offSummary.errorMessages.joinToString())
            val offRow = assertNotNull(db.playlistSourceDao().getById("src-strict"))
            assertEquals(1, offRow.lastSyncChannelCount)
            assertEquals("", offRow.lastSyncError)

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
            val onSummary = repo.syncAllEnabledSources()
            assertEquals(0, onSummary.failedSources, onSummary.errorMessages.joinToString())
            val onRow = assertNotNull(db.playlistSourceDao().getById("src-strict"))
            assertEquals(1, onRow.lastSyncChannelCount)
            assertTrue(onRow.lastSyncError.contains("HTTPS"), onRow.lastSyncError)
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
            db.close()
            dir.deleteRecursively()
        }
    }
}
