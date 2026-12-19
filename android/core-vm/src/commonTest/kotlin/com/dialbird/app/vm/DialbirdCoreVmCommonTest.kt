package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.ui.theme.DialbirdPaletteTokens
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.VmAtomicBoolean
import com.dialbird.app.vm.core.VmAtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialbirdCoreVmCommonTest {
    @Test
    fun countryFilterExcludeModePreservesUnselectedCountries() {
        val cfg = CountryFilterConfig(
            allowedCountries = setOf("US"),
            includeUntagged = false,
            mode = CountryFilterMode.EXCLUDE_SELECTED,
        )
        val usChannel = ChannelEntity(channelId = "ch-us", sourceId = "s1", streamRef = "r1", title = "US| Sports", rawGroup = "US | Sports")
        val ukChannel = ChannelEntity(channelId = "ch-uk", sourceId = "s1", streamRef = "r2", title = "UK| BBC", rawGroup = "UK | News")
        val untaggedChannel = ChannelEntity(channelId = "ch-un", sourceId = "s1", streamRef = "r3", title = "Movie Channel", rawGroup = "Cinema")

        assertFalse(CountryChannelFilter.matches(usChannel, cfg))
        assertTrue(CountryChannelFilter.matches(ukChannel, cfg))
        assertTrue(CountryChannelFilter.matches(untaggedChannel, cfg))
        assertFalse(DialbirdPaletteTokens.CinemaGlassLight.isDark)
        assertTrue(DialbirdPaletteTokens.CinemaGlassDark.isDark)
    }

    @Test
    fun inMemorySecretStoreAndAtomicsWorkAcrossTargets() {
        val store = InMemorySecretStore()
        store.setSecrets("s1", SourceSecrets(xtreamUsername = "demo"))
        assertEquals("demo", store.getSecrets("s1").xtreamUsername)
        store.deleteSecrets("s1")
        assertEquals("", store.getSecrets("s1").xtreamUsername)

        val counter = VmAtomicLong(10L)
        assertEquals(11L, counter.incrementAndGet())
        val flag = VmAtomicBoolean(false)
        assertTrue(flag.compareAndSet(false, true))
        assertFalse(flag.compareAndSet(false, true))

        val map = SynchronizedVmMap<String, Int>()
        map["a"] = 1
        assertEquals(1, map["a"])
    }

    @Test
    fun mainUiStateDefaultsExposeCountryFilterAndTheme() {
        val state = MainUiState()
        assertEquals(CountryFilterMode.INCLUDE_ONLY, state.countryFilterMode)
        assertTrue(state.countryFilterIncludeUntagged)
    }
}
