package com.dialbird.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.ui.browse.filterDirectoryChannels
import com.dialbird.app.ui.onboarding.SelectableChoiceTile
import com.dialbird.app.ui.player.PlayerEngineOptions
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdTopUtilityRow
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_confirm
import com.dialbird.shared.ui.generated.resources.plex_label
import com.dialbird.shared.ui.generated.resources.settings_picker_hour_label
import com.dialbird.shared.ui.generated.resources.settings_picker_increase_a11y
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * Remediation tests covering shared-ui shell, platform actuals, Coil cache, browse search,
 * TV focus/confirm keys, and accessible time picker (UI-SH-P1-01/05/06/08/10, P2-03/05/06/07/10, P3-03).
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoilApi::class)
class PlatformShellRemediationTest {

    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()

    @Test
    fun desktopShowsOnlyActiveEngineAndAndroidSwitchesEngines() = runComposeUiTest {
        var sdkInt by mutableIntStateOf(PlatformSystemInfo.sdkInt)
        val selections = mutableListOf<PlaybackEnginePreference>()
        val labels = runBlocking { PlaybackEnginePreference.entries.associateWith { getString(it.labelRes()) } }
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                PlayerEngineOptions("libmpv", PlaybackEnginePreference.AUTO, true, sdkInt) { selections += it }
            }
        }
        onNodeWithText("libmpv", substring = true).assertIsDisplayed()
        for (label in labels.values) onNodeWithText(label).assertDoesNotExist()
        assertTrue(selections.isEmpty())
        runOnIdle { sdkInt = 35 }
        for (label in labels.values) onNodeWithText(label).performClick()
        runOnIdle { assertEquals(PlaybackEnginePreference.entries, selections) }
    }

    @Test
    fun ignoreCacheHeadersStrategyRejectsNon2xxOnReadAndWrite() = runBlocking {
        val request = NetworkRequest(url = "https://example.invalid/logo.png")
        val options = Options(PlatformContext.INSTANCE)

        val ok200 = NetworkResponse(code = 200)
        val err404 = NetworkResponse(code = 404)
        val err500 = NetworkResponse(code = 500)

        assertEquals(ok200, IgnoreCacheHeadersStrategy.write(null, request, ok200, options).response)
        assertEquals(CacheStrategy.WriteResult.DISABLED, IgnoreCacheHeadersStrategy.write(null, request, err404, options))
        assertEquals(CacheStrategy.WriteResult.DISABLED, IgnoreCacheHeadersStrategy.write(null, request, err500, options))

        val readOk = IgnoreCacheHeadersStrategy.read(ok200, request, options)
        assertEquals(ok200, readOk.response)
        assertNull(readOk.request)

        val readErr = IgnoreCacheHeadersStrategy.read(err404, request, options)
        assertNull(readErr.response)
        assertEquals(request, readErr.request)
    }

    @Test
    fun jvmPlatformArtworkHostPurgesJellyfinDiskCacheOnOriginSwitchAndShutdown() {
        val tempRoot = Files.createTempDirectory("dialbird-artwork-test-").toFile()
        val host = JvmPlatformArtworkHost(cacheRootDir = tempRoot)
        try {
            val cacheDir = File(tempRoot, "jellyfin_image_cache_v2")
            assertTrue(cacheDir.mkdirs())
            val staleMarker = File(cacheDir, "stale-token-art.bin")
            staleMarker.writeText("cached-bytes")
            assertTrue(staleMarker.exists())

            val originA = "https://jellyfin-a.example.invalid".toHttpUrl()
            val loaderA = host.getOrCreateJellyfinImageLoader(originA)
            assertNotNull(loaderA)

            // Simulate cached artifact from origin A before switching to origin B.
            cacheDir.mkdirs()
            val markerA = File(cacheDir, "origin-a.bin").apply { writeText("a") }
            assertTrue(markerA.exists())

            val originB = "https://jellyfin-b.example.invalid".toHttpUrl()
            val loaderB = host.getOrCreateJellyfinImageLoader(originB)
            assertNotNull(loaderB)
            assertFalse("Switching Jellyfin origin must purge/move prior origin cache dir", markerA.exists())

            // Re-seed marker and verify shutdownJellyfinImageLoader purges it.
            cacheDir.mkdirs()
            val markerB = File(cacheDir, "origin-b.bin").apply { writeText("b") }
            assertTrue(markerB.exists())
            host.shutdownJellyfinImageLoader()
            assertFalse("shutdownJellyfinImageLoader must purge Jellyfin disk cache", markerB.exists())

            // Re-seed marker and verify host.shutdown() synchronously cleans Jellyfin cache before cancelling cleanupScope.
            cacheDir.mkdirs()
            val markerShutdown = File(cacheDir, "origin-shutdown.bin").apply { writeText("s") }
            assertTrue(markerShutdown.exists())
            host.shutdown()
            assertFalse("shutdown must synchronously remove Jellyfin disk cache before cancelling cleanupScope", markerShutdown.exists())
        } finally {
            host.shutdown()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun mimeTypesToAllowedExtensionsAndOwnerOnlyFileWrite() {
        assertEquals(setOf(".json"), mimeTypesToAllowedExtensions(arrayOf("application/json")))
        assertEquals(setOf(".m3u", ".m3u8"), mimeTypesToAllowedExtensions(arrayOf("audio/x-mpegurl")))
        assertNull(mimeTypesToAllowedExtensions(arrayOf("*/*")))
        assertNull(mimeTypesToAllowedExtensions(arrayOf("application/octet-stream")))
        assertNull(mimeTypesToAllowedExtensions(emptyArray()))

        val tempDir = Files.createTempDirectory("dialbird-owner-write-").toFile()
        try {
            val target = File(tempDir, "backup.json")
            writeOwnerOnlyTextFile(target, """{"ok":true}""")
            val path = target.toPath()
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path))
            } else {
                val view = requireNotNull(Files.getFileAttributeView(path, java.nio.file.attribute.AclFileAttributeView::class.java))
                val grants = view.acl.filter { it.type() == java.nio.file.attribute.AclEntryType.ALLOW }
                assertEquals(setOf(view.owner), grants.map { it.principal() }.toSet())
            }
            assertEquals("""{"ok":true}""", target.readText(Charsets.UTF_8))
            val failed = runCatching {
                writeOwnerOnlyTextFile(target, "replacement") { channel, bytes ->
                    channel.write(java.nio.ByteBuffer.wrap(bytes, 0, 3))
                    throw java.io.IOException("Synthetic full disk")
                }
            }
            assertTrue(failed.isFailure)
            assertEquals("""{"ok":true}""", target.readText())
            assertEquals(listOf(target), tempDir.listFiles()?.toList())
            // A complete export replaces the prior backup.
            writeOwnerOnlyTextFile(target, """{"v":2}""")
            assertEquals("""{"v":2}""", target.readText(Charsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun escapeRemainsUsableAfterDialogDismissWithoutManualKeyTrackerReset() = runComposeUiTest {
        var firstDialogOpen by mutableStateOf(true)
        var secondDialogOpen by mutableStateOf(false)
        var secondDismisses by mutableIntStateOf(0)

        setContent {
            ProvidePlatformBackHost {
                Box(Modifier.size(600.dp, 400.dp).dialbirdPlatformBackDispatch()) {
                    if (firstDialogOpen) {
                        AdaptiveDialog(onDismissRequest = { firstDialogOpen = false }) {
                            val btnFocus = remember { FocusRequester() }
                            Button(
                                onClick = {},
                                modifier = Modifier.testTag("first_btn").focusRequester(btnFocus).focusable(),
                            ) { Text("First") }
                            LaunchedEffect(Unit) { btnFocus.requestFocusSafely() }
                        }
                    }
                    if (secondDialogOpen) {
                        AdaptiveDialog(onDismissRequest = {
                            secondDismisses++
                            secondDialogOpen = false
                        }) {
                            val btnFocus = remember { FocusRequester() }
                            Button(
                                onClick = {},
                                modifier = Modifier.testTag("second_btn").focusRequester(btnFocus).focusable(),
                            ) { Text("Second") }
                            LaunchedEffect(Unit) { btnFocus.requestFocusSafely() }
                        }
                    }
                }
            }
        }
        waitForIdle()
        // Dismiss first dialog via Escape; intentionally do NOT call resetJvmKeyRepeatState() between dialogs.
        onNodeWithTag("first_btn").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(firstDialogOpen)

        secondDialogOpen = true
        waitForIdle()
        onNodeWithTag("second_btn").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse("Second Escape must not be dropped as a stale repeat (UI-SH-P1-01)", secondDialogOpen)
        assertEquals(1, secondDismisses)
    }

    @Test
    fun channelNumberInputIgnoresDigitsWhenDisabled() {
        val input = ChannelNumberInput(enabled = false)
        input.append('4', repeat = 0)
        assertEquals("", input.digits)
        assertFalse(input.active)
    }

    @Test
    fun filterDirectoryChannelsMatchesCustomTitlesAndGroups() {
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/live/1.ts",
            title = "Raw Provider 101",
            rawGroup = "Misc",
            bucket = "other",
            normBlob = "RAW PROVIDER 101 MISC",
        )
        val prefs = mapOf(
            "ch-1" to ChannelPrefEntity(
                channelId = "ch-1",
                customTitle = "Hometown Sports",
                customGroup = "Local Favorites",
            ),
        )
        val byCustomTitle = filterDirectoryChannels(
            baseChannels = listOf(ch),
            query = "hometown",
            ftsSearchChannelIds = null,
            favoriteIds = emptySet(),
            favoritesOnly = false,
            channelPrefs = prefs,
        )
        assertEquals(listOf("ch-1"), byCustomTitle.map { it.channelId })

        val byCustomGroup = filterDirectoryChannels(
            baseChannels = listOf(ch),
            query = "local favorites",
            ftsSearchChannelIds = null,
            favoriteIds = emptySet(),
            favoritesOnly = false,
            channelPrefs = prefs,
        )
        assertEquals(listOf("ch-1"), byCustomGroup.map { it.channelId })
    }

    @Test
    fun doubleRingCardDoesNotInterceptConfirmKeyWhenChildButtonHasFocus() = runComposeUiTest {
        var cardClicks = 0
        var childClicks = 0
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    val childFocus = remember { FocusRequester() }
                    DialbirdDoubleRingCard(onClick = { cardClicks++ }) {
                        Column {
                            Button(
                                onClick = { childClicks++ },
                                modifier = Modifier.testTag("child_action").focusRequester(childFocus),
                            ) { Text("Child Action") }
                        }
                    }
                    LaunchedEffect(Unit) { childFocus.requestFocusSafely() }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("child_action").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("Focused child button should handle Enter", 1, childClicks)
        assertEquals("Parent DialbirdDoubleRingCard must not intercept child Enter (UI-SH-P1-10)", 0, cardClicks)
    }

    @Test
    fun topUtilityRowUsesPlexLabelInPlexOnlyModeAndTimePickerSteppersWorkOnTv() = runComposeUiTest {
        val plexOnly = EnabledAppModules(
            iptvLive = false,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = true,
            jellyfin = false,
        )
        val plexLabel = runBlocking { getString(Res.string.plex_label) }
        val hourLabel = runBlocking { getString(Res.string.settings_picker_hour_label) }
        val incHourA11y = runBlocking { getString(Res.string.settings_picker_increase_a11y, hourLabel) }
        val confirmLabel = runBlocking { getString(Res.string.common_confirm) }
        var picked: Pair<Int, Int>? = null
        var showPicker by mutableStateOf(false)

        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Box(Modifier.size(width = 900.dp, height = 600.dp)) {
                            DialbirdTopUtilityRow(
                                state = MainUiState(
                                    activeSection = NavSection.VOD_LIBRARY,
                                    enabledModules = plexOnly,
                                    modulesConfigured = true,
                                ),
                                onRefresh = {},
                            )
                            if (showPicker) {
                                DialbirdTimePickerDialog(
                                    title = "Pick Time",
                                    initialHour = 14,
                                    initialMinute = 30,
                                    is24Hour = true,
                                    onDismiss = { showPicker = false },
                                    onTimeSelected = { h, m ->
                                        picked = h to m
                                        showPicker = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(plexLabel).assertIsDisplayed()

        showPicker = true
        waitForIdle()
        onNodeWithContentDescription(incHourA11y).performClick()
        onNodeWithText(confirmLabel).performClick()
        waitForIdle()
        assertEquals(15 to 30, picked)
    }

    @Test
    fun selectableChoiceTileTogglesOnceOnTvConfirmKey() = runComposeUiTest {
        var toggleCount by mutableIntStateOf(0)
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    val focus = remember { FocusRequester() }
                    Box(Modifier.size(400.dp, 120.dp)) {
                        SelectableChoiceTile(
                            title = "Live TV",
                            subtitle = "Channels",
                            selected = toggleCount % 2 == 1,
                            accentColor = Color.Yellow,
                            focusRequester = focus,
                            onClick = { toggleCount++ },
                        )
                    }
                    LaunchedEffect(Unit) { focus.requestFocusSafely() }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Live TV").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("Confirm key must toggle exactly once without double-firing (UI-SH-P1-06)", 1, toggleCount)
        onNodeWithText("Live TV").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("Second Enter must not be dropped as sticky held repeat in JvmKeyRepeatTracker", 2, toggleCount)
    }
}
