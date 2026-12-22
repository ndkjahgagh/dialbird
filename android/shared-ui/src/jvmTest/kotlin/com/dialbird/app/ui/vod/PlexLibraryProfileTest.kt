package com.dialbird.app.ui.vod

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class PlexLibraryProfileTest {
    private val owner = PlexHomeUser(uuid = "owner", title = "Alex", admin = true, protected = true)
    private val guest = PlexHomeUser(uuid = "guest", title = "Taylor")
    private val plex = PlexUiState(
        isConfigured = true,
        homeUsers = listOf(owner, guest),
        activeHomeUserUuid = "OWNER",
        activeHomeUserTitle = "Stale name",
    )

    private fun ComposeUiTest.renderProfiles(
        initial: PlexUiState,
        afterSelection: suspend (String, String?) -> Unit,
    ) {
        var state by mutableStateOf(MainUiState(plex = initial, isTvDevice = true))
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        PlexLibraryProfileAction(
                            profiles = plexLibraryProfiles(state),
                            popup = remember { PlexProfilePopup() },
                            state = state,
                            entryFocus = remember { FocusRequester() },
                            onRefresh = {},
                            onSwitch = { uuid, pin ->
                                state = state.copy(plex = plex.copy(
                                    activeHomeUserUuid = uuid,
                                    sessionRevision = state.plex.sessionRevision + 1,
                                ))
                                afterSelection(uuid, pin)
                                true
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun protectedChoiceSurvivesLibraryRefreshDuringSignIn() = runComposeUiTest {
        val calls = mutableListOf<String>()
        val routeReady = CompletableDeferred<Unit>()
        val label = runBlocking { getString(Res.string.plex_current_profile, owner.title) }
        val protectedChoice = runBlocking { getString(Res.string.plex_profile_pin_required, owner.title) }
        val pinTitle = runBlocking { getString(Res.string.plex_home_pin_title) }
        renderProfiles(plex.copy(homeSessionLocked = true, activeHomeUserUuid = "")) { uuid, pin ->
            assertEquals("1111", pin)
            calls += uuid
            // The controller publishes the identity before the first route and library are ready.
            routeReady.await()
        }
        onNodeWithText(label).assertDoesNotExist()
        onNodeWithText(protectedChoice).performClick()
        repeat(3) { onNodeWithText("1").performClick() }
        onNodeWithText(pinTitle).assertIsDisplayed()
        assertTrue(calls.isEmpty())
        onNodeWithText("1").performClick()
        waitForIdle()
        assertEquals(listOf(owner.uuid), calls)
        routeReady.complete(Unit)
        waitForIdle()
        onNodeWithText(pinTitle).assertDoesNotExist()
        onNodeWithText(guest.title).assertDoesNotExist()
        onNodeWithText(label).assertIsFocused().performClick()
        onNodeWithText(guest.title).assertIsDisplayed()
    }

    @Test
    fun activeProfileIsAnActionAndSwitchingUpdatesItsNameAndReturnsTvFocus() = runComposeUiTest {
        val calls = mutableListOf<String>()
        val ownerLabel = runBlocking { getString(Res.string.plex_current_profile, owner.title) }
        val guestLabel = runBlocking { getString(Res.string.plex_current_profile, guest.title) }
        val close = runBlocking { getString(Res.string.common_close) }
        renderProfiles(plex) { uuid, pin ->
            assertNull(pin)
            calls += uuid
        }
        onNodeWithText(guest.title).assertDoesNotExist()
        onNodeWithText(ownerLabel).performClick()
        onNodeWithText(guest.title).assertIsDisplayed()
        onNodeWithText(close).performClick()
        waitForIdle()
        onNodeWithText(ownerLabel).assertIsFocused()
        assertTrue(calls.isEmpty())
        onNodeWithText(ownerLabel).performClick()
        onNodeWithText(guest.title).performClick()
        waitForIdle()
        assertEquals(listOf(guest.uuid), calls)
        onNodeWithText(guestLabel).assertIsFocused()
        onNodeWithText(ownerLabel).assertDoesNotExist()
    }

    @Test
    fun lockedOrMissingIdentityCannotImplicitlySelectTheAdmin() {
        for (session in listOf(
            plex.copy(homeSessionLocked = true),
            plex.copy(activeHomeUserUuid = ""),
            plex.copy(activeHomeUserUuid = "gone"),
        )) {
            val profiles = plexLibraryProfiles(MainUiState(plex = session))
            assertTrue(profiles.requiresChoice)
            assertNull(profiles.active)
            assertFalse(profiles.canChange)
        }
        assertFalse(plexLibraryProfiles(MainUiState(plex = PlexUiState(isConfigured = true))).requiresChoice)
    }

    @Test
    fun restrictedViewerCannotSeeAnOldOwnerNameOrSwitchToAnotherUser() {
        val kids = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true, plexHomeUserUuid = "GUEST")
        val state = MainUiState(plex = plex, activeProfile = kids)
        val waiting = plexLibraryProfiles(state)
        assertEquals(listOf(guest), waiting.choices)
        assertNull(waiting.active)
        assertTrue(waiting.requiresChoice)
        val active = plexLibraryProfiles(state.copy(plex = plex.copy(activeHomeUserUuid = guest.uuid)))
        assertEquals(guest, active.active)
        assertFalse(active.canChange)
        assertFalse(active.requiresChoice)
        val restricted = plexLibraryProfiles(MainUiState(
            plex = plex,
            parent = ParentRules(enabled = true, unlocked = false),
        ))
        assertTrue(restricted.choices.isEmpty())
        assertTrue(restricted.requiresChoice)
    }
}
