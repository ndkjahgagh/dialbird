package com.dialbird.app.tvhome

import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.testing.InMemorySharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

/**
 * Unit coverage for TV Home / Watch Next remediations and decomposed collaborators
 * (`P0-12`, `P0-15`, `APP-P1-00`, `APP-P1-3`, `APP-P1-13`, `APP-P3-1`, `APP-P3-4`).
 */
class TvHomeRemediationTest {

    @Test
    fun initializeReceiverDispatchPolicyAndRateLimitingAndLiveCardPreservation() {
        assertTrue(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
                targetPackage = "com.dialbird.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = true,
                plexEnabled = false,
                hasStoredChannelId = true,
                watchNextProgramId = -1L,
                previewProgramId = -1L,
            ),
        )
        assertTrue(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED,
                targetPackage = "com.dialbird.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = true,
                plexEnabled = false,
                hasStoredChannelId = true,
                watchNextProgramId = -1L,
                previewProgramId = 42L,
            ),
        )
        assertFalse(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED,
                targetPackage = "com.dialbird.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = true,
                plexEnabled = false,
                hasStoredChannelId = true,
                watchNextProgramId = -1L,
                previewProgramId = -1L,
            ),
        )
        assertFalse(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
                targetPackage = "com.other.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = true,
                plexEnabled = true,
                hasStoredChannelId = true,
                watchNextProgramId = -1L,
                previewProgramId = -1L,
            ),
        )
        assertFalse(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = "com.evil.RANDOM_ACTION",
                targetPackage = "com.dialbird.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = true,
                plexEnabled = true,
                hasStoredChannelId = true,
                watchNextProgramId = 1L,
                previewProgramId = 1L,
            ),
        )
        assertFalse(
            TvHomeInitializeReceiver.shouldDispatchBroadcast(
                action = TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
                targetPackage = "com.dialbird.app",
                appPackage = "com.dialbird.app",
                iptvLiveEnabled = false,
                plexEnabled = false,
                hasStoredChannelId = false,
                watchNextProgramId = -1L,
                previewProgramId = -1L,
            ),
        )

        // Rate-limit INITIALIZE_PROGRAMS bursts within 60s window once preview channel exists
        val prefs = InMemorySharedPreferences(
            mapOf(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID to 101L),
        )
        assertFalse(TvPreviewChannelPublisher.shouldThrottleInitializePrograms(prefs, nowMs = 1_000L))
        TvPreviewChannelPublisher.recordInitializeProgramsAttempt(prefs, nowMs = 1_000L)
        assertTrue(TvPreviewChannelPublisher.shouldThrottleInitializePrograms(prefs, nowMs = 30_000L))
        assertFalse(TvPreviewChannelPublisher.shouldThrottleInitializePrograms(prefs, nowMs = 62_000L))

        // Preserve non-expired live sports cards during INITIALIZE_PROGRAMS
        val expiries = mapOf("game:nba_123" to 500_000L, "game:expired" to 300_000L)
        assertTrue(
            TvPreviewChannelPublisher.shouldPreserveExistingLiveProviderRow(
                providerId = "game:nba_123",
                preserveExistingLiveCards = true,
                storedExpiries = expiries,
                nowMs = 400_000L,
            ),
        )
        assertFalse(
            TvPreviewChannelPublisher.shouldPreserveExistingLiveProviderRow(
                providerId = "game:expired",
                preserveExistingLiveCards = true,
                storedExpiries = expiries,
                nowMs = 400_000L,
            ),
        )
        assertFalse(
            TvPreviewChannelPublisher.shouldPreserveExistingLiveProviderRow(
                providerId = "rec:ch_1",
                preserveExistingLiveCards = true,
                storedExpiries = expiries,
                nowMs = 400_000L,
            ),
        )
    }

    @Test
    fun syncWorkerChunksChannelQueriesToAvoidSqlite999BindLimit() = runBlocking {
        val requestedIds = (1..1_250).map { "ch_$it" }
        val batchSizes = ArrayList<Int>()
        val result = TvHomeSyncWorker.fetchChannelsByIdsChunked(requestedIds) { chunk ->
            batchSizes += chunk.size
            assertTrue("Batch size ${chunk.size} exceeds SQLite safety chunk of 500", chunk.size <= 500)
            chunk.map { id -> ChannelEntity(channelId = id, sourceId = "src1", streamRef = "https://cdn.example/$id", title = id) }
        }
        assertEquals(listOf(500, 500, 250), batchSizes)
        assertEquals(1_250, result.size)
        assertTrue(TvHomeSyncWorker.fetchChannelsByIdsChunked(emptyList()) { error("should not query empty") }.isEmpty())
    }

    @Test
    fun dismissalStoreFailsClosedOnMissingRowOrNonZeroBrowsableAndVerifiesAddedOwnership() {
        // P0-12: Missing row (spoofed/foreign programId) MUST NOT record a 90-day dismissal!
        assertFalse(TvHomeDismissalStore.shouldAcceptBrowsableDisabled(rowInfo = null))
        assertFalse(
            TvHomeDismissalStore.shouldAcceptBrowsableDisabled(
                TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 1, packageName = "com.dialbird.app"),
                expectedPackageName = "com.dialbird.app",
            ),
        )
        assertFalse(
            TvHomeDismissalStore.shouldAcceptBrowsableDisabled(
                TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 0, packageName = "com.other.app"),
                expectedPackageName = "com.dialbird.app",
            ),
        )
        assertTrue(
            TvHomeDismissalStore.shouldAcceptBrowsableDisabled(
                TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 0, packageName = "com.dialbird.app"),
                expectedPackageName = "com.dialbird.app",
            ),
        )

        // P0-12: PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT requires verified TvProvider row ownership
        assertEquals(
            "rec:ch_1",
            TvHomeDismissalStore.resolveVerifiedAddedToWatchNextProviderId(
                watchNextProgramId = 10L,
                watchNextRow = TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 1, packageName = "com.dialbird.app"),
                previewProgramId = 20L,
                previewRow = TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 1, packageName = "com.dialbird.app"),
                expectedPackageName = "com.dialbird.app",
            ),
        )
        assertNull(
            TvHomeDismissalStore.resolveVerifiedAddedToWatchNextProviderId(
                watchNextProgramId = 10L,
                watchNextRow = null,
                previewProgramId = 20L,
                previewRow = null,
                expectedPackageName = "com.dialbird.app",
            ),
        )
        assertNull(
            TvHomeDismissalStore.resolveVerifiedAddedToWatchNextProviderId(
                watchNextProgramId = 10L,
                watchNextRow = TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_other", browsable = 1, packageName = "com.dialbird.app"),
                previewProgramId = 20L,
                previewRow = TvHomeDismissalStore.QueriedProgramRow(providerId = "rec:ch_1", browsable = 1, packageName = "com.dialbird.app"),
                expectedPackageName = "com.dialbird.app",
            ),
        )
    }

    @Test
    fun watchNextFilterFailsClosedOnMissingChannelIdForRestrictedAndKidsProfiles() {
        val allowedCh = ChannelEntity(
            channelId = "ch_kids",
            sourceId = "s1",
            streamRef = "https://cdn.example/kids.ts",
            title = "Kids TV",
            bucket = "Kids",
        )
        val channelsById = mapOf(allowedCh.channelId to allowedCh)
        val kidsProfile = UserProfileEntity(
            id = "kids_1",
            name = "Kids",
            isKidsProfile = true,
            allowedGroupsJson = """["Kids"]""",
        )
        val adultProfile = UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Default",
            isKidsProfile = false,
        )
        val restrictedRules = ParentRules(enabled = true, unlocked = false, groups = setOf("Adult"))

        val items = listOf(
            // Missing / blank channelId on catchup / recording / iptv_vod / offline_vod must FAIL CLOSED (P0-15)
            PlaybackProgressEntity("catchup:orphan", "catchup", "orphan", "Orphan Catchup", null, 30_000L, 120_000L, 1_000L),
            PlaybackProgressEntity("recording:orphan", "recording", "rec_missing", "Orphan Rec", "", 30_000L, 120_000L, 1_000L),
            PlaybackProgressEntity("iptv_vod:orphan", "iptv_vod", "v1", "Orphan VOD", null, 30_000L, 120_000L, 1_000L),
            PlaybackProgressEntity("offline_vod:dl1", "offline_vod", "dl1", "Orphan Offline", "", 30_000L, 120_000L, 1_000L),
            // Unresolvable channelId must also FAIL CLOSED
            PlaybackProgressEntity("catchup:deleted", "catchup", "del", "Deleted Ch", "ch_deleted", 30_000L, 120_000L, 1_000L),
            // Valid permitted Kids catchup item passes
            PlaybackProgressEntity("catchup:ok", "catchup", "ok", "Cartoon", allowedCh.channelId, 30_000L, 120_000L, 1_000L),
        )

        val kidsFiltered = TvWatchNextPublisher.filterWatchNextForProfile(
            items = items,
            activeProfile = kidsProfile,
            rules = restrictedRules,
            byIdForProfile = channelsById,
            channelPrefs = emptyMap(),
            sourceTypes = mapOf("s1" to "M3U_PLAYLIST"),
        )
        assertEquals(listOf("catchup:ok"), kidsFiltered.map { it.itemKey })

        // Even with unrestricted parent rules, a Kids profile still fails closed on missing/unresolved channelId
        val kidsUnrestrictedRules = TvWatchNextPublisher.filterWatchNextForProfile(
            items = items,
            activeProfile = kidsProfile,
            rules = ParentRules(enabled = false),
            byIdForProfile = channelsById,
            channelPrefs = emptyMap(),
            sourceTypes = mapOf("s1" to "M3U_PLAYLIST"),
        )
        assertEquals(listOf("catchup:ok"), kidsUnrestrictedRules.map { it.itemKey })

        // Restricted adult profile also fails closed on missing/unresolved channelId
        val adultRestricted = TvWatchNextPublisher.filterWatchNextForProfile(
            items = items,
            activeProfile = adultProfile,
            rules = restrictedRules,
            byIdForProfile = channelsById,
            channelPrefs = emptyMap(),
            sourceTypes = mapOf("s1" to "M3U_PLAYLIST"),
        )
        assertEquals(listOf("catchup:ok"), adultRestricted.map { it.itemKey })
    }

    private fun watchNextRow(id: Long, providerId: String, type: Int?, channelId: String? = null) =
        TvWatchNextPublisher.WatchNextRow(
            rowId = id,
            providerId = providerId,
            watchNextType = type,
            target = channelId?.let(TvHomeChannelPublisher.DeepLinkTarget::Channel),
        )

    @Test
    fun watchNextKeepsUserAddedCardsAndStillTreatsItsOwnRowsAsReplaceable() {
        val watchlist = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST
        val continueType = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
        val rows = listOf(
            watchNextRow(1L, "ch:news", watchlist, "news"),
            watchNextRow(2L, "game:match", watchlist, "sport"),
            // A launcher that leaves the type or the provider id out.
            watchNextRow(3L, "ch:films", null),
            watchNextRow(4L, "", watchlist, "music"),
            // The same card added twice.
            watchNextRow(5L, "ch:news", watchlist, "news"),
            // Rows this app wrote, now or in an older version.
            watchNextRow(6L, "catchup:old", continueType),
            watchNextRow(7L, "channel:news", continueType, "news"),
            watchNextRow(8L, "plex:srv:1", TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT),
        )
        assertEquals(
            listOf(1L, 2L, 3L, 4L, 5L),
            rows.filter(TvWatchNextPublisher::isUserAddedRow).map { it.rowId },
        )

        val plan = TvWatchNextPublisher.planUserAddedRows(rows) { true }
        assertEquals(listOf(5L), plan.deleteRowIds)
        assertEquals(setOf("channel:news", "channel:sport", "channel:films", "channel:music"), plan.keptTargets)
        val ownCardForKeptChannel =
            PlaybackProgressEntity("channel:news", "channel", "news", "News", "news", 30_000L, 120_000L, 1_000L)
        assertTrue(TvWatchNextPublisher.resolveWatchNextTargetKey(ownCardForKeptChannel) in plan.keptTargets)

        val blocked = TvWatchNextPublisher.planUserAddedRows(rows) { false }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), blocked.deleteRowIds)
        assertTrue(blocked.keptTargets.isEmpty())
    }

    @Test
    fun watchNextRemovesUserAddedCardsThatAreNowBlocked() {
        val watchlist = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST
        fun channel(id: String, group: String) = ChannelEntity(
            channelId = id,
            sourceId = "s1",
            streamRef = "https://cdn.example/$id.ts",
            title = id,
            bucket = group,
        )
        val channels = listOf(channel("cartoons", "Kids"), channel("late", "Late Night")).associateBy { it.channelId }
        val adult = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", isKidsProfile = false)
        val kids = UserProfileEntity(id = "k", name = "Kids", isKidsProfile = true, allowedGroupsJson = """["Kids"]""")
        val open = ParentRules(enabled = false)
        val locked = ParentRules(enabled = true, unlocked = false, groups = setOf("Late Night"))
        fun allowed(
            channelId: String,
            rules: ParentRules,
            profile: UserProfileEntity? = adult,
            liveTv: Boolean = true,
            providerId: String = "ch:$channelId",
        ) = TvWatchNextPublisher.isUserAddedRowAllowed(
            row = watchNextRow(1L, providerId, watchlist, channelId),
            iptvLiveEnabled = liveTv,
            activeProfile = profile,
            rules = rules,
            channelsById = channels,
            channelPrefs = emptyMap(),
            sourceTypes = mapOf("s1" to "M3U_PLAYLIST"),
        )

        assertTrue(allowed("late", open))
        assertFalse(allowed("late", locked))
        // A live game card is judged by the channel it opens.
        assertFalse(allowed("late", locked, providerId = "game:match"))
        assertTrue(allowed("cartoons", locked))
        assertTrue(allowed("cartoons", open, kids))
        assertFalse(allowed("late", open, kids))
        // Unknown channels stay for an unrestricted profile and fail closed otherwise.
        assertTrue(allowed("gone", open))
        assertFalse(allowed("gone", locked))
        assertFalse(allowed("gone", open, kids))
        assertFalse(allowed("cartoons", open, profile = null))
        assertFalse(allowed("cartoons", open, liveTv = false))
    }

    @Test
    fun offlineVodModuleGatingAndDeepLinkParsingAndPlexDedupDeterminismAndPosterDowngradePin() {
        // APP-P1-13: offline_vod Watch Next gated on enabled modules
        assertTrue(
            TvWatchNextPublisher.isWatchNextItemModuleEnabled(
                itemType = "offline_vod",
                iptvLiveEnabled = false,
                sportsEnabled = false,
                dvrEnabled = false,
                iptvVodEnabled = false,
                plexEnabled = true,
                offlineSourceType = "plex",
            ),
        )
        assertFalse(
            TvWatchNextPublisher.isWatchNextItemModuleEnabled(
                itemType = "offline_vod",
                iptvLiveEnabled = true,
                sportsEnabled = true,
                dvrEnabled = true,
                iptvVodEnabled = false,
                plexEnabled = false,
                offlineSourceType = "plex",
            ),
        )
        assertFalse(
            TvWatchNextPublisher.isWatchNextItemModuleEnabled(
                itemType = "offline_vod",
                iptvLiveEnabled = true,
                sportsEnabled = true,
                dvrEnabled = true,
                iptvVodEnabled = false,
                plexEnabled = false,
                offlineSourceType = "iptv_vod",
            ),
        )

        // APP-P1-13: offline_vod deep link host & parser round-trip
        assertEquals("offline_vod", TvDeepLinkParser.HOST_OFFLINE_VOD)
        val parsed = TvDeepLinkParser.parseDeepLinkParts(
            scheme = "dialbird",
            authority = "offline_vod",
            pathSegments = listOf("dl_abc_123"),
        )
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.OfflineVod("dl_abc_123"), parsed)

        // APP-P1-3: Plex Watch Next dedup hash is deterministic (no System.currentTimeMillis() drift)
        val item1 = PlexMediaItem(
            ratingKey = "rk-1",
            key = "/library/metadata/rk-1",
            type = "episode",
            title = "Severance",
            viewOffsetMs = 120_000L,
            durationMs = 3_000_000L,
            lastViewedAt = 1_700_000_000L,
        )
        val hashA = TvWatchNextPublisher.computePlexWatchNextDedupHash(
            items = listOf(item1),
            serverId = "srv1",
            posterUriStrings = listOf("content://dialbird/p1.webp"),
            activeHomeUserUuid = "u1",
            activeProfileId = "default",
        )
        val hashB = TvWatchNextPublisher.computePlexWatchNextDedupHash(
            items = listOf(item1),
            serverId = "srv1",
            posterUriStrings = listOf("content://dialbird/p1.webp"),
            activeHomeUserUuid = "u1",
            activeProfileId = "default",
        )
        val hashChangedPos = TvWatchNextPublisher.computePlexWatchNextDedupHash(
            items = listOf(item1.copy(viewOffsetMs = 180_000L)),
            serverId = "srv1",
            posterUriStrings = listOf("content://dialbird/p1.webp"),
            activeHomeUserUuid = "u1",
            activeProfileId = "default",
        )
        assertEquals(hashA, hashB)
        assertNotEquals(hashA, hashChangedPos)

        // APP-P1-00: Poster HTTP client blocks HTTPS -> HTTP redirects
        val urls = mutableListOf<String>()
        val dns = object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
        }
        val client = TvPosterCache.buildPosterClient(dns).newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                urls.add(request.url.toString())
                okhttp3.Response.Builder()
                    .request(request)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://example.invalid/cover.jpg")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
            .build()
        val request = okhttp3.Request.Builder()
            .url("https://example.invalid/cover.jpg")
            .header("Authorization", "Bearer fixture")
            .build()
        val failure = runCatching { client.newCall(request).execute().use { it.code } }.exceptionOrNull()
        assertTrue(failure is com.dialbird.app.data.ingest.CredentialTransportException)
        assertEquals(listOf(request.url.toString()), urls)
    }
}
