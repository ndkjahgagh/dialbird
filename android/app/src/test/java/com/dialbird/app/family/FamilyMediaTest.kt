package com.dialbird.app.family

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FamilyMediaTest {
    @Test
    fun restrictedPickerRequiresLocalDocumentAuthority() {
        val provider = "com.android.externalstorage.documents"
        assertTrue(FamilyMedia.isLocalDocument("content", provider))
        assertTrue(FamilyMedia.isLocalDocument("content", "com.android.providers.media.documents"))
        assertTrue(FamilyMedia.isLocalDocument("content", "com.android.providers.downloads.documents"))
        for (scheme in listOf(null, "file", "http", "https", "android.resource")) {
            assertFalse(FamilyMedia.isLocalDocument(scheme, provider))
        }
        for (authority in listOf(null, "", "cloud.documents", "$provider.example", "other@$provider")) {
            assertFalse(FamilyMedia.isLocalDocument("content", authority))
        }
    }

    @Test
    fun boundedCopyPreservesDeviceSpaceAndRejectsUnknownLength() {
        assertTrue(fitsFamilyLibrary(512_000_000, 1_488_000_000, 576_000_000))
        assertFalse(fitsFamilyLibrary(512_000_001, 0, Long.MAX_VALUE))
        assertFalse(fitsFamilyLibrary(512_000_000, 1_488_000_001, Long.MAX_VALUE))
        assertFalse(fitsFamilyLibrary(512_000_000, 0, 575_999_999))
        for (size in listOf(-1L, 0L, 31L, Long.MAX_VALUE)) {
            assertFalse(fitsFamilyLibrary(size, 0, Long.MAX_VALUE))
        }
    }

    @Test
    fun progressNeverDividesByAnUnknownOrZeroDuration() {
        for (duration in listOf(Int.MIN_VALUE, -1, 0)) {
            assertEquals(0f, familyPlaybackProgress(0, duration), 0f)
            assertEquals(0f, familyPlaybackProgress(100, duration), 0f)
        }
        assertEquals(0f, familyPlaybackProgress(-5, 100), 0f)
        assertEquals(0.5f, familyPlaybackProgress(50, 100), 0f)
        assertEquals(1f, familyPlaybackProgress(110, 100), 0f)
    }

    @Test
    fun playbackTimeHandlesHours() {
        assertEquals("0:09", familyTime(9))
        assertEquals("1:00", familyTime(60))
        assertEquals("1:01:03", familyTime(3663))
    }
}
