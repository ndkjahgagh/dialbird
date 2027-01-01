package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * From android/ run ./gradlew :core-data:jvmTest --tests '*SyncApplyBoundaryTest'.
 * All fixtures use an in-memory Room database and in-memory settings.
 * The tests assert the intended behavior, so regressions make the suite fail.
 */
class SyncApplyBoundaryTest {
    private val now = 1_800_000_000_000L

    private class Interrupted : RuntimeException("Simulated interruption before preferences commit")

    private class InterruptiblePrefs(
        private val backing: InMemoryPreferencesStore,
    ) : PreferencesStore by backing {
        var interruptNextCommit = false

        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            if (commit && interruptNextCommit) {
                interruptNextCommit = false
                throw Interrupted()
            }
            return backing.edit(commit, block)
        }
    }

    @Test
    fun moduleEditAfterExportSurvivesApply() = checkModuleEdit(restart = false)

    @Test
    fun moduleEditAfterExportSurvivesCheckpointRecovery() = checkModuleEdit(restart = true)

    private fun checkModuleEdit(restart: Boolean) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val interruptible = InterruptiblePrefs(prefs)
            val repo = UserSyncRepository(db, interruptible, InMemorySecretStore(), nowMs = { now + 100 })
            repo.setSyncConfiguredHint(true)
            val old = EnabledAppModules(iptvLive = true, plex = false, jellyfin = false)
            ModuleGatingPolicy.persistModules(prefs, old, commit = true)
            repo.recordModulesChanged(old, now - 100)
            val snapshot = repo.exportLocalPayload("test-device", now)
            assertEquals(false, snapshot.enabledAppModules?.plex)

            // The user enables Plex while the exported snapshot is in flight.
            val edited = old.copy(plex = true)
            ModuleGatingPolicy.persistModules(prefs, edited, commit = true)
            repo.recordModulesChanged(edited, now + 10)
            assertEquals(true, ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.plex)

            // With no remote changes, the exported snapshot is also the merged payload.
            suspend fun applySnapshot() {
                repo.applyMergedPayload(snapshot, preSyncLocal = snapshot, snapshotTimestampMs = now)
            }
            if (restart) {
                interruptible.interruptNextCommit = true
                assertFailsWith<Interrupted> { applySnapshot() }
                val recovered = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 500 })
                assertTrue(recovered.recoverPendingApplyCheckpointIfNeeded())
            } else {
                applySnapshot()
            }

            assertEquals(
                true, ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.plex,
                "Applying the older snapshot must preserve a newer local Plex toggle (restart=$restart).",
            )
            val nextExport = repo.exportLocalPayload("test-device", now + 600)
            assertEquals(edited, nextExport.enabledAppModules)
            assertEquals(now + 10, nextExport.enabledAppModulesUpdatedAtEpochMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun unchangedLocalSettingsAcceptRemoteChangesOnRecovery() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val interruptible = InterruptiblePrefs(prefs)
            val repo = UserSyncRepository(db, interruptible, InMemorySecretStore(), nowMs = { now })
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(plex = true), commit = true)
            val snapshot = repo.exportLocalPayload("test-device", now)
            val incoming = snapshot.copy(
                enabledAppModules = EnabledAppModules(jellyfin = true),
                enabledAppModulesUpdatedAtEpochMs = now + 10,
                uxSettings = SyncedUxSettings(simpleTvMode = true, updatedAtEpochMs = now + 10),
            )
            interruptible.interruptNextCommit = true
            assertFailsWith<Interrupted> {
                repo.applyMergedPayload(incoming, preSyncLocal = snapshot, snapshotTimestampMs = now)
            }
            val recovered = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 500 })
            assertTrue(recovered.recoverPendingApplyCheckpointIfNeeded())
            assertEquals(incoming.enabledAppModules, ModuleGatingPolicy.readPersistedModulesOrNull(prefs))
            assertEquals(incoming.uxSettings, UxPreferencesStore.readUxSettings(prefs))
            val exported = recovered.exportLocalPayload("test-device", now + 600)
            assertEquals(incoming.enabledAppModulesUpdatedAtEpochMs, exported.enabledAppModulesUpdatedAtEpochMs)
            assertEquals(incoming.uxSettings, exported.uxSettings)
            assertFalse(recovered.recoverPendingApplyCheckpointIfNeeded())
        } finally {
            db.close()
        }
    }

    @Test
    fun firstLocalSettingsDuringUploadAndLaterModuleChangeSurviveRestart() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val interruptible = InterruptiblePrefs(prefs)
            val repo = UserSyncRepository(db, interruptible, InMemorySecretStore(), nowMs = { now })
            val snapshot = repo.exportLocalPayload("test-device", now)
            val incoming = snapshot.copy(
                enabledAppModules = EnabledAppModules(jellyfin = true),
                enabledAppModulesUpdatedAtEpochMs = now + 60_000,
                uxSettings = SyncedUxSettings(simpleTvMode = true, updatedAtEpochMs = now),
            )
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(plex = true), commit = true)
            // A device clock adjustment must not disguise a local edit after export.
            val editedUx = UxPreferencesStore.writeUxSettings(
                prefs, SyncedUxSettings(rewindOnResumeSec = 11), updatedAtMs = now - 10_000, commit = true,
            )
            interruptible.interruptNextCommit = true
            assertFailsWith<Interrupted> {
                repo.applyMergedPayload(incoming, preSyncLocal = snapshot, snapshotTimestampMs = now)
            }
            val editedAgain = EnabledAppModules(localMedia = true)
            ModuleGatingPolicy.persistModules(prefs, editedAgain, commit = true)
            val recovered = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 500 })
            assertTrue(recovered.recoverPendingApplyCheckpointIfNeeded())
            assertEquals(editedAgain, ModuleGatingPolicy.readPersistedModulesOrNull(prefs))
            val expectedUx = editedUx.copy(updatedAtEpochMs = now + 1)
            assertEquals(expectedUx, UxPreferencesStore.readUxSettings(prefs))
            val exported = recovered.exportLocalPayload("test-device", now + 600)
            assertTrue(exported.enabledAppModulesUpdatedAtEpochMs > incoming.enabledAppModulesUpdatedAtEpochMs)
            val nextMerge = UserSyncRepository.mergeSyncPayloads(exported, incoming)
            assertEquals(editedAgain, nextMerge.enabledAppModules)
            assertEquals(expectedUx, nextMerge.uxSettings)
        } finally {
            db.close()
        }
    }

    @Test
    fun skewedModuleEditDuringUploadAndUxEditAfterCrashWinNextMerge() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val interruptible = InterruptiblePrefs(prefs)
            val repo = UserSyncRepository(db, interruptible, InMemorySecretStore(), nowMs = { now })
            val snapshot = repo.exportLocalPayload("test-device", now)
            val remoteRevision = now + 60_000
            val incoming = snapshot.copy(
                enabledAppModules = EnabledAppModules(jellyfin = true),
                enabledAppModulesUpdatedAtEpochMs = remoteRevision,
                uxSettings = SyncedUxSettings(simpleTvMode = true, updatedAtEpochMs = remoteRevision),
            )
            val modules = EnabledAppModules(plex = true)
            ModuleGatingPolicy.persistModules(prefs, modules, commit = true)
            repo.recordModulesChanged(modules, now - 100)
            interruptible.interruptNextCommit = true
            assertFailsWith<Interrupted> {
                repo.applyMergedPayload(incoming, preSyncLocal = snapshot, snapshotTimestampMs = now)
            }
            val ux = UxPreferencesStore.writeUxSettings(
                prefs, SyncedUxSettings(rewindOnResumeSec = 17), updatedAtMs = now - 100, commit = true,
            )
            val recovered = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 500 })
            assertTrue(recovered.recoverPendingApplyCheckpointIfNeeded())
            val exported = recovered.exportLocalPayload("test-device", now + 600)
            assertEquals(remoteRevision + 1, exported.enabledAppModulesUpdatedAtEpochMs)
            val nextMerge = UserSyncRepository.mergeSyncPayloads(exported, incoming)
            assertEquals(modules, nextMerge.enabledAppModules)
            assertEquals(ux.copy(updatedAtEpochMs = remoteRevision + 1), nextMerge.uxSettings)
        } finally {
            db.close()
        }
    }

    @Test
    fun profileRemovedDuringPostCommitFileCleanupCannotRegainPersonalization() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            for (id in listOf("purged", "concurrent")) {
                db.userProfileDao().upsert(UserProfileEntity(id = id, name = id, createdAtEpochMs = now - 5_000))
            }
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "dl", profileId = "purged", sourceId = "src", itemKind = "movie",
                    itemId = "m", title = "Test", streamRef = "ref", localPath = "/media/movie.mp4",
                    status = VodDownloadEntity.STATUS_PAUSED,
                ),
            )
            val repo = UserSyncRepository(
                db, prefs, InMemorySecretStore(), nowMs = { now },
                deleteDownloadFile = {
                    // This callback runs after the initial Room commit and before preferences.
                    runBlocking { db.userProfileDao().deleteById("concurrent") }
                    true
                },
            )
            val item = VodWatchlistItem(
                profileId = "concurrent", itemKey = "iptv_movie:src:m", itemKind = "iptv_movie",
                itemId = "m", sourceId = "src", title = "Sample",
                addedAtEpochMs = now - 100, updatedAtEpochMs = now - 100,
            )
            val rule = FollowedProgrammeRule(id = "show", profileId = "concurrent", titleQuery = "Show", updatedAtEpochMs = now)
            repo.applyMergedPayload(
                UserSyncPayload(
                    exportedAtEpochMs = now, deviceId = "peer",
                    profiles = listOf(SyncedProfile(id = "purged", name = "", updatedAtEpochMs = now, deleted = true)),
                    vodWatchlist = listOf(item, item.copy(profileId = UserProfileEntity.DEFAULT_ID)),
                    followedProgrammes = listOf(
                        rule, rule.copy(id = "old", deleted = true, deletionPublishedAtEpochMs = now),
                    ),
                ),
            )
            assertFalse(db.userProfileDao().getAll().any { it.id == "concurrent" })
            assertEquals(listOf(item.itemKey), UxPreferencesStore.readVodWatchlist(prefs, UserProfileEntity.DEFAULT_ID).map { it.itemKey })
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs, "concurrent", includeDeleted = true).isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs, "concurrent", includeDeleted = true).isEmpty())
            assertTrue(repo.loadTombstones().followedDeletionPublishedAt.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun profileDeletionAlonePreventsOrphanWatchlistRows() = checkProfileDeletion(editUx = false)

    @Test
    fun profileDeletionWithUnrelatedSettingsEditAlsoPreventsOrphans() = checkProfileDeletion(editUx = true)

    private fun checkProfileDeletion(editUx: Boolean) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val interruptible = InterruptiblePrefs(prefs)
            val repo = UserSyncRepository(db, interruptible, InMemorySecretStore(), nowMs = { now })
            val id = "removed-profile"
            db.userProfileDao().upsert(UserProfileEntity(id = id, name = "Temp", createdAtEpochMs = now - 5_000))
            val item = VodWatchlistItem(
                profileId = id, itemKey = "iptv_movie:src-1:movie", itemKind = "iptv_movie",
                itemId = "movie", sourceId = "src-1", title = "Sample",
                addedAtEpochMs = now - 100, updatedAtEpochMs = now - 100,
            )
            val retained = item.copy(profileId = UserProfileEntity.DEFAULT_ID)
            val rule = FollowedProgrammeRule(id = "series", profileId = id, titleQuery = "Series", updatedAtEpochMs = now - 100)
            val retainedRule = rule.copy(profileId = UserProfileEntity.DEFAULT_ID)
            val payload = UserSyncPayload(
                exportedAtEpochMs = now, deviceId = "peer",
                profiles = listOf(SyncedProfile(id = id, name = "Temp", updatedAtEpochMs = now - 5_000)),
                vodWatchlist = listOf(
                    item, retained,
                    item.copy(itemKey = "iptv_movie:src-1:old", itemId = "old", deleted = true, deletionPublishedAtEpochMs = now),
                ),
                followedProgrammes = listOf(
                    rule, retainedRule,
                    rule.copy(id = "old-series", deleted = true, deletionPublishedAtEpochMs = now),
                ),
            )
            interruptible.interruptNextCommit = true
            assertFailsWith<Interrupted> { repo.applyMergedPayload(payload, snapshotTimestampMs = now) }

            // Only the control case also advances the preferences revision.
            val revision = prefs.personalizationRevision()
            if (editUx) {
                UxPreferencesStore.writeUxSettings(
                    prefs, SyncedUxSettings(simpleTvMode = true, rewindOnResumeSec = 5, updatedAtEpochMs = now + 100),
                    updatedAtMs = now + 100, commit = true,
                )
            }
            db.userProfileDao().deleteById(id)
            assertEquals(editUx, prefs.personalizationRevision() != revision)
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs, id).isEmpty())

            val recovered = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 500 })
            assertTrue(recovered.recoverPendingApplyCheckpointIfNeeded())
            assertFalse(db.userProfileDao().getAll().any { it.id == id })
            assertEquals(
                listOf(retained.itemKey),
                UxPreferencesStore.readVodWatchlist(prefs, UserProfileEntity.DEFAULT_ID).map { it.itemKey },
                "Recovery must preserve the surviving profile's entry.",
            )
            assertEquals(
                0, UxPreferencesStore.readVodWatchlist(prefs, id).size,
                "Recovery must discard rows for a profile removed from Room (extra UX edit=$editUx).",
            )
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs, id, includeDeleted = true).isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs, id, includeDeleted = true).isEmpty())
            assertEquals(
                listOf(retainedRule.id),
                UxPreferencesStore.readFollowedProgrammes(prefs, UserProfileEntity.DEFAULT_ID).map { it.id },
            )
            val tombstones = recovered.loadTombstones()
            assertTrue(tombstones.watchlistDeletionPublishedAt.isEmpty())
            assertTrue(tombstones.followedDeletionPublishedAt.isEmpty())
        } finally {
            db.close()
        }
    }
}
