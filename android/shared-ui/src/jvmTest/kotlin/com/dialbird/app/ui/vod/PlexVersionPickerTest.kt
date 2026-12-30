package com.dialbird.app.ui.vod

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import coil3.ImageLoader
import coil3.PlatformContext
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalPlatformArtworkHost
import com.dialbird.app.ui.PlatformArtworkHost
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class PlexVersionPickerTest {
    private val loader = ImageLoader.Builder(PlatformContext.INSTANCE).build()

    @After
    fun tearDownImageLoader() {
        loader.shutdown()
    }
    private val artwork = object : PlatformArtworkHost {
        override fun defaultImageLoader(): ImageLoader = loader
        override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader = loader
    }
    private val ultraHd = PlexMediaVersion(
        id = 1L, height = 2160, width = 3840, bitrateKbps = 60_000,
        parts = listOf(
            PlexMediaPart(
                id = 10L, key = "/library/parts/10/file.mkv",
                streams = listOf(
                    PlexMediaStream(id = 100L, streamType = 2, codec = "truehd", displayTitle = "English lossless"),
                    PlexMediaStream(id = 101L, streamType = 2, codec = "ac3", displayTitle = "Commentary"),
                ),
            ),
        ),
    )
    private val fullHd = PlexMediaVersion(
        id = 2L, height = 1080, width = 1920, bitrateKbps = 10_000,
        parts = listOf(
            PlexMediaPart(
                id = 20L, key = "/library/parts/20/file.mp4",
                streams = listOf(PlexMediaStream(id = 200L, streamType = 2, codec = "aac", displayTitle = "English stereo")),
            ),
        ),
    )
    private val ultraHdLabel = "4K · TrueHD · 60 Mbps"
    private val fullHdLabel = "1080p · AAC · 10 Mbps"
    // Read inside a test, once the harness has set the locale.
    private val title by lazy { runBlocking { getString(Res.string.plex_versions_title) } }
    private val play by lazy { runBlocking { getString(Res.string.common_play) } }

    private fun movie(vararg versions: PlexMediaVersion) = PlexMediaItem(
        ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "The Matrix", media = versions.toList(),
    )

    private fun ComposeUiTest.showDetail(
        store: DialbirdStore,
        item: PlexMediaItem,
        onSubtitles: (Long?, Boolean) -> Unit = { _, _ -> },
        onPlay: (PlexMediaItem, Long?) -> Unit = { _, _ -> },
    ) {
        store.uiStateAccess.update { it.copy(enabledModules = it.enabledModules.copy(plex = true)) }
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalPlatformArtworkHost provides artwork,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        PlexDetailDialog(
                            viewModel = store,
                            item = item,
                            state = MainUiState(
                                enabledModules = EnabledAppModules(plex = true),
                                plex = PlexUiState(isConfigured = true, serverMachineId = "srv-1"),
                            ),
                            imageLoader = loader,
                            retryGeneration = 0,
                            onLoadChildren = {},
                            onPlay = { target, _, _, _, _, audioId, subId, auto ->
                                onSubtitles(subId, auto)
                                onPlay(target, audioId)
                            },
                            onDownload = { _, _ -> },
                            onToggleSmartRule = { _, _ -> },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun subtitleChoiceMatchesPlaybackAndResetsOnVersionChange() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        val saved = runBlocking { getString(Res.string.plex_subtitles_use_saved) }
        val auto = runBlocking { getString(Res.string.common_auto) }
        val off = runBlocking { getString(Res.string.plex_subtitles_off) }
        val track = "English captions"
        val subtitles = PlexMediaStream(id = 301L, streamType = 3, codec = "srt", displayTitle = track)
        fun withTrack(version: PlexMediaVersion) = version.copy(
            parts = version.parts.map { it.copy(streams = listOf(subtitles)) },
        )
        runComposeUiTest {
            val plays = mutableListOf<Pair<Long?, Boolean>>()
            showDetail(store, movie(withTrack(ultraHd), withTrack(fullHd)), onSubtitles = { id, reset ->
                plays += id to reset
            })
            fun verifyPlay(choice: String, expectedId: Long?, reset: Boolean) {
                for (label in listOf(saved, auto, off, track)) {
                    if (label == choice) onNodeWithText(label).assertIsSelected()
                    else onNodeWithText(label).assertIsNotSelected()
                }
                onNodeWithText(play).performClick()
                waitForIdle()
                assertEquals(listOf(expectedId to reset), plays)
                plays.clear()
            }
            verifyPlay(saved, null, false)
            onNodeWithText(auto).performClick()
            verifyPlay(auto, null, true)
            onNodeWithText(off).performClick()
            verifyPlay(off, PLEX_SUBTITLES_OFF, false)
            onNodeWithText(track).performClick()
            verifyPlay(track, subtitles.id, false)
            onNodeWithText(auto).performClick()
            onNodeWithText(saved).performClick()
            verifyPlay(saved, null, false)
            onNodeWithText(auto).performClick()
            onNodeWithText("1080p · 10 Mbps").performClick()
            verifyPlay(saved, null, false)
        }
    }

    @Test
    fun versionBadgesSeparateDvdFromBlurayAndDeduplicateCodecAliases() {
        fun version(id: Long, vararg codecs: String) = PlexMediaVersion(
            id = id,
            parts = listOf(PlexMediaPart(
                id = id, key = "/library/parts/$id/file.mkv",
                streams = codecs.mapIndexed { index, codec ->
                    PlexMediaStream(id = id * 10 + index, streamType = 3, codec = codec)
                },
            )),
        )
        val choices = plexVersionChoices(movie(
            version(1L, "dvd_subtitle", "VobSub"),
            version(2L, "HDMV_PGS_SUBTITLE", "pgs"),
            version(3L, "vobsub", "PGS", "dvd_subtitle"),
            version(4L, "srt"),
        ))
        assertEquals(listOf("VobSub", "PGS", "VobSub · PGS", ""), choices.map { it.details })
    }

    @Test
    fun choosingAVersionShowsItsTracksAndPlaysIt() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        runComposeUiTest {
            val played = mutableListOf<Pair<Long?, Long?>>()
            showDetail(store, movie(ultraHd, fullHd)) { target, audioId -> played += target.primaryPart?.id to audioId }
            onNodeWithText(title).assertIsDisplayed()
            onNodeWithText(ultraHdLabel).assertIsSelected()
            onNodeWithText(fullHdLabel).assertIsNotSelected()

            onNodeWithText("Commentary").performClick()
            waitForIdle()
            onNodeWithText(fullHdLabel).performClick()
            waitForIdle()
            onNodeWithText(fullHdLabel).assertIsSelected()
            onNodeWithText(ultraHdLabel).assertIsNotSelected()
            onNodeWithText("English stereo").assertExists()
            onNodeWithText("Commentary").assertDoesNotExist()
            assertEquals(20L, store.plexController.selectedPartIdFor("42"))

            // The track picked in the first version does not exist in this one.
            onNodeWithText(play).performClick()
            waitForIdle()
            assertEquals(listOf<Pair<Long?, Long?>>(20L to null), played)
        }
    }

    @Test
    fun anEarlierChoiceIsShownWhenTheTitleOpensAgain() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        store.uiStateAccess.update { it.copy(enabledModules = it.enabledModules.copy(plex = true)) }
        assertTrue(store.plexController.selectPlaybackPart(movie(ultraHd, fullHd), 20L))
        runComposeUiTest {
            showDetail(store, movie(ultraHd, fullHd))
            onNodeWithText(fullHdLabel).assertIsSelected()
        }
    }

    @Test
    fun aSingleVersionShowsNoPicker() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        runComposeUiTest {
            val split = fullHd.copy(parts = fullHd.parts + PlexMediaPart(id = 21L, key = "/library/parts/21/file.mp4"))
            showDetail(store, movie(split))
            onNodeWithText(play).assertIsDisplayed()
            onNodeWithText(title).assertDoesNotExist()
        }
    }

    @Test
    fun aRefusedChoiceKeepsTheVersionAndSaysWhy() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        runComposeUiTest {
            showDetail(store, movie(ultraHd, fullHd))
            store.uiStateAccess.update { it.copy(plex = it.plex.copy(homeSessionLocked = true)) }
            onNodeWithText(fullHdLabel).performClick()
            waitForIdle()
            onNodeWithText(ultraHdLabel).assertIsSelected()
            onNodeWithText(runBlocking { getString(Res.string.parental_access_required) }).assertExists()
        }
    }

    @Test
    fun versionsWithTheSameFormatAreNumbered() {
        val choices = plexVersionChoices(movie(fullHd, fullHd.copy(id = 3L, parts = listOf(PlexMediaPart(30L, "/library/parts/30/file.mp4"))),
            ultraHd, PlexMediaVersion(id = 4L, parts = listOf(PlexMediaPart(40L, "/library/parts/40/file.mp4")))))
        assertEquals(listOf(20L, 30L, 10L, 40L), choices.map { it.partId })
        assertEquals(listOf(1, 2, 3, 4), choices.map { it.number })
        // The second copy lists no audio track, so its badges already differ from the first.
        assertEquals(listOf(false, false, false, true), choices.map { it.needsNumber })
        val twins = plexVersionChoices(movie(fullHd, fullHd.copy(id = 3L, parts = fullHd.parts.map { it.copy(id = 30L) })))
        assertEquals(listOf(true, true), twins.map { it.needsNumber })
        val low = plexVersionChoices(movie(fullHd, PlexMediaVersion(id = 5L, height = 480, width = 720, parts = listOf(PlexMediaPart(50L, "k")))))
        assertEquals("480p", low.last().details)
    }
}
