package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.SyncedProfile
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.UiStateAccess
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** All WebDAV requests terminate in the interceptor. Every test gets a fresh Room database. */
class ProfileSyncApprovalTest {
    private class Fixture(val db: DialbirdDatabase, scope: CoroutineScope, mainImmediate: CoroutineDispatcher) : UiStateAccess {
        private val state = MutableStateFlow(MainUiState())
        override val value: MainUiState get() = state.value
        override fun update(transform: (MainUiState) -> MainUiState) = state.update(transform)

        val prefs = InMemoryPreferencesStore()
        val parentControls = ParentalControls(prefs)
        val secrets = InMemorySecretStore()
        val uploads = AtomicInteger()
        @Volatile var onPut: () -> Unit = {}
        @Volatile private var remote = ""
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val code = when (request.method) {
                "GET" -> 200
                "MKCOL" -> 201
                "PUT" -> {
                    uploads.incrementAndGet()
                    onPut()
                    201
                }
                else -> 405
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .header("ETag", "\"test\"")
                .body((if (request.method == "GET") remote else "").toResponseBody(null)).build()
        }.build()
        private val http = IptvHttpClient(okClient)
        private val toasts = ToastController(scope, mainImmediate = mainImmediate)
        val profiles = ProfileController(
            parent = scope, ui = this, prefs = prefs, parental = parentControls, dbProvider = { db },
            host = object : ProfileHost {
                override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
            },
            toasts = toasts, ioDispatcher = Dispatchers.IO, mainImmediate = mainImmediate,
        )
        val sync = UserSyncController(
            parent = scope, ui = this, dbProvider = { db }, prefs = prefs, secretProvider = secrets,
            userSyncSecretStore = secrets, smbSecretStore = secrets, toasts = toasts, httpClient = http,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainImmediate,
            syncApprovalError = profiles::syncApprovalError,
            profileSessionGeneration = { profiles.profileSessionGeneration },
        )
        val kids = UserProfileEntity("kids", "Kids", isKidsProfile = true, allowedGroupsJson = """["Family"]""")
        val adult = UserProfileEntity("adult", "Adult", pinHash = ProfileController.hashPin("1234"))
        private val remoteUpdatedAt = System.currentTimeMillis()
        val turnOffKids = SyncedProfile(kids.id, kids.name, updatedAtEpochMs = remoteUpdatedAt)
        val clearAdultPin = SyncedProfile(adult.id, adult.name, updatedAtEpochMs = remoteUpdatedAt)

        suspend fun seed(adminPin: Boolean = false) {
            val default = UserProfileEntity(
                UserProfileEntity.DEFAULT_ID, "Default",
                pinHash = if (adminPin) ProfileController.hashPin("9876") else "",
            )
            val all = listOf(default, kids, adult)
            db.userProfileDao().upsertAll(all)
            update { it.copy(profiles = all, activeProfile = default, parent = parentControls.rules()) }
            secrets.setUserSyncConfig(
                UserSyncConfig(
                    enabled = true, backend = UserSyncBackend.WEBDAV, webDavBaseUrl = "https://dav.example.com/sync",
                    webDavUsername = "test", webDavPassword = "test", syncPassphrase = "synthetic-only",
                ),
            )
        }

        fun incoming(vararg changes: SyncedProfile) {
            val payload = UserSyncPayload(profiles = changes.toList(), deviceId = "other")
            remote = ConfigBackupCodec.encryptCompressedBackupJson(Json.encodeToString(payload), "synthetic-only")
        }

