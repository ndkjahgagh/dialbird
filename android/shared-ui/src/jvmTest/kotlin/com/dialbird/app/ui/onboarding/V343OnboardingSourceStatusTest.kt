package com.dialbird.app.ui.onboarding

import kotlin.test.Test
import kotlin.test.assertEquals

/** D-57: the onboarding source row must not show a healthy green dot for a failed or still-running first sync. */
class V343OnboardingSourceStatusTest {
    @Test
    fun syncingWinsOverEverything() {
        assertEquals(OnboardingSourceStatus.SYNCING, onboardingSourceStatus(true, "", 0L))
        assertEquals(OnboardingSourceStatus.SYNCING, onboardingSourceStatus(true, "HTTP 403", 1_700_000_000L))
    }

    @Test
    fun failedSyncIsAnErrorEvenWithZeroChannels() {
        assertEquals(OnboardingSourceStatus.ERROR, onboardingSourceStatus(false, "Playlist document unavailable", 0L))
        assertEquals(OnboardingSourceStatus.ERROR, onboardingSourceStatus(false, "HTTP 403", 1_700_000_000L))
    }

    @Test
    fun neverSyncedIsPendingAndSuccessfulSyncIsOk() {
        assertEquals(OnboardingSourceStatus.PENDING, onboardingSourceStatus(false, "  ", 0L))
        assertEquals(OnboardingSourceStatus.OK, onboardingSourceStatus(false, "", 1_700_000_000L))
    }
}
