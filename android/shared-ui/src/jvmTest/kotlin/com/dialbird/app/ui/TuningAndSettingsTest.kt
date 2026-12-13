package com.dialbird.app.ui

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.settings.SettingTarget
import org.junit.Assert.*
import org.junit.Test

class TuningAndSettingsTest {
    @Test fun preservesSixDigitsAndLeadingZeroesWhileIgnoringHeldKeys() {
        for (number in listOf("7", "007", "1234", "12345", "123456")) {
            val input = ChannelNumberInput()
            for (digit in number) {
                input.append(digit, 0)
                input.append(digit, 1)
            }
            assertEquals(number, input.digits)
            input.commit()
            assertEquals(number, input.pendingChoice)
            assertFalse(input.active)
        }
    }

    @Test fun cancelAndOverflowCannotSubmitATruncatedNumber() {
        val input = ChannelNumberInput()
        "12345678".forEach { input.append(it, 0) }
        assertTrue(input.active)
        input.commit()
        assertEquals("", input.pendingChoice)
        input.append('4', 0)
        input.cancel()
        input.commit()
        assertEquals("", input.pendingChoice)
    }

    @Test fun localizedLabelsAliasesAndVisibleModulesAreIndependent() {
        assertTrue(SettingTarget.Passthrough.matches("Formate", "DTS passthrough"))
        assertTrue(SettingTarget.DolbyVision.matches("Modo", "hDr"))
        assertTrue(SettingTarget.Timeshift.matches("Décalage", "décal"))
        assertTrue(SettingTarget.Timeshift.matches("Timeshift", "time shift"))
        assertFalse(SettingTarget.Timeshift.matches("Timeshift", "dvr"))
        val modules = EnabledAppModules(iptvLive = false, plex = true)
        assertFalse(SettingTarget.PrePad.available(modules))
        assertFalse(SettingTarget.Buffer.available(modules))
        assertTrue(SettingTarget.Mode.available(modules))
        assertFalse(SettingTarget.Mode.available(modules.copy(plex = false)))
        assertFalse(SettingTarget.Loudness.available(modules, passthrough = true))
        assertTrue(SettingTarget.DvrModule.available(EnabledAppModules(dvrRecordings = false)))
    }
}
