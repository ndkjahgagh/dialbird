package com.dialbird.app

import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.store.SinglePlaybackCoordinator
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.ReminderProgrammePolicy
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Release 3.9.1 `:core-vm` audit remediation tests covering:
 * - `VM-1`: Memoized sparse `emptyMap()` `effectiveGuideIds` does not re-query Room / re-run `resolveAll`.
 * - `VM-2`: `.trim()` on `canonicalKey` in `buildChannelStreamVariants`, background `CatalogIndex` pre-warm,
 *   and `NAS_SHARED_SOURCE_ID && channelId !in raw.byId` guard in `LocalDvrDelegate` & `ParentalSessionCoordinator`.
 * - `VM-3`: `enabledChannelsByFeedKey` O(1) lookup and off-Main `refreshProfileBudget` for large catalogs.
 * - `VM-4`: LAN editor channel/group patches do not bump `SyncRepository.catalogRevision`.
 * - `VM-5` (Part A): `SyncRepository.epgRevision` bump refreshes `effectiveGuideIds` inside the running EPG loop.
 * - `VM-6`: Keyed `reprojectForDisplaySettings` re-reads latest UI state without concurrent pileup.
 * - `VM-9`: `reloadCatalogFromDb(force = false)` reuses `catalogIndex` when catalog revision and source keys match.
 */
class Patch391CoreVmAuditTest {
    @Test
    fun playbackIndexPreparesLargeTitleGroupsAndKeepsSmallListsLazy() {
        val channels = List(500) {
            ChannelEntity(channelId = "c$it", sourceId = "s", streamRef = "xtream:live:$it.ts", title = "Channel $it")
        }
        assertFalse(CatalogIndex.forPlayback(channels.take(2)).isByNormTitleInitialized)
        val prepared = CatalogIndex.forPlayback(channels)
        assertTrue(prepared.isByNormTitleInitialized)
        assertTrue(prepared.isByTvgIdLowerInitialized)
        assertTrue(prepared.isByFeedKeyInitialized)
    }

    @Test
    fun aFinalClearWinsOverPendingProgressUpdatesForOnlyThatTitle() =
        runIsolatedStoreTest { store, db, _, _, _, _ ->
            val profile = store.uiState.value.activeProfile.id
            val key = PlaybackProgressEntity.buildKey("vod", "movie")
            val other = PlaybackProgressEntity.buildKey("vod", "second")
            repeat(16) { i ->
                store.singlePlayback.saveWatchProgressInternal("vod", "movie", "First", null, 10_000L + i, 80_000L)
                store.singlePlayback.saveWatchProgressInternal("vod", "second", "Second", null, 10_000L + i, 80_000L)
            }
            store.singlePlayback.clearWatchProgress(key)
            store.singlePlayback.awaitPendingWatchProgressWrites()
            assertEquals(null, db.playbackProgressDao().getByKey(key, profile))
            assertEquals(10_015L, db.playbackProgressDao().getByKey(other, profile)?.positionMs)
        }

    @Test
    fun unattendedAudioRequiresNoOngoingProgrammeRatingCheck() {
        val locked = ParentRules(enabled = true, unlocked = false, maxRating = "PG")
        fun allowed(rules: ParentRules) = SinglePlaybackCoordinator.permitsUnattendedAudio(MainUiState(parent = rules))
        assertFalse(allowed(locked))
        assertFalse(allowed(locked.copy(maxRating = null, blockAdult = true)))
        assertTrue(allowed(locked.copy(unlocked = true)))
        assertTrue(allowed(locked.copy(maxRating = null)))
    }

