package com.dialbird.app.family

import com.dialbird.app.testing.InMemorySharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FamilyAccessTest {
    @Test fun unknownAndInvalidYearsCannotAuthorizeNetworkFeatures() {
        listOf("", "    ", "20", "20000", "1900", "0000", "1.00", "2027").forEach {
            assertEquals(AgeResult.INVALID, classifyBirthYear(it, 2026))
        }
    }

    @Test fun yearBoundaryDoesNotAssumeABirthdayHasAlreadyOccurred() {
        for (year in 2008..2026) assertEquals(AgeResult.LOCAL, classifyBirthYear(year.toString(), 2026))
        assertEquals(AgeResult.ADULT, classifyBirthYear("2007", 2026))
        assertEquals(AgeResult.ADULT, classifyBirthYear("1950", 2026))
    }

    @Test fun returningFromPickerExpiresManagementBeforeOpeningMainApp() {
        val session = FamilySession()
        assertFalse(session.requiresTimeout)
        session.checkingPin = true
        assertTrue(session.requiresTimeout)
        session.stoppedAt = 1000L
        session.gateAuthorized = true
        session.checkingPin = false
        assertTrue(session.requiresTimeout)
        assertFalse(session.adult)
        assertTrue(session.canManage(120999L))
        assertFalse(session.canManage(121000L))
        session.gateAuthorized = false
        assertFalse(session.canManage(2000L))
    }

    @Test fun aNewSessionIsRestrictedAndAnIdleSessionMustRelock() {
        val session = FamilySession()
        assertFalse(session.adult)
        assertFalse(session.pendingLaunch)
        assertFalse(session.stale(900))
        session.stoppedAt = 1000L
        assertFalse(session.stale(120999L))
        assertTrue(session.stale(121000L))
        assertTrue(session.stale(1))
    }

    @Test
    fun familyLockUsesMonotonicElapsedClockAndBootCountAgainstWallClockManipulation() = runBlocking {
        val prefs = InMemorySharedPreferences()
        var wallMs = 1_700_000_000_000L
        var elapsedMs = 50_000L
        var boot = 7
        val lock = FamilyLock(
            prefs = prefs,
            elapsed = { elapsedMs },
            wall = { wallMs },
            bootCount = { boot },
        )

        assertFalse(lock.configured)
        assertEquals(PinResult.GRANTED, lock.check("2468", enrolling = true))
        assertTrue(lock.configured)

        // Five consecutive wrong attempts trigger a 60s lockout anchored to monotonic uptime + boot count.
        repeat(4) {
            assertEquals(PinResult.RETRY, lock.check("0000", enrolling = false))
        }
        assertEquals(PinResult.LOCKED, lock.check("0000", enrolling = false))

        // Forward wall-clock manipulation (+10 minutes) must NOT bypass lockout while monotonic uptime has not elapsed.
        wallMs += 600_000L
        assertEquals(PinResult.LOCKED, lock.check("2468", enrolling = false))

        // Backward wall-clock rollback (-2 hours) must NOT extend lockout once monotonic uptime advances past 60s.
        wallMs -= 7_200_000L
        elapsedMs += 60_001L
        assertEquals(PinResult.GRANTED, lock.check("2468", enrolling = false))

        // Trigger lockout again, then simulate reboot (bootCount increments and uptime resets to 1s).
        repeat(4) {
            assertEquals(PinResult.RETRY, lock.check("9999", enrolling = false))
        }
        assertEquals(PinResult.LOCKED, lock.check("9999", enrolling = false))

        boot += 1
        elapsedMs = 1_000L
        wallMs += 10_000L // Only 10s wall time elapsed across reboot -> ~50s still remaining.
        assertEquals(PinResult.LOCKED, lock.check("2468", enrolling = false))

        // Advancing post-reboot monotonic uptime past the re-anchored remaining window lifts lockout.
        elapsedMs += 55_000L
        assertEquals(PinResult.GRANTED, lock.check("2468", enrolling = false))
    }
}
