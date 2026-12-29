package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalPinFormatException
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.UiStateAccess
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext

/** v3.4.3 review follow-ups: D-19 step-1 verify, locked-placeholder guards, inline lockout and D-20 idle re-lock. */
@OptIn(ExperimentalCoroutinesApi::class)
class V343ProfileFollowupTest {

    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-v343-followup-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    private class Harness(
        val controller: ProfileController,
        val ui: MutableStateFlow<MainUiState>,
        val prefs: InMemoryPreferencesStore,
        val parental: ParentalControls,
        val db: DialbirdDatabase,
        /** Number of times the 210k-iteration PBKDF2 hash of a new PIN has run. */
        val pinHashes: AtomicInteger,
    )

    private fun withController(block: suspend (Harness) -> Unit) = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-followup-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val prefs = InMemoryPreferencesStore()
            val parental = ParentalControls(prefs)
            val pinHashes = AtomicInteger(0)
            val uiFlow = MutableStateFlow(MainUiState())
            val ui = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val controller = ProfileController(
                parent = scope,
                ui = ui,
                prefs = prefs,
                parental = parental,
                dbProvider = { db },
                host = object : ProfileHost {
                    override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
                },
                toasts = ToastController(scope, mainImmediate = testDispatcher),
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
                defaultDispatcher = Dispatchers.Default,
                pinHasher = { pin ->
                    pinHashes.incrementAndGet()
                    ProfileController.hashPin(pin)
                },
            )
            controller.initialize()
            block(Harness(controller, uiFlow, prefs, parental, db, pinHashes))
        } finally {
            closeDatabaseAfterWork(scope, db)
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- D-19 step 1

    @Test
    fun kidsExitPinIsVerifiedWithoutSwitchingAndWithoutClearingTheLockout() = withController { h ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val mom = c.createProfile(name = "Mom", pin = "2222")
        val kids = c.createProfile(name = "Kids", isKidsProfile = true)
        assertTrue(c.switchProfile(kids.id))

        assertFalse(c.verifyKidsExitPin("2222"), "the target's PIN is not a Kids-exit PIN")
        assertEquals(1, h.prefs.getInt("profile_pin_attempts", 0), "a wrong step-1 PIN counts toward the lockout")
        assertTrue(c.verifyKidsExitPin("1111"))
        assertEquals(kids.id, c.activeProfile.id, "step 1 never switches")
        assertEquals(1, h.prefs.getInt("profile_pin_attempts", 0), "a correct step-1 PIN does not clear the counter")

        // Step 2 brute force cannot be reset by re-verifying step 1, and the lockout is reported for inline display.
        repeat(4) {
            assertTrue(c.verifyKidsExitPin("1111"))
            assertFalse(c.switchProfile(mom.id, pinInput = "1111", targetPinInput = "0000"))
        }
        assertEquals(1, h.prefs.getInt("profile_pin_lockout_level", 0))
        val locked = c.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE)
        assertNotNull(locked)
        assertTrue(locked in 1..60, "first lockout is 60 s, got $locked")
        assertNotNull(c.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT), "admin PIN is the only Kids-exit PIN")
        assertFalse(c.verifyKidsExitPin("1111"), "locked out")
    }

    @Test
    fun lockoutCountdownIsNullWhileTheParentPinStillWorks() = withController { h ->
        val c = h.controller
        h.parental.setPin("3333")
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val mom = c.createProfile(name = "Mom", pin = "2222")
        val kids = c.createProfile(name = "Kids", isKidsProfile = true)
        assertTrue(c.switchProfile(kids.id))
        // Step 1 passes with the parent PIN each time; only the profile-PIN counter locks out.
        repeat(5) { assertFalse(c.switchProfile(mom.id, pinInput = "3333", targetPinInput = "0000")) }
        assertNotNull(c.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE))
        assertNull(h.parental.lockoutRemainingSeconds())
        // The parent PIN is still accepted, so the Kids-exit prompt must not show a countdown.
        assertNull(c.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT))
        assertTrue(c.verifyKidsExitPin("3333"))
    }

    @Test
    fun combinedLockoutNeedsEveryAcceptedPinLockedOut() {
        assertNull(ProfileController.combinedLockoutSeconds(false, null, false, null))
        assertNull(ProfileController.combinedLockoutSeconds(true, null, false, null))
        assertEquals(30, ProfileController.combinedLockoutSeconds(true, 30, false, null))
        assertNull(ProfileController.combinedLockoutSeconds(true, 30, true, null))
        assertEquals(12, ProfileController.combinedLockoutSeconds(true, 30, true, 12))
        assertEquals(12, ProfileController.combinedLockoutSeconds(false, 99, true, 12))
    }

    @Test
    fun parentalLockoutRemainingSecondsIsReadOnly() {
        val prefs = InMemoryPreferencesStore()
        val parental = ParentalControls(prefs)
        parental.setPin("4444")
        assertNull(parental.lockoutRemainingSeconds())
        repeat(5) { assertFalse(parental.verify("0000")) }
        val secs = parental.lockoutRemainingSeconds()
        assertNotNull(secs)
        assertTrue(secs in 1..60)
        val attemptsBefore = prefs.getInt("attempts", -1)
        repeat(3) { parental.lockoutRemainingSeconds() }
        assertEquals(attemptsBefore, prefs.getInt("attempts", -1))
    }

    // ---------------------------------------------------------------- D-17 placeholder

    @Test
    fun lockedPlaceholderNeverUnlocksKidsSettings() = withController { h ->
        val c = h.controller
        val defaultProfile = h.ui.value.activeProfile
        // No admin PIN and no parental PIN: a real Kids profile would unlock without a PIN.
        h.ui.update { it.copy(activeProfile = ProfileController.lockedPlaceholderProfile(), kidsSettingsUnlocked = false) }
        assertFalse(c.unlockKidsSettings(null))
        assertFalse(h.ui.value.kidsSettingsUnlocked)
        h.ui.update { it.copy(activeProfile = defaultProfile) }
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        h.ui.update { it.copy(activeProfile = ProfileController.lockedPlaceholderProfile()) }
        assertFalse(c.unlockKidsSettings("1111"))
        assertFalse(h.ui.value.kidsSettingsUnlocked)
        assertFalse(c.verifyKidsExitPin("1111"), "the placeholder has no Kids-exit gate to pass")

        // Even a stray unlocked flag keeps the placeholder restricted.
        val stray = MainUiState(activeProfile = ProfileController.lockedPlaceholderProfile(), kidsSettingsUnlocked = true)
        assertTrue(stray.isKidsModeRestricted)
        assertTrue(stray.isMutationRestricted)
        assertFalse(stray.isParentPinVerified)
    }

    // ---------------------------------------------------------------- updateProfile ordering

    @Test
    fun updateProfileChecksNewPinFormatAndAuthorizationBeforeHashing() = withController { h ->
        val c = h.controller
        val mom = c.createProfile(name = "Mom", pin = "5555")
        val before = h.db.userProfileDao().getById(mom.id)!!.pinHash
        val hashesBefore = h.pinHashes.get()

        assertFailsWith<ParentalPinFormatException> { c.updateProfile(mom.id, pin = "12", authPin = "0000") }
        assertEquals(0, h.prefs.getInt("profile_pin_attempts", 0), "a malformed new PIN fails before any PIN check")
        assertEquals(hashesBefore, h.pinHashes.get(), "a malformed new PIN is never hashed")

        assertFailsWith<IllegalStateException> { c.updateProfile(mom.id, pin = "6666", authPin = "0000") }
        assertEquals(1, h.prefs.getInt("profile_pin_attempts", 0))
        assertEquals(before, h.db.userProfileDao().getById(mom.id)!!.pinHash)
        assertEquals(hashesBefore, h.pinHashes.get(), "the new PIN is not hashed until authorization succeeds")

        val updated = c.updateProfile(mom.id, pin = "6666", authPin = "5555")!!
        assertTrue(ProfileController.verifyPinHash("6666", updated.pinHash))
        assertEquals(hashesBefore + 1, h.pinHashes.get(), "an authorized change hashes the new PIN exactly once")
    }

    // ---------------------------------------------------------------- D-20 idle re-lock

    @Test
    fun idleRelockPolicy() {
        assertEquals(10, MainUiState().parentalIdleRelockMinutes)
        assertEquals(10, ParentalIdleRelockPolicy.clamp(7))
        assertEquals(0, ParentalIdleRelockPolicy.clamp(0))
        assertTrue(ParentalIdleRelockPolicy.OFF in ParentalIdleRelockPolicy.OPTIONS_MIN)

        assertTrue(ParentalIdleRelockPolicy.hasUnlockedState(parentUnlocked = true, kidsSettingsUnlocked = false, activeProfileIsKids = false))
        assertTrue(ParentalIdleRelockPolicy.hasUnlockedState(parentUnlocked = false, kidsSettingsUnlocked = true, activeProfileIsKids = true))
        assertFalse(ParentalIdleRelockPolicy.hasUnlockedState(parentUnlocked = false, kidsSettingsUnlocked = true, activeProfileIsKids = false))

        fun remaining(now: Long, minutes: Int = 10, unlocked: Boolean = true, playing: Boolean = false) =
            ParentalIdleRelockPolicy.remainingMs(now, lastActivityMs = 1_000L, minutes = minutes, hasUnlockedState = unlocked, playbackActive = playing)
        assertEquals(600_000L, remaining(1_000L))
        assertEquals(1_000L, remaining(600_000L))
        assertEquals(0L, remaining(601_000L))
        assertEquals(0L, remaining(10_000_000L))
        assertNull(remaining(10_000_000L, minutes = 0), "Off")
        assertNull(remaining(10_000_000L, unlocked = false), "nothing to re-lock")
        assertNull(remaining(10_000_000L, playing = true), "playback counts as activity")
        assertEquals(300_000L, remaining(1_000L, minutes = 5))
    }

    // ---------------------------------------------------------------- admin PIN lockout

    @Test
    fun switchingProfilesDoesNotForgiveAdminPinGuesses() = withController { h ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val kidsA = c.createProfile(name = "Kids A", isKidsProfile = true)
        val kidsB = c.createProfile(name = "Kids B", isKidsProfile = true, pin = "5678")
        assertTrue(c.switchProfile(kidsA.id))

        repeat(4) { assertFalse(c.verifyKidsExitPin("0000")) }
        assertTrue(c.switchProfile(kidsB.id, pinInput = "5678", targetPinInput = "5678"))
        assertEquals(kidsB.id, c.activeProfile.id)
        assertEquals(0, h.prefs.getInt("profile_pin_attempts", -1), "the known PIN clears its own counter")

        assertFalse(c.verifyKidsExitPin("0000"), "fifth wrong admin PIN")
        assertEquals(1, h.prefs.getInt("admin_pin_lockout_level", 0))
        assertNotNull(c.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT))
        assertFalse(c.verifyKidsExitPin("1111"), "locked out")
        assertNull(
            c.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE),
            "guesses at the admin PIN do not lock other profiles",
        )
    }

    @Test
    fun leavingKidsModeWithTheAdminPinClearsBothCounters() = withController { h ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val kids = c.createProfile(name = "Kids", isKidsProfile = true)
        assertTrue(c.switchProfile(kids.id))
        repeat(4) { assertFalse(c.verifyKidsExitPin("0000")) }
        assertEquals(4, h.prefs.getInt("admin_pin_attempts", 0))

        assertTrue(c.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "1111"))
        assertEquals(0, h.prefs.getInt("admin_pin_attempts", -1))
        assertEquals(0, h.prefs.getInt("profile_pin_attempts", -1))
    }
}
