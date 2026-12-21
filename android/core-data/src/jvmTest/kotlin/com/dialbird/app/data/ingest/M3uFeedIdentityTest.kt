package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.InMemorySecretStore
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
                val guide = db.epgProgramDao().getProgramsForTvgInWindow(original.tvgIdLower, start, start + 3600)
                assertEquals("Headlines", guide.single().title)
            }
        } finally {
            db.close()
        }
    }
}
