package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.ui.settings.SourceGroupFilterDialog
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PlaylistPickerDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun mount(saved: List<String>, load: suspend () -> List<SourceGroupSummary>): List<List<String>> {
        val source = PlaylistSourceEntity(
            "test", "Provider", SourceType.XTREAM.name, ClassificationMode.CURATED_PASSTHROUGH.name,
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(saved),
        )
        val writes = mutableListOf<List<String>>()
        compose.setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    ProvidePlatformBackHost {
                        SourceGroupFilterDialog(source, load, { writes.add(it.toList()) }, {})
                    }
                }
            }
        }
        return writes
    }

    @Test fun selectsOnlyRequestedGroupOnTv() {
        val writes = mount(emptyList()) { listOf(SourceGroupSummary("News", 1), SourceGroupSummary("Sports", 3)) }
        compose.onNodeWithText("Save & Sync").assertIsNotEnabled()
        compose.onNodeWithText("Sports (3)").performClick()
        compose.onNodeWithText("Save & Sync").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(listOf("Sports")), writes) }
    }

    @Test fun discoveryFailureRequiresExplicitImportAllBeforeClearing() {
        val writes = mount(listOf("Saved")) { error("offline") }
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Save & Sync").assertIsNotEnabled()
        compose.onNodeWithText("Import All").assertIsEnabled().performClick()
        compose.onNodeWithText("Save & Sync").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(emptyList<String>()), writes) }
    }
}
