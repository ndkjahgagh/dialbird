package com.dialbird.app

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.db.*
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.recording.directory
import com.dialbird.app.recording.mediaParts
import com.dialbird.app.vm.ProfileController
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run with -e retention seed on a clean 3.6.3 emulator, then -e retention verify after install -r.
 * The second phase never seeds missing data. Recording parts are byte markers, not playable video.
 */
@RunWith(AndroidJUnit4::class)
class UpgradeRetentionTest {
    private fun requireDisposableEmulator(args: Bundle) {
        val isEmulatorHardware = Build.HARDWARE in setOf("ranchu", "goldfish", "cutf_cvm") ||
            Build.HARDWARE.startsWith("vsoc_")
        val allowNonEmulator = args.getString("allowNonEmulator") == "true"
        check((isEmulatorHardware || allowNonEmulator) && BuildConfig.DEBUG) {
            "Retention tests require a disposable debug emulator or -e allowNonEmulator true " +
                "(hardware=${Build.HARDWARE}, debug=${BuildConfig.DEBUG})"
        }
    }

    @Test fun retainInstalledState() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("retention")
        assumeTrue(phase == "seed" || phase == "verify")
        requireDisposableEmulator(args)
        val expectedCode = args.getString("expectedVersionCode")?.toIntOrNull()
        if (phase == "seed") {
            assertEquals(expectedCode ?: 363, BuildConfig.VERSION_CODE)
        } else if (expectedCode != null) {
            assertEquals(expectedCode, BuildConfig.VERSION_CODE)
        } else {
            assertTrue(
                "Expected upgraded BuildConfig.VERSION_CODE in 394..396 (or pass -e expectedVersionCode), got ${BuildConfig.VERSION_CODE}",
                BuildConfig.VERSION_CODE in 394..396,
            )
        }
        val origin = args.getString("originVersionCode")?.toIntOrNull() ?: 363
        require(origin in 363..BuildConfig.VERSION_CODE)
        verifyFixture(phase == "seed", origin = origin)
    }

    /** Replay a real 394 install over a distinct APK, including local rebuilds before code allocation. */
    @Test fun retainBuild394State() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("retention391")
        assumeTrue(phase == "seed" || phase == "verify")
        requireDisposableEmulator(args)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val seed = phase == "seed"
        val target = requireNotNull(args.getString("targetCode")).toInt()
        check(target in 394..396)
        val expectedCode = if (seed) 394 else target
        assertEquals(expectedCode.toLong(), installed.longVersionCode)
        val expectedName = when (expectedCode) {
            394 -> "3.9.1"
            395 -> "3.10.0"
            else -> "3.11.0"
        }
        assertEquals(expectedName, installed.versionName)
        val digest = MessageDigest.getInstance("SHA-256")
        File(ctx.applicationInfo.sourceDir).inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(requireNotNull(args.getString("apkSha256")).lowercase(), hash)
        val prefs = ctx.getSharedPreferences("dialbird_prefs", 0)
        if (seed) {
            check(!prefs.contains("upgrade_394_digest"))
            verifyFixture(true, origin = 394)
            check(prefs.edit().putString("upgrade_394_digest", hash).commit())
        } else {
            val previous = requireNotNull(prefs.getString("upgrade_394_digest", null))
            assertEquals(requireNotNull(args.getString("originalSha256")).lowercase(), previous)
            assertNotEquals(previous, hash)
            verifyFixture(false, origin = 394)
        }
    }

    private suspend fun verifyFixture(seed: Boolean, origin: Int) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = DialbirdDatabase.getInstance(ctx)
        val prefs = ctx.getSharedPreferences("dialbird_prefs", 0)
        // Cold start prunes progress older than 30 days. Persist one recent timestamp
        // so verification can compare the entire row without making it newer.
        val watchedAt = if (seed) System.currentTimeMillis() else prefs.getLong("upgrade_fixture_watched", -1)
        check(watchedAt > 0)
        val providers = listOf("fixture-a", "fixture-b")
        val profiles = listOf("ordinary", "locked", "kids")
        val chain = """["fixture-b:7","fixture-a:8"]"""
        val rule = AutoDvrRuleEntity("fixture-hour", "Hour", "RECURRING", "Fixture", "fixture-a:7",
            createdAtEpochMs = 1, newOnly = true, recurrenceRule = "DAILY", recurrenceStartMinutes = 60,
            recurrenceDurationMinutes = 60)
        val recording = Recording("36400000-0000-4000-8000-000000000001", "fixture-a:7", "fixture-a", "News", "group",
            "feed", "Replay", watchedAt - 99000, watchedAt, Recording.COMPLETE)
        val progress = PlaybackProgressEntity("recording:${recording.id}", "recording", recording.id,
            recording.title, positionMs = 67000, durationMs = 99000, updatedAtEpochMs = watchedAt,
            partIndex = 1, partPositionMs = 7000, profileId = "locked")
        val parts = listOf("stream.ts", "stream-1.ts")
        fun marker(i: Int) = ByteArray(RecordingStorage.MIN_VALID_TS_BYTES.toInt() + 188) { (i + 1).toByte() }
        if (seed) {
            check(db.playlistSourceDao().getAll().isEmpty() && db.recordingDao().find(recording.id) == null)
            check(profiles.none { db.userProfileDao().getById(it) != null })
            db.userProfileDao().upsertAll(listOf(
                UserProfileEntity("ordinary", "Ordinary"),
                UserProfileEntity("locked", "Locked", pinHash = ProfileController.hashPin("5317")),
                UserProfileEntity("kids", "Kids", isKidsProfile = true, allowedGroupsJson = """["Family"]"""),
            ))
            db.playlistSourceDao().upsertAll(providers.map {
                PlaylistSourceEntity(it, it, SourceType.M3U_PLAYLIST.name,
                    ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, enabled = false)
            })
            db.channelDao().insertBatch((providers.map { "$it:7" } + "fixture-a:8").map {
                ChannelEntity(it, it.substringBefore(':'), it.substringAfter(':'), title = "News")
            })
            db.favoriteDao().upsert(FavoriteChannelEntity("fixture-a:7", profileId = "ordinary"))
            db.favoriteDao().upsert(FavoriteChannelEntity("fixture-b:7", profileId = "kids"))
            db.channelPrefDao().upsert(ChannelPrefEntity("fixture-a:7", backupChannelId = "fixture-b:7",
                backupChannelIdsJson = chain))
            db.autoDvrRuleDao().upsert(rule)
            db.recordingDao().upsert(recording)
            val dir = recording.directory(ctx).apply { mkdirs() }
            parts.forEachIndexed { i, name -> File(dir, name).writeBytes(marker(i)) }
            db.playbackProgressDao().upsert(progress)
            check(prefs.edit().putInt("upgrade_fixture_origin", BuildConfig.VERSION_CODE)
                .putLong("upgrade_fixture_watched", watchedAt).commit())
        }
        assertEquals(origin, prefs.getInt("upgrade_fixture_origin", -1))
        assertEquals("Ordinary", db.userProfileDao().getById("ordinary")?.name)
        assertTrue(ProfileController.verifyPinHash("5317", db.userProfileDao().getById("locked")!!.pinHash))
        val kids = db.userProfileDao().getById("kids")!!
        assertTrue(kids.isKidsProfile)
        assertEquals("""["Family"]""", kids.allowedGroupsJson)
        assertEquals(listOf("fixture-a:7"), db.favoriteDao().getAllIds("ordinary"))
        assertEquals(listOf("fixture-b:7"), db.favoriteDao().getAllIds("kids"))
        assertTrue(db.favoriteDao().getAllIds("locked").isEmpty())
        assertEquals(chain, db.channelPrefDao().getById("fixture-a:7")?.backupChannelIdsJson)
        assertTrue(rule in db.autoDvrRuleDao().getAll())
        assertEquals(progress, db.playbackProgressDao().getByKey(progress.itemKey, "locked"))
        assertEquals(recording, db.recordingDao().find(recording.id))
        val retained = recording.mediaParts(ctx)
        assertEquals(parts, retained.map { it.name })
        retained.forEachIndexed { i, part -> assertArrayEquals(marker(i), part.readBytes()) }
        providers.forEachIndexed { i, id ->
            assertEquals(id, db.playlistSourceDao().getById(id)?.name)
            assertEquals(id, db.channelDao().getById("$id:7")?.sourceId)
            val partial = File(ctx.filesDir, "$id.part")
            val bytes = "partial-$id".toByteArray()
            val row = VodDownloadEntity(id, "locked", id, "plex_episode", "7", title = "Pilot",
                streamRef = "fixture", localPath = partial.absolutePath, bytesDownloaded = bytes.size.toLong(),
                totalBytes = 9000, status = VodDownloadEntity.STATUS_PAUSED, plexServerMachineId = id)
            val plexRule = PlexDownloadRuleEntity("locked", id, "9", keepNextUnwatchedCount = i + 1)
            if (seed) {
                partial.writeBytes(bytes)
                db.vodDownloadDao().upsert(row)
                db.plexDownloadRuleDao().upsert(plexRule)
            }
            assertEquals(row, db.vodDownloadDao().getById(id))
            assertArrayEquals(bytes, partial.readBytes())
            assertEquals(plexRule, db.plexDownloadRuleDao().getByKey("locked", id, "9"))
        }
    }
}
