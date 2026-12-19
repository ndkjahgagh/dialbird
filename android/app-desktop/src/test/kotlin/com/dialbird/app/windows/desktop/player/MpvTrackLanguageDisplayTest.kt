package com.dialbird.app.windows.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class MpvTrackLanguageDisplayTest {
    @Test
    fun displayLanguageNameLocalizesIso639CodesAndDropsUnd() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("English", MpvTrackController.displayLanguageName("eng"))
            assertEquals("French", MpvTrackController.displayLanguageName("fre"))
            assertEquals("Spanish", MpvTrackController.displayLanguageName("spa"))
            assertEquals("German", MpvTrackController.displayLanguageName("ger"))
            assertEquals("", MpvTrackController.displayLanguageName("und"))
            assertEquals("", MpvTrackController.displayLanguageName(""))
        } finally {
            Locale.setDefault(prev)
        }
    }
}
