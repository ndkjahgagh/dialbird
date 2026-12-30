package com.dialbird.app.recording
import com.dialbird.app.data.db.*
import com.dialbird.app.data.config.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class AuditDvrCasesSync {
    @Test fun explicitClearSurvivesSerializationAndRequiresApproval() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val kid = UserProfileEntity(id = "p", name = "One", isKidsProfile = true, plexHomeUserUuid = "home1")
            db.userProfileDao().upsert(kid)
            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), InMemorySecretStore(), nowMs = { now })
            val json = UserSyncRepository.syncPayloadJson
            val cleared = profile.copy(plexHomeUserUuid = null)
            val message = UserSyncPayload(profiles = listOf(cleared))
            val incoming = json.decodeFromString<UserSyncPayload>(json.encodeToString(message))
            val change = UserSyncRepository.detectIncomingParentalRelaxations(listOf(kid), incoming)
            assertEquals(SyncParentalRelaxationKind.WIDEN_KIDS_SCOPE, change.single().kind)
            repo.applyMergedPayload(incoming)
            assertEquals("home1", db.userProfileDao().getById("p")?.plexHomeUserUuid)
            repo.applyMergedPayload(incoming, allowParentalRelaxations = true, approvalStillValid = { true })
            assertNull(db.userProfileDao().getById("p")?.plexHomeUserUuid)
            val legacy = SyncedProfile(id = "p", name = "One", isKidsProfile = true, updatedAtEpochMs = now)
            val preserved = UserSyncRepository.mergeSyncPayloads(
                UserSyncPayload(profiles = listOf(profile)), UserSyncPayload(profiles = listOf(legacy)),
            )
            assertEquals("home1", preserved.profiles.single().plexHomeUserUuid)
            assertTrue(UserSyncRepository.detectIncomingParentalRelaxations(listOf(kid), preserved).isEmpty())
        } finally { db.close() }
    }

    val now = 1_800_000_000_000L
    val profile = SyncedProfile(id="p",name="One",isKidsProfile=true,plexHomeUserUuid="home1",updatedAtEpochMs=now-10)
    @Test fun reviewOnPlexHomeChange() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val p=UserProfileEntity(id="p",name="One",isKidsProfile=true,plexHomeUserUuid="home1")
            db.userProfileDao().upsert(p)
            val repo=UserSyncRepository(db,InMemoryPreferencesStore(),InMemorySecretStore(),nowMs={now})
            val payload=UserSyncPayload(profiles=listOf(profile.copy(plexHomeUserUuid="home2",updatedAtEpochMs=now)))
            val review=UserSyncRepository.detectIncomingParentalRelaxations(listOf(p),payload)
            repo.applyMergedPayload(payload)
            assertEquals("home1",db.userProfileDao().getById("p")?.plexHomeUserUuid, "With no approval, review was "+review)
        } finally {db.close()}
    }
    @Test fun explicitUnlinkIsNotRestored() {
        val merged=UserSyncRepository.mergeSyncPayloads(
             UserSyncPayload(profiles=listOf(profile.copy(plexHomeUserUuid=null,updatedAtEpochMs=now))),
             UserSyncPayload(profiles=listOf(profile)))
        assertNull(merged.profiles.single().plexHomeUserUuid)
    }
    @Test fun delayedProfileDeletionMustReachOtherDevices() {
        val deletionTime=now-91L*86_400_000L
        val old=UserSyncPayload(profiles=listOf(profile.copy(updatedAtEpochMs=deletionTime-100L)),exportedAtEpochMs=deletionTime-1L)
        val updated=UserSyncPayload(profiles=listOf(profile.copy(deleted=true,updatedAtEpochMs=deletionTime)),exportedAtEpochMs=now)
        val uploaded=UserSyncRepository.mergeSyncPayloads(updated,old)
        assertEquals(deletionTime, uploaded.profiles.single().updatedAtEpochMs)
        val recreated = UserSyncPayload(profiles = listOf(profile.copy(updatedAtEpochMs = deletionTime + 1L)))
        assertFalse(UserSyncRepository.mergeSyncPayloads(recreated, uploaded).profiles.single().deleted)
        val future = UserSyncPayload(exportedAtEpochMs = now + UserSyncRepository.TOMBSTONE_TTL_MS + 1L)
        assertTrue(UserSyncRepository.mergeSyncPayloads(future, uploaded).profiles.isEmpty())
        val fromOtherDevice=UserSyncRepository.mergeSyncPayloads(old.copy(exportedAtEpochMs=now+1),uploaded)
        assertFalse(fromOtherDevice.profiles.any { it.id=="p" && !it.deleted }, "First upload had "+uploaded.profiles)
    }
}
