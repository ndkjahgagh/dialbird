package com.dialbird.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.MainUiState
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.settings.FamilyPrivacy
import com.dialbird.app.ui.settings.FeedbackDialog
import com.dialbird.app.ui.settings.PrivacyPolicyDialog
import com.dialbird.app.ui.settings.hasMeaningfulRedactedFeedback
import com.dialbird.app.ui.settings.redactFeedbackText
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FeedbackDialogDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun feedbackDialogOpensAndPreviewsRedactionOnDevice() {
        val normal = MainUiState()
        compose.setContent {
            CompositionLocalProvider(LocalAdultSession provides true) {
                FeedbackDialog(normal, onDismiss = {})
            }
        }
        compose.onNodeWithText("Send feedback").assertExists()
        compose.onNodeWithText("Send").assertIsNotEnabled()

        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("https://user:pass@tv.example.com/live?token=abc123")
        compose.onNode(hasText("Message preview", substring = true) and hasText("[redacted]", substring = true))
            .assertExists()
        compose.onNodeWithText("Send").assertIsNotEnabled()

        field.performTextReplacement(
            "Guide froze on [fd00::1234]:8080 password=topsecret mac=aa:bb:cc:dd:ee:ff Cookie=sess99",
        )
        compose.onNode(
            hasText("Message preview", substring = true) and
                hasText("Guide froze on", substring = true) and
                hasText("[redacted]", substring = true),
        ).assertExists()
        compose.onNodeWithText("Send").assertIsEnabled()

        compose.waitForIdle()
        compose.onNodeWithText("Include diagnostic log")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Include diagnostic log").assertIsOn()
        compose.waitForIdle()
        compose.onNode(hasText("Dialbird ", substring = true)).performScrollTo().assertExists()
    }

    @Test fun switchingToKidsOrLosingAdultAccessClosesFeedbackAndRemovesDraft() {
        val normal = MainUiState()
        val current = mutableStateOf(normal)
        val adult = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalAdultSession provides adult.value) {
                FeedbackDialog(current.value, onDismiss = {})
            }
        }
        fun assertBlocked() {
            compose.onNodeWithText("Ask a parent or guardian", substring = true).assertExists()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("Send").assertDoesNotExist()
            compose.onNodeWithText("Include diagnostic log").assertDoesNotExist()
        }
        assertBlocked()
        compose.runOnIdle { adult.value = true }
        compose.onNode(hasSetTextAction()).performTextReplacement("Draft playback report")
        compose.runOnIdle {
            current.value = normal.copy(activeProfile = normal.activeProfile.copy(isKidsProfile = true))
        }
        assertBlocked()
        compose.runOnIdle { current.value = normal }
        compose.onNodeWithText("Draft playback report", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Send").assertIsNotEnabled()
        compose.runOnIdle { adult.value = false }
        assertBlocked()
    }

    @Test fun offlinePolicyRemainsReadableWithoutBrowserContactOrTvQr() {
        val normal = MainUiState()
        val current = mutableStateOf(normal)
        val adult = mutableStateOf(false)
        val tv = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalAdultSession provides adult.value, LocalIsTvDevice provides tv.value) {
                PrivacyPolicyDialog(current.value, onDismiss = {})
            }
        }
        fun assertOfflineOnly() {
            compose.onNodeWithText("Data stored on your device").assertExists()
            compose.onNodeWithText("Privacy inquiries").assertExists()
            compose.onNodeWithText("Cloudflare processes support requests", substring = true).assertExists()
            compose.onNodeWithText("Ask a parent or guardian", substring = true).assertExists()
            compose.onNodeWithText("Open public privacy policy").assertDoesNotExist()
            compose.onNodeWithText("Contact Dialbird").assertDoesNotExist()
            compose.onNodeWithText("dialbird.pages.dev", substring = true).assertDoesNotExist()
            compose.onNodeWithContentDescription("dialbird.pages.dev", substring = true).assertDoesNotExist()
        }
        assertOfflineOnly()
        compose.runOnIdle { adult.value = true }
        compose.onNodeWithText("Open public privacy policy").assertExists()
        compose.onNodeWithText("Contact Dialbird").assertExists()
        compose.runOnIdle {
            current.value = normal.copy(activeProfile = normal.activeProfile.copy(isKidsProfile = true))
        }
        assertOfflineOnly()
        compose.runOnIdle { tv.value = true }
        assertOfflineOnly()
    }

    @Test fun familyPolicyNeverOffersAFormEvenIfAnAdultSessionIsInherited() {
        compose.setContent {
            CompositionLocalProvider(LocalAdultSession provides true) {
                DialbirdAppTheme { FamilyPrivacy(onDismiss = {}) }
            }
        }
        compose.onNodeWithText("never saves or sends the year", substring = true).assertExists()
        compose.onNodeWithText("Privacy inquiries").assertExists()
        compose.onNodeWithText("Contact Dialbird").assertDoesNotExist()
        compose.onNodeWithText("Open public privacy policy").assertDoesNotExist()
        compose.onNodeWithText("dialbird.pages.dev", substring = true).assertDoesNotExist()
    }

    @Test fun familyClipPlaysInAFreshThemeWithoutAProviderOrMainViewModel() {
        var closed = false
        val activity = compose.activity
        compose.runOnUiThread {
            // The test rule replaces the default window recomposer. Use Android's
            // lifecycle-bound dispatcher so the clip's IO continuation creates
            // and releases ExoPlayer on the same UI looper as the video surface.
            val parent = activity.window.decorView.createLifecycleAwareWindowRecomposer(lifecycle = activity.lifecycle)
            activity.setContent(parent) {
                DialbirdAppTheme { OfflineFamilyDemo { closed = true } }
            }
        }
        // This composition advances on real frames, independently of the test clock.
        fun awaitLabel(label: String) {
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
        }
        awaitLabel("TV Guide")
        compose.onNodeWithText("TV Guide").performScrollTo().performClick()
        awaitLabel("Play")
        compose.onNodeWithText("Play").performScrollTo().performClick()
        awaitLabel("Pause")
        compose.onNodeWithText("Sunset Lake").assertExists()
        compose.onNodeWithText("Pause").performClick()
        awaitLabel("Play")
        compose.onNodeWithText("Back").performClick()
        awaitLabel("Close")
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun allAuditedAndroidIcuRegexesCompileAndRedactCleanly() {
        val sample = listOf(
            "Playback stalled",
            "Authorization: Bearer tok987654",
            "X-Api-Key=mykey123",
            "\"cookie\": \"sid=abc123\"",
            "user:alice password=hunter2",
            "mac aa:bb:cc:dd:ee:ff and 11-22-33-44-55-66",
            "ipv6 [fd00::1234]:8080/live",
            "share \\\\nas.local\\dvr",
        ).joinToString("\n")
        val redacted = redactFeedbackText(sample)
        assertTrue(redacted.contains("Playback stalled"))
        assertTrue(redacted.contains("[redacted]"))
        for (secret in listOf("tok987654", "mykey123", "sid=abc123", "alice", "hunter2", "aa:bb:cc:dd:ee:ff", "11-22-33-44-55-66", "fd00::1234", "nas.local")) {
            assertFalse("Expected secret '$secret' to be redacted in: $redacted", redacted.contains(secret, ignoreCase = true))
        }
        assertTrue(hasMeaningfulRedactedFeedback(redactFeedbackText(sample)))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("https://tv.example.com/live?token=secret")))

        // Exercise other audited regexes on Android's ICU engine.
        assertTrue(SmbRecordingStorage.sanitizeAsciiFileComponent("Game:Live*4K", 32, "rec").isNotBlank())
        assertTrue(extractBadgeCode("US: ESPN/HD").isNotBlank())
        assertTrue(SmartChannelMapper.normalizeCopyFallbackKey("US: ESPN 4K").isNotBlank())
    }
}
