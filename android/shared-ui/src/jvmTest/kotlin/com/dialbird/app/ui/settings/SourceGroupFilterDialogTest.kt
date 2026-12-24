package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class SourceGroupFilterDialogTest {
    @Test
    fun cancelledScansCannotPublishOrClearTheirReplacement() = runBlocking {
        repeat(2) {
            val discovery = SourceDiscovery()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val seen = mutableListOf<String>()
            discovery.start<String>(this, { kotlinx.coroutines.awaitCancellation() }) { seen.addAll(it) }
            kotlinx.coroutines.yield()
            assertTrue(discovery.busy)
            discovery.cancel()
            assertTrue(!discovery.busy)
            discovery.start(this, { gate.await(); listOf("current") }) { seen.addAll(it) }
            kotlinx.coroutines.yield()
            assertTrue(discovery.busy)
            gate.complete(Unit)
            kotlinx.coroutines.yield()
            assertTrue(!discovery.busy)
            assertEquals(listOf("current"), seen)
        }
    }

    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun draftDiscoveryRetriesWithoutSavingAndCommitsOnlyTheChosenGroups() = runComposeUiTest {
        val playlist = "https://example.org/channels.m3u"
        val bridge = object : PlatformUiBridge {
            override fun readClipboardText() = playlist
        }
        val store = InMemorySecretStore()
        val attempts = mutableListOf<Pair<String, String>>()
        val saved = mutableListOf<PlaylistSourceEntity>()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides bridge) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                            secretStore = store,
                            onDismiss = {},
                            onSave = { source, _, _, done -> saved.add(source); done(true) },
                            onCatchupOffsetSaved = { _, _ -> },
                            onLoadDraftGroups = { source, secrets ->
                                attempts.add(source.id to secrets.playlistUrl)
                                when (attempts.size) {
                                    1 -> error("offline")
                                    2 -> emptyList()
                                    else -> listOf(SourceGroupSummary("Local", -1), SourceGroupSummary("News", 8))
                                }
                            },
                        )
                    }
                }
            }
        }

        val retry = label(Res.string.common_retry)
        val save = label(Res.string.source_groups_save_sync)
        val importAll = label(Res.string.source_groups_import_all)
        onNodeWithText(label(Res.string.source_paste_url)).performScrollTo().performClick()
        onNodeWithText(label(Res.string.browse_choose_groups)).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(importAll).assertIsNotEnabled()
        onNodeWithText(save).assertIsNotEnabled()
        onNodeWithText(retry).performClick()
        onNodeWithText(label(Res.string.source_groups_empty)).assertExists()
        onNodeWithText(importAll).assertIsNotEnabled()
        onNodeWithText(save).assertIsNotEnabled()
        onNodeWithText(retry).performClick()
        onNodeWithText("Local").performClick()
        onNodeWithText("Local").performClick()
        onNodeWithText(save).assertIsNotEnabled()
        onNodeWithText("News (8)").performClick()
        assertTrue(saved.isEmpty())
        onNodeWithText(save).performClick()
        waitForIdle()
        val result = saved.single()
        assertEquals(List(3) { result.id to playlist }, attempts)
        assertEquals(listOf("News"), SourceGroupFilter.parseDisplayGroups(result.includedGroupsJson))
    }

    @Test
    fun portalIdentityIsLoadedEditedAndSaved() = runComposeUiTest {
        val source = PlaylistSourceEntity(
            id = "portal", name = "Portal", sourceType = SourceType.STALKER.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val stored = SourceSecrets(
            portalUrl = "https://portal.example.com/c/", portalMac = "00:1A:79:11:22:33",
            portalSerial = "s1", portalDeviceId = "d1", portalDeviceId2 = "e1", portalSignature = "g1",
        )
        val saved = mutableListOf<SourceSecrets>()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(source, SourceType.STALKER),
                            secretStore = InMemorySecretStore().apply { setSecrets(source.id, stored) },
                            onDismiss = { check(saved.isNotEmpty()) { "Changes dropped without asking" } },
                            onSave = { _, secrets, _, done -> saved.add(secrets); done(true) },
                            onCatchupOffsetSaved = { _, _ -> },
                            onLoadDraftGroups = { _, _ -> emptyList() },
                        )
                    }
                }
            }
        }
        fun replace(old: String, new: String) =
            onNode(hasSetTextAction() and hasText(old)).performScrollTo().performTextReplacement(new)
        val values = listOf("s1", "d1", "e1", "g1")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("s1").fetchSemanticsNodes().isNotEmpty() }
        for (value in values) {
            // Each value alone is a change that the editor asks about before it closes.
            replace(value, "new-$value")
            onNodeWithText(label(Res.string.common_cancel)).performClick()
            onNodeWithText(label(Res.string.source_keep_editing)).performClick()
            replace("new-$value", value)
        }
        for (value in values) replace(value, " new-$value ")
        onNodeWithText(label(Res.string.source_save_and_sync)).performClick()
        waitUntil(timeoutMillis = 5_000) { saved.isNotEmpty() }
        assertEquals(values.map { "new-$it" }, saved.single().portalIdentity().values.toList())
    }

    @Test
    fun theJellyfinTunerSourceIsEditedWithoutAnAddressOrAnotherType() = runComposeUiTest {
        val source = PlaylistSourceEntity(
            id = SourceType.JELLYFIN_LIVE_SOURCE_ID, name = "Home TV", sourceType = SourceType.JELLYFIN_LIVE.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, priority = 100,
        )
        val saved = mutableListOf<PlaylistSourceEntity>()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(source, SourceType.JELLYFIN_LIVE),
                            secretStore = InMemorySecretStore(),
                            onDismiss = {},
                            onSave = { edited, _, _, done -> saved.add(edited); done(true) },
                            onCatchupOffsetSaved = { _, _ -> },
                            onLoadDraftGroups = { _, _ -> emptyList() },
                        )
                    }
                }
            }
        }
        onNodeWithText(label(Res.string.source_type_jellyfin_live)).assertExists()
        onNodeWithText(label(Res.string.source_type_m3u)).assertDoesNotExist()
        onNode(hasSetTextAction() and hasText("Home TV")).performTextReplacement("Attic")
        onNodeWithText(label(Res.string.source_save_and_sync)).performClick()
        waitUntil(timeoutMillis = 5_000) { saved.isNotEmpty() }
        assertEquals(source.copy(name = "Attic"), saved.single())
    }

    private fun ComposeUiTest.showSavedFilter(
        load: suspend () -> List<SourceGroupSummary>,
        dismiss: () -> Unit = {},
        save: (Collection<String>) -> Unit,
    ) {
        val source = PlaylistSourceEntity(
            id = "saved", name = "Provider", sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("Local")),
        )
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceGroupFilterDialog(
                            source = source,
                            onLoadGroups = load,
                            onSaveGroups = save,
                            onDismiss = dismiss,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun failedDiscoveryAllowsExplicitlyClearingSavedFilter() = verifySavedFilterRecovery { error("offline") }

    @Test
    fun emptyDiscoveryAllowsExplicitlyClearingSavedFilter() = verifySavedFilterRecovery { emptyList() }

    private fun verifySavedFilterRecovery(load: suspend () -> List<SourceGroupSummary>) = runComposeUiTest {
        val saves = mutableListOf<Collection<String>>()
        showSavedFilter(load) { saves.add(it) }
        val retry = label(Res.string.common_retry)
        val save = label(Res.string.source_groups_save_sync)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(save).assertIsNotEnabled()
        onNodeWithText(label(Res.string.source_groups_import_all)).assertIsEnabled().performClick()
        assertTrue(saves.isEmpty())
        onNodeWithText(save).assertIsEnabled().performClick()
        assertEquals(emptyList<String>(), saves.single())
    }

    @Test
    fun retryAndCancelDiscardUnconfirmedImportAll() = runComposeUiTest {
        val retryResult = CompletableDeferred<List<SourceGroupSummary>>()
        var attempts = 0
        var dismissals = 0
        showSavedFilter(
            load = { if (++attempts == 1) error("offline") else retryResult.await() },
            dismiss = { dismissals++ },
            save = { error("Filter changed before confirmation") },
        )
        val importAll = onNodeWithText(label(Res.string.source_groups_import_all))
        val save = onNodeWithText(label(Res.string.source_groups_save_sync))
        val retry = label(Res.string.common_retry)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        importAll.performClick()
        save.assertIsEnabled()
        onNodeWithText(retry).performClick()
        importAll.assertIsNotEnabled()
        save.assertIsNotEnabled()

        retryResult.complete(emptyList())
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        save.assertIsNotEnabled()
        importAll.performClick()
        onNodeWithText(label(Res.string.common_cancel)).performClick()
        assertEquals(1, dismissals)
    }

    @Test
    fun bulkActionsAffectOnlySearchMatchesAndClearingTheFilterRequiresImportAll() = runComposeUiTest {
        var saved: Collection<String>? = null
        showSavedFilter(
            load = { listOf("Local", "US News", "US Sports").map { SourceGroupSummary(it, -1) } },
            save = { saved = it },
        )

        val save = label(Res.string.source_groups_save_sync)
        onNode(hasSetTextAction()).performTextInput("US")
        onNodeWithText(label(Res.string.source_groups_select_visible)).performClick()
        onNodeWithText(label(Res.string.source_groups_deselect_visible)).performClick()
        onNodeWithText(save).assertIsEnabled().performClick()
        assertEquals(listOf("Local"), saved)
        onNodeWithText(label(Res.string.source_groups_import_all)).performClick()
        onNodeWithText(save).performClick()
        assertEquals(emptyList<String>(), saved)
    }

    @Test
    fun tvRestoresInitiatingActionAfterValidationErrorAndPickerCancel() = runComposeUiTest {
        val bridge = object : PlatformUiBridge {
            override fun readClipboardText() = "https://example.org/channels.m3u"
        }
        val store = InMemorySecretStore()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true, LocalDialbirdPlatformUi provides bridge) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                            secretStore = store,
                            onDismiss = { error("Editor dismissed") },
                            onSave = { _, _, _, _ -> error("Draft saved") },
                            onCatchupOffsetSaved = { _, _ -> },
                            onLoadDraftGroups = { _, _ -> listOf(SourceGroupSummary("News", 1)) },
                        )
                    }
                }
            }
        }

        val save = onNodeWithText(label(Res.string.source_save_and_sync))
        save.performSemanticsAction(SemanticsActions.RequestFocus)
        save.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        val error = label(Res.string.source_err_m3u_url)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        save.assertIsFocused()

        onNodeWithText(label(Res.string.source_paste_url)).performSemanticsAction(SemanticsActions.OnClick)
        val choose = onNodeWithText(label(Res.string.browse_choose_groups))
        choose.performSemanticsAction(SemanticsActions.RequestFocus)
        choose.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("News (1)").fetchSemanticsNodes().isNotEmpty() }
        choose.assertIsNotEnabled()
        onNode(hasText(label(Res.string.common_cancel)) and isEnabled()).performSemanticsAction(SemanticsActions.OnClick)
        choose.assertIsEnabled().assertIsFocused()
    }
}
