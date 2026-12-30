package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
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
    fun rejectedPlaylistShowsAVisibleErrorAndCanBeCorrectedInAShortWindow() =
        runDesktopComposeUiTest(width = 360, height = 184) {
            // 360 x 248 dp split window, minus system bars and host chrome.
            val store = InMemorySecretStore()
            val saved = mutableListOf<String>()
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                        ProvidePlatformBackHost {
                            SourceEditorDialog(
                                target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                                secretStore = store,
                                onDismiss = {},
                                onSave = { _, secrets, _, done -> saved.add(secrets.playlistUrl); done(true) },
                                onCatchupOffsetSaved = { _, _ -> },
                                onLoadDraftGroups = { _, _ -> emptyList() },
                            )
                        }
                    }
                }
            }
            val save = onNodeWithText(label(Res.string.source_save_and_sync))
            val error = label(Res.string.source_err_m3u_url)
            for (action in listOf(save, onNodeWithText(label(Res.string.common_cancel)))) {
                val button = action.assertIsDisplayed().fetchSemanticsNode()
                assertEquals(button.size.height.toFloat(), button.boundsInWindow.height, 1f)
            }
            save.performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            onNodeWithText(error).assertIsDisplayed()
            assertTrue(saved.isEmpty())
            val url = "https://example.org/channels.m3u"
            onNode(hasSetTextAction() and hasText(label(Res.string.source_field_playlist_url)))
                .assertIsDisplayed().performTextReplacement(url)
            onNodeWithText(error).assertDoesNotExist()
            save.assertIsDisplayed().performClick()
            waitUntil(timeoutMillis = 5_000) { saved.isNotEmpty() }
            assertEquals(listOf(url), saved)
        }

    @Test
    fun failedSaveScrollsToGeneralErrorEvenWithHttpNoticeAndCanRetry() =
        runDesktopComposeUiTest(width = 360, height = 184) {
            val store = InMemorySecretStore()
            var attempts = 0
            var dismissed = false
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                        ProvidePlatformBackHost {
                            SourceEditorDialog(
                                target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                                secretStore = store,
                                onDismiss = { dismissed = true },
                                onSave = { _, _, _, done -> done(++attempts > 1) },
                                onCatchupOffsetSaved = { _, _ -> },
                                onLoadDraftGroups = { _, _ -> emptyList() },
                            )
                        }
                    }
                }
            }
            val save = onNodeWithText(label(Res.string.source_save_and_sync))
            val error = label(Res.string.source_err_save_failed)
            val warning = label(Res.string.source_http_warning)
            onNode(hasSetTextAction() and hasText(label(Res.string.source_field_playlist_url)))
                .performScrollTo().performTextReplacement("http://example.org/channels.m3u")
            onNodeWithText(warning).assertExists()
            onNodeWithText(label(Res.string.source_show_advanced)).performScrollTo()
            save.assertIsDisplayed().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            onNodeWithText(error).assertIsDisplayed()
            onNodeWithText(warning).assertExists()
            assertTrue(!dismissed)
            save.assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5_000) { dismissed }
            assertEquals(2, attempts)
        }

    @Test
    fun collapsedInvalidOffsetsReopenAndClearWhenCorrected() = runComposeUiTest {
        val store = InMemorySecretStore()
        val saved = mutableListOf<Int>()
        var catchup: Int? = null
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                            secretStore = store,
                            onDismiss = {},
                            onSave = { source, _, _, done -> saved.add(source.epgOffsetMinutes); done(true) },
                            onCatchupOffsetSaved = { _, minutes -> catchup = minutes },
                            onLoadDraftGroups = { _, _ -> emptyList() },
                        )
                    }
                }
            }
        }
        onNode(hasSetTextAction() and hasText(label(Res.string.source_field_playlist_url)))
            .performScrollTo().performTextReplacement("https://example.org/channels.m3u")
        onNodeWithText(label(Res.string.source_show_advanced)).performScrollTo().performClick()
        val save = onNodeWithText(label(Res.string.source_save_and_sync))
        for ((fieldLabel, errorLabel, valid) in listOf(
            Triple(Res.string.source_epg_offset_label, Res.string.source_err_epg_offset, "-30"),
            Triple(Res.string.source_catchup_offset_label, Res.string.source_err_catchup_offset, "-720"),
        )) {
            val field = onNode(hasSetTextAction() and hasText(label(fieldLabel)))
            field.performScrollTo().performTextReplacement("721")
            onNodeWithText(label(Res.string.source_hide_advanced)).performScrollTo().performClick()
            field.assertDoesNotExist()
            save.performClick()
            val error = label(errorLabel)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            assertTrue(saved.isEmpty())
            onNodeWithText(error).assertIsDisplayed()
            field.assertIsDisplayed().performTextReplacement(valid)
            onNodeWithText(error).assertDoesNotExist()
        }
        save.performClick()
        waitUntil(timeoutMillis = 5_000) { saved.isNotEmpty() }
        assertEquals(listOf(-30), saved)
        assertEquals(-720, catchup)
    }

    @Test
    fun grantedPlaylistsShowTheirOwnNamesAndTypedProvidersAreNotQueried() = runComposeUiTest {
        val first = "content://example.test/document/msf%3A18"
        val second = "content://example.test/document/msf%3A20"
        val labels = mapOf(first to "Sample.m3u", second to "Other.m3u")
        val queried = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bridge = object : PlatformUiBridge {
            override fun hasPersistedReadPermission(uriString: String) = uriString in labels
            override fun playlistDocumentName(uriString: String): String? {
                queried.add(uriString)
                return labels[uriString]
            }
        }
        val store = InMemorySecretStore()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides bridge) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        SourceEditorDialog(
                            target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                            secretStore = store,
                            onDismiss = {},
                            onSave = { _, _, _, _ -> error("Unexpected save") },
                            onCatchupOffsetSaved = { _, _ -> },
                            onLoadDraftGroups = { _, _ -> emptyList() },
                        )
                    }
                }
            }
        }
        val field = onNode(hasSetTextAction() and hasText(label(Res.string.source_field_playlist_url)))
        for ((reference, name) in labels) {
            field.performScrollTo().performTextReplacement(reference)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText(name).performScrollTo().assertIsDisplayed()
            onNode(hasSetTextAction() and hasText(reference)).assertExists()
        }
        field.performScrollTo().performTextReplacement("content://other.test/document/untrusted")
        waitForIdle()
        labels.values.forEach { onNodeWithText(it).assertDoesNotExist() }
        assertEquals(labels.keys, queried.toSet())
    }

    @Test
    fun shortGroupPickerScrollsFromSearchAndBulkActionsToLastResult() =
        runDesktopComposeUiTest(width = 360, height = 256) {
            var selected: Collection<String>? = null
            showSavedFilter(
                load = { List(32) { SourceGroupSummary("Feed $it", -1) } },
                save = { selected = it },
            )
            val list = onNode(hasScrollToIndexAction())
            list.performScrollToNode(hasSetTextAction())
            onNode(hasSetTextAction()).assertIsDisplayed().performTextInput("Feed")
            val bulk = label(Res.string.source_groups_select_visible)
            list.performScrollToNode(hasText(bulk))
            onNodeWithText(bulk).assertIsDisplayed()
            for (name in listOf("Feed 0", "Feed 31")) {
                list.performScrollToNode(hasText(name))
                onNodeWithText(name).assertIsDisplayed().performClick()
            }
            onNodeWithText(label(Res.string.source_groups_save_sync)).assertIsEnabled().performClick()
            assertEquals(setOf("Local", "Feed 0", "Feed 31"), selected?.toSet())
        }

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
        // Existing sources load their secrets on Dispatchers.IO before the editor is composed.
        val nameField = hasSetTextAction() and hasText(source.name)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(nameField).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(label(Res.string.source_type_jellyfin_live)).assertExists()
        onNodeWithText(label(Res.string.source_type_m3u)).assertDoesNotExist()
        onNode(nameField).performTextReplacement("Attic")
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
