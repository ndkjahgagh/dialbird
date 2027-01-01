package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.Recording
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.Path.Companion.toPath
import org.junit.Assert.*
import org.junit.Test

class PlaylistImpactGuardTest {
    private fun playlist(replacement: String? = null) = buildString {
        appendLine("#EXTM3U")
        for (i in 1..560) {
            val sports = i <= 40 && replacement == null
            val name = if (sports) "Metro Sports" else if (i <= 40) replacement else "News"
            val id = if (sports || i > 40) "ch$i" else "$replacement$i"
            val group = if (sports) "Sports" else "News"
            appendLine("#EXTINF:-1 tvg-id=\"$id.us\" group-title=\"$group\",$name $i")
            appendLine("https://cdn.example.com/live/$id.ts")
        }
    }

    @Test
    fun unchangedLineupPrunesOnlyMissingIdsAcrossSavedBatches() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val secrets = InMemorySecretStore().apply {
                setSecrets("source", SourceSecrets(playlistUrl = "content://local/impact.m3u"))
            }
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("source", "Test", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name),
            )
            val repo = SyncRepository(db = db, secretProvider = secrets, localDocumentOpener = object : LocalDocumentOpener {
                override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(playlist())
            })
            assertEquals(560, repo.syncAllEnabledSources().totalVisibleChannels)
            val ids = db.channelDao().getBySource("source").map { it.channelId }.toSet()
            db.favoriteDao().upsertAll((ids + "orphan").map { FavoriteChannelEntity(channelId = it, addedEpochSec = 1) })
            assertEquals(560, repo.syncAllEnabledSources().totalVisibleChannels)
            assertEquals(ids, db.favoriteDao().getAllIdsAcrossProfiles().toSet())
        } finally {
            db.close()
        }
    }

    @Test
    fun sameSizeReplacementRequiresExplicitReviewOfThatCandidate() = runBlocking {
        val dir = Files.createTempDirectory("lineup-review").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            var body = playlist()
            val secrets = InMemorySecretStore().apply {
                setSecrets("source", SourceSecrets(playlistUrl = "content://local/impact.m3u"))
            }
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("source", "Test", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name),
            )
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                localDocumentOpener = object : LocalDocumentOpener {
                    override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(body)
                },
                guideHealthStore = GuideHealthStore(storagePath = dir.resolve(GuideHealthStore.FILE_NAME).absolutePath.toPath()),
            )
            assertEquals(560, repo.syncAllEnabledSources().totalVisibleChannels)
            val old = db.channelDao().getBySource("source")
            val favorite = old.first { it.title == "Metro Sports 1" }
            val scheduled = old.first { it.title == "Metro Sports 2" }
            db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = favorite.channelId, addedEpochSec = 1))
            db.recordingDao().insert(
                Recording(channelId = scheduled.channelId, sourceId = "source", channelTitle = scheduled.title,
                    groupKey = "", feedKey = "", title = "Game", startMs = 2_000_000_000_000, endMs = 2_000_000_100_000),
            )
            db.myTeamDao().upsert(
                MyTeamEntity("team", "Team", "T", "T", rsnKeywordsJson = """["Metro Sports"]""", enabled = true),
            )

            body = playlist("Movies")
            val error = repo.syncSingleSource("source").orEmpty()
            assertTrue(error, "favorites 1" in error && "recordings 1" in error && "sports channels 40" in error && "teams 1" in error)
            val token = requireNotNull(repo.pendingLineupReview("source"))
            assertEquals(token, repo.pendingLineupReview("source", error))
            assertNull(repo.pendingLineupReview("source", "other sync failure"))
            assertEquals(1, repo.syncAllEnabledSources().failedSources)
            assertEquals(old.map { it.channelId }.toSet(), db.channelDao().getBySource("source").map { it.channelId }.toSet())
            assertEquals(scheduled.channelId, db.recordingDao().pending().single().channelId)

            body = playlist("Cooking")
            repo.syncSingleSource("source", reviewedLineup = token)
            val revised = requireNotNull(repo.pendingLineupReview("source"))
            assertNotEquals(token, revised)
            assertTrue(db.channelDao().getBySource("source").any { it.channelId == favorite.channelId })
            repo.syncSingleSource("source", reviewedLineup = revised)
            assertNull(repo.pendingLineupReview("source"))
            assertTrue(db.channelDao().getBySource("source").any { it.title == "Cooking 1" })

            // A successful provider ID rotation and deliberate group exclusion must not be held.
            val accepted = db.channelDao().getBySource("source")
            val moved = accepted.first()
            db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = moved.channelId, addedEpochSec = 1))
            val guard = PlaylistImpactGuard(db, "source", null)
            guard.review("rotation", { _, _ -> true }, { mapOf(moved.channelId to "rotated") }) {
                db.channelDao().deleteBySource("source")
                db.channelDao().insertBatch(accepted.drop(1) + moved.copy(channelId = "rotated"))
            }
            guard.review("filtered", { _, _ -> false }, { emptyMap() }) {
                db.channelDao().deleteBySource("source")
            }
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun rotatingTemporaryStreamTokensDoNotInvalidateTheSameReview() = runBlocking {
        val dir = Files.createTempDirectory("rotating-lineup").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            var body = playlist()
            val source = "source"
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(source, "Test", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name),
            )
            val repo = SyncRepository(
                db = db,
                secretProvider = InMemorySecretStore().apply {
                    setSecrets(source, SourceSecrets(playlistUrl = "content://local/impact.m3u"))
                },
                localDocumentOpener = object : LocalDocumentOpener {
                    override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(body)
                },
                guideHealthStore = GuideHealthStore(storagePath = dir.resolve(GuideHealthStore.FILE_NAME).absolutePath.toPath()),
            )
            assertEquals(560, repo.syncAllEnabledSources().totalVisibleChannels)
            val replacement = playlist("Movies")
            body = replacement.replace(".ts", ".ts?token=first")
            repo.syncSingleSource(source)
            val approval = requireNotNull(repo.pendingLineupReview(source))

            body = replacement.replace(".ts", ".ts?token=second")
            repo.syncSingleSource(source, reviewedLineup = approval)
            assertTrue("Identical stations still held after approval", db.channelDao().getBySource(source).any { it.title == "Movies 1" })
            assertNull(repo.pendingLineupReview(source))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aManyToOneRemapCannotSilentlyDropAScheduledWindow() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = "provider"
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(source, "Test", SourceType.DISPATCHARR.name, ClassificationMode.CURATED_PASSTHROUGH.name),
            )
            val old = (1..20).map {
                ChannelEntity("ch$it", source, "", tvgIdLower = if (it < 3) "shared" else "station$it",
                    title = if (it < 3) "Local" else "Local $it")
            }
            db.channelDao().insertBatch(old)
            val start = 2_000_000_000_000L
            for (i in 1..2) {
                db.recordingDao().insert(
                    Recording(id = "rec$i", channelId = "ch$i", sourceId = source, channelTitle = "Local",
                        groupKey = "", feedKey = "", title = "Game $i", startMs = start, endMs = start + i * 3_600_000L),
                )
            }
            val installed = old.drop(2) + old.first().copy(channelId = "replacement") +
                old.first().copy(channelId = "extra", tvgIdLower = "other", title = "Other")
            val moves = ChannelIdRemapper.computeRemapByTvgOrNumber(
                db, source, installed.map { it.channelId }.toSet(), mapOf("shared" to "replacement"),
                dispatcharrTitles = mapOf("replacement" to "Local"),
            )
            try {
                PlaylistImpactGuard(db, source, null).review("candidate", { _, _ -> true }, { moves }) {
                    db.channelDao().deleteBySource(source)
                    db.channelDao().insertBatch(installed)
                    ChannelIdRemapper.remapChannelIdsLocked(db, moves)
                }
            } catch (review: LineupReviewRequired) {
                assertTrue(review.impact.recordings > 0)
                return@runBlocking
            }
            assertEquals(setOf("rec1", "rec2"), db.recordingDao().pending().map { it.id }.toSet())
        } finally {
            db.close()
        }
    }

    @Test
    fun currentManualGuideMappingsAndTeamConfigurationApplyToBothSnapshots() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val rows = (1..12).map {
                ChannelEntity("id$it", "provider", "", tvgIdLower = "station$it", title = "Local $it",
                    callSign = if (it == 1) "WXYZ" else "")
            }
            val withoutIds = rows.map { it.copy(tvgIdLower = "dialbird-name:" + it.channelId) }
            val guard = PlaylistImpactGuard(db, "provider", null)
            db.channelDao().insertBatch(rows)
            suspend fun replace(channels: List<ChannelEntity>) = guard.review("catalog", { _, _ -> true }, { emptyMap() }) {
                db.channelDao().insertBatch(channels)
            }
            val guideHold = runCatching { replace(withoutIds) }.exceptionOrNull() as LineupReviewRequired
            assertEquals(12, guideHold.impact.guide)
            db.channelDao().insertBatch(rows)
            rows.forEach { db.channelPrefDao().upsert(ChannelPrefEntity(it.channelId, customEpgTvgId = "override-" + it.channelId)) }
            replace(withoutIds)
            val team = MyTeamEntity("team", "Home", "H", "H", homeDmaCallSignsJson = """{"ABC":["WXYZ"]}""", enabled = true)
            db.myTeamDao().upsert(team)
            val changedStations = withoutIds.map { it.copy(callSign = "") }
            val lost = runCatching { replace(changedStations) }.exceptionOrNull() as LineupReviewRequired
            assertEquals(1, lost.impact.teams)
            db.channelDao().insertBatch(withoutIds)
            db.myTeamDao().upsert(team.copy(homeDmaCallSignsJson = """{"ABC":["WAAA"]}"""))
            replace(changedStations)
        } finally {
            db.close()
        }
    }

    @Test
    fun householdLossOrMajorCoverageDropRequiresReview() {
        assertTrue(LineupImpact(1, 0, 0, 0, 0).needsReview(0, 0))
        assertTrue(LineupImpact(0, 1, 0, 0, 0).needsReview(0, 0))
        assertTrue(LineupImpact(0, 0, 0, 1, 0).needsReview(0, 0))
        assertTrue(LineupImpact(0, 0, 40, 0, 0).needsReview(40, 10_000))
        assertTrue(LineupImpact(0, 0, 0, 0, 5).needsReview(0, 10))
        assertFalse(LineupImpact(0, 0, 2, 0, 1).needsReview(40, 10_000))
    }
}
