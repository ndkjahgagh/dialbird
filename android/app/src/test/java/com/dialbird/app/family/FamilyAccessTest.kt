package com.dialbird.app.family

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
}