    @Test
    fun deletedProfileLosesOnlyItsOwnFollowAlerts() {
        val prefs = InMemoryPreferencesStore()
        val first = FollowedProgrammeRule(id = "one", profileId = "a", titleQuery = "News", notifyEnabled = true)
        val second = first.copy(id = "two", profileId = "b")
        UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(first, second))
        assertEquals(mapOf("one" to "a", "two" to "b"), UxPreferencesStore.activeFollowAlertOwnersOrNull(prefs))
        UxPreferencesStore.removeProfilePersonalization(prefs, "a")
        assertEquals(mapOf("two" to "b"), UxPreferencesStore.activeFollowAlertOwnersOrNull(prefs))
    }

    @Test
    fun remindersRecheckShiftedProgrammeRatingAndVisibilityAtDelivery() =
        runIsolatedStoreTest { _, db, _, _, _, _ ->
            val start = 1_800_000_000L
            db.playlistSourceDao().upsert(PlaylistSourceEntity(
                id = "s", name = "Live", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = "CURATED_PASSTHROUGH", enabled = true,
            ))
            val ch = ChannelEntity(
                channelId = "live", sourceId = "s", streamRef = "xtream:live:1.ts",
                title = "Live", tvgIdLower = "live", tvgShiftMinutes = 5,
            )
            val event = ReminderEntity(
                reminderId = "epg_live", channelId = "live", title = "Film", subtitle = "",
                gameId = "", triggerEpochSec = start + 300L, fired = false,
            )
            val pref = ChannelPrefEntity(channelId = "live")
            val rules = ParentRules(enabled = true, unlocked = false, maxRating = "PG")
            suspend fun allowed(preference: ChannelPrefEntity = pref) =
                ReminderProgrammePolicy.allows(db, event, ch, preference, rules, ParentRules())
            assertFalse(allowed())
            val programme = EpgProgramEntity(
                sourceId = "s", tvgIdLower = "live", startEpochSec = start,
                endEpochSec = start + 3600L, title = "Film", contentRating = "G",
            )
            db.epgProgramDao().insertBatch(listOf(programme))
            assertTrue(allowed())
            assertFalse(allowed(pref.copy(hidden = true)))
            val auto = ch.copy(tvgIdLower = "obsolete", canonicalKey = "station")
            val donor = ch.copy(channelId = "donor", canonicalKey = "station")
            db.channelDao().insertBatch(listOf(auto, donor))
            assertTrue(ReminderProgrammePolicy.allows(db, event, auto, pref, rules, ParentRules()))
            assertTrue(ReminderProgrammePolicy.allows(db, event, auto, pref.copy(customEpgTvgId = "live"), rules, rules))
            assertFalse(ReminderProgrammePolicy.allows(db, event, auto, pref.copy(customEpgTvgId = "unknown"), rules, rules))
            db.epgProgramDao().insertBatch(listOf(programme.copy(contentRating = "R")))
            assertFalse(allowed())
        }


    @Test
    fun vm1_steadyStateEmptyEffectiveGuideIdsDoesNotRequeryOrRerunResolveAll() {
        val scheduledAuto = CopyOnWriteArrayList<Recording>()
        val platform = ControllableStorePlatformHost(nowMs = 1_800_000_000_000L)
        val nowSec = platform.nowMs / 1000L
        val prefs = InMemoryPreferencesStore()
        val recordingPlatform = object : DvrPlatform by JvmDvrPlatform(prefs) {
            override suspend fun scheduleAutoDvrRecording(
                item: Recording,
                prePaddingMinutes: Int,
                postPaddingMinutes: Int,
                trims: List<ScheduledWindowTrim>,
            ) {
                scheduledAuto.add(item)
            }
        }
        runIsolatedStoreTest(
            prefs = prefs,
            platform = platform,
            dvrPlatform = recordingPlatform,
        ) { store, db, _, _, _, _ ->
            val src = PlaylistSourceEntity(
                id = "src-vm1",
                name = "VM1 Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val ch = ChannelEntity(
                channelId = "ch-vm1",
                sourceId = "src-vm1",
                streamRef = "xtream:live:10.ts",
                tvgId = "espn.us",
                tvgIdLower = "espn.us",
                title = "ESPN HD",
                canonicalKey = "espn_us",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-vm1",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec + 3_600L,
                        endEpochSec = nowSec + 7_200L,
                        title = "Steady State Finals",
                    ),
                ),
            )
            db.autoDvrRuleDao().upsert(
                AutoDvrRuleEntity(
                    id = "rule-vm1",
                    label = "Steady State Finals",
                    ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                    matchQuery = "Steady State Finals",
                    channelId = "ch-vm1",
                    enabled = true,
                ),
            )
            val followRule = FollowedProgrammeRule(
                id = "follow-vm1",
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Steady State Finals",
                channelId = "ch-vm1",
                channelName = "ESPN HD",
                createdAtEpochMs = platform.nowMs,
                updatedAtEpochMs = platform.nowMs,
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(followRule))
            store.uiStateHolder.update {
                it.copy(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                    followedProgrammes = listOf(followRule),
                    effectiveGuideIds = emptyMap(),
                )
            }

            // First resolution computes sparse overrides -> steady-state emptyMap() (channel matches own tvgIdLower).
            val firstResolved = store.epgGuide.ensureEffectiveGuideIds(store.uiState.value)
            assertTrue("Steady-state channel matching own tvgIdLower produces empty sparse overrides", firstResolved.isEmpty())
            assertEquals(1L, store.epgGuide.effectiveGuideIdsResolveCount.get())

            // Both AutoDVR and Followed-Programme evaluation must hit the memoized emptyMap() cache without re-running resolveAll.
            store.dvr.evaluateAutoDvrRules()
            assertTrue(
                "AutoDvrDelegate must schedule recording using channel's own tvgIdLower",
                awaitCondition { scheduledAuto.any { it.channelId == "ch-vm1" && it.title == "Steady State Finals" } },
            )
            store.uxPersonalization.evaluateFollowedProgrammesAsync()
            assertTrue(
                "FollowAndWatchlistDelegate must match programme using channel's own tvgIdLower",
                awaitCondition {
                    store.uiState.value.upcomingFollowedMatches.any {
                        it.channelId == "ch-vm1" && it.programTitle == "Steady State Finals"
                    }
                },
            )
            assertTrue(store.epgGuide.ensureEffectiveGuideIds(store.uiState.value).isEmpty())
            assertEquals(
                "Steady-state empty sparse overrides must NOT re-query Room or re-run EffectiveGuideIdResolver.resolveAll",
                1L,
                store.epgGuide.effectiveGuideIdsResolveCount.get(),
            )
        }
    }

    @Test
    fun vm2_trimCanonicalKeyInStreamVariantsAndBackgroundPrewarmAndNasGuard() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm2",
            name = "VM2 Source",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val padded = ChannelEntity(
            channelId = "ch-pad",
            sourceId = "src-vm2",
            streamRef = "xtream:live:1.ts",
            title = "Alpha Feed",
            canonicalKey = " espn_us ",
            rawGroup = "Sports",
            bucket = "Sports",
        )
        val trimmed = ChannelEntity(
            channelId = "ch-trim",
            sourceId = "src-vm2",
            streamRef = "xtream:live:2.ts",
            tvgId = "espn.us",
            tvgIdLower = "espn.us",
            title = "Beta Stream",
            canonicalKey = "espn_us",
            rawGroup = "Sports",
            bucket = "Sports",
        )

        // (c) Missing .trim() fix: padded canonicalKey must match trimmed CatalogIndex.byFeedKey entries.
        val variantIndex = CatalogIndex(listOf(padded, trimmed))
        store.catalogProjection.catalogIndex = variantIndex
        store.catalogProjection.enabledChannelsById = variantIndex.byId
        store.uiStateHolder.update {
            it.copy(
                sources = listOf(src),
                allEnabledChannels = listOf(padded, trimmed),
                visibleChannels = listOf(padded, trimmed),
            )
        }
        val variants = store.singlePlayback.buildChannelStreamVariants(padded, store.uiState.value)
        assertEquals(
            "buildChannelStreamVariants must trim channel.canonicalKey before looking up byFeedKey",
            setOf("ch-pad", "ch-trim"),
            variants.map { it.channelId }.toSet(),
        )

        // (d) Guard in LocalDvrDelegate & ParentalSessionCoordinator: local/known recordings must NOT touch byFeedKey or byNormTitle.
        val guardedIndex = CatalogIndex(listOf(trimmed))
        assertFalse(guardedIndex.isByFeedKeyInitialized)
        assertFalse(guardedIndex.isByNormTitleInitialized)
        store.catalogProjection.catalogIndex = guardedIndex
        store.catalogProjection.enabledChannelsById = guardedIndex.byId
        store.uiStateHolder.update {
            it.copy(
                parent = ParentRules(enabled = true, unlocked = false),
                allEnabledChannels = listOf(trimmed),
                visibleChannels = listOf(trimmed),
            )
        }
        val localRec = Recording(
            id = "rec-local-vm2",
            channelId = "ch-trim",
            sourceId = "src-vm2",
            channelTitle = "Beta Stream",
            groupKey = "Sports",
            feedKey = "espn_us",
            title = "Local Game",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
        )
        assertTrue(store.dvr.canAccessRecording(localRec))
        assertFalse("Local known-channel recording must not materialize byFeedKey", guardedIndex.isByFeedKeyInitialized)
        assertFalse("Local known-channel recording must not materialize byNormTitle", guardedIndex.isByNormTitleInitialized)

        val progress = PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey("recording", localRec.id),
            itemType = "recording",
            itemId = localRec.id,
            title = localRec.title,
            channelId = localRec.channelId,
            positionMs = 500L,
            durationMs = 1_000L,
            updatedAtEpochMs = 2_000L,
        )
        val filteredCw = store.parentalSession.filterContinueWatchingForParent(
            items = listOf(progress),
            parent = store.uiState.value.parent,
            recordings = listOf(localRec),
            raw = guardedIndex,
        )
        assertEquals(listOf(localRec.id), filteredCw.map { it.itemId })
        assertFalse("filterContinueWatchingForParent without missing NAS recording must not materialize byFeedKey", guardedIndex.isByFeedKeyInitialized)
        assertFalse("filterContinueWatchingForParent without missing NAS recording must not materialize byNormTitle", guardedIndex.isByNormTitleInitialized)

        // Shared NAS recording with unknown local channelId MUST still cross-check byFeedKey / byNormTitle and succeed.
        val nasRec = Recording(
            id = "rec-nas-vm2",
            channelId = "remote-tv-ch",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "Beta Stream",
            groupKey = "Sports",
            feedKey = "espn_us",
            title = "Shared NAS Game",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
        )
        assertTrue(store.dvr.canAccessRecording(nasRec))
        assertTrue("Shared NAS recording with unknown channelId must use byFeedKey", guardedIndex.isByFeedKeyInitialized)
        assertTrue("Shared NAS recording with unknown channelId must use byNormTitle", guardedIndex.isByNormTitleInitialized)

        // (a) Background pre-warm on defaultDispatcher after catalog publish warms byFeedKey & byTvgIdLower without touching byNormTitle.
        store.uiStateHolder.update { it.copy(parent = ParentRules()) }
        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(listOf(trimmed))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(
            "Background pre-warm must initialize byFeedKey and byTvgIdLower after catalog publish",
            awaitCondition {
                val idx = store.catalogProjection.catalogIndex
                idx.isByFeedKeyInitialized && idx.isByTvgIdLowerInitialized
            },
        )
        assertFalse(
            "Background pre-warm must not eagerly materialize byNormTitle",
            store.catalogProjection.catalogIndex.isByNormTitleInitialized,
        )
    }

    @Test
    fun vm3_enabledChannelsByFeedKeyAndOffMainLargeCatalogProfileBudget() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm3",
            name = "VM3 Source",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "CURATED_PASSTHROUGH",
            maxConnections = 4,
            enabled = true,
        )
        val count = MultiViewController.PROFILE_BUDGET_SYNC_THRESHOLD + 64
        val channels = (1..count).map { i ->
            ChannelEntity(
                channelId = "ch-vm3-$i",
                sourceId = "src-vm3",
                streamRef = "xtream:live:$i.ts",
                title = "Channel $i",
                canonicalKey = if (i <= 2) "lin:news" else "lin:other:$i",
                visibility = if (i == 2) "standby" else "visible",
                rawGroup = "News",
                bucket = "News",
            )
        }
        val idx = CatalogIndex(channels)
        store.catalogProjection.catalogIndex = idx
        store.catalogProjection.enabledChannelsById = idx.byId
        store.uiStateHolder.update {
            it.copy(
                sources = listOf(src),
                allEnabledChannels = channels,
                visibleChannels = channels,
                multiViewDecoderCap = 2,
            )
        }

        val feedPeers = store.catalogProjection.enabledChannelsByFeedKey("lin:news", store.uiState.value)
        assertEquals(setOf("ch-vm3-1", "ch-vm3-2"), feedPeers.map { it.channelId }.toSet())

        store.setMultiViewDecoderCap(4)
        assertTrue(
            "Large catalog refreshProfileBudget must offload to defaultDispatcher and publish maxConcurrentTiles == 4",
            awaitCondition { store.uiState.value.multiViewBudget.maxConcurrentTiles == 4 },
        )
    }

    @Test
    fun vm3_setMultiViewDecoderCapNotClobberedByConcurrentBudgetRefreshOrProbe() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm3-race",
            name = "VM3 Race Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "CURATED_PASSTHROUGH",
            maxConnections = 4,
            enabled = true,
        )
        val channels = (1..4).map { i ->
            ChannelEntity(
                channelId = "ch-vm3-race-$i",
                sourceId = "src-vm3-race",
                streamRef = "https://example.invalid/$i.ts",
                title = "Race Channel $i",
                rawGroup = "Sports",
                bucket = "Sports",
            )
        }
        val idx = CatalogIndex(channels)
        store.catalogProjection.catalogIndex = idx
        store.catalogProjection.enabledChannelsById = idx.byId
        store.uiStateHolder.update {
            it.copy(
                sources = listOf(src),
                allEnabledChannels = channels,
                visibleChannels = channels,
                multiViewDecoderCap = 2,
            )
        }

        // Launch both background startup budget computations while cap is 2, then immediately raise cap to 4.
        repeat(10) {
            store.prefs.edit { remove("mv_decoder_cap") }
            store.uiStateHolder.update { it.copy(multiViewDecoderCap = 2) }
            store.multiView.refreshConnectionBudgetAsync(listOf(src))
            store.multiView.startDecoderCapProbe()
            store.setMultiViewDecoderCap(4)
            assertTrue(
                "setMultiViewDecoderCap(4) must publish maxConcurrentTiles == 4",
                awaitCondition { store.uiState.value.multiViewBudget.maxConcurrentTiles == 4 },
            )
            delay(30L)
            assertEquals(4, store.uiState.value.multiViewDecoderCap)
            assertEquals(4, store.uiState.value.multiViewBudget.maxConcurrentTiles)
            assertTrue("2x2" in store.uiState.value.multiViewBudget.allowedLayouts)
        }
    }

    @Test
    fun vm4_lanEditorChannelAndGroupEditsDoNotBumpCatalogRevision() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm4",
            name = "VM4 Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val ch = ChannelEntity(
            channelId = "ch-vm4",
            sourceId = "src-vm4",
            streamRef = "https://example.invalid/1.ts",
            title = "News 1",
            rawGroup = "News",
            bucket = "News",
        )
        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(listOf(ch))
        store.catalogProjection.reloadCatalogFromDb(force = true)

        val revBefore = SyncRepository.catalogRevision.value
        val handler = store.lanEditor.buildHandler()
        val (chStatus, _) = handler.handlePatchChannels("""{"patches":[{"channelId":"ch-vm4","customTitle":"Renamed News"}]}""")
        val (grpStatus, _) = handler.handlePatchGroups("""{"patches":[{"groupKey":"News","hidden":true}]}""")
        assertEquals(200, chStatus)
        assertEquals(200, grpStatus)
        assertEquals(
            "LAN channel/group pref edits must not bump SyncRepository.catalogRevision",
            revBefore,
            SyncRepository.catalogRevision.value,
        )
    }

    @Test
    fun vm5_epgRevisionBumpRefreshesEffectiveGuideIdsInsideRunningLoop() {
        val platform = ControllableStorePlatformHost(nowMs = 1_800_000_000_000L)
        val nowSec = platform.nowMs / 1000L
        runIsolatedStoreTest(platform = platform) { store, db, _, _, _, _ ->
            val src = PlaylistSourceEntity(
                id = "src-vm5",
                name = "VM5 Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            val donor = ChannelEntity(
                channelId = "ch-vm5-donor",
                sourceId = "src-vm5",
                streamRef = "xtream:live:1.ts",
                tvgId = "espn.us",
                tvgIdLower = "espn.us",
                title = "ESPN HD",
                canonicalKey = "espn_us",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            val copyBlankTvg = ChannelEntity(
                channelId = "ch-vm5-copy",
                sourceId = "src-vm5",
                streamRef = "xtream:live:2.ts",
                tvgId = "",
                tvgIdLower = "",
                title = "ESPN Backup",
                canonicalKey = "espn_us",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(donor, copyBlankTvg))
            store.catalogProjection.reloadCatalogFromDb(force = true)

            assertTrue(
                "Initial EPG loop pass must complete with no guide rows yet",
                awaitCondition { store.epgGuide.effectiveGuideIdsResolveCount.get() >= 1L },
            )
            val resolvesBefore = store.epgGuide.effectiveGuideIdsResolveCount.get()
            assertTrue(store.uiState.value.effectiveGuideIds.isEmpty())

            // Background EPG-only sync writes programs and bumps SyncRepository.epgRevision without restarting the loop.
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-vm5",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec - 600L,
                        endEpochSec = nowSec + 3_600L,
                        title = "Live Finals",
                    ),
                ),
            )
            SyncRepository.invalidateGuideProjection()

            assertTrue(
                "epgRevision bump must re-run ensureEffectiveGuideIds and hydrate the blank-tvgId copy channel",
                awaitCondition(timeoutMs = 5_000L) {
                    store.epgGuide.effectiveGuideIdsResolveCount.get() > resolvesBefore &&
                        store.uiState.value.effectiveGuideIds["ch-vm5-copy"] == "espn.us" &&
                        store.uiState.value.epgByChannelId["ch-vm5-copy"]?.firstOrNull()?.title == "Live Finals"
                },
            )
        }
    }

    @Test
    fun vm6_reprojectForDisplaySettingsUsesKeyedJobAndAppliesLatestCountryFilter() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm6",
            name = "VM6 Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val usCh = ChannelEntity(
            channelId = "ch-us",
            sourceId = "src-vm6",
            streamRef = "https://example.invalid/us.ts",
            tvgId = "cnn.us",
            tvgIdLower = "cnn.us",
            title = "US | CNN",
            rawGroup = "US | News",
            bucket = "News",
        )
        val ukCh = ChannelEntity(
            channelId = "ch-uk",
            sourceId = "src-vm6",
            streamRef = "https://example.invalid/uk.ts",
            tvgId = "bbc1.uk",
            tvgIdLower = "bbc1.uk",
            title = "UK | BBC One",
            rawGroup = "UK | News",
            bucket = "News",
        )
        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(listOf(usCh, ukCh))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertEquals(2, store.uiState.value.visibleChannels.size)

        // Rapid consecutive toggles cancel prior keyed reprojection and converge on the latest state ("US").
        store.setAllowedCountries(setOf("UK"))
        store.setAllowedCountries(setOf("US"))
        assertTrue(
            "Keyed display-settings reproject must converge on the latest US country filter",
            awaitCondition { store.uiState.value.visibleChannels.map { it.channelId } == listOf("ch-us") },
        )
        delay(80L)
        assertEquals(listOf("ch-us"), store.uiState.value.visibleChannels.map { it.channelId })
    }

    @Test
    fun vm9_reloadCatalogFromDbNonForceReusesCatalogIndexWhenCatalogAndSourcesUnchanged() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vm9",
            name = "VM9 Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val ch = ChannelEntity(
            channelId = "ch-vm9",
            sourceId = "src-vm9",
            streamRef = "https://example.invalid/vm9.ts",
            title = "Original VM9",
            rawGroup = "News",
            bucket = "News",
        )
        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(listOf(ch))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        val initialIndex = store.catalogProjection.catalogIndex

        // Mutate only channel_prefs so alreadyPublishedSame is false while catalogRev and curSourceKeys stay identical.
        db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-vm9", customTitle = "Custom VM9"))
        store.catalogProjection.reloadCatalogFromDb(force = false)
        assertSame(
            "reloadCatalogFromDb(force = false) must reuse existing CatalogIndex when catalogRev and source keys are unchanged",
            initialIndex,
            store.catalogProjection.catalogIndex,
        )
        assertEquals("Custom VM9", store.uiState.value.channelPrefs["ch-vm9"]?.customTitle)

        // force = true must still reload from SQLite and publish a fresh CatalogIndex.
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertNotSame(
            "reloadCatalogFromDb(force = true) must still re-read channels from SQLite",
            initialIndex,
            store.catalogProjection.catalogIndex,
        )
    }
}
