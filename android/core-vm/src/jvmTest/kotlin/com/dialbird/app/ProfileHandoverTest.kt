package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileHandoverTest {
    private val source = PlaylistSourceEntity(
        id = "source", name = "Test", sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
    )
    private val sports = ChannelEntity(
        channelId = "sports", sourceId = source.id, title = "Sports", bucket = "Sports", streamRef = "1",
    )
    private val family = ChannelEntity(
        channelId = "family", sourceId = source.id, title = "Family", bucket = "Kids", streamRef = "2",
    )

    // Observe the publish on its own thread of execution and cancel the dialog before the
    // first post-commit database read. This models disposal without a sleep or a frame race.
    private suspend fun dismissAtCommit(store: DialbirdStore, target: UserProfileEntity, pin: String? = null) =
        withTimeout(10_000L) {
            val picker = launch(start = CoroutineStart.LAZY) { store.switchProfile(target.id, pin) }
            val handover = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                store.uiState.first { it.activeProfile.id == target.id && !it.showProfilePicker }
                    .also { picker.cancel() }
            }
            picker.start()
            val firstFrame = handover.await()
            picker.join()
            assertTrue(picker.isCancelled)
            firstFrame
        }

    @Test
    fun dismissingPickerCannotLeaveOutgoingContentOrInterruptRestrictedReload() =
        runIsolatedStoreTest { store, db, _, _, _, _ ->
            store.profileController.initialize()
            val child = store.createProfile("Child", isKidsProfile = true, allowedGroupsJson = """["Kids"]""")
            val raw = listOf(sports, family)
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(raw)
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = family.channelId, profileId = child.id, sortOrder = 1))
            store.catalogProjection.latestRawEnabledChannels.set(raw)
            store.catalogProjection.updateRawEnabledIndexes(raw)
            store.uiStateAccess.update { state ->
                state.copy(
                    enabledModules = EnabledAppModules(sportsHub = false, dvrRecordings = false),
                    showProfilePicker = true,
                    sources = listOf(source),
                    hasLoadedCatalog = true,
                    allEnabledChannels = raw,
                    visibleChannels = raw,
                    selectedBucket = sports.bucket,
                    buckets = listOf(sports.bucket, family.bucket),
                    guideSearchQuery = sports.title,
                    favoriteChannelIds = setOf(sports.channelId),
                    multiView = MultiViewUiState(tileChannels = raw),
                    plex = state.plex.copy(isConfigured = true, activeHomeUserUuid = "outgoing"),
                )
            }
            val first = dismissAtCommit(store, child)
            assertTrue(first.isKidsModeRestricted)
            assertTrue(first.plex.homeSessionLocked)
            assertTrue(first.visibleChannels.isEmpty())
            assertTrue(first.allEnabledChannels.isEmpty())
            assertTrue(first.multiView.tileChannels.isEmpty())
            assertTrue(first.favoriteChannelIds.isEmpty())
            assertTrue(first.guideSearchQuery.isEmpty())
            assertNull(first.selectedBucket)
            val reloaded = withTimeout(10_000L) {
                store.uiState.first { it.channelGroupingProfileId == child.id }
            }
            assertEquals(listOf(family.channelId), reloaded.visibleChannels.map { it.channelId })
            assertEquals(setOf(family.channelId), reloaded.favoriteChannelIds)
        }

    @Test
    fun pinUnlockRebuildsFromDatabaseAndResumesDeferredWorkAfterPickerDisposal() =
        runIsolatedStoreTest { store, db, _, _, _, _ ->
            store.profileController.initialize()
            val adult = store.createProfile("Adult", pin = "1234")
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(family, sports))
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = EnabledAppModules(sportsHub = false, dvrRecordings = false),
                    activeProfile = ProfileController.lockedPlaceholderProfile(),
                    showProfilePicker = true,
                    sources = listOf(source),
                    hasLoadedCatalog = true,
                    allEnabledChannels = listOf(family),
                    visibleChannels = listOf(family),
                    autoResumeLastChannel = false,
                )
            }
            store.hostLifecycle.autoResumeDeferredByProfilePicker = true
            assertFalse(store.switchProfile(adult.id, pinInput = "0000"))
            assertTrue(store.uiState.value.isProfileSelectionRequired)
            assertTrue(store.hostLifecycle.autoResumeDeferredByProfilePicker)
            dismissAtCommit(store, adult, "1234")
            assertTrue(awaitCondition { !store.hostLifecycle.autoResumeDeferredByProfilePicker })
            assertEquals(setOf(family.channelId, sports.channelId), store.uiState.value.visibleChannels.map { it.channelId }.toSet())
        }

    @Test
    fun dismissalBeforeAuthorizationDoesNotSwitchProfiles() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.profileController.initialize()
        val other = store.createProfile("Other")
        store.openProfilePicker()
        val existingJobs = store.jobs.activeTrackedSnapshot().toSet()
        coroutineScope {
            // The isolated harness runs the queued store work on this same single-thread executor.
            val picker = launch(start = CoroutineStart.UNDISPATCHED) { store.switchProfile(other.id) }
            picker.cancelAndJoin()
        }
        withTimeout(10_000L) { store.jobs.activeTrackedSnapshot().filterNot { it in existingJobs }.joinAll() }
        assertEquals(UserProfileEntity.DEFAULT_ID, store.uiState.value.activeProfile.id)
        assertTrue(store.uiState.value.isProfilePickerVisible)
    }
}
