package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.ArrayDeque
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class FeedbackDialogRedactionTest {

    private fun clearFeedbackEventsForTest() {
        val field = FeedbackEvents::class.java.getDeclaredField("events").apply { isAccessible = true }
        synchronized(FeedbackEvents) {
            (field.get(FeedbackEvents) as ArrayDeque<*>).clear()
        }
    }

    @Before
    fun resetGlobalStateBefore() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        clearFeedbackEventsForTest()
    }

    @After
    fun clearConfiguredSecrets() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        clearFeedbackEventsForTest()
    }

    @Test
    fun redactsCaseInsensitiveShortBoundaryPercentEncodedAndExtraSecrets() {
        StreamUrlResolver.updateActiveConfiguredSecrets(
            allSecrets = listOf(
                SourceSecrets(
                    xtreamBaseUrl = "https://tv.example.invalid",
                    xtreamUsername = "Xy9z",
                    xtreamPassword = "AbCdEf9876",
                    exportHeaderValue = "sec/ret+1",
                ),
            ),
            userSyncConfig = UserSyncConfig(
                webDavPassword = "WebDavPassValue99",
                syncPassphrase = "SyncPhraseValue88",
            ),
            tmdbConfig = TmdbConfig(
                enabled = true,
                apiReadAccessToken = "TmdbTokenValue77",
            ),
        )

        val matchers = compileActiveSecretMatchers(extraSecrets = listOf("ExtraVaultSecret42"))
        val raw = buildString {
            append("Failed using abcdef9876 and ABCDEF9876; ")
            append("short=XY9Z inside word=prefixXy9zSuffix; ")
            append("encoded lower=sec%2fret%2b1 upper=sec%2Fret%2B1; ")
            append("webdav=webdavpassvalue99 sync=SYNCPHRASEVALUE88 tmdb=tmdbtokenvalue77 extra=extravaultsecret42")
        }

        val redacted = redactFeedbackText(raw, matchers)
        assertFalse("Mixed-case secret must be redacted: $redacted", redacted.contains("abcdef9876", ignoreCase = true))
        assertFalse("Standalone 4-char token must be redacted: $redacted", redacted.contains("short=XY9Z", ignoreCase = true))
        assertTrue("4-char boundary matcher must not mangle unrelated words: $redacted", redacted.contains("prefixXy9zSuffix"))
        assertFalse("Lowercase percent-encoded secret must be redacted: $redacted", redacted.contains("sec%2fret%2b1", ignoreCase = true))
        assertFalse("Uppercase percent-encoded secret must be redacted: $redacted", redacted.contains("sec%2Fret%2B1", ignoreCase = true))
        assertFalse("WebDAV password must be redacted: $redacted", redacted.contains("WebDavPassValue99", ignoreCase = true))
        assertFalse("E2E sync passphrase must be redacted: $redacted", redacted.contains("SyncPhraseValue88", ignoreCase = true))
        assertFalse("TMDB token must be redacted: $redacted", redacted.contains("TmdbTokenValue77", ignoreCase = true))
        assertFalse("Extra secret must be redacted: $redacted", redacted.contains("ExtraVaultSecret42", ignoreCase = true))
    }

    @Test
    fun prepareFeedbackSubmissionSnapshotSendsExactPreviewedDiagnosticsWithFreshMatchers() {
        val previewed = "Dialbird 3.4.3\nLinux\n1700000001 APP_OPENED\nLateTokenSecret99"
        // Record a newer event after preview was already captured.
        FeedbackEvents.record(FeedbackEvents.Event.SYNC_FAILED)

        val freshMatchers = compileActiveSecretMatchers(extraSecrets = listOf("LateTokenSecret99"))
        val snapshot = prepareFeedbackSubmissionSnapshot(
            rawMessage = "Playback stalled on live guide after LateTokenSecret99",
            includeDiagnostics = true,
            previewedDiagnostics = previewed,
            matchers = freshMatchers,
        )

        assertFalse(snapshot.message.contains("LateTokenSecret99", ignoreCase = true))
        val sentDiagnostics = requireNotNull(snapshot.diagnostics)
        assertTrue(sentDiagnostics.contains("1700000001 APP_OPENED"))
        assertFalse("Must apply fresh secret matchers to previewed diagnostics", sentDiagnostics.contains("LateTokenSecret99", ignoreCase = true))
        assertFalse("Must never pull unpreviewed post-capture events", sentDiagnostics.contains("SYNC_FAILED"))

        val withoutDiag = prepareFeedbackSubmissionSnapshot(
            rawMessage = "Playback stalled on live guide",
            includeDiagnostics = false,
            previewedDiagnostics = previewed,
            matchers = freshMatchers,
        )
        assertEquals(null, withoutDiag.diagnostics)
    }

    @Test
    fun feedbackDialogUiSubmitsExactPreviewedDiagnosticsSnapshotAndRedactsMessage() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = listOf(
                    SourceSecrets(
                        xtreamBaseUrl = "https://tv.example.invalid",
                        xtreamPassword = "UiSecretToken55",
                    ),
                ),
            )
            FeedbackEvents.record(FeedbackEvents.Event.APP_OPENED)

            val includeDiagLbl = runBlocking { getString(Res.string.feedback_include_diagnostics) }
            val sendLbl = runBlocking { getString(Res.string.feedback_send) }
            val receivedTitle = runBlocking { getString(Res.string.feedback_received_title) }
            var submitted: FeedbackSubmissionSnapshot? = null

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            FeedbackDialogContent(
                                onDismiss = {},
                                onSubmit = { _, snapshot ->
                                    submitted = snapshot
                                    "CASE-42"
                                },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Type message containing a mixed-case configured secret and enable diagnostics preview.
            onNode(hasSetTextAction()).performTextInput("Guide froze with uisecrettoken55")
            waitForIdle()
            onNodeWithText(includeDiagLbl).performClick()
            waitForIdle()

            val expectedPreview = redactFeedbackText(FeedbackEvents.preview(), compileActiveSecretMatchers())

            // Inject a new event AFTER the user previewed diagnostics -> must NOT silently appear in submission.
            FeedbackEvents.record(FeedbackEvents.Event.PLAYER_RECOVERY)

            onNodeWithText(sendLbl).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(receivedTitle).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(receivedTitle).assertIsDisplayed()

            val snap = requireNotNull(submitted)
            assertFalse("Message secret must be redacted: ${snap.message}", snap.message.contains("UiSecretToken55", ignoreCase = true))
            assertEquals("Submitted diagnostics must exactly match previewed text", expectedPreview, snap.diagnostics)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }
}
