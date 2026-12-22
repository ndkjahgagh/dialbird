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
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.ui.DocumentOpenOutcome
import com.dialbird.app.ui.DocumentOpenResult
import com.dialbird.app.ui.DocumentSaveOutcome
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class BackupRestoreDialogTest {

    private val sanitizedBackupJson: String by lazy {
        ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
        )
    }

    @Test
    fun saveOutcomeUnavailableDisplaysNoDocumentSaverMessage() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val exportSettingsLbl = runBlocking { getString(Res.string.settings_backup_export_settings) }
            val saveFileLbl = runBlocking { getString(Res.string.settings_backup_save_file) }
            val noDocSaverMsg = runBlocking { getString(Res.string.settings_backup_no_doc_saver) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            BackupRestoreDialog(
                                onExportBackup = { _, _ -> sanitizedBackupJson },
                                onImportBackup = { _, _ -> "ok" },
                                onDismiss = {},
                                rememberSaveLauncher = { onResult ->
                                    { _, _ -> onResult(DocumentSaveOutcome.UNAVAILABLE) }
                                },
                                rememberOpenLauncher = { _, _ -> { _ -> } },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithText(exportSettingsLbl).performClick()
            waitForIdle()
            onNodeWithText(saveFileLbl).performClick()

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(noDocSaverMsg).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(noDocSaverMsg).assertIsDisplayed()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun openOutcomeCancelledLeavesStatusUntouchedWhileUnavailableAndFailedShowDistinctErrors() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val initialStatus = runBlocking { getString(Res.string.settings_backup_initial_status) }
            val openFileLbl = runBlocking { getString(Res.string.settings_backup_open_file) }
            val noDocPickerMsg = runBlocking { getString(Res.string.settings_backup_no_doc_picker) }
            val readFailedMsg = runBlocking { getString(Res.string.settings_backup_read_failed) }
            var nextOpenResult = DocumentOpenResult(DocumentOpenOutcome.CANCELLED, null)

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            BackupRestoreDialog(
                                onExportBackup = { _, _ -> sanitizedBackupJson },
                                onImportBackup = { _, _ -> "ok" },
                                onDismiss = {},
                                rememberSaveLauncher = { _ -> { _, _ -> } },
                                rememberOpenLauncher = { _, onResult ->
                                    { _ -> onResult(nextOpenResult) }
                                },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // CANCELLED must leave initial status untouched without reporting read failure.
            onNodeWithText(openFileLbl).performClick()
            waitForIdle()
            onNodeWithText(initialStatus).assertIsDisplayed()
            onNodeWithText(readFailedMsg).assertDoesNotExist()
            onNodeWithText(noDocPickerMsg).assertDoesNotExist()

            // UNAVAILABLE must display dedicated missing-picker error.
            nextOpenResult = DocumentOpenResult(DocumentOpenOutcome.UNAVAILABLE, null)
            onNodeWithText(openFileLbl).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(noDocPickerMsg).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(noDocPickerMsg).assertIsDisplayed()

            // FAILED must display read-failed error.
            nextOpenResult = DocumentOpenResult(DocumentOpenOutcome.FAILED, null)
            onNodeWithText(openFileLbl).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(readFailedMsg).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(readFailedMsg).assertIsDisplayed()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun loadingNewFileResetsStaleCredentialConfirmationAndPreviewState() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val encryptedJson = ConfigBackupCodec.encryptBackupJson(
                plaintextJson = sanitizedBackupJson,
                passphrase = "test-passphrase-1234",
            )
            val exportCredsLbl = runBlocking { getString(Res.string.settings_backup_export_creds) }
            val openFileLbl = runBlocking { getString(Res.string.settings_backup_open_file) }
            val saveFileLbl = runBlocking { getString(Res.string.settings_backup_save_file) }
            val confirmSaveCredsLbl = runBlocking { getString(Res.string.settings_backup_confirm_save_creds) }
            val copyLbl = runBlocking { getString(Res.string.settings_backup_copy) }
            val loadedFileMsg = runBlocking { getString(Res.string.settings_backup_loaded_file) }
            val savedFileMsg = runBlocking { getString(Res.string.settings_backup_saved_file) }
            val previewRestoreLbl = runBlocking { getString(Res.string.settings_backup_preview_restore) }
            val restoreDialogTitle = runBlocking { getString(Res.string.settings_backup_restore_dialog_title) }
            val cancelLbl = runBlocking { getString(Res.string.common_cancel) }

            var saveInvocations = 0
            val imports = mutableListOf<Pair<String, String?>>()
            var lastCopiedSensitive: Boolean? = null
            val fakeBridge = object : PlatformUiBridge {
                override fun copyToClipboard(label: String, text: String, sensitive: Boolean): Boolean {
                    lastCopiedSensitive = sensitive
                    return true
                }
            }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides fakeBridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            BackupRestoreDialog(
                                onExportBackup = { includeCreds, _ ->
                                    if (includeCreds) encryptedJson else sanitizedBackupJson
                                },
                                onImportBackup = { json, pass ->
                                    imports.add(json to pass)
                                    if (imports.size > 1) throw com.dialbird.app.LocalizedBackupRestoreException("Invalid profile")
                                    "restored"
                                },
                                onDismiss = {},
                                rememberSaveLauncher = { onResult ->
                                    { _, _ ->
                                        saveInvocations++
                                        onResult(DocumentSaveOutcome.SAVED)
                                    }
                                },
                                rememberOpenLauncher = { _, onResult ->
                                    { _ -> onResult(DocumentOpenResult(DocumentOpenOutcome.LOADED, sanitizedBackupJson)) }
                                },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // 1. Export encrypted backup with credentials and trigger the first-click save warning.
            onAllNodes(hasSetTextAction())[0].performTextInput("test-passphrase-1234")
            waitForIdle()
            onNodeWithText(exportCredsLbl).performClick()
            waitForIdle()
            onNodeWithText(saveFileLbl).performClick()
            waitForIdle()
            onNodeWithText(confirmSaveCredsLbl).assertIsDisplayed()
            assertEquals(0, saveInvocations)

            // 2. Loading a sanitized file must clear confirmSaveWithCreds & includesCreds.
            onNodeWithText(openFileLbl).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(loadedFileMsg).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(confirmSaveCredsLbl).assertDoesNotExist()
            onNodeWithText(saveFileLbl).assertIsDisplayed().performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(savedFileMsg).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, saveInvocations)

            // Copy on loaded sanitized file must treat payload as non-sensitive.
            onNodeWithText(copyLbl).performClick()
            waitForIdle()
            assertEquals(false, lastCopiedSensitive)

            // 3. Preview dialog opens cleanly for the loaded sanitized backup and cancels cleanly.
            onNodeWithText(previewRestoreLbl).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(restoreDialogTitle).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(restoreDialogTitle).assertIsDisplayed()
            onNodeWithText(cancelLbl).performClick()
            waitForIdle()
            assertFalse(onAllNodesWithText(restoreDialogTitle).fetchSemanticsNodes().isNotEmpty())
            assertTrue(imports.isEmpty())
            val confirm = runBlocking { getString(Res.string.settings_backup_restore_action) }
            val failure = runBlocking { getString(Res.string.settings_backup_restore_failed, "Invalid profile") }
            for (expected in listOf("restored", failure)) {
                onNodeWithText(previewRestoreLbl).performClick()
                waitUntil(timeoutMillis = 5_000L) { onAllNodesWithText(confirm).fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText(confirm).performClick()
                waitUntil(timeoutMillis = 5_000L) { onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(sanitizedBackupJson.trim() to "test-passphrase-1234", imports.last())
            }
            assertEquals(2, imports.size)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }
}
