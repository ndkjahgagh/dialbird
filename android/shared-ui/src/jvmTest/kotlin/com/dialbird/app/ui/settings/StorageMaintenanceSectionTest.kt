package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.db.StorageMaintenancePolicy.QuickCleanResult
import com.dialbird.app.data.db.StorageMaintenancePolicy.StorageBreakdown
import com.dialbird.app.data.db.StorageMaintenancePolicy.VacuumEligibility
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.settings.cards.StorageMaintenanceSection
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class StorageMaintenanceSectionTest {
    private val previousLocale = Locale.getDefault()
    private val mib = 1_048_576L

    @Before
    fun useEnglish() = Locale.setDefault(Locale.ENGLISH)

    @After
    fun restoreLocale() = Locale.setDefault(previousLocale)

    private fun label(resource: StringResource): String = runBlocking { getString(resource) }

    private fun sizes(artwork: Long) = StorageBreakdown(
        databaseBytes = 40L * mib,
        walBytes = 2L * mib,
        freelistBytes = 0L,
        artworkCacheBytes = artwork,
        playbackCacheBytes = 0L,
        offlineDownloadsBytes = 300L * mib,
        recordingsBytes = 500L * mib,
        usableDiskBytes = -1L,
    )

    private fun ComposeUiTest.show(
        allowed: Boolean = true,
        onMeasure: suspend () -> StorageBreakdown? = { null },
        onQuickClean: suspend () -> QuickCleanResult? = { null },
        onCompact: suspend () -> VacuumEligibility? = { null },
        availableRamBytes: () -> Long = { 1024L * mib },
    ) {
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Column(Modifier.size(960.dp, 900.dp).verticalScroll(rememberScrollState())) {
                            StorageMaintenanceSection(
                                allowed = allowed,
                                syncing = false,
                                onMeasure = onMeasure,
                                onQuickClean = onQuickClean,
                                onCompact = onCompact,
                                availableRamBytes = availableRamBytes,
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun sizesAppearOnRequestAndRefreshAfterAConfirmedClean() = runComposeUiTest {
        var artwork = 7L * mib
        var measures = 0
        var cleans = 0
        show(
            onMeasure = { measures++; sizes(artwork) },
            onQuickClean = { cleans++; artwork = 0L; QuickCleanResult.CLEARED },
        )
        assertEquals("Opening Settings must not walk the storage folders", 0, measures)

        onNodeWithText(label(Res.string.settings_storage_measure)).performClick()
        waitForIdle()
        onNodeWithText("42.0 MB").assertIsDisplayed()
        onNodeWithText("7.0 MB").assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(label(Res.string.settings_storage_free)).fetchSemanticsNodes().size)

        val clean = label(Res.string.settings_storage_clean)
        val cancel = hasText(label(Res.string.common_cancel)) and isFocusable()
        onNodeWithText(clean).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_storage_clean_body)).assertIsDisplayed()
        onNode(cancel).assertIsFocused()
        onNode(cancel).performClick()
        waitForIdle()
        assertEquals("Cancelling must not delete anything", 0, cleans)

        onNodeWithText(clean).performClick()
        waitForIdle()
        onNode(hasText(label(Res.string.common_clear)) and isFocusable()).performClick()
        waitForIdle()
        assertEquals(1, cleans)
        assertEquals(2, measures)
        onNodeWithText(label(Res.string.settings_storage_clean_done)).assertIsDisplayed()
        assertEquals(0, onAllNodesWithText("7.0 MB").fetchSemanticsNodes().size)
    }

    @Test
    fun closingTheCleanConfirmationReturnsFocusToItsButton() = runComposeUiTest {
        show(onQuickClean = { QuickCleanResult.CLEARED })
        val measure = onNode(hasText(label(Res.string.settings_storage_measure)) and isFocusable())
        val clean = onNode(hasText(label(Res.string.settings_storage_clean)) and isFocusable())
        for (choice in listOf(Res.string.common_cancel, Res.string.common_clear)) {
            // Focus rests elsewhere when the dialog opens, so only an explicit restore can reach the clean button.
            measure.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            measure.assertIsFocused()
            clean.performSemanticsAction(SemanticsActions.OnClick)
            waitForIdle()
            onNodeWithText(label(Res.string.settings_storage_clean_body)).assertIsDisplayed()
            onNode(hasText(label(choice)) and isFocusable()).performClick()
            waitForIdle()
            onNodeWithText(label(Res.string.settings_storage_clean_body)).assertDoesNotExist()
            clean.assertIsFocused()
        }
    }

    @Test
    fun refusedAndFailedActionsExplainWhatHappened() = runComposeUiTest {
        show(
            onMeasure = { error("disk") },
            onQuickClean = { QuickCleanResult.PLAYBACK_FILES_KEPT },
            onCompact = { VacuumEligibility.INSUFFICIENT_FREE_SPACE },
        )
        onNodeWithText(label(Res.string.settings_storage_measure)).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_storage_unavailable)).assertIsDisplayed()

        onNodeWithText(label(Res.string.settings_vacuum_action)).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_vacuum_space)).assertIsDisplayed()

        onNodeWithText(label(Res.string.settings_storage_clean)).performClick()
        waitForIdle()
        onNode(hasText(label(Res.string.common_clear)) and isFocusable()).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_storage_clean_kept)).assertIsDisplayed()
    }

    @Test
    fun lockedSettingsDisableEveryStorageAction() = runComposeUiTest {
        show(allowed = false)
        for (action in listOf(
            Res.string.settings_storage_measure,
            Res.string.settings_storage_clean,
            Res.string.settings_vacuum_action,
        )) {
            onNodeWithText(label(action)).assertIsNotEnabled()
        }
    }

    @Test
    fun tightAvailableRamPromptsBeforeCompacting() = runComposeUiTest {
        var compacts = 0
        show(
            onMeasure = {
                sizes(artwork = 0L).copy(
                    databaseBytes = 80L * mib,
                    freelistBytes = 40L * mib,
                    availableRamBytes = 100L * mib, // >= 72 MiB required, < 144 MiB tight threshold
                )
            },
            onCompact = { compacts++; VacuumEligibility.ELIGIBLE },
        )
        onNodeWithText(label(Res.string.settings_storage_measure)).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_vacuum_action)).performClick()
        waitForIdle()
        onNodeWithText(label(Res.string.settings_vacuum_memory_caution)).assertIsDisplayed()
        onNodeWithText(label(Res.string.settings_vacuum_memory)).assertDoesNotExist()
        onNode(hasText(label(Res.string.common_cancel)) and isFocusable()).performClick()
        waitForIdle()
        assertEquals(0, compacts)
    }
}