        suspend fun pause(vararg changes: SyncedProfile): UserSyncResult.ParentalConfirmationRequired {
            incoming(*changes)
            val result = assertIs<UserSyncResult.ParentalConfirmationRequired>(sync.syncNowWithUserRemoteAsync())
            assertEquals(0, uploads.get())
            assertEquals(kids, db.userProfileDao().getById(kids.id))
            assertEquals(adult, db.userProfileDao().getById(adult.id))
            return result
        }
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-profile-review-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("review.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("profile-sync-approval-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val created = Fixture(db, scope, mainDisp)
        try {
            created.block()
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = {
                        withContext(mainDisp) {
                            created.sync.onCleared()
                            created.profiles.onCleared()
                        }
                    },
                )
            } finally {
                created.okClient.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun revocationBeforeCommitRollsBackProtectedProfileDeletion() = fixture {
        seed()
        val repo = UserSyncRepository(db, prefs, secrets)
        val snapshot = repo.exportLocalPayload("fixture", System.currentTimeMillis())
        val change = snapshot.copy(profiles = listOf(clearAdultPin.copy(deleted = true)))
        var checks = 0
        assertFailsWith<IllegalStateException> {
            repo.applyMergedPayload(change, preSyncLocal = snapshot, allowParentalRelaxations = true,
                approvalStillValid = { ++checks == 1 })
        }
        assertEquals(2, checks)
        assertEquals(adult, db.userProfileDao().getById(adult.id))
    }

    @Test
    fun revocationAfterCheckpointWriteRollsBackProfileAndCheckpoint() = fixture {
        seed()
        val repo = UserSyncRepository(db, prefs, secrets)
        val snapshot = repo.exportLocalPayload("fixture", System.currentTimeMillis())
        val change = snapshot.copy(profiles = listOf(clearAdultPin.copy(deleted = true)))
        var checks = 0
        assertFailsWith<IllegalStateException> {
            repo.applyMergedPayload(change, preSyncLocal = snapshot, allowParentalRelaxations = true,
                approvalStillValid = { ++checks < 3 })
        }
        assertEquals(3, checks)
        assertEquals(null, db.syncApplyCheckpointDao().getById("user_sync_apply"))
        assertEquals(null, db.syncApplyCheckpointDao().getById("user_sync_apply:0"))
        assertEquals(adult, db.userProfileDao().getById(adult.id))
    }

    @Test
    fun fiveAdminFailuresLockOutEvenTheCorrectPin() = fixture {
        seed(adminPin = true)
        pause(turnOffKids)
        repeat(5) { assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("000$it")) }
        assertTrue((profiles.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT) ?: 0) > 0)
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("9876"))
        assertEquals(0, uploads.get())
        assertEquals(kids, db.userProfileDao().getById(kids.id))
    }

    @Test
    fun parentalLockoutDoesNotFallThroughToAdmin() = fixture {
        parentControls.setPin("4567")
        seed(adminPin = true)
        pause(turnOffKids)
        repeat(5) { assertFalse(parentControls.verify("0000")) }
        assertTrue((parentControls.lockoutRemainingSeconds() ?: 0) > 0)
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("9876"))
        assertEquals(0, uploads.get())
    }

    @Test
    fun unpinnedDefaultCannotAuthorizeMixedOrKidsChanges() = fixture {
        seed()
        val blocked = pause(turnOffKids, clearAdultPin)
        assertEquals(
            setOf(SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE, SyncParentalRelaxationKind.CHANGE_PROFILE_PIN),
            blocked.relaxations.map { it.kind }.toSet(),
        )
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("1234"))
        update { it.copy(activeProfile = kids, kidsSettingsUnlocked = true) }
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync())
        assertEquals(0, uploads.get())
        val repo = UserSyncRepository(db, prefs, secrets)
        repo.applyMergedPayload(blocked.mergedPayload)
        assertEquals(kids, db.userProfileDao().getById(kids.id))
        assertEquals(adult, db.userProfileDao().getById(adult.id))
        repo.applyMergedPayload(UserSyncPayload(profiles = listOf(clearAdultPin.copy(deleted = true))))
        assertEquals(adult, db.userProfileDao().getById(adult.id))
    }

    @Test
    fun onlyTheReviewedAdultCanApproveTheirOwnDeletion() = fixture {
        seed()
        val blocked = pause(clearAdultPin.copy(deleted = true))
        assertEquals(SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE, blocked.relaxations.single().kind)
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("0000"))
        assertIs<UserSyncResult.Success>(sync.confirmPendingParentalRelaxationSync("1234"))
        assertEquals(null, db.userProfileDao().getById(adult.id))
        assertEquals(1, uploads.get())
        assertTrue(value.userSyncStatus.pendingParentalRelaxations.isEmpty())
    }

    @Test
    fun changedScopeRequiresFreshReviewEvenWhenTheSummaryIsIdentical() = fixture {
        seed(adminPin = true)
        val widening = turnOffKids.copy(isKidsProfile = true, allowedGroupsJson = """["Family","News"]""")
        val first = pause(widening)
        val oldId = value.userSyncStatus.pendingParentalReviewId
        incoming(widening.copy(allowedGroupsJson = null))
        val next = assertIs<UserSyncResult.ParentalConfirmationRequired>(sync.confirmPendingParentalRelaxationSync("9876"))
        assertEquals(first.relaxations, next.relaxations)
        assertNotEquals(oldId, value.userSyncStatus.pendingParentalReviewId)
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("9876", oldId))
        assertEquals(0, uploads.get())
        assertEquals(kids, db.userProfileDao().getById(kids.id))
        assertIs<UserSyncResult.Success>(sync.confirmPendingParentalRelaxationSync("9876"))
        assertEquals(null, db.userProfileDao().getById(kids.id)!!.allowedGroupsJson)
        assertEquals(1, uploads.get())
    }

    @Test
    fun interruptedPublicationCannotUseAnOlderAdultPromptToApproveKidsChanges() = fixture {
        seed()
        pause(clearAdultPin)
        val displayed = value.userSyncStatus
        pause(turnOffKids)
        // Model cancellation after the repository accepted the replacement snapshot but
        // before the controller published it. The UI still shows the adult-only prompt.
        update { it.copy(userSyncStatus = displayed) }
        val fresh = assertIs<UserSyncResult.ParentalConfirmationRequired>(
            sync.confirmPendingParentalRelaxationSync("1234", displayed.pendingParentalReviewId),
        )
        assertEquals(SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE, fresh.relaxations.single().kind)
        assertNotEquals(displayed.pendingParentalReviewId, fresh.reviewId)
        assertEquals(0, uploads.get())
        assertEquals(kids, db.userProfileDao().getById(kids.id))
    }

    @Test
    fun aQueuedDismissCannotDiscardAReplacementReview() = fixture {
        seed()
        val first = pause(clearAdultPin)
        val next = pause(turnOffKids)
        sync.dismissPendingParentalRelaxationSync(first.reviewId)
        assertEquals(next.reviewId, value.userSyncStatus.pendingParentalReviewId)
        assertEquals(next.relaxations, value.userSyncStatus.pendingParentalRelaxations)
        sync.dismissPendingParentalRelaxationSync(next.reviewId)
        assertEquals(0L, value.userSyncStatus.pendingParentalReviewId)
        assertEquals(emptyList(), value.userSyncStatus.pendingParentalRelaxations)
        assertEquals(0, uploads.get())
    }

    @Test
    fun dismissAndRelockInvalidateOutstandingApprovals() = fixture {
        parentControls.setPin("4567")
        seed()
        pause(turnOffKids)
        sync.dismissPendingParentalRelaxationSync()
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("4567"))
        pause(turnOffKids)
        onPut = { profiles.lockKidsSettings() }
        assertIs<UserSyncResult.Failed>(sync.confirmPendingParentalRelaxationSync("4567"))
        assertEquals(1, uploads.get())
        assertEquals(kids, db.userProfileDao().getById(kids.id))
    }
}
