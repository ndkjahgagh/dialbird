package com.dialbird.app.ui

import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.ui.browse.filterDirectoryChannels
import com.dialbird.app.ui.settings.formatXtreamMirrorInputs
import com.dialbird.app.ui.settings.parseXtreamMirrorInputs
import com.dialbird.app.ui.settings.resolveCleanXtreamMirrorsForSave
import com.dialbird.app.ui.settings.shouldAutoClearUneditedXtreamMirrors
import com.dialbird.app.ui.settings.shouldShowPlexHomeSwitchAction
import com.dialbird.app.ui.settings.switchablePlexHomeUsersForSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialbirdV340AuditRemediationSharedUiTest {

    @Test
    fun xtreamMirrors_formatParseAndCleanPreserveAdditionalBackupUrlsAndStripPrimary() {
        val formatted = formatXtreamMirrorInputs(
            backupUrl = "http://backup1.example.com:8080/",
            fallbackUrls = listOf(
                "http://backup2.example.com:8080",
                "http://backup1.example.com:8080",
                "https://backup3.example.com:8443/",
            ),
        )
        assertEquals(
            listOf(
                "http://backup1.example.com:8080",
                "http://backup2.example.com:8080",
                "https://backup3.example.com:8443",
            ),
            parseXtreamMirrorInputs(formatted),
        )

        val cleaned = resolveCleanXtreamMirrorsForSave(
            rawMirrors = "http://primary.example.com:8080/, http://backup1.example.com:8080\nhttp://backup2.example.com:8080;",
            primaryBaseUrl = "http://primary.example.com:8080",
        )
        assertEquals(
            listOf(
                "http://backup1.example.com:8080",
                "http://backup2.example.com:8080",
            ),
            cleaned,
        )

        // D18: Blank/delimiter-only inputs return emptyList() and literal commas/semicolons in URL paths remain intact
        assertEquals(emptyList<String>(), parseXtreamMirrorInputs(""))
        assertEquals(emptyList<String>(), parseXtreamMirrorInputs(" , ; \n\t ; "))
        assertEquals(
            listOf(
                "https://first-mirror.example.com/channel,pack;v2",
                "https://second-mirror.example.com/account",
            ),
            parseXtreamMirrorInputs(",; https://first-mirror.example.com/channel,pack;v2/, https://second-mirror.example.com/account; ,"),
        )
    }

    @Test
    fun xtreamMirrors_autoClearTriggersOnPrimaryUsernameOrPasswordChangeUnlessUserEdited() {
        assertFalse(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = false,
                savedPrimaryUrl = "http://primary.example.com:8080",
                savedUsername = "demo-user",
                savedPassword = "secret",
                nextPrimaryUrl = "http://primary.example.com:8080/",
                nextUsername = "demo-user",
                nextPassword = "secret",
            ),
        )
        assertTrue(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = false,
                savedPrimaryUrl = "http://primary.example.com:8080",
                savedUsername = "demo-user",
                savedPassword = "secret",
                nextPrimaryUrl = "http://other.example.com:8080",
                nextUsername = "demo-user",
                nextPassword = "secret",
            ),
        )
        assertTrue(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = false,
                savedPrimaryUrl = "http://primary.example.com:8080",
                savedUsername = "demo-user",
                savedPassword = "secret",
                nextPrimaryUrl = "http://primary.example.com:8080",
                nextUsername = "other-user",
                nextPassword = "secret",
            ),
        )
        assertTrue(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = false,
                savedPrimaryUrl = "http://primary.example.com:8080",
                savedUsername = "demo-user",
                savedPassword = "secret",
                nextPrimaryUrl = "http://primary.example.com:8080",
                nextUsername = "demo-user",
                nextPassword = "updated-password",
            ),
        )
        assertFalse(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = true,
                savedPrimaryUrl = "http://primary.example.com:8080",
                savedUsername = "demo-user",
                savedPassword = "secret",
                nextPrimaryUrl = "http://other.example.com:8080",
                nextUsername = "other-user",
                nextPassword = "updated-password",
            ),
        )
    }

    @Test
    fun filterDirectoryChannels_preDebounceMatchesNormBlobMultiTokenTvgNameAndChannelNumber() {
        val chSports = ChannelEntity(
            channelId = "ch-sports",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/1.ts",
            tvgName = "US| Premier Network",
            title = "Premier Feed",
            rawGroup = "UK Football",
            bucket = "sports",
            channelNumber = 402,
            normBlob = "PREMIER NETWORK UK FOOTBALL SPORTS 402",
        )
        val chNews = ChannelEntity(
            channelId = "ch-news",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/2.ts",
            tvgName = "US News Now",
            title = "Headline Desk",
            rawGroup = "News",
            bucket = "news",
            channelNumber = 105,
            normBlob = "HEADLINE DESK US NEWS NOW",
        )
        val channels = listOf(chSports, chNews)

        // Multi-token pre-debounce query spanning rawGroup + title / normBlob
        val multiTokenHits = filterDirectoryChannels(
            baseChannels = channels,
            query = "uk premier",
            ftsSearchChannelIds = null,
            favoriteIds = emptySet(),
            favoritesOnly = false,
        )
        assertEquals(listOf("ch-sports"), multiTokenHits.map { it.channelId })

        // Pre-debounce channel number exact match
        val numberHits = filterDirectoryChannels(
            baseChannels = channels,
            query = "402",
            ftsSearchChannelIds = null,
            favoriteIds = emptySet(),
            favoritesOnly = false,
        )
        assertEquals(listOf("ch-sports"), numberHits.map { it.channelId })

        // FTS result set intersected with favoritesOnly
        val ftsFavHits = filterDirectoryChannels(
            baseChannels = channels,
            query = "news",
            ftsSearchChannelIds = setOf("ch-sports", "ch-news"),
            favoriteIds = setOf("ch-news"),
            favoritesOnly = true,
        )
        assertEquals(listOf("ch-news"), ftsFavHits.map { it.channelId })
    }

    @Test
    fun plexSettingsHomeUserSwitcher_filtersDisallowedTargetsAndHidesDeadEndSwitchPill() {
        val owner = PlexHomeUser(uuid = "u-owner", title = "Owner", admin = true, protected = true)
        val kid = PlexHomeUser(uuid = "u-kid", title = "Kid")
        val basePlex = PlexUiState(
            isConfigured = true,
            homeUsers = listOf(owner, kid),
            activeHomeUserUuid = "u-kid",
            homeSessionLocked = false,
        )

        // Bound Kids profile already on its own unlocked Plex Home user: no switch pill and only u-kid permitted
        val kidsBound = UserProfileEntity(id = "kids-1", name = "Kids", isKidsProfile = true, plexHomeUserUuid = "u-kid")
        val kidsActiveState = MainUiState(activeProfile = kidsBound, profiles = listOf(kidsBound), plex = basePlex)
        assertEquals(listOf("u-kid"), switchablePlexHomeUsersForSettings(kidsActiveState).map { it.uuid })
        assertFalse(shouldShowPlexHomeSwitchAction(kidsActiveState))

        // Bound Kids profile when homeSessionLocked == true: pill is shown so u-kid can unlock, still hiding u-owner
        val kidsLockedHomeState = kidsActiveState.copy(plex = basePlex.copy(homeSessionLocked = true))
        assertEquals(listOf("u-kid"), switchablePlexHomeUsersForSettings(kidsLockedHomeState).map { it.uuid })
        assertTrue(shouldShowPlexHomeSwitchAction(kidsLockedHomeState))

        // Kids profile after parent PIN unlocks Kids Settings: all Home users become switchable
        val kidsParentUnlocked = kidsActiveState.copy(kidsSettingsUnlocked = true)
        assertEquals(listOf("u-owner", "u-kid"), switchablePlexHomeUsersForSettings(kidsParentUnlocked).map { it.uuid })
        assertTrue(shouldShowPlexHomeSwitchAction(kidsParentUnlocked))

        // Unbound profile with locked parental controls: zero permitted targets, switch pill hidden
        val parentalLocked = MainUiState(
            parent = ParentRules(enabled = true, unlocked = false),
            plex = basePlex.copy(activeHomeUserUuid = "u-owner"),
        )
        assertTrue(switchablePlexHomeUsersForSettings(parentalLocked).isEmpty())
        assertFalse(shouldShowPlexHomeSwitchAction(parentalLocked))

        // Unrestricted adult profile with 2 Home users: switch pill shown and both users offered
        val unrestricted = MainUiState(plex = basePlex.copy(activeHomeUserUuid = "u-owner"))
        assertEquals(listOf("u-owner", "u-kid"), switchablePlexHomeUsersForSettings(unrestricted).map { it.uuid })
        assertTrue(shouldShowPlexHomeSwitchAction(unrestricted))
    }
}
