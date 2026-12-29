package com.dialbird.app.ui

import android.app.UiAutomation
import android.content.ContentValues
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercises ACTION_OPEN_DOCUMENT. Only test-owned, empty playlists are created or removed. */
@SdkSuppress(minSdkVersion = 29) // MediaStore.Downloads is available from Android 10.
class PlaylistDocumentPickerDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<PlaylistPickerTestActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver

    private fun createDownload(name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-mpegurl")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use { it.write("#EXTM3U\n") }
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, publish, null, null) == 1)
            return uri
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun tapPickerNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled) return false
        val automation = instrumentation.uiAutomation
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        // The drawer and list both publish labels while their rows are still sliding.
        // Refresh the matched node after the transition and verify its identity again.
        try {
            automation.waitForIdle(400, 2_000)
        } catch (_: java.util.concurrent.TimeoutException) {
            return false
        }
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled ||
            node.text?.toString() != text || node.contentDescription?.toString() != description ||
            automation.rootInActiveWindow?.windowId != node.windowId
        ) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return false
        // RecyclerView uses the pointer tool type to distinguish a touch open
        // from a mouse selection. Send a real finger gesture to the matched label.
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val point = MotionEvent.PointerCoords().apply {
            x = bounds.exactCenterX()
            y = bounds.exactCenterY()
            size = 1f
            pressure = 1f
        }
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            if (action == MotionEvent.ACTION_UP) {
                SystemClock.sleep(65)
                point.pressure = 0f
            }
            val event = MotionEvent.obtain(
                time, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(point),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                check(automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        return true
    }

    private fun chooseDocument(name: String) {
        compose.onNodeWithText("Open playlist file").performScrollTo().performTouchInput { click() }
        val automation = instrumentation.uiAutomation
        val start = SystemClock.elapsedRealtime()
        var openedDrawer = false
        var openedDownloads = false
        var switchedToList = false
        var pickerVisible = false
        var matched = false
        while (SystemClock.elapsedRealtime() - start < 15_000) {
            val root = automation.rootInActiveWindow
            if (root != null && root.packageName?.toString()?.endsWith(".documentsui") == true) {
                pickerVisible = true
                val hit = root.findAccessibilityNodeInfosByText(name).firstOrNull { node ->
                    val description = node.contentDescription?.toString().orEmpty()
                    node.isVisibleToUser && (node.text?.toString() == name ||
                        description == name || description.startsWith("$name,"))
                }
                if (hit != null) {
                    if (!matched) instrumentation.sendStatus(2, Bundle().apply {
                        val bounds = Rect().also { hit.getBoundsInScreen(it) }
                        putString("pickerTarget", "enabled=${hit.isEnabled} visible=${hit.isVisibleToUser} bounds=$bounds")
                    })
                    matched = true
                    if (tapPickerNode(hit)) {
                        val until = SystemClock.elapsedRealtime() + 2_000
                        while (SystemClock.elapsedRealtime() < until) {
                            if (automation.rootInActiveWindow?.packageName?.toString() == context.packageName) return
                            SystemClock.sleep(80)
                        }
                    }
                } else if (SystemClock.elapsedRealtime() - start > 1_500) {
                    val pkg = root.packageName?.toString().orEmpty()
                    val docPkgs = listOf(pkg, "com.google.android.documentsui", "com.android.documentsui")
                        .filter { it.isNotBlank() }
                        .distinct()
                    fun findByIds(vararg ids: String): List<AccessibilityNodeInfo> =
                        docPkgs.flatMap { p ->
                            ids.flatMap { id -> root.findAccessibilityNodeInfosByViewId("$p:id/$id") }
                        }

                    // Landscape Grid View can push .m3u filenames below the fold under tall audio thumbnails.
                    // Prefer DocumentsUI resource IDs before falling back to localized/English labels.
                    val listToggle = if (!switchedToList) {
                        findByIds("sub_menu_list", "option_menu_list").firstOrNull {
                            it.isVisibleToUser && it.isEnabled
                        } ?: root.findAccessibilityNodeInfosByText("List view").firstOrNull {
                            it.isVisibleToUser && it.contentDescription?.toString().equals("List view", ignoreCase = true)
                        }
                    } else null
                    val rootsContainer = findByIds("roots_list", "roots_drawer").firstOrNull { it.isVisibleToUser }
                    val folder = rootsContainer?.let { container ->
                        container.findAccessibilityNodeInfosByViewId("android:id/title").firstOrNull { node ->
                            val label = node.text?.toString().orEmpty()
                            node.isVisibleToUser && (
                                label.equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true) ||
                                    label.equals("Downloads", ignoreCase = true)
                                )
                        }
                    } ?: root.findAccessibilityNodeInfosByText("Downloads").firstOrNull { node ->
                        node.isVisibleToUser && node.text?.toString() == "Downloads" &&
                            generateSequence(node.parent) { it.parent }.take(10).any {
                                it.viewIdResourceName?.substringAfter(":id/") in setOf("roots_list", "roots_drawer")
                            }
                    }
                    if (listToggle != null) {
                        switchedToList = tapPickerNode(listToggle)
                    } else if (folder != null) {
                        openedDownloads = tapPickerNode(folder)
                    } else if (!openedDrawer && !openedDownloads) {
                        val toolbar = findByIds("toolbar").firstOrNull { it.isVisibleToUser }
                        val drawer = toolbar?.let { bar ->
                            (0 until bar.childCount).mapNotNull { bar.getChild(it) }.firstOrNull { child ->
                                child.isVisibleToUser && child.isEnabled && child.isClickable &&
                                    child.className?.toString()?.endsWith("ImageButton") == true
                            }
                        } ?: root.findAccessibilityNodeInfosByText("Show roots").firstOrNull {
                            it.isVisibleToUser && it.contentDescription?.toString() == "Show roots"
                        }
                        if (drawer != null) openedDrawer = tapPickerNode(drawer)
                    }
                }
            }
            SystemClock.sleep(100)
        }
        fail("Playlist missing from DocumentsUI (visible=$pickerVisible, list=$switchedToList, drawer=$openedDrawer, downloads=$openedDownloads, matched=$matched)")
    }

    @Suppress("DEPRECATION") // Display.rotation is available on API 29.
    @Test
    fun twoPickedPlaylistsShowProviderNamesAfterEachRotation() {
        val token = SystemClock.elapsedRealtime().toString(36)
        val names = listOf("DB-A-$token.m3u", "DB-B-$token.m3u")
        val created = mutableListOf<Uri>()
        val picked = ConcurrentHashMap<String, String>()
        val bridge = object : PlatformUiBridge {
            override fun playlistDocumentName(uriString: String): String? {
                val name = AndroidPlatformUiBridge.queryPlaylistDocumentName(context, uriString) ?: return null
                picked[name] = uriString
                return name
            }
        }
        val activity = compose.activity
        val display = activity.windowManager.defaultDisplay
        val originalRotation = display.rotation
        val autoRotate = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) != 0
        val automation = instrumentation.uiAutomation
        val secrets = InMemorySecretStore()
        var primaryFailure: Throwable? = null
        try {
            for (name in names) created += createDownload(name)
            compose.setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides bridge) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        SourceEditorDialog(
                            target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                            secretStore = secrets,
                            onDismiss = {},
                            onSave = { _, _, _, _ -> error("Picking a document must not save a source") },
                            onLoadDraftGroups = { _, _ -> emptyList() },
                            onCatchupOffsetSaved = { _, _ -> },
                        )
                    }
                }
            }
            for ((index, name) in names.withIndex()) {
                chooseDocument(name)
                compose.waitUntil(8_000) { picked.containsKey(name) }
                val reference = Uri.parse(picked.getValue(name))
                assertEquals("content", reference.scheme)
                assertNotEquals(name, reference.lastPathSegment)
                val displayed = compose.onNodeWithText(name, useUnmergedTree = true)
                displayed.performScrollTo().assertIsDisplayed()
                if (index > 0) compose.onNodeWithText(names.first(), useUnmergedTree = true).assertDoesNotExist()
                val previousOrientation = activity.resources.configuration.orientation
                val rotation = if (index == 0) (originalRotation + 1) % 4 else originalRotation
                assertTrue("Rotate the picker host", automation.setRotation(rotation))
                compose.waitUntil(8_000) {
                    display.rotation == rotation &&
                        activity.resources.configuration.orientation != previousOrientation
                }
                assertSame("Rotation should retain the source dialog", activity, compose.activity)
                displayed.performScrollTo().assertIsDisplayed()
                val config = activity.resources.configuration
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("pickerCheck", "selection=${index + 1} ${config.screenWidthDp}x${config.screenHeightDp}dp rotation=$rotation")
                })
            }
            assertEquals(2, picked.values.toSet().size)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                runCatching {
                    automation.setRotation(if (autoRotate) UiAutomation.ROTATION_UNFREEZE else originalRotation)
                }.exceptionOrNull()?.let { primaryFailure?.addSuppressed(it) }
            } finally {
                val deleted = created.map { uri -> runCatching { resolver.delete(uri, null, null) }.getOrDefault(0) }
                if (!deleted.all { it == 1 }) {
                    val cleanupError = AssertionError("Test downloads must be cleaned up (deleted=$deleted)")
                    val primary = primaryFailure
                    if (primary != null) {
                        primary.addSuppressed(cleanupError)
                    } else {
                        throw cleanupError
                    }
                }
            }
        }
    }
}
