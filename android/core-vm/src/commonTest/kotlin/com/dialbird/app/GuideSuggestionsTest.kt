package com.dialbird.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GuideSuggestionsTest {
    @Test
    fun oneEditOnlyAndNoNumericShortQueryExpansion() {
        assertTrue(nearGuideTitle("EPSN", "espn"))
        assertTrue(nearGuideTitle("ESPNN", "ESPN"))
        assertTrue(nearGuideTitle("ESPN", "ESPNU"))
        assertTrue(nearGuideTitle("ESPM", "ESPN"))
        assertFalse(nearGuideTitle("ESPN", "ESPN"))
        assertFalse(nearGuideTitle("123", "124"))
        assertFalse(nearGuideTitle("ESPN", "ESPNEWS"))
        assertFalse(nearGuideTitle("ASPQ", "ESPN"))
    }
}
