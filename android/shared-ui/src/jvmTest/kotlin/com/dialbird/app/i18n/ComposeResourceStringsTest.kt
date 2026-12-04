package com.dialbird.app.i18n

import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeResourceStringsTest {
    @Test
    fun resolvesAllStringAndPluralKeysAcrossAllSupportedLocales() {
        val locales = listOf("en", "es", "zh-CN", "hi", "ar", "pt-BR", "fr")
        for (tag in locales) {
            val strings = ComposeResourceStrings { tag }
            for (key in VmStringKey.entries) {
                val resolved = strings.str(key, "arg1", "arg2", "arg3")
                assertFalse("Missing translation for $key in locale $tag", resolved.isBlank())
            }
            for (pluralKey in VmPluralKey.entries) {
                val singular = strings.quantity(pluralKey, 1, 1)
                val plural = strings.quantity(pluralKey, 5, 5)
                assertFalse("Missing singular plural for $pluralKey in $tag", singular.isBlank())
                assertFalse("Missing other plural for $pluralKey in $tag", plural.isBlank())
            }
        }
        val enStrings = ComposeResourceStrings { "en" }
        assertTrue(enStrings.quantity(VmPluralKey.CHANNELS, 1).contains("1"))
        assertTrue(enStrings.quantity(VmPluralKey.CHANNELS, 12).contains("12"))
    }
}
