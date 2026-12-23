package com.dialbird.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.settings.FeedbackDialog
import com.dialbird.app.ui.settings.hasMeaningfulRedactedFeedback
import com.dialbird.app.ui.settings.redactFeedbackText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FeedbackDialogDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun feedbackDialogOpensAndPreviewsRedactionOnDevice() {
        compose.setContent {
            FeedbackDialog(onDismiss = {})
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
