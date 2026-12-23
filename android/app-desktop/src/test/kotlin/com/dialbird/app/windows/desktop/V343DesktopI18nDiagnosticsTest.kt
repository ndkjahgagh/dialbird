package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.vm.core.VmStringKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale

/** v3.4.3 desktop i18n & diagnostics: D-07, D-40, D-41. */
class V343DesktopI18nDiagnosticsTest {

    private inline fun withHost(block: (WindowsStorePlatformHost) -> Unit) {
        val tempDir = Files.createTempDirectory("dialbird v343 i18n diag ").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            block(WindowsStorePlatformHost(paths = paths, prefs = WindowsPreferencesStore(paths)))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** D-07: applying an in-app language moves the JVM default; "System default" restores the OS locale. */
    @Test
    fun windowsLocaleHostAppliesInAppLanguageAndRestoresSystemLocale() {
        val systemLocale = DesktopAppLocale.systemLocale
        val prefs = InMemoryPreferencesStore()
        val seen = mutableListOf<String>()
        val host = WindowsLocaleHost(prefs) { seen += it }
        val strings = ComposeResourceStrings { host.readStoredLanguageTag() }
        try {
            host.writeStoredLanguageTag("fr")
            assertEquals("fr", Locale.getDefault().language)
            assertEquals("fr", host.readStoredLanguageTag())
            // VM strings and the JVM default agree on the selected language.
            val key = VmStringKey.ERR_DVR_MODULE_DISABLED
            assertEquals(ComposeResourceStrings { "fr" }.str(key), strings.str(key))
            assertNotEquals(ComposeResourceStrings { "en" }.str(key), strings.str(key))

            host.applyApplicationLocale("zh-CN")
            assertEquals(Locale.forLanguageTag("zh-CN"), Locale.getDefault())

            host.writeStoredLanguageTag("")
            host.applyApplicationLocale("")
            assertEquals(systemLocale, Locale.getDefault())
            assertEquals(systemLocale.toLanguageTag(), host.activeLocaleTag())
            assertEquals(listOf("fr", "zh-CN", "", ""), seen)
            assertTrue(strings.str(VmStringKey.entries.first()).isNotBlank())
        } finally {
            DesktopAppLocale.apply("")
        }
        assertEquals(systemLocale, Locale.getDefault())
    }

    /** D-40: sync outcomes reach the diagnostics preview, which names the real desktop OS. */
    @Test
    fun syncFeedbackEventsAndOsLabelAppearInDiagnosticsPreview() = withHost { host ->
        host.recordSyncFeedbackEvent(completed = false)
        host.recordSyncFeedbackEvent(completed = true)
        val preview = FeedbackEvents.preview()
        assertTrue(preview, preview.contains(" SYNC_FAILED"))
        assertTrue(preview, preview.contains(" SYNC_COMPLETED"))
        val osName = System.getProperty("os.name").orEmpty()
        assertTrue(PlatformSystemInfo.osLabel, PlatformSystemInfo.osLabel.startsWith(osName))
        assertFalse(PlatformSystemInfo.osLabel.startsWith("Desktop JVM"))
    }

    /** D-41: bare configured secrets (not in URL or key=value form) are stripped from desktop diagnostics. */
    @Test
    fun diagnosticsRedactionStripsBareConfiguredSecrets() = withHost { host ->
        val password = "Zq7 pW3xLm9"
        val pctPassword = "Zq7%20pW3xLm9"
        val token = "tok_example_4f9d2c"
        try {
            StreamUrlResolver.updateActiveConfiguredSecrets(
                listOf(
                    SourceSecrets(
                        xtreamBaseUrl = "https://example.invalid",
                        xtreamUsername = "viewer01",
                        xtreamPassword = password,
                        exportHeaderName = "X-Token",
                        exportHeaderValue = token,
                    ),
                ),
            )
            val raw = "403 Forbidden for token $token after login with $password (retry path $pctPassword)"
            val redacted = host.redactDiagnosticText(raw)
            assertFalse(redacted, redacted.contains(password))
            assertFalse(redacted, redacted.contains(token))
            // Percent-encoded variant: only the Android/Apple-parity active-secret matcher pass strips this.
            assertFalse(redacted, redacted.contains(pctPassword))
            assertTrue(redacted, redacted.contains("***") || redacted.contains("[redacted]"))

            val details = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
                appVersion = "3.4.3",
                category = PlaybackFailureCategory.AUTH,
                errorCode = PlaybackErrorCode.NONE,
                httpStatusCode = 403,
                errorSummary = raw,
                diag = null,
                fallbackDecoderMode = "auto",
                audioOutputMode = "auto",
                loudnessMode = "off",
                redactor = host::redactDiagnosticText,
            )
            assertFalse(details, details.contains(password))
            assertFalse(details, details.contains(pctPassword))
            assertFalse(details, details.contains(token))
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }
}
