package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.SyncParentalRelaxation
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_confirm
import com.dialbird.shared.ui.generated.resources.settings_user_sync_now_btn
import com.dialbird.shared.ui.generated.resources.settings_user_sync_save_btn
import com.dialbird.shared.ui.generated.resources.settings_user_sync_test_btn
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards Settings card state lifetime across sync timestamp refreshes, owner changes,
 * and Lazy list disposal while an approval or save request is still in flight.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsCardLifetimeTest {
    private val baseConfig = UserSyncConfig(
        enabled = true,
        backend = UserSyncBackend.WEBDAV,
        webDavBaseUrl = "https://sync.example.test/dav",
        webDavUsername = "household",
        syncPassphrase = "example-passphrase",
        lastSyncEpochMs = 1_000L,
    )

    @Test
    fun unsavedDraftSurvivesSyncTimestampRefreshAndResetsOnOwnerChange() = runComposeUiTest {
        val testLabel = runBlocking { getString(Res.string.settings_user_sync_test_btn) }
        val syncNowLabel = runBlocking { getString(Res.string.settings_user_sync_now_btn) }
        val saveLabel = runBlocking { getString(Res.string.settings_user_sync_save_btn) }
        var config by mutableStateOf(baseConfig)
        var owner by mutableStateOf("profile-a")
        var status by mutableStateOf(
            UserSyncStatus(
                isConfigured = true,
                hasPassphrase = true,
                lastSyncEpochMs = 1_000L,
                testOk = true,
                testMessage = "Connected",
            ),
        )
        var lastSaved: UserSyncConfig? = null

        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                val drafts = rememberUserSyncDrafts(config, owner = owner)
                UserSyncSettingsCard(
                    syncConfig = config,
                    syncStatus = status,
                    smbDvr = SmbDvrUiState(),
                    activeTimeZone = TimeZone.getTimeZone("UTC"),
                    use24HourTime = true,
                    activeLocale = Locale.ENGLISH,
                    onConfigureSmbDvr = {},
                    onSaveSyncConfig = { candidate, _, _ ->
                        lastSaved = candidate
                        true
                    },
                    onTestConnection = {},
                    onSyncNow = {},
                    syncPinOwner = null,
                    hasParentOrAdminPin = false,
                    onConfirmProfileSync = { _, _ -> UserSyncResult.NotConfigured },
                    onDismissProfileSync = {},
                    onClearSync = {},
                    drafts = drafts,
                )
            }
        }

        onNodeWithText(testLabel).assertIsEnabled()
        onNodeWithText(syncNowLabel).assertIsEnabled()
        onNodeWithText("Connected").assertIsDisplayed()

        // Edit the WebDAV URL -> dirty disables Test / Sync Now and hides stale test message.
        onAllNodes(hasSetTextAction())[0].performTextReplacement("https://edited.example.test/dav")
        waitForIdle()
        onNodeWithText(testLabel).assertIsNotEnabled()
        onNodeWithText(syncNowLabel).assertIsNotEnabled()
        onNodeWithText("Connected").assertDoesNotExist()

        // Completing a background sync updates only lastSyncEpochMs and must NOT wipe unsaved edits.
        runOnIdle {
            config = config.copy(lastSyncEpochMs = 99_000L)
            status = status.copy(lastSyncEpochMs = 99_000L)
        }
        waitForIdle()
        onNodeWithText("https://edited.example.test/dav").assertIsDisplayed()
        onNodeWithText(testLabel).assertIsNotEnabled()

        // Saving commits the edited URL.
        onNodeWithText(saveLabel).performClick()
        waitForIdle()
        assertEquals("https://edited.example.test/dav", lastSaved?.webDavBaseUrl)

        // Switching owners recreates drafts cleanly from the authoritative config.
        runOnIdle { owner = "profile-b" }
        waitForIdle()
        onNodeWithText("https://sync.example.test/dav").assertIsDisplayed()
        onNodeWithText(testLabel).assertIsEnabled()
        onNodeWithText(syncNowLabel).assertIsEnabled()
    }

    @Test
    fun parentalApprovalSurvivesLazyDisposalWhenCallerSuppliesScopeAndDrafts() = runComposeUiTest {
        val confirmLabel = runBlocking { getString(Res.string.common_confirm) }
        val gate = CompletableDeferred<UserSyncResult>()
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        var confirmedCount = 0
        var lastPin: String? = null
        val listState = androidx.compose.foundation.lazy.LazyListState()
        val scopeRef = arrayOfNulls<kotlinx.coroutines.CoroutineScope>(1)
        val status = UserSyncStatus(
            isConfigured = true,
            hasPassphrase = true,
            pendingParentalReviewId = 42L,
            pendingParentalRelaxations = listOf(
                SyncParentalRelaxation(
                    profileId = "kids-1",
                    profileName = "Kids",
                    kind = SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE,
                ),
            ),
        )

        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                val hostScope = rememberCoroutineScope()
                scopeRef[0] = hostScope
                val drafts = rememberUserSyncDrafts(baseConfig, owner = "admin")
                LazyColumn(
                    state = listState,
                    modifier = Modifier.width(420.dp).height(500.dp),
                ) {
                    item(key = "sync_card") {
                        UserSyncSettingsCard(
                            syncConfig = baseConfig,
                            syncStatus = status,
                            smbDvr = SmbDvrUiState(),
                            activeTimeZone = TimeZone.getTimeZone("UTC"),
                            use24HourTime = true,
                            activeLocale = Locale.ENGLISH,
                            onConfigureSmbDvr = {},
                            onSaveSyncConfig = { _, _, _ -> false },
                            onTestConnection = {},
                            onSyncNow = {},
                            syncPinOwner = "Parent",
                            hasParentOrAdminPin = true,
                            onConfirmProfileSync = { pin, reviewId ->
                                assertEquals(42L, reviewId)
                                lastPin = pin
                                confirmedCount++
                                started.complete(Unit)
                                try {
                                    gate.await()
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    cancelled = true
                                    throw e
                                }
                            },
                            onDismissProfileSync = {},
                            onClearSync = {},
                            scope = hostScope,
                            drafts = drafts,
                        )
                    }
                    item(key = "spacer") {
                        Box(Modifier.height(1_400.dp))
                    }
                }
            }
        }

        // Last text field is the PIN approval input inside the pending-relaxation block.
        val inputs = onAllNodes(hasSetTextAction())
        inputs[inputs.fetchSemanticsNodes().lastIndex].performTextReplacement("1234")
        onNodeWithText(confirmLabel).assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000L) { started.isCompleted }

        // Scroll the card completely out of view so LazyColumn disposes it while approval is pending.
        runOnIdle { scopeRef[0]!!.launch { listState.scrollToItem(1) } }
        waitForIdle()
        onNodeWithText(confirmLabel).assertDoesNotExist()
        assertFalse("Disposing the card must not cancel an in-flight approval", cancelled)

        // Complete the approval and scroll back to verify the error shows and isSaving reset cleanly.
        runOnIdle { gate.complete(UserSyncResult.Failed("Wrong PIN")) }
        waitForIdle()
        runOnIdle { scopeRef[0]!!.launch { listState.scrollToItem(0) } }
        waitForIdle()
        assertEquals(1, confirmedCount)
        assertEquals("1234", lastPin)
        assertTrue(!cancelled)
        onNodeWithText("Wrong PIN").performScrollTo().assertIsDisplayed()
        // PIN field was cleared on submit, so Confirm stays disabled until a new PIN is typed.
        onNodeWithText(confirmLabel).performScrollTo().assertIsNotEnabled()
        val reInputs = onAllNodes(hasSetTextAction())
        reInputs[reInputs.fetchSemanticsNodes().lastIndex].performTextReplacement("5678")
        waitForIdle()
        onNodeWithText(confirmLabel).performScrollTo().assertIsEnabled()
    }
}
