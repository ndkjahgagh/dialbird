package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.RecordingChannelRow
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.ChannelFeedKeys
import com.dialbird.app.vm.ExternalProfilePolicy
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI

class OrderedDesktopRecordingPeersTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun stagedMatchesRetainAmbiguityAndRankOnlyEquivalentFeeds() {
        fun row(id: String, source: String, key: String, priority: Int, order: Int) =
            RecordingChannelRow(1L, priority, order, id, source, key, id, "", "", "", "")
        val first = row("A", "a", "west", 1, 10)
        val match = RecordingMatch("preferred")
        match.offer(first)
        match.offer(row("B", "b", "east", 0, 0))
        assertNull(match.id)
        // A preferred row can resolve even earlier ambiguity. Only its peers can invalidate it.
        match.offer(row("C", "preferred", "west", 10, 3))
        match.offer(row("D", "other", "east", 0, 0))
        assertEquals("C", match.id)
        match.offer(row("E", "preferred", "west", 10, 1))
        assertEquals("E", match.id)
        match.offer(row("F", "preferred", "north", 10, 9))
        assertNull(match.id)
        val equivalent = RecordingMatch(null)
        equivalent.offer(first)
        equivalent.offer(row("B", "b", "west", 0, 99))
        assertEquals("B", equivalent.id)
        val unknown = RecordingMatch(null)
        unknown.offer(first.copy(canonicalKey = ""))
        unknown.offer(first.copy(channelId = "B", canonicalKey = ""))
        assertNull(unknown.id)
    }

    @Test
    fun recycledIdChoosesPreferredProviderAcrossRoomPagesAndRejectsAmbiguousLegacyGuideIds() = runBlocking {
        val paths = WindowsPlatformPaths.detect(temp.newFolder()).ensureDirectories()
        seedCompanionOwner(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val prefs = WindowsPreferencesStore(paths)
            val parental = ParentalControls(prefs.openParentalStore(paths))
            val now = System.currentTimeMillis()
            val handler = CompanionScheduleHandler(
                paths = paths, prefs = prefs, creds = DesktopCredentialStore(paths.asDesktopPaths()),
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths), json = Json, allowLoopback = false,
                scheduleWindowsTasks = false, nowMsProvider = { now }, scheduleLock = Any(), getDatabase = { db },
                loadPolicy = { ExternalProfilePolicy.load(it, UserProfileEntity.DEFAULT_ID, parental) },
                canAccessRecording = { _, _, _, _ -> true },
            )
            for ((priority, id) in listOf("first", "other", "preferred", "disabled").withIndex()) {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(id, id, SourceType.M3U_PLAYLIST.name,
                        ClassificationMode.CURATED_PASSTHROUGH.name, enabled = id != "disabled", priority = priority),
                )
            }
            val template = ChannelEntity(
                "first-0", "first", "https://example.invalid/feed", title = "Local Sport",
                canonicalKey = "west", tvgId = "Local", tvgIdLower = "local", visibility = "visible",
            )
            val preferred = template.copy(channelId = "chosen", sourceId = "preferred", canonicalKey = "east")
            val channels = List(256) { i -> template.copy(channelId = "first-" + i, sortOrder = i) } + listOf(
                template.copy(channelId = "recycled", sourceId = "preferred", title = "Unrelated",
                    canonicalKey = "wrong", tvgId = "other", tvgIdLower = "other"),
                template.copy(channelId = "other-feed", sourceId = "other", canonicalKey = "north"),
                preferred,
                template.copy(channelId = "off", sourceId = "disabled", canonicalKey = "south"),
            )
            val dao = db.channelDao()
            dao.insertBatch(channels)
            val firstPage = dao.recordingTvgPage("local", Long.MIN_VALUE)
            assertEquals(256, firstPage.size)
            assertEquals(listOf("other-feed", "chosen"), dao.recordingTvgPage("local", firstPage.last().pageKey).map { it.channelId })
            val oldKey = ChannelFeedKeys.previousCanonicalKey(preferred)
            check(oldKey.isNotBlank() && oldKey != preferred.canonicalKey)
            var slot = 0
            fun request(id: String, source: String, feed: String = "", tvg: String = "LOCAL"): Int {
                val start = now + ++slot * 600_000L
                val body = CompanionScheduleRequest(
                    id = id, sourceId = source, channelId = "recycled", channelTitle = "Local Sport",
                    tvgId = tvg, feedKey = feed, title = "Match", startMs = start, endMs = start + 120_000L,
                )
                val output = ByteArrayOutputStream()
                val payload = Json.encodeToString(CompanionScheduleRequest.serializer(), body).toByteArray()
                handler.handleSchedule(CompanionHttpRequest("POST", "/api/dvr/recordings/schedule", emptyMap(), payload), output)
                return output.toString("UTF-8").substringAfter("HTTP/1.1 ").substringBefore(' ').toInt()
            }
            assertEquals(201, request("by-guide", "preferred"))
            assertEquals("chosen", db.recordingDao().find("by-guide")?.channelId)
            assertEquals(201, request("by-key", "preferred", feed = oldKey))
            assertEquals("chosen", db.recordingDao().find("by-key")?.channelId)
            assertEquals(201, request("by-title", "preferred", tvg = ""))
            assertEquals("chosen", db.recordingDao().find("by-title")?.channelId)
            assertEquals(409, request("ambiguous", "missing"))
            assertNull(db.recordingDao().find("ambiguous"))
            dao.insertBatch(listOf(preferred.copy(channelId = "duplicate", canonicalKey = "regional")))
            assertEquals(409, request("also-ambiguous", "preferred"))
            assertNull(db.recordingDao().find("also-ambiguous"))
        } finally {
            db.close()
        }
    }

    @Test fun roomBackedPlanPreservesMirrorOrderAndRechecksVisibilityBeforeFailover() = runBlocking {
        val paths = WindowsPlatformPaths.detect(temp.newFolder()).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore(paths.asDesktopPaths())
        seedCompanionOwner(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val channels = mutableListOf<ChannelEntity>()
            for ((index, id) in listOf("main", "a", "b", "c").withIndex()) {
                val secrets = SourceSecrets(
                    xtreamBaseUrl = "https://$id.example.invalid",
                    xtreamBackupBaseUrl = "https://mirror-$id.example.invalid",
                    xtreamUsername = "viewer-$id", xtreamPassword = "test",
                    streamStorageKey = StreamFieldCipher.newKey(),
                )
                creds.setSecrets(id, secrets)
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(id, id, SourceType.XTREAM.name,
                        ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true, maxConnections = 1),
                )
                channels += ChannelEntity(
                    channelId = id, sourceId = id, title = "Live $id",
                    streamRef = StreamFieldCipher(secrets.streamStorageKey).seal("xtream:live:${index + 1}.ts"),
                )
            }
            db.channelDao().insertBatch(channels)
            db.channelPrefDao().upsert(ChannelPrefEntity("main").withBackupChain(listOf("c", "a", "b")))
            val now = System.currentTimeMillis()
            val recording = Recording(
                id = "ordered", channelId = "main", sourceId = "main", channelTitle = "Live main", feedKey = "",
                title = "Game", groupKey = "Sports", startMs = now - 500, endMs = now + 60_000,
                status = Recording.ACTIVE,
            )
            db.recordingDao().insert(recording)
            val plan = checkNotNull(DvrStreamRequestResolver(paths, false).resolveRequest(recording, db, creds, prefs) {})
            assertEquals("main.example.invalid", URI(plan.primary.url).host)
            db.channelPrefDao().upsert(ChannelPrefEntity("a", hidden = true))
            fun next() = URI(checkNotNull(plan.backupProvider()).url).host
            assertEquals("mirror-main.example.invalid", next())
            assertEquals("c.example.invalid", next())
            assertEquals("main", db.recordingDao().find(recording.id)?.sourceId)
            plan.backupAccepted()
            assertEquals("c", db.recordingDao().find(recording.id)?.sourceId)
            assertEquals("mirror-c.example.invalid", next())
            assertEquals("b.example.invalid", next())
            assertEquals("mirror-b.example.invalid", next())
            assertNull(plan.backupProvider())
        } finally {
            db.close()
        }
    }
}
