package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.shutdownForTest
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.ux.WorkCopyAvailability
import com.dialbird.app.vm.ux.WorkCopyGroupingService
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.app.vod.VodCatalogItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class G02WorkCopyChooserTest {

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeTmdbSecrets : TmdbSecretStore {
        private var cfg = TmdbConfig()
        override fun getTmdbConfig(): TmdbConfig = cfg
        override fun setTmdbConfig(config: TmdbConfig) { cfg = config }
        override fun clearTmdbConfig() { cfg = TmdbConfig() }
    }

    private class FakeUxHost : UxPersonalizationHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isHostForeground(): Boolean = true
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = true
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String = channel.title
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = channel
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
        ): Boolean = false
        override fun canAccessRecording(recording: Recording): Boolean = true
        override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String = item.categoryName
        override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String = item.libraryViewName
        override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) = Unit
        override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) = Unit
        override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) = Unit
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? = StreamDiagnosticsSnapshot.EMPTY
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun activeVodCaptionScopeKey(): String? = null
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = CaptionStylePrefs()
    }

    private fun householdCopies(includeRecordingExternalId: Boolean = true): List<WorkCopyOption> {
        val sharedExternal = mapOf("imdb" to "tt2543164")
        val plexTheatrical = WorkCopyOption(
            copyKey = "plex:101",
            workGroupKey = "plex:101",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "plex:srv-1:user-1",
            itemId = "101",
            editionLabel = "Theatrical",
            title = "Arrival",
            durationMs = 112L * 60_000L,
            resumePositionMs = (41L * 60L + 12L) * 1_000L,
            available = WorkCopyAvailability.UNAVAILABLE,
            requiresConversion = false,
            connectionCostRank = 1,
            qualityRank = 1080,
            isPreferredSource = true,
            exclusionReason = "LAN server unavailable",
            timelineVerifiedCompatible = true,
            lastVerifiedEpochMs = 4_000L,
            externalIds = sharedExternal,
        )
        val jellyfinExtended = WorkCopyOption(
            copyKey = "jellyfin:202",
            workGroupKey = "jellyfin:202",
            sourceKind = WorkCopySourceKind.JELLYFIN,
            accountScope = "jellyfin:srv-2:user-2",
            itemId = "202",
            mediaSourceId = "ms-ext-202",
            editionLabel = "Extended",
            title = "Arrival",
            durationMs = 129L * 60_000L,
            resumePositionMs = (9L * 60L + 20L) * 1_000L,
            available = WorkCopyAvailability.AVAILABLE,
            requiresConversion = true,
            conversionSummary = "Audio conversion required",
            connectionCostRank = 1,
            qualityRank = 1080,
            timelineVerifiedCompatible = true,
            lastVerifiedEpochMs = 3_000L,
            externalIds = sharedExternal,
        )
        val localTheatrical = WorkCopyOption(
            copyKey = "local:303",
            workGroupKey = "local:303",
            sourceKind = WorkCopySourceKind.LOCAL_FILE,
            accountScope = "local:dev-1:root-usb",
            itemId = "303",
            editionLabel = "Theatrical",
            title = "Arrival",
            durationMs = 112L * 60_000L,
            resumePositionMs = 0L,
            available = WorkCopyAvailability.AVAILABLE,
            requiresConversion = false,
            connectionCostRank = 0,
            qualityRank = 1080,
            timelineVerifiedCompatible = true,
            lastVerifiedEpochMs = 2_000L,
            externalIds = sharedExternal,
        )
        val recordedBroadcast = WorkCopyOption(
            copyKey = "dvr:404",
            workGroupKey = "dvr:404",
            sourceKind = WorkCopySourceKind.SAVED_RECORDING,
            accountScope = "dvr:nas-1",
            itemId = "404",
            editionLabel = "Broadcast",
            title = "Arrival",
            durationMs = 145L * 60_000L,
            resumePositionMs = 58L * 60_000L,
            available = WorkCopyAvailability.UNAVAILABLE,
            connectionCostRank = 1,
            qualityRank = 720,
            exclusionReason = "NAS temporarily unavailable",
            // Intentionally pass true to verify projector forces SAVED_RECORDING timelineVerifiedCompatible = false.
            timelineVerifiedCompatible = true,
            lastVerifiedEpochMs = 5_000L,
            externalIds = if (includeRecordingExternalId) sharedExternal else emptyMap(),
        )
        return listOf(plexTheatrical, jellyfinExtended, localTheatrical, recordedBroadcast)
    }

    @Test
    fun fourCopyHouseholdScenario_groupsReliably_preservesEditionsAndResumes_keepsRecordingTimelineSeparate() {
        val groups = WorkCopyGroupingService.projectWorkCopyGroups(
            profileId = UserProfileEntity.DEFAULT_ID,
            copies = householdCopies(includeRecordingExternalId = true),
        )
        assertEquals(1, groups.size, "All 4 verified-IMDb copies should group into one work chooser")
        val group = groups.single()
        assertEquals("imdb:tt2543164", group.workGroupKey)
        assertTrue(group.hasMultipleCopies)
        assertFalse(group.isManuallyGrouped)
        assertEquals(4, group.copies.size)

        // Local theatrical wins (AVAILABLE + direct play + lowest connection cost).
        assertEquals("local:303", group.primaryCopy.copyKey)
        assertEquals("Theatrical", group.primaryCopy.editionLabel)
        assertEquals(0L, group.primaryCopy.resumePositionMs)
        assertEquals("LAN server unavailable", group.highestExcludedReason)

        // Every copy preserves its own edition and independent resume position.
        val byKey = group.copies.associateBy { it.copyKey }
        assertEquals((41L * 60L + 12L) * 1_000L, byKey.getValue("plex:101").resumePositionMs)
        assertEquals("Theatrical", byKey.getValue("plex:101").editionLabel)
        assertEquals((9L * 60L + 20L) * 1_000L, byKey.getValue("jellyfin:202").resumePositionMs)
        assertEquals("Extended", byKey.getValue("jellyfin:202").editionLabel)
        assertEquals("Audio conversion required", byKey.getValue("jellyfin:202").conversionSummary)
        assertEquals(58L * 60_000L, byKey.getValue("dvr:404").resumePositionMs)
        assertFalse(
            byKey.getValue("dvr:404").timelineVerifiedCompatible,
            "SAVED_RECORDING must always stay timeline-incompatible",
        )

        // Timeline transfer verification: never transfer from recording or across different editions.
        assertFalse(WorkCopyGroupingService.canOfferResumeTransfer(byKey.getValue("dvr:404"), byKey.getValue("local:303")))
        assertFalse(WorkCopyGroupingService.canOfferResumeTransfer(byKey.getValue("jellyfin:202"), byKey.getValue("local:303")))
        assertTrue(WorkCopyGroupingService.canOfferResumeTransfer(byKey.getValue("plex:101"), byKey.getValue("local:303")))

        // Explicit Extended edition requirement selects Jellyfin extended with its 09:20 resume & conversion note.
        val extendedChoice = WorkCopyGroupingService.projectWorkCopyGroups(
            profileId = UserProfileEntity.DEFAULT_ID,
            copies = householdCopies(includeRecordingExternalId = true),
            requiredEditionLabel = "Extended",
        ).single()
        assertEquals("jellyfin:202", extendedChoice.primaryCopy.copyKey)
        assertEquals((9L * 60L + 20L) * 1_000L, extendedChoice.primaryCopy.resumePositionMs)
        assertTrue(extendedChoice.primaryCopy.requiresConversion)

        // Without verified external ID on the broadcast recording, NEVER false-merge it into the movie by title alone!
        val unverifiedRecordingGroups = WorkCopyGroupingService.projectWorkCopyGroups(
            profileId = UserProfileEntity.DEFAULT_ID,
            copies = householdCopies(includeRecordingExternalId = false),
        )
        assertEquals(2, unverifiedRecordingGroups.size, "Unverified recording must remain separate from movie")
        val recGroup = unverifiedRecordingGroups.first { it.primaryCopy.copyKey == "dvr:404" }
        assertEquals(1, recGroup.copies.size)
        assertFalse(recGroup.hasMultipleCopies)
    }

    @Test
    fun preProjectionParentalIsolation_blockedCopyContributesZeroTitleArtworkCountOrReason() {
        val sharedExt = mapOf("imdb" to "tt2543164")
        val allowedLocal = WorkCopyOption(
            copyKey = "local:allowed",
            workGroupKey = "local:allowed",
            sourceKind = WorkCopySourceKind.LOCAL_FILE,
            accountScope = "local:dev:root",
            itemId = "allowed",
            editionLabel = "Family Cut",
            title = "Allowed Family Title",
            durationMs = 6_000_000L,
            available = WorkCopyAvailability.AVAILABLE,
            connectionCostRank = 0,
            qualityRank = 720,
            externalIds = sharedExt,
            posterUrl = "local://allowed-poster.jpg",
            profileId = "kids-profile",
        )
        val blockedPlex = WorkCopyOption(
            copyKey = "plex:blocked",
            workGroupKey = "plex:blocked",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "plex:srv:adult",
            itemId = "blocked",
            editionLabel = "Unrated",
            title = "Restricted Adult Title",
            durationMs = 7_500_000L,
            available = WorkCopyAvailability.AVAILABLE,
            connectionCostRank = 1,
            qualityRank = 2160,
            isPreferredSource = true,
            exclusionReason = "Blocked by adult rating",
            externalIds = sharedExt,
            posterUrl = "https://example.invalid/adult-poster.jpg",
            profileId = "kids-profile",
        )
        val restrictedOnlyWork = WorkCopyOption(
            copyKey = "jellyfin:restricted-only",
            workGroupKey = "jellyfin:restricted-only",
            sourceKind = WorkCopySourceKind.JELLYFIN,
            accountScope = "jellyfin:srv:adult",
            itemId = "r-only",
            title = "Totally Hidden Movie",
            available = WorkCopyAvailability.RESTRICTED,
            externalIds = mapOf("imdb" to "tt9999999"),
            posterUrl = "https://example.invalid/hidden.jpg",
            profileId = "kids-profile",
        )
        val wrongProfileCopy = allowedLocal.copy(
            copyKey = "local:other-profile",
            title = "Other Profile Leak",
            posterUrl = "https://example.invalid/other-profile.jpg",
            profileId = "adult-profile",
        )

        val groups = WorkCopyGroupingService.projectWorkCopyGroups(
            profileId = "kids-profile",
            copies = listOf(blockedPlex, allowedLocal, restrictedOnlyWork, wrongProfileCopy),
            allowsCopy = { copy -> copy.copyKey != "plex:blocked" },
        )

        assertEquals(1, groups.size, "Restricted-only work and wrong-profile copies must not appear")
        val group = groups.single()
        assertEquals(1, group.copies.size, "Blocked copy must contribute zero to copy count")
        assertFalse(group.hasMultipleCopies)
        assertEquals("Allowed Family Title", group.title)
        assertEquals("Family Cut", group.editionLabel)
        assertEquals("local://allowed-poster.jpg", group.posterUrl)
        assertEquals("", group.highestExcludedReason, "Blocked copy must contribute zero exclusion hints")
        assertEquals(6_000_000L, group.primaryCopy.durationMs)
    }

    @Test
    fun deterministicRanking_isCompletelyImmuneToSourceListReordering() {
        val base = householdCopies(includeRecordingExternalId = true)
        fun <T> permutations(items: List<T>): List<List<T>> {
            if (items.size <= 1) return listOf(items)
            val result = ArrayList<List<T>>()
            for (i in items.indices) {
                val elem = items[i]
                val rest = items.subList(0, i) + items.subList(i + 1, items.size)
                for (perm in permutations(rest)) {
                    result.add(listOf(elem) + perm)
                }
            }
            return result
        }

        val allPerms = permutations(base)
        assertEquals(24, allPerms.size)
        val expected = WorkCopyGroupingService.projectWorkCopyGroups(UserProfileEntity.DEFAULT_ID, allPerms.first())
        for (perm in allPerms) {
            val actual = WorkCopyGroupingService.projectWorkCopyGroups(UserProfileEntity.DEFAULT_ID, perm)
            assertEquals(expected, actual, "Permutation must yield identical primary copy, order, and exclusion reason")
        }

        // Verify exact tie-breaker stability when two copies match on every ranking attribute except copyKey.
        val tieA = WorkCopyOption(
            copyKey = "copy-alpha",
            workGroupKey = "w",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "plex:1",
            itemId = "1",
            title = "Tie Film",
            available = WorkCopyAvailability.AVAILABLE,
            requiresConversion = false,
            connectionCostRank = 1,
            qualityRank = 1080,
            externalIds = mapOf("tmdb" to "603"),
        )
        val tieB = tieA.copy(copyKey = "copy-beta", itemId = "2")
        val forward = WorkCopyGroupingService.projectWorkCopyGroups(UserProfileEntity.DEFAULT_ID, listOf(tieA, tieB)).single()
        val reversed = WorkCopyGroupingService.projectWorkCopyGroups(UserProfileEntity.DEFAULT_ID, listOf(tieB, tieA)).single()
        assertEquals("copy-alpha", forward.primaryCopy.copyKey)
        assertEquals(forward, reversed, "Tie-breaker by copyKey must remain stable under reversed order")
    }

    @Test
    fun reversibleManualGrouping_groupUngroupAndResetOverridesInRoom() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.workCopyGroupingDao()
            val copyA = WorkCopyOption(
                copyKey = "plex:manual-a",
                workGroupKey = "plex:manual-a",
                sourceKind = WorkCopySourceKind.PLEX,
                accountScope = "plex:s1:u1",
                itemId = "manual-a",
                title = "Mystery Film",
                available = WorkCopyAvailability.AVAILABLE,
                connectionCostRank = 1,
                qualityRank = 1080,
            )
            val copyB = WorkCopyOption(
                copyKey = "local:manual-b",
                workGroupKey = "local:manual-b",
                sourceKind = WorkCopySourceKind.LOCAL_FILE,
                accountScope = "local:d1:r1",
                itemId = "manual-b",
                title = "Mystery Film (USB)",
                available = WorkCopyAvailability.AVAILABLE,
                connectionCostRank = 0,
                qualityRank = 1080,
            )

            // Without external IDs or overrides, copies stay separate.
            val before = WorkCopyGroupingService.projectWorkCopyGroups(
                profileId = UserProfileEntity.DEFAULT_ID,
                copies = listOf(copyA, copyB),
                overrides = dao.getAll(),
            )
            assertEquals(2, before.size)

            // Manually group copies.
            WorkCopyGroupingService.groupWorkCopies(
                dao = dao,
                copyKeys = listOf(copyA.copyKey, copyB.copyKey),
                targetGroupId = "grp-mystery",
                nowMs = 10_000L,
            )
            val grouped = WorkCopyGroupingService.projectWorkCopyGroups(
                profileId = UserProfileEntity.DEFAULT_ID,
                copies = listOf(copyA, copyB),
                overrides = dao.getAll(),
            )
            assertEquals(1, grouped.size)
            assertEquals("grp-mystery", grouped.single().workGroupKey)
            assertTrue(grouped.single().isManuallyGrouped)
            assertTrue(grouped.single().hasMultipleCopies)
            assertEquals("local:manual-b", grouped.single().primaryCopy.copyKey)

            // Undo grouping via ungroupWorkCopy -> copyB separates cleanly!
            WorkCopyGroupingService.ungroupWorkCopy(dao = dao, copyKey = copyB.copyKey, nowMs = 11_000L)
            val ungrouped = WorkCopyGroupingService.projectWorkCopyGroups(
                profileId = UserProfileEntity.DEFAULT_ID,
                copies = listOf(copyA, copyB),
                overrides = dao.getAll(),
            )
            assertEquals(2, ungrouped.size)
            assertTrue(ungrouped.any { it.primaryCopy.copyKey == copyB.copyKey && !it.hasMultipleCopies })

            // Also verify ungroupWorkCopy can split an automatic external-ID match, and resetGroupingOverride restores it.
            val autoA = copyA.copy(copyKey = "plex:auto-a", externalIds = mapOf("imdb" to "tt0133093"))
            val autoB = copyB.copy(copyKey = "local:auto-b", externalIds = mapOf("imdb" to "tt0133093"))
            WorkCopyGroupingService.ungroupWorkCopy(dao = dao, copyKey = autoB.copyKey, nowMs = 12_000L)
            val splitAuto = WorkCopyGroupingService.projectWorkCopyGroups(
                profileId = UserProfileEntity.DEFAULT_ID,
                copies = listOf(autoA, autoB),
                overrides = dao.getAll(),
            )
            assertEquals(2, splitAuto.size, "Separated copy must break out of automatic external-ID group")

            WorkCopyGroupingService.resetGroupingOverride(dao = dao, copyKey = autoB.copyKey)
            val restoredAuto = WorkCopyGroupingService.projectWorkCopyGroups(
                profileId = UserProfileEntity.DEFAULT_ID,
                copies = listOf(autoA, autoB),
                overrides = dao.getAll(),
            )
            assertEquals(1, restoredAuto.size, "Resetting override must restore automatic external-ID group")
            assertEquals("imdb:tt0133093", restoredAuto.single().workGroupKey)
        } finally {
            db.close()
        }
    }

    @Test
    fun profileSwitch_invalidatesInFlightWorkCopyProjection_andParentalGateHidesBlockedPlexCopy() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("g02-main")
        val (ioExec, baseIoDisp) = newDaemonSingleThreadDispatcher("g02-io")
        val blockNextIo = AtomicBoolean(false)
        val trappedIo = CompletableDeferred<Runnable>()
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (blockNextIo.compareAndSet(true, false)) {
                    trappedIo.complete(block)
                } else {
                    baseIoDisp.dispatch(context, block)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okClient = OkHttpClient.Builder().build()
        val clock = AtomicLong(1_767_000_500_000L)
        val adultProfile = UserProfileEntity(id = "adult", name = "Adult")
        val kidsProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true)
        val blockedPlexItem = PlexMediaItem(
            ratingKey = "900",
            key = "/library/metadata/900",
            guid = "imdb://tt2543164",
            type = "movie",
            title = "Restricted Thriller",
            contentRating = "R",
            durationMs = 7_200_000L,
            viewOffsetMs = 1_200_000L,
            librarySectionTitle = "Movies",
            thumb = "/library/metadata/900/thumb",
        )
        val ui = FakeUi(
            MainUiState(
                activeProfile = adultProfile,
                enabledModules = EnabledAppModules(plex = true),
                plex = PlexUiState(
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeBaseUrl = "https://example.invalid:32400",
                    hubs = listOf(
                        PlexHub(
                            hubIdentifier = "continueWatching",
                            title = "Continue Watching",
                            items = listOf(blockedPlexItem),
                        ),
                    ),
                ),
            ),
        )
        val controller = UxPersonalizationAndDiagnosticsController(
            parent = scope,
            ui = ui,
            prefs = InMemoryPreferencesStore(),
            dbProvider = { db },
            secretStore = InMemorySecretStore(),
            tmdbSecretStore = FakeTmdbSecrets(),
            httpClient = IptvHttpClient(okClient),
            host = FakeUxHost(),
            toasts = ToastController(scope, mainDisp),
            strings = KeyTokenStrings,
            ioDispatcher = gatedIo,
            mainImmediate = mainDisp,
            defaultDispatcher = baseIoDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            // Adult sees the R-rated Plex copy.
            val adultGroups = controller.computeUnifiedWorkCopyGroups(ui.value)
            assertEquals(1, adultGroups.size)
            assertEquals("Restricted Thriller", adultGroups.single().title)

            // Pause an in-flight async work-copy projection for the adult profile.
            blockNextIo.set(true)
            val staleResult = CompletableDeferred<List<com.dialbird.app.vm.ux.UnifiedWorkCopyGroup>?>()
            val staleJob = launch {
                staleResult.complete(controller.computeUnifiedWorkCopyGroupsWithOverrides(ui.value))
            }
            val pendingIo = withTimeout(5_000L) { trappedIo.await() }

            // Switch to Kids profile while adult projection is still in flight.
            ui.update { it.copy(activeProfile = kidsProfile, parent = ParentRules(enabled = true, unlocked = false, maxRating = "PG")) }
            controller.reloadUxAndProfilePrefs(kidsProfile.id)

            // Release stale IO and verify it returns null (invalidated!) instead of leaking adult results.
            baseIoDisp.dispatch(kotlin.coroutines.EmptyCoroutineContext, pendingIo)
            staleJob.join()
            assertNull(staleResult.await(), "In-flight copy projection must be invalidated when profile changes")

            // Fresh projection for Kids profile hides the R-rated copy completely pre-projection.
            val kidsGroups = controller.computeUnifiedWorkCopyGroupsWithOverrides(ui.value)
            assertNotNull(kidsGroups)
            assertTrue(kidsGroups.isEmpty(), "Kids profile must see zero groups for R-rated Plex item")
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { controller.onCleared() },
                )
            } finally {
                okClient.shutdownForTest()
                mainDisp.close()
                baseIoDisp.close()
                mainExec.shutdownNow()
                ioExec.shutdownNow()
            }
        }
    }
}
