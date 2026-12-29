package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SourceGroupTvFocusTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun searchDownVisitsBulkActionsBeforeAndAfterLazyRowsRecycle() =
        runDesktopComposeUiTest(width = 960, height = 540) {
            val source = PlaylistSourceEntity(
                id = "tv", name = "Test", sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            val bulk = hasText(label(Res.string.source_groups_import_all)) or
                hasText(label(Res.string.source_groups_select_visible)) or
                hasText(label(Res.string.source_groups_deselect_visible))
            val groups = listOf(SourceGroupSummary("Other", -1)) + List(12) { SourceGroupSummary("Feed $it", -1) }
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(locale = Locale.getDefault()) {
                        ProvidePlatformBackHost {
                            SourceGroupFilterDialog(
                                source = source,
                                onLoadGroups = { groups },
                                onSaveGroups = { error("No save requested") },
                                onDismiss = { error("Unexpected dismissal") },
                            )
                        }
                    }
                }
            }
            // In TV browse mode the field is read-only until the first Enter.
            val search = onNode(hasText(label(Res.string.source_groups_search_label)) and isFocusable())
            search.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            onNode(hasSetTextAction()).assertIsFocused().performTextInput("Feed")
            onNodeWithText("Other").assertDoesNotExist()
            search.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
            onNode(bulk and isFocused()).assertIsDisplayed().performKeyInput { pressKey(Key.DirectionDown) }
            for (index in 0..10) {
                onNodeWithText("Feed $index").assertIsFocused().assertIsDisplayed()
                    .performKeyInput { pressKey(Key.DirectionDown) }
            }
            onNodeWithText("Feed 11").assertIsFocused().assertIsDisplayed()
            onNodeWithText("Feed 0").assertDoesNotExist()
            for (index in 11 downTo 0) {
                onNodeWithText("Feed $index").assertIsFocused().assertIsDisplayed()
                    .performKeyInput { pressKey(Key.DirectionUp) }
            }
            onNode(bulk and isFocused()).assertIsDisplayed().performKeyInput { pressKey(Key.DirectionUp) }
            search.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
            onNode(bulk and isFocused()).assertIsDisplayed().performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("Feed 0").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Feed 0").assertIsSelected()
        }
}
