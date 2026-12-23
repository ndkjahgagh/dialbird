package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.toStaging
import kotlinx.coroutines.runBlocking
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class M3uFeedIdentityTest {
    @Test
    fun remapRetainsProfileLinksAndRekeysAlarmsAndCatchupHistory() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val profiles = setOf("parent", "child")
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val mapping = mapOf("old_feed" to "new_feed", "old_primary" to "new_primary")
            val follows = profiles.map { profile ->
                FollowedProgrammeRule(id = "rule_$profile", titleQuery = "News", channelId = "old_feed",
                    profileId = profile, updatedAtEpochMs = 50)
            }
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, follows)
            ChannelGrouping.fromLinksOrNull(mapOf("old_feed" to "old_primary"))!!.save(prefs, "parent")
            ChannelGrouping.fromLinksOrNull(mapOf("old_primary" to "old_primary"))!!.save(prefs, "child")
            assertEquals(mapping.keys, ChannelIdRemapper.preferenceChannelIds(prefs, profiles))
            val reminder = ReminderEntity("follow_rule_parent_old_feed_5000", "News",
                channelId = "old_feed", triggerEpochSec = 4900)
            db.reminderDao().upsert(reminder)
            fun progress(channel: String, profile: String, time: Long) = PlaybackProgressEntity(
                "catchup:$channel:4567", "catchup", "$channel:4567", "News", channel,
                positionMs = time, durationMs = 500, updatedAtEpochMs = time, profileId = profile,
            )
            val dao = db.playbackProgressDao()
            dao.upsertAll(listOf(progress("old_feed", "parent", 50), progress("old_feed", "child", 25),
                progress("new_feed", "parent", 51), progress("new_feed", "child", 20)))
            val effects = db.runInWriteTransaction { ChannelIdRemapper.remapChannelIdsLocked(db, mapping) }
            ChannelIdRemapper.remapPreferences(prefs, profiles, effects.mapping, 100)
            assertEquals(mapOf("new_feed" to "new_primary"), ChannelGrouping.read(prefs, "parent").toLinksMap())
            assertEquals(mapOf("new_primary" to "new_primary"), ChannelGrouping.read(prefs, "child").toLinksMap())
            for (rule in follows) {
                assertEquals(rule.copy(channelId = "new_feed", updatedAtEpochMs = 100),
                    UxPreferencesStore.readFollowedProgrammes(prefs, profileId = rule.profileId).single())
                assertNull(dao.getByKey("catchup:old_feed:4567", rule.profileId))
            }
            assertEquals(51L, dao.getByKey("catchup:new_feed:4567", "parent")?.positionMs)
            assertEquals(25L, dao.getByKey("catchup:new_feed:4567", "child")?.positionMs)
            val updated = reminder.copy(reminderId = "follow_rule_parent_new_feed_5000", channelId = "new_feed")
            assertNull(db.reminderDao().getById(reminder.reminderId))
            assertEquals(updated, db.reminderDao().getById(updated.reminderId))
            assertEquals(mapOf(reminder.reminderId to updated), effects.reminderChanges)
        } finally {
            db.close()
        }
    }

    private val secrets = SourceSecrets(streamStorageKey = StreamFieldCipher.newKey())
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)

    private fun feed(path: String) = ChannelEntity(
        channelId = "candidate-$path", sourceId = "test", streamRef = "https://example.org/$path.ts",
        title = "News", rawGroup = "Local",
    )

    private fun previous() = StoredStreamIdentity(
        channelId = "installed", streamRef = cipher.seal(feed("a").streamRef),
        tvgId = "", title = "News", rawGroup = "Local",
    )

    @Test
    fun insertedSiblingCannotClaimInstalledIdEvenBeforeStaging() {
        val storage = M3uChannelStorage(listOf(previous()), secrets)
        assertNotEquals("installed", storage.prepare(feed("b")).channelId)
        val original = storage.prepare(feed("a"))
        assertEquals("installed", original.channelId)
        assertEquals("dialbird-name:installed", original.tvgIdLower)
    }

    @Test
    fun aSecondHostWithTheSamePathDoesNotDisplaceARotatingFeed() {
        val prior = previous().copy(streamRef = cipher.seal("https://example.org/a.ts?sig=first"))
        val storage = M3uChannelStorage(listOf(prior), secrets)
        val other = feed("b").copy(streamRef = "https://mirror.example.org/a.ts")
        val rotated = feed("a").copy(streamRef = "https://example.org/a.ts?sig=second")
        assertNotEquals("installed", storage.prepare(other).channelId)
        assertEquals("installed", storage.prepare(rotated).channelId)
    }

    @Test
    fun onlyAUniqueMoveRetainsTheInstalledIdAndNameBasedGuideKey() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            suspend fun refresh(vararg paths: String): List<ChannelEntity> {
                val storage = M3uChannelStorage(listOf(previous()), secrets)
                val dao = db.channelDao()
                for (path in paths) {
                    dao.insertStagingBatch(listOf(storage.prepare(feed(path)).toStaging("stage")))
                }
                db.runInWriteTransaction {
                    storage.resolveStagedMoves(db, "stage")
                    dao.commitStagingChannels("stage", "test")
                }
                return dao.getBySource("test")
            }
            val moved = refresh("moved").single()
            assertEquals("installed", moved.channelId)
            assertEquals("dialbird-name:installed", moved.tvgIdLower)
            assertEquals(feed("moved").streamRef, cipher.open(moved.streamRef, allowLegacyPlaintext = false))
            val ambiguous = refresh("b", "c")
            assertEquals(2, ambiguous.size)
            ambiguous.forEach { row ->
                assertNotEquals("installed", row.channelId)
                assertEquals("dialbird-name:" + row.channelId, row.tvgIdLower)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun aRenamedFeedKeepsItsIdOnlyWhenTheAddressIsUnique() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            suspend fun refresh(installedRef: String, vararg incoming: Pair<String, String>): List<ChannelEntity> {
                val prior = previous().copy(streamRef = cipher.seal(installedRef))
                val storage = M3uChannelStorage(listOf(prior), secrets, "test")
                val dao = db.channelDao()
                for ((title, ref) in incoming) {
                    val row = feed(title).copy(streamRef = ref, title = title)
                    dao.insertStagingBatch(listOf(storage.prepareForStaging(row).toStaging("stage")))
                }
                db.runInWriteTransaction {
                    storage.resolveStagedMoves(db, "stage")
                    dao.commitStagingChannels("stage", "test")
                }
                return dao.getBySource("test")
            }
            val url = "https://example.org/a.ts"
            val renamed = refresh(url, "News HD" to url).single()
            assertEquals("installed", renamed.channelId)
            assertEquals("News HD", renamed.title)
            assertEquals("dialbird-name:installed", renamed.tvgIdLower)
            assertEquals("installed", refresh("$url?token=1", "News HD" to "$url?token=2").single().channelId)

            // One address under two titles, or a parameter that may select another channel, proves nothing.
            val shared = refresh(url, "News HD" to url, "News SD" to url)
            assertEquals(2, shared.map { it.channelId }.toSet().size)
            shared.forEach { assertNotEquals("installed", it.channelId) }
            assertNotEquals("installed", refresh("$url?feed=1", "Sports" to "$url?feed=2").single().channelId)
        } finally {
            db.close()
        }
    }

    @Test
    fun aNewStationAtTheOldAddressCannotTakeTheIdOfAStationStillInThePlaylist() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.favoriteDao().upsert(FavoriteChannelEntity("installed", 1L))
            val newcomer = feed("a").copy(title = "Sports")
            val dao = db.channelDao()
            suspend fun commit(storage: M3uChannelStorage, vararg incoming: ChannelEntity): List<ChannelEntity> {
                for (row in incoming) {
                    dao.insertStagingBatch(listOf(storage.prepareForStaging(row).toStaging("stage")))
                }
                db.runInWriteTransaction {
                    storage.resolveStagedMoves(db, "stage")
                    dao.commitStagingChannels("stage", "test")
                }
                return dao.getBySource("test")
            }

            // The original is listed twice, so neither copy proves which one moved.
            val duplicated = commit(M3uChannelStorage(listOf(previous()), secrets, "test"), feed("b"), feed("c"), newcomer)
            assertEquals(setOf("News", "Sports"), duplicated.map { it.title }.toSet())
            assertEquals(3, duplicated.size)
            duplicated.forEach { assertNotEquals("installed", it.channelId) }

            // The original moved and is hidden by the Smart filter. Its saved state follows it.
            val storage = M3uChannelStorage(listOf(previous()), secrets, "test")
            storage.preserveFilteredIds(feed("b"), null)
            assertNotEquals("installed", commit(storage, newcomer).single().channelId)
            val movedId = M3uChannelStorage(emptyList(), secrets, "test").prepare(feed("b")).channelId
            assertEquals(
                mapOf("installed" to movedId),
                storage.filteredRemaps(db, filtered = false, preferenceIds = emptySet()),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun aRenamedFeedHiddenByTheSmartFilterMovesItsSavedStateToTheNewId() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.favoriteDao().upsert(FavoriteChannelEntity("installed", 1L))
            val row = feed("a").copy(title = "News HD")
            suspend fun remaps(vararg siblings: ChannelEntity): Map<String, String> {
                val storage = M3uChannelStorage(listOf(previous()), secrets, "test")
                val candidates = mutableSetOf("installed")
                storage.preserveFilteredIds(row, candidates)
                assertEquals(emptySet<String>(), candidates)
                siblings.forEach { storage.prepareForStaging(it) }
                storage.resolveStagedMoves(db, "stage")
                return storage.filteredRemaps(db, filtered = false, preferenceIds = emptySet())
            }
            assertEquals(setOf("installed"), remaps().keys)
            assertEquals(emptyMap<String, String>(), remaps(row.copy(title = "News SD")))
        } finally {
            db.close()
        }
    }

    @Test
    fun renamedAndRegroupedFeedKeepsUserStateThroughAFullSync() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "test", name = "Local", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            var news = """tvg-id="News.1" group-title="Local",News"""
            val opener = object : LocalDocumentOpener {
                override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(
                    "#EXTM3U\n#EXTINF:-1 $news\n${feed("a").streamRef}\n" +
                        "#EXTINF:-1 tvg-id=\"sports\" group-title=\"Local\",Sports\nhttps://example.org/sports.ts\n",
                )
            }
            db.playlistSourceDao().upsert(source)
            val store = InMemorySecretStore().apply {
                setSecrets(source.id, secrets.copy(playlistUrl = "content://local/test.m3u"))
            }
            val repo = SyncRepository(db = db, secretProvider = store, localDocumentOpener = opener)
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            val installed = db.channelDao().getBySource(source.id)
            val id = installed.single { it.title == "News" }.channelId
            val other = installed.single { it.title == "Sports" }.channelId
            db.favoriteDao().upsert(FavoriteChannelEntity(id, 1L))
            db.recentChannelDao().upsert(RecentChannelEntity(id, 1L))
            val pref = ChannelPrefEntity(channelId = id, customTitle = "My local news")
            val backup = ChannelPrefEntity(channelId = other, backupChannelId = id, backupChannelIdsJson = """["$id"]""")
            db.channelPrefDao().upsertAll(listOf(pref, backup))
            for (change in listOf(
                """tvg-id="News.1" group-title="Local",News Extra""",
                """tvg-id="News.1" group-title="Regional",News Extra""",
                """tvg-id="News.2" group-title="Regional",News Extra""",
            )) {
                news = change
                assertEquals(1, repo.syncAllEnabledSources().syncedSources)
                assertEquals(2, db.channelDao().getBySource(source.id).size)
                assertEquals("News Extra", db.channelDao().getById(id)?.title)
                assertEquals(id, db.favoriteDao().getAllIdsAcrossProfiles().single())
                assertEquals(id, db.recentChannelDao().getAllAcrossProfiles().single().channelId)
                assertEquals(pref, db.channelPrefDao().getById(id))
                assertEquals(backup, db.channelPrefDao().getById(other))
            }
            assertEquals("News.2", db.channelDao().getById(id)?.tvgId)
        } finally {
            db.close()
        }
    }

    @Test
    fun savedFeedAndIncomingBackupLinksSurviveBothPlaylistOrders() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "test", name = "Local", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            var paths = listOf("a")
            val opener = object : LocalDocumentOpener {
                override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(buildString {
                    appendLine("#EXTM3U")
                    for (path in paths) {
                        appendLine("""#EXTINF:-1 tvg-id="News.1" group-title="Local",News""")
                        appendLine(feed(path).streamRef)
                    }
                    appendLine("""#EXTINF:-1 tvg-id="sports" group-title="Local",Sports""")
                    appendLine("https://example.org/sports.ts")
                })
            }
            db.playlistSourceDao().upsert(source)
            val store = InMemorySecretStore().apply {
                setSecrets(source.id, secrets.copy(playlistUrl = "content://local/test.m3u"))
            }
            val repo = SyncRepository(db = db, secretProvider = store, localDocumentOpener = opener)
            assertNull(repo.syncSingleSource(source.id))
            val installed = db.channelDao().getBySource(source.id)
            val id = installed.single { it.title == "News" }.channelId
            val other = installed.single { it.title == "Sports" }.channelId
            db.favoriteDao().upsert(FavoriteChannelEntity(id, 1L))
            db.recentChannelDao().upsert(RecentChannelEntity(id, 1L))
            val pref = ChannelPrefEntity(channelId = id, customTitle = "My local news")
            val backup = ChannelPrefEntity(channelId = other, backupChannelId = id, backupChannelIdsJson = """["$id"]""")
            db.channelPrefDao().upsertAll(listOf(pref, backup))
            val start = System.currentTimeMillis() / 1000L
            val program = EpgProgramEntity(
                sourceId = source.id, tvgIdLower = "news.1", title = "Headlines",
                startEpochSec = start, endEpochSec = start + 3600,
            )
            db.epgProgramDao().insertBatch(listOf(program))
            for (order in listOf(listOf("b", "a"), listOf("a", "b"))) {
                paths = order
                assertNull(repo.syncSingleSource(source.id))
                assertEquals(3, db.channelDao().getBySource(source.id).size)
                assertEquals(id, db.favoriteDao().getAllIdsAcrossProfiles().single())
                assertEquals(id, db.recentChannelDao().getAllAcrossProfiles().single().channelId)
                assertEquals(pref, db.channelPrefDao().getById(id))
                assertEquals(backup, db.channelPrefDao().getById(other))
                val original = assertNotNull(db.channelDao().getById(id))
                assertEquals(feed("a").streamRef, cipher.open(original.streamRef, allowLegacyPlaintext = false))
                assertEquals("News.1", original.tvgId)
                assertEquals("Local", original.rawGroup)
                val guide = db.epgProgramDao().getProgramsForTvgsInWindow(listOf(original.tvgIdLower), start, start + 3600)
                assertEquals("Headlines", guide.single().title)
            }
        } finally {
            db.close()
        }
    }
}
