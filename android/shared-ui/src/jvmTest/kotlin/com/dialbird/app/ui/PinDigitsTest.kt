package com.dialbird.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PinDigitsTest {
    @Test
    fun preservesLeadingZeroesAndCanonicalizesDecimalKeyboards() {
        assertEquals("0123", "0123".normalizedPinOrNull(4))
        assertEquals("0123", "٠۱۲३".normalizedPinOrNull(4))
        assertEquals("01", "０𝟏".normalizedPinOrNull(2))
        assertEquals("", "".normalizedPinOrNull(8))
    }

    @Test
    fun rejectsAnInvalidEditWithoutSilentlyChangingThePin() {
        assertNull("١a٢٣٤".normalizedPinOrNull(4))
        assertNull("01234".normalizedPinOrNull(4))
        assertNull("²".normalizedPinOrNull(4))
    }
}
