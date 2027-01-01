package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.plex.PlexCollectionRoute
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalPlatformArtworkHost
import com.dialbird.app.ui.PlatformArtworkHost
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.rememberSaveableTvFocusRestoreScope
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class OnDemandAndPlexRemediationTest {

    private val keyboardInputModeManager = object : InputModeManager {
        override val inputMode: InputMode = InputMode.Keyboard
        override fun requestInputMode(inputMode: InputMode): Boolean = true
    }

    private fun editableTextMatcher(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)

    private val createdArtworkHosts = CopyOnWriteArrayList<RecordingArtworkHost>()

    @After
    fun clearKeys() {
        createdArtworkHosts.forEach { runCatching { it.shutdown() } }
        createdArtworkHosts.clear()
        resetJvmKeyRepeatState()
    }

    private inner class RecordingArtworkHost(
        private val failWithDecodeError: Boolean = false,
    ) : PlatformArtworkHost {
        val requests = CopyOnWriteArrayList<ImageRequest>()
        val evictedKeys = CopyOnWriteArrayList<String>()

        private val loader: ImageLoader = ImageLoader.Builder(PlatformContext.INSTANCE)
            .components {
                add(
                    object : Interceptor {
                        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                            requests += chain.request
                            val error = if (chain.request.data.toString().endsWith("network-failure.jpg")) {
                                java.io.IOException("Fixture transport failure")
                            } else if (failWithDecodeError) {
                                IllegalStateException("corrupt image")
                            } else {
                                RuntimeException("offline test stub")
                            }
                            return ErrorResult(image = null, request = chain.request, throwable = error)
                        }
                    },
                )
            }
            .build()

        init {
            createdArtworkHosts.add(this)
        }

        override fun defaultImageLoader(): ImageLoader = loader

        override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader = loader

        override fun evictJellyfinDiskCacheKeysAsync(keys: Collection<String>) {
            evictedKeys.addAll(keys)
        }

        fun shutdown() {
            loader.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withTestStore(block: (DialbirdStore) -> Unit) {
        val prevLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-vod-remed-test") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var mainSet = false
        var tempDir: File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            mainSet = true
            val createdDir = Files.createTempDirectory("dialbird-vod-remed-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("sync_on_launch", false)
                    putBoolean("bg_sync_enabled", false)
                }
            }
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = emptyList(),
                    scoresStale = false,
                    lastSuccessEpochSec = 0.0,
                )
            }
            val noOpEngine = object : PlaybackEngine {
                private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
                private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
                override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
                override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                    override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
                    override fun play() = Unit
                    override fun pause() = Unit
                    override fun seekTo(positionMs: Long) = Unit
                    override fun stop() = Unit
                    override fun setVolume(volume: Float) = Unit
                    override fun setPlaybackSpeed(speed: Float) = Unit
                    override fun setAudioDelayMs(delayMs: Long) = Unit
                    override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
                    override fun selectTrack(type: TrackType, trackId: String?) = Unit
                    override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
                    override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
                }
                override fun releaseSlot(slotId: Int) = Unit
                override fun supportsSoftwareVideoDecoder(): Boolean = false
                override fun recommendedMaxMultiViewSlots(): Int = 2
                override fun addListener(listener: PlaybackEngineListener) { listeners.addIfAbsent(listener) }
                override fun removeListener(listener: PlaybackEngineListener) { listeners.remove(listener) }
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = noOpEngine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore
            block(createdStore)
        } finally {
            runCatching { store?.onCleared() }
            runCatching {
                runBlocking {
                    withContext(NonCancellable) {
                        parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    }
                }
            }
            runCatching { db?.close() }
            if (mainSet) {
                runCatching { Dispatchers.resetMain() }
            }
            runCatching { mainExecutor.shutdownNow() }
            runCatching { tempDir?.deleteRecursively() }
            Locale.setDefault(prevLocale)
        }
    }

    private fun sampleDownload(
        id: String,
        status: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
        title: String = "Interstellar",
        totalBytes: Long = 2_684_354_560L,
        bytesDownloaded: Long = totalBytes,
    ) = VodDownloadEntity(
        downloadId = id,
        profileId = profileId,
        sourceId = "plex",
        itemKind = "plex_movie",
        itemId = "item-$id",
        title = title,
        subtitle = "2014",
        streamRef = "https://plex.example.com/file.mkv",
        localPath = "/tmp/$id.mkv",
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes,
        status = status,
    )

    @Test
    fun catchupChannelMapIgnoresByteProgressAndTracksIdentityChanges() = runComposeUiTest {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val row = com.dialbird.app.data.db.ChannelEntity("target", "src", "local", title = "Target")
        val channels = object : AbstractList<com.dialbird.app.data.db.ChannelEntity>() {
            override val size = 20_000
            override fun get(index: Int): com.dialbird.app.data.db.ChannelEntity {
                reads.incrementAndGet()
                return row
            }
        }
        val catchup = sampleDownload("catchup", VodDownloadEntity.STATUS_DOWNLOADING).copy(
            sourceId = "src",
            itemKind = com.dialbird.app.vod.VodDownloadManager.CATCHUP,
            itemId = """{"channelId":"missing"}""",
        )
        val other = sampleDownload("movie", VodDownloadEntity.STATUS_DOWNLOADING)
        var downloads by mutableStateOf(listOf(catchup, other))
        val resolved = java.util.concurrent.atomic.AtomicReference<Set<String>?>(null)
        setContent {
            val matches = rememberCatchupDownloadChannels(downloads, channels)
            androidx.compose.runtime.SideEffect { resolved.set(matches?.keys) }
        }
        waitUntil(timeoutMillis = 5_000L) { resolved.get() != null }
        assertTrue(resolved.get()!!.isEmpty())
        repeat(10) { n ->
            runOnIdle { downloads = listOf(catchup, other.copy(bytesDownloaded = n.toLong())) }
        }
        runOnIdle {
            assertEquals(20_000, reads.get())
            downloads = listOf(catchup.copy(itemId = """{"channelId":"target"}"""))
        }
        waitUntil(timeoutMillis = 5_000L) { resolved.get() == setOf("target") }
        assertEquals(20_001, reads.get())
    }

    @Test
    fun hiddenEpisodeNeverSelectsItsOwnStillBackdropOrTaglessOriginal() {
        val server = "https://jellyfin.example"
        val episode = JellyfinItem(
            id = "episode", name = "Finale", type = "Episode",
            primaryImageItemId = "episode", primaryImageTag = "still", episodeStillImageTag = "still",
            backdropImageItemId = "episode", backdropImageTag = "reveal",
        )
        for (wide in listOf(true, false)) {
            assertEquals(null, episode.artworkTarget(wide, hideSpoilers = true))
            assertEquals(null, episode.copy(primaryImageItemId = "", backdropImageItemId = "").artworkTarget(wide, true))
            val safe = requireNotNull(episode.copy(seriesId = "series").artworkTarget(wide, true))
            assertEquals("series", safe.itemId)
            assertTrue(safe.tag.isBlank())
            for (url in listOf(safe.url(server, 280), safe.url(server, 280, rawOriginal = true), safe.url(server, 280, forceJpg = true))) {
                assertTrue(url.contains("/Items/series/Images/Primary"))
                assertFalse(url.contains("still") || url.contains("reveal"))
            }
            assertEquals("episode", episode.copy(playbackPositionTicks = 10_000L).artworkTarget(wide, true)?.itemId)
            assertEquals("episode", episode.copy(played = true).artworkTarget(wide, true)?.itemId)
            assertEquals("episode", episode.artworkTarget(wide, false)?.itemId)
        }
        assertEquals("", jellyfinWatchlistPosterUrl(server, episode))
        assertEquals("series", episode.copy(backdropImageItemId = "series").artworkTarget(true, true)?.itemId)
    }

    @Test
    fun hiddenNextUpAndDetailMakeNoEpisodeRequestsUntilPlaybackStarts() = runComposeUiTest {
        val host = RecordingArtworkHost(failWithDecodeError = true)
        val server = "https://jellyfin.example"
        var episode by mutableStateOf(
            JellyfinItem(
                id = "ep", name = "Finale", type = "Episode", seriesId = "series",
                primaryImageItemId = "ep", primaryImageTag = "still", episodeStillImageTag = "still",
                backdropImageItemId = "ep", backdropImageTag = "spoiler",
            ),
        )
        setContent {
            CompositionLocalProvider(
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    val loader = host.getOrCreateJellyfinImageLoader(null)
                    JellyfinPosterCard(
                        item = episode, serverUrl = server, cacheAccountKey = "test", imageLoader = loader,
                        retryGeneration = 0, landscape = true, isNextUpShelf = true,
                        hideUnstartedEpisodeSpoilers = true, modifier = Modifier.size(224.dp, 200.dp), onClick = {},
                    )
                    ProvidePlatformBackHost {
                        JellyfinDetailDialog(
                            item = episode, serverUrl = server, cacheAccountKey = "test", imageLoader = loader,
                            seasons = emptyList(), selectedSeasonId = null, episodes = emptyList(), isLoading = false,
                            hideUnstartedEpisodeSpoilers = true, onSelectSeason = {},
                            onPlayItem = { _, _, _, _ -> }, onDismiss = {},
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { host.requests.any { "/Items/series/" in it.data.toString() } }
        waitForIdle()
        assertTrue(host.requests.none { "/Items/ep/" in it.data.toString() })
        runOnIdle { episode = episode.copy(playbackPositionTicks = 10_000L) }
        waitUntil(timeoutMillis = 5_000) { host.requests.any { "/Items/ep/" in it.data.toString() } }
    }

    @Test
    fun jellyfinStillStartsLoadingWhenTheScopedLoaderArrives() = runComposeUiTest {
        val host = RecordingArtworkHost()
        var loader by mutableStateOf<ImageLoader?>(null)
        val episode = JellyfinItem(
            id = "late", name = "Episode", type = "Episode", episodeStillImageTag = "still", played = true,
        )
        setContent {
            CompositionLocalProvider(
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        JellyfinDetailDialog(
                            item = JellyfinItem("series", "Series", "Series"),
                            serverUrl = "https://jellyfin.example", cacheAccountKey = "test", imageLoader = loader,
                            seasons = listOf(JellyfinItem("season", "Season 1", "Season")),
                            selectedSeasonId = "season", episodes = listOf(episode), isLoading = false,
                            hideUnstartedEpisodeSpoilers = true, onSelectSeason = {},
                            onPlayItem = { _, _, _, _ -> }, onDismiss = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        assertTrue(host.requests.isEmpty())
        runOnIdle { loader = host.getOrCreateJellyfinImageLoader(null) }
        waitUntil(timeoutMillis = 5_000) { host.requests.any { "/Items/late/" in it.data.toString() } }
    }

    @Test
    fun offlineArtworkResolvesPlexThumbAndSeparatesLibraryAccounts() {
        val state = MainUiState(
            plex = PlexUiState(activeBaseUrl = "https://plex.example", serverMachineId = "server", activeHomeUserUuid = "owner"),
            jellyfin = JellyfinUiState(serverUrl = "https://jf.example", username = "viewer"),
        )
        val download = sampleDownload("one", VodDownloadEntity.STATUS_COMPLETED)
            .copy(posterUrl = "/library/metadata/1/thumb/2", plexServerMachineId = "server", plexUserUuid = "owner")
        val (url, key) = downloadArtwork(download, state)
        assertTrue(url.startsWith("https://plex.example/photo/:/transcode?"))
        assertTrue(key?.startsWith("plex-art:v2:") == true)
        assertTrue(downloadArtwork(download.copy(plexUserUuid = "other"), state).first.isBlank())
        val jellyfin = download.copy(sourceId = "jellyfin", itemKind = "jellyfin_movie", posterUrl = "https://jf.example/Items/movie/Images/Primary?tag=v2")
        val jf = downloadArtwork(jellyfin, state)
        assertTrue(jf.first.contains("/Items/movie/Images/Primary?tag=v2"))
        assertTrue(jf.second?.startsWith("jf4:") == true)
        assertNotEquals(jf.second, downloadArtwork(jellyfin, state.copy(jellyfin = state.jellyfin.copy(username = "other"))).second)
    }

    @Test
    fun collectionRestoreWaitsForCollectionSeventyFiveOrAnExhaustedIndex() {
        val all = (1..120).map { PlexMediaItem(it.toString(), "/$it", type = "collection", title = "Collection $it") }
        assertEquals(null, plexCollectionRestorePosition(all.take(60), "75", true, 60, 0))
        assertEquals(74, plexCollectionRestorePosition(all, "75", true, 120, 60))
        val removed = all.filterNot { it.ratingKey == "75" }
        assertEquals(null, plexCollectionRestorePosition(removed, "75", true, 120, 60))
        assertEquals(0, plexCollectionRestorePosition(removed, "75", false, 120, 120))
        assertEquals(-1, plexCollectionRestorePosition(emptyList(), "75", false, 0, 0))
        assertEquals(0, plexCollectionRestorePosition(removed, "75", true, 120, 120))
    }

    @Test
    fun focusedTvGridMovieFitsBelowTheHeaderInAShortViewport() = runComposeUiTest {
        val host = RecordingArtworkHost()
        val movies = (1..4).map { PlexMediaItem(it.toString(), "/$it", type = "movie", title = "Feature Film $it") }
        var viewport by mutableStateOf(256.dp) // 512 px at the 320 dpi TV configuration
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalInputModeManager provides keyboardInputModeManager,
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                LocalDensity provides Density(1f),
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(width = 840.dp, height = viewport)) {
                        PlexItemsGrid(
                            items = movies,
                            plex = PlexUiState(),
                            imageLoader = host.defaultImageLoader(),
                            retryGeneration = 0,
                            focusRestore = rememberSaveableTvFocusRestoreScope(),
                            hasMore = false,
                            hideUnstartedEpisodeSpoilers = true,
                            onLoadMore = {},
                            onItemClick = {},
                        )
                    }
                }
            }
        }
        val movie = onNode(hasText("Feature Film 1") and isFocusable())
        movie.requestFocus()
        waitForIdle()
        val compact = movie.assertIsFocused().assertIsDisplayed().fetchSemanticsNode()
        assertTrue(compact.size.height * CinemaTokens.FOCUS_SCALE_ARTWORK <= viewport.value)
        assertTrue(compact.boundsInRoot.height >= compact.size.height - 1f)
        val compactWidth = compact.size.width
        viewport = 440.dp
        waitForIdle()
        val tall = movie.assertIsFocused().fetchSemanticsNode()
        assertTrue("Tall TV layouts should keep wide posters", tall.size.width > compactWidth)
    }

    @Test
    fun returningToAPagedPlexCollectionRestoresTheActualTileFocus() = runComposeUiTest {
        val host = RecordingArtworkHost()
        val all = (1..120).map { PlexMediaItem(it.toString(), "/$it", type = "collection", title = "Collection $it") }
        val index = PlexCollectionRoute.index("1")
        var offset by mutableStateOf(60)
        var restore by mutableStateOf<String?>("75")
        var requests = 0
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalInputModeManager provides keyboardInputModeManager,
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(width = 640.dp, height = 480.dp)) {
                        PlexItemsGrid(
                            items = all.take(offset),
                            plex = PlexUiState(selectedSectionKey = index, sectionNextOffset = offset),
                            imageLoader = host.defaultImageLoader(),
                            retryGeneration = 0,
                            focusRestore = rememberSaveableTvFocusRestoreScope(),
                            hasMore = offset < all.size,
                            hideUnstartedEpisodeSpoilers = true,
                            onLoadMore = {
                                requests++
                                offset = all.size
                            },
                            onItemClick = {},
                            restoreRatingKey = restore,
                            onRestored = { restore = null },
                        )
                    }
                }
            }
        }
        waitForIdle()
        assertEquals(1, requests)
        assertEquals(null, restore)
        onNode(hasText("Collection 75") and isFocusable()).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun narrowPostersSeparateTranslatedCountsAndRatings() = runComposeUiTest {
        val count = "12 épisodes non visionnés"
        var width by mutableStateOf(108.dp)
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f), LocalIsTvDevice provides false) {
                    VodPosterCardBase(
                        title = "Show", subtitle = "Drama", rating = "8.5", posterUrl = "", imageLoader = null,
                        progressFraction = 0f, isInWatchlist = true, badgeText = count,
                        modifier = Modifier.width(width), onClick = {},
                    )
                }
            }
        }
        for (size in listOf(108.dp, 132.dp)) {
            runOnIdle { width = size }
            val rating = onNodeWithText("★ 8.5", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val badge = onNodeWithText(count, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("rating=$rating and count=$badge", rating.bottom <= badge.top)
        }
    }

    @Test
    fun compactLibrarySearchRetainsInputWhileClearAppearsAtTwoHundredPercent() = runComposeUiTest {
        var text by mutableStateOf("")
        val field = FocusRequester()
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    Row(Modifier.width(300.dp)) {
                        LibrarySearchControls(
                            draft = text, query = "", onDraft = { text = it }, onSubmit = {},
                            fieldFocusRequester = field, up = { FocusRequester.Default }, down = { FocusRequester.Default },
                        )
                    }
                }
            }
        }
        val input = onNode(editableTextMatcher())
        input.requestFocus()
        input.performTextInput("a")
        input.assertIsFocused().performTextInput("bc")
        assertEquals("abc", text)
        assertTrue(input.fetchSemanticsNode().boundsInRoot.width >= 200f)
        onNodeWithText("Clear").assertIsDisplayed().performClick()
        input.assertIsFocused()
        assertEquals("", text)
    }

    // ==================== P0-03: Filtered FocusRequester Guards & Container Focus ====================

    @Test
    fun jellyfinHomePersonFilterYieldingZeroResultsDoesNotCrashOnDpadDown() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val movie = JellyfinItem(id = "jf-1", name = "Dune", type = "Movie", productionYear = 2021)
            val state = MainUiState(
                isTvDevice = true,
                personFilterQuery = "NonExistentPerson",
                tmdbMetadataByKey = emptyMap(),
                jellyfin = JellyfinUiState(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "https://jf.example.com",
                    username = "alex",
                    resumeItems = listOf(movie),
                ),
            )
            val noItemsText = runBlocking { getString(Res.string.vod_no_items_found) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                JellyfinLibraryBody(
                                    state = state,
                                    viewModel = store,
                                    defaultImageLoader = host.defaultImageLoader(),
                                    imageLoader = host.getOrCreateJellyfinImageLoader(null),
                                    retryGeneration = 0,
                                    onRetryArtwork = {},
                                    isPhoneCompact = false,
                                    focusRestore = rememberSaveableTvFocusRestoreScope(),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(noItemsText).assertIsDisplayed()
            val searchField = onNode(editableTextMatcher())
            searchField.requestFocus()
            waitForIdle()
            // Must NOT throw IllegalStateException (unattached bodyContentEntryRequester).
            searchField.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
    }

    @Test
    fun jellyfinBrowseGridPersonFilterYieldingZeroResultsDoesNotCrashOnDpadDown() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val movie = JellyfinItem(id = "jf-2", name = "Arrival", type = "Movie", productionYear = 2016)
            val state = MainUiState(
                isTvDevice = true,
                personFilterQuery = "NonExistentPerson",
                tmdbMetadataByKey = emptyMap(),
                jellyfin = JellyfinUiState(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "https://jf.example.com",
                    username = "alex",
                    selectedViewId = "view-movies",
                    browseItems = listOf(movie),
                ),
            )
            val noItemsText = runBlocking { getString(Res.string.vod_no_items_found) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                JellyfinLibraryBody(
                                    state = state,
                                    viewModel = store,
                                    defaultImageLoader = host.defaultImageLoader(),
                                    imageLoader = host.getOrCreateJellyfinImageLoader(null),
                                    retryGeneration = 0,
                                    onRetryArtwork = {},
                                    isPhoneCompact = false,
                                    focusRestore = rememberSaveableTvFocusRestoreScope(),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(noItemsText).assertIsDisplayed()
            val searchField = onNode(editableTextMatcher())
            searchField.requestFocus()
            waitForIdle()
            searchField.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
    }

    @Test
    fun jellyfinHomeDpadDownTargetsUnifiedContinueWatchingShelfFirst() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val ucwItem = UnifiedContinueWatchingItem(
                key = "ucw-1",
                source = ContinueWatchingSource.PLEX,
                title = "Top Shelf Movie",
                subtitle = "2024",
                positionMs = 60_000L,
                durationMs = 3_600_000L,
                updatedAtEpochMs = 1_000L,
                completionPercent = 20,
            )
            val jfMovie = JellyfinItem(id = "jf-3", name = "Lower Shelf Movie", type = "Movie", productionYear = 2023)
            val state = MainUiState(
                isTvDevice = true,
                unifiedContinueWatching = listOf(ucwItem),
                jellyfin = JellyfinUiState(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "https://jf.example.com",
                    username = "alex",
                    resumeItems = listOf(jfMovie),
                ),
            )

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                JellyfinLibraryBody(
                                    state = state,
                                    viewModel = store,
                                    defaultImageLoader = host.defaultImageLoader(),
                                    imageLoader = host.getOrCreateJellyfinImageLoader(null),
                                    retryGeneration = 0,
                                    onRetryArtwork = {},
                                    isPhoneCompact = false,
                                    focusRestore = rememberSaveableTvFocusRestoreScope(),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            val searchField = onNode(editableTextMatcher())
            searchField.requestFocus()
            waitForIdle()
            searchField.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            onNode(hasText("Top Shelf Movie") and isFocusable()).assertIsFocused()
        }
    }

    @Test
    fun iptvVodPersonFilterYieldingZeroResultsDoesNotCrashOnDpadDown() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val cat = VodCategory(id = "cat-1", name = "Sci-Fi", kind = VodKind.MOVIE)
            val movie = VodCatalogItem(
                id = "vod-1",
                sourceId = "src-1",
                kind = VodKind.MOVIE,
                title = "Blade Runner",
                categoryId = "cat-1",
                categoryName = "Sci-Fi",
                year = "1982",
            )
            val state = MainUiState(
                isTvDevice = true,
                iptvVodEnabled = true,
                personFilterQuery = "NonExistentDirector",
                tmdbMetadataByKey = emptyMap(),
                iptvVod = IptvVodUiState(
                    selectedSourceId = "src-1",
                    selectedKind = VodKind.MOVIE,
                    categories = listOf(cat),
                    selectedCategoryId = "cat-1",
                    items = listOf(movie),
                ),
            )
            val noItemsText = runBlocking { getString(Res.string.vod_no_items_found) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                IptvVodLibraryBody(
                                    state = state,
                                    viewModel = store,
                                    defaultImageLoader = host.defaultImageLoader(),
                                    isPhoneCompact = false,
                                    focusRestore = rememberSaveableTvFocusRestoreScope(),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(noItemsText).assertIsDisplayed()
            val searchField = onNode(editableTextMatcher())
            searchField.requestFocus()
            waitForIdle()
            searchField.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            val catChip = onNode(hasText("Sci-Fi") and isFocusable())
            catChip.assertIsFocused()
            // Pressing Down from category chip with 0 visible filtered grid items must NOT crash.
            catChip.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
    }

    @Test
    fun plexLibraryBodyContainerEntryFocusRequesterSurvivesRecyclingHomePill() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val entryFocus = FocusRequester()
            val sections = (1..20).map { idx ->
                PlexLibrarySection(key = "sec-$idx", title = "Library Section $idx", type = "movie")
            }
            val state = MainUiState(
                isTvDevice = true,
                plex = PlexUiState(
                    isConfigured = true,
                    serverName = "Living Room Plex",
                    serverMachineId = "machine-1",
                    activeBaseUrl = "https://plex.example.com",
                    homeUsersHydrated = true,
                    sections = sections,
                ),
            )
            val homeLabel = runBlocking { getString(Res.string.plex_tab_home) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 480.dp, height = 640.dp)) {
                                PlexLibraryBody(
                                    state = state,
                                    viewModel = store,
                                    imageLoader = host.defaultImageLoader(),
                                    retryGeneration = 0,
                                    isPhoneCompact = false,
                                    focusRestore = rememberSaveableTvFocusRestoreScope(),
                                    entryFocusRequester = entryFocus,
                                    upFocusRequester = null,
                                    navigationFocusRequester = null,
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(homeLabel).assertIsDisplayed()
            // Scroll the section LazyRow far right so plex_sec_home is recycled out of composition.
            onAllNodes(hasScrollAction())[0].performScrollToNode(hasText("Library Section 20"))
            waitForIdle()
            onNodeWithText(homeLabel).assertDoesNotExist()
            // Container-attached entryFocusRequester remains initialized and focusable without crashing.
            val focused = runOnIdle { entryFocus.requestFocus() }
            assertTrue(focused)
            waitForIdle()
        }
    }

    // ==================== UI-PB-P1-10: VodDownloadsBody Fail-Closed ====================

    @Test
    fun vodDownloadsBodyFailsClosedWhenStateIsNullOrMutationRestricted() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val completed = sampleDownload("dl-1", VodDownloadEntity.STATUS_COMPLETED)
            val paused = sampleDownload("dl-2", VodDownloadEntity.STATUS_PAUSED, title = "Dune Part Two")
            val downloading = sampleDownload("dl-3", VodDownloadEntity.STATUS_DOWNLOADING, title = "Oppenheimer")

            // Pure policy helpers fail closed when state == null or mutation restricted.
            assertFalse(canMutateOfflineDownload(paused, null))
            assertFalse(canDeleteOrPauseOfflineDownload(completed, null))
            val lockedState = MainUiState(
                parent = ParentRules(enabled = true, unlocked = false),
                plex = PlexUiState(isConfigured = true),
            )
            assertTrue(lockedState.isMutationRestricted)
            assertFalse(canMutateOfflineDownload(paused, lockedState))
            assertFalse(canDeleteOrPauseOfflineDownload(completed, lockedState))
            val adultState = MainUiState(
                parent = ParentRules(enabled = false),
                plex = PlexUiState(isConfigured = true),
            )
            assertTrue(canMutateOfflineDownload(paused, adultState))
            assertTrue(canDeleteOrPauseOfflineDownload(completed, adultState))

            val playOfflineLabel = runBlocking { getString(Res.string.vod_download_play_offline) }
            val deleteLabel = runBlocking { getString(Res.string.common_delete) }
            val pauseLabel = runBlocking { getString(Res.string.vod_download_pause) }
            val resumeLabel = runBlocking { getString(Res.string.vod_download_resume) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 800.dp, height = 720.dp)) {
                            VodDownloadsBody(
                                downloads = listOf(completed, paused, downloading),
                                imageLoader = host.defaultImageLoader(),
                                state = null,
                                onPause = {},
                                onResume = {},
                                onPlayOffline = {},
                                onDelete = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(playOfflineLabel).assertIsDisplayed()
            onNodeWithText(deleteLabel).assertDoesNotExist()
            onNodeWithText(pauseLabel).assertDoesNotExist()
            onNodeWithText(resumeLabel).assertDoesNotExist()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // ==================== UI-PB-P1-12: PlexFindSubtitles & PlexDetailDialog Cache Scope ====================

    @Test
    fun plexFindSubtitlesUsesActiveLocaleBlocksDismissWhileBusyFocusesConfirmAndPreservesOffersOnError() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            // Host JVM default is ENGLISH, while active Dialbird theme locale is FRENCH -> expects "fra".
            Locale.setDefault(Locale.ENGLISH)
            val searchLabel = runBlocking { getString(Res.string.common_search) }
            val closeLabel = runBlocking { getString(Res.string.common_close) }
            val cancelLabel = runBlocking { getString(Res.string.common_cancel) }
            val confirmLabel = runBlocking { getString(Res.string.common_confirm) }
            val unavailableLabel = runBlocking { getString(Res.string.plex_sub_unavailable) }

            val searchedLanguages = mutableListOf<String>()
            val searchGate = CompletableDeferred<List<PlexSubtitleOption<String>>>()
            val attachGate = CompletableDeferred<Pair<PlexMediaItem, Long>>()
            var dismissCount = 0

            val opt1 = PlexSubtitleOption(
                payload = "sub-alpha",
                stableKey = "k-alpha",
                provider = "OpenSubtitles",
                title = "Sub Alpha",
                language = "fra",
                codec = "srt",
                forced = false,
                hearingImpaired = false,
            )
            val opt2 = PlexSubtitleOption(
                payload = "sub-beta",
                stableKey = "k-beta",
                provider = "OpenSubtitles",
                title = "Sub Beta",
                language = "fra",
                codec = "srt",
                forced = false,
                hearingImpaired = false,
            )

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.FRENCH) {
                        ProvidePlatformBackHost {
                            PlexSubtitleDialogCore(
                                title = "Find subtitles",
                                onSearch = { lang, _, _ ->
                                    searchedLanguages += lang
                                    searchGate.await()
                                },
                                onAttach = { attachGate.await() },
                                onAdded = { _, _ -> },
                                onDismiss = { dismissCount++ },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Search uses active Dialbird locale ("fra") rather than Locale.getDefault() ("eng").
            onNodeWithText(searchLabel).performClick()
            waitForIdle()
            assertEquals(listOf("fra"), searchedLanguages)
            // While busy, dismiss is blocked: Close and Cancel are disabled.
            onNodeWithText(closeLabel).assertIsNotEnabled()
            onNodeWithText(cancelLabel).assertIsNotEnabled()
            onNodeWithText(cancelLabel).performClick()
            waitForIdle()
            assertEquals(0, dismissCount)

            searchGate.complete(listOf(opt1, opt2))
            waitForIdle()
            onNodeWithText("Sub Alpha", substring = true).assertIsDisplayed()
            onNodeWithText("Sub Beta", substring = true).assertIsDisplayed()

            // Entering confirmation view moves TV focus to Confirm button.
            onNodeWithText("Sub Alpha", substring = true).performClick()
            waitForIdle()
            onNodeWithText(confirmLabel).assertIsFocused()

            // Confirm starts in-flight mutation; busy blocks dismiss; failure preserves both offers.
            onNodeWithText(confirmLabel).performClick()
            waitForIdle()
            onNodeWithText(closeLabel).assertIsNotEnabled()
            onNodeWithText(cancelLabel).assertIsNotEnabled()
            attachGate.completeExceptionally(IllegalStateException("Plex server timeout"))
            waitForIdle()

            onNodeWithText(unavailableLabel).assertIsDisplayed()
            onNodeWithText("Sub Alpha", substring = true).assertIsDisplayed()
            onNodeWithText("Sub Beta", substring = true).assertIsDisplayed()
            assertEquals(0, dismissCount)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun plexFindSubtitlesStableKeysDeduplicateWithoutIndexSuffix() {
        val items = listOf("a|srt", "b|srt", "a|srt")
        val keyed = assignStableSubtitleKeys(items) { it }
        assertEquals(listOf("a|srt", "b|srt", "a|srt#2"), keyed.map { it.first })
        // Reordering unique items preserves each item's exact domain key.
        val reordered = assignStableSubtitleKeys(listOf("b|srt", "a|srt")) { it }.toMap()
        assertEquals("b|srt", reordered.keys.first())
        assertTrue("a|srt" in reordered.keys)
    }

    @Test
    fun plexDetailDialogScopesArtworkCacheKeyByProfileAndPreservesR3AutoSubtitlesDefault() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val movie = PlexMediaItem(
                ratingKey = "42",
                key = "/library/metadata/42",
                type = "movie",
                title = "The Matrix",
                thumb = "/library/metadata/42/thumb/1",
                media = listOf(
                    PlexMediaVersion(
                        id = 1L,
                        parts = listOf(
                            PlexMediaPart(
                                id = 10L,
                                key = "/library/parts/10/file.mkv",
                                streams = listOf(
                                    PlexMediaStream(id = 100L, streamType = 3, codec = "srt", language = "English", languageCode = "eng"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val adultPlex = PlexUiState(
                isConfigured = true,
                serverName = "Home Plex",
                serverMachineId = "srv-1",
                activeBaseUrl = "https://plex.example.com",
                activeHomeUserUuid = "owner-uuid",
                artworkScope = "acct-scope",
                artworkProfileId = "profile-adult",
            )
            val kidsPlex = adultPlex.copy(artworkProfileId = "profile-kids", activeHomeUserUuid = "kids-uuid")
            val expectedKey = plexDetailArtworkCacheKey(adultPlex, movie)
            assertTrue(expectedKey.startsWith("plex-art:v2:"))
            assertNotEquals(expectedKey, plexDetailArtworkCacheKey(kidsPlex, movie))
            assertNotEquals(expectedKey, plexDetailArtworkCacheKey(adultPlex.copy(artworkProfileId = "profile-kids"), movie))
            assertNotEquals(expectedKey, plexDetailArtworkCacheKey(adultPlex.copy(activeHomeUserUuid = "kids-uuid"), movie))

            val playCalls = mutableListOf<Pair<Long?, Boolean>>()
            val playLabel = runBlocking { getString(Res.string.common_play) }
            val autoLabel = runBlocking { getString(Res.string.common_auto) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            PlexDetailDialog(
                                viewModel = store,
                                item = movie,
                                state = MainUiState(plex = adultPlex),
                                imageLoader = host.defaultImageLoader(),
                                retryGeneration = 0,
                                onLoadChildren = {},
                                onPlay = { _, _, _, _, _, _, subId, autoSubs ->
                                    playCalls += (subId to autoSubs)
                                },
                                onDownload = { _, _ -> },
                                onToggleSmartRule = { _, _ -> },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                host.requests.any { it.data.toString().contains("plex.example.com") }
            }
            waitForIdle()
            // Artwork request uses profile/home-user-scoped PlexOwnership cacheKey (never null).
            val detailReq = host.requests.firstOrNull { it.data.toString().contains("plex.example.com") }
            assertNotNull(detailReq)
            assertEquals(expectedKey, detailReq!!.memoryCacheKey)
            assertEquals(expectedKey, detailReq.diskCacheKey)

            // R-3 invariant: default Play preserves saved preference (automaticSubtitles = false, selectedSubId = null);
            // explicitly clicking "Auto" flips automaticSubtitles = true to reset saved preference.
            onNodeWithText(playLabel).performClick()
            waitForIdle()
            assertEquals(listOf<Pair<Long?, Boolean>>(null to false), playCalls)

            val autoNodes = onAllNodesWithText(autoLabel)
            val autoCount = autoNodes.fetchSemanticsNodes().size
            // L06: PlexPlaybackMode.AUTO lives inside collapsible Playback Options, so only the subtitle selector pill is visible by default.
            assertEquals(1, autoCount)
            autoNodes[0].performClick()
            waitForIdle()
            onNodeWithText(playLabel).performClick()
            waitForIdle()
            assertEquals(listOf<Pair<Long?, Boolean>>(null to false, null to true), playCalls)
        }
    }

    // ==================== UI-PB-P2-2: SHA-256 Profile-Scoped Key, Hoisted RETRY_EXTRA_KEY, Jellyfin-Only Eviction ====================

    @Test
    fun jellyfinCacheAccountKeyUsesSha256AndScopesByProfileId() {
        val keyA = buildJellyfinCacheAccountKey("profile-a", "https://jf.example.com", "alice")
        val keyB = buildJellyfinCacheAccountKey("profile-b", "https://jf.example.com", "alice")
        assertEquals(64, keyA.length)
        assertTrue(keyA.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(keyA, keyB)
        // Length-prefixed payload prevents delimiter ambiguity.
        assertNotEquals(
            buildJellyfinCacheAccountKey("p", "a:b", "c"),
            buildJellyfinCacheAccountKey("p", "a", "b:c"),
        )
    }

    @Test
    fun vodPosterArtworkEvictsJellyfinCacheOnlyForJellyfinDecodeFailuresAndUsesSharedRetryExtraKey() = runComposeUiTest {
        val host = RecordingArtworkHost(failWithDecodeError = true)
        val plexKey = "plex-art:v2:plex-hash"
        val jfKey = "jf4:deadbeef:item1:Primary:280"
        val networkFailureKey = "jf4:deadbeef:item2:Primary:280"
        val terminalErrors = AtomicInteger(0)

        setContent {
            CompositionLocalProvider(
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Row(Modifier.size(width = 240.dp, height = 160.dp)) {
                        VodPosterArtwork(
                            title = "Plex Movie",
                            posterUrl = "https://plex.example.com/poster.jpg",
                            imageLoader = host.defaultImageLoader(),
                            decodeWidthPx = 240,
                            decodeHeightPx = 360,
                            cacheKey = plexKey,
                            retryGeneration = 3,
                            itemKey = "plex-1",
                            onTerminalLoadResult = { _, success, _, _ ->
                                if (!success) terminalErrors.incrementAndGet()
                            },
                            isJellyfinArtwork = false,
                            modifier = Modifier.size(width = 100.dp, height = 150.dp),
                        )
                        VodPosterArtwork(
                            title = "Jellyfin Movie",
                            posterUrl = "https://jf.example.com/poster.jpg",
                            imageLoader = host.getOrCreateJellyfinImageLoader(null),
                            decodeWidthPx = 280,
                            decodeHeightPx = 420,
                            cacheKey = jfKey,
                            retryGeneration = 3,
                            itemKey = "jf-1",
                            onTerminalLoadResult = { _, success, _, _ ->
                                if (!success) terminalErrors.incrementAndGet()
                            },
                            isJellyfinArtwork = true,
                            modifier = Modifier.size(width = 100.dp, height = 150.dp),
                        )
                        VodPosterArtwork(
                            title = "Jellyfin Movie",
                            posterUrl = "https://jf.example.com/network-failure.jpg",
                            imageLoader = host.getOrCreateJellyfinImageLoader(null),
                            decodeWidthPx = 280,
                            decodeHeightPx = 420,
                            cacheKey = networkFailureKey,
                            retryGeneration = 3,
                            itemKey = "jf-2",
                            onTerminalLoadResult = { _, success, _, _ ->
                                if (!success) terminalErrors.incrementAndGet()
                            },
                            isJellyfinArtwork = true,
                            modifier = Modifier.size(width = 100.dp, height = 150.dp),
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) {
            host.requests.size >= 3 && terminalErrors.get() >= 3
        }
        waitForIdle()
        assertTrue(host.requests.all { it.extras[RETRY_EXTRA_KEY] == 3 })
        assertTrue(jfKey in host.evictedKeys)
        assertFalse(plexKey in host.evictedKeys)
        assertFalse(networkFailureKey in host.evictedKeys)
    }

    // ==================== UI-PB-P2-6: Delete Confirmation & Episode Start Over ====================

    @Test
    fun vodDownloadsBodyRequiresConfirmationDialogBeforeDeletingDownload() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val dl = sampleDownload("dl-confirm", VodDownloadEntity.STATUS_COMPLETED, title = "Interstellar")
            val deletedIds = mutableListOf<String>()
            val deleteLabel = runBlocking { getString(Res.string.common_delete) }
            val cancelLabel = runBlocking { getString(Res.string.common_cancel) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 800.dp, height = 600.dp)) {
                                VodDownloadsBody(
                                    downloads = listOf(dl),
                                    imageLoader = host.defaultImageLoader(),
                                    state = MainUiState(parent = ParentRules(enabled = false)),
                                    onPause = {},
                                    onResume = {},
                                    onPlayOffline = {},
                                    onDelete = { deletedIds += it },
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // First click opens confirmation dialog and does NOT delete immediately.
            onNodeWithText(deleteLabel).performClick()
            waitForIdle()
            assertTrue(deletedIds.isEmpty())
            onNode(hasText("2.50 GB", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()

            // Canceling dismisses dialog without deleting.
            onNode(hasText(cancelLabel) and hasAnyAncestor(isDialog())).performClick()
            waitForIdle()
            assertTrue(deletedIds.isEmpty())

            // Re-opening and confirming deletes the download.
            onNodeWithText(deleteLabel).performClick()
            waitForIdle()
            onNode(hasText(deleteLabel) and hasAnyAncestor(isDialog())).performClick()
            waitForIdle()
            assertEquals(listOf("dl-confirm"), deletedIds)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun asyncSeasonsBelowLongOverviewFocusTheSelectedOffscreenChip() = runComposeUiTest {
        val host = RecordingArtworkHost()
        val item = JellyfinItem(
            id = "long-series",
            name = "Long series",
            type = "Series",
            overview = "A long, detailed overview of this series. ".repeat(100),
        )
        val seasons = (1..18).map { JellyfinItem(id = "season-$it", name = "Season $it", type = "Season") }
        var loading by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalInputModeManager provides keyboardInputModeManager,
                LocalPlatformArtworkHost provides host,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        JellyfinDetailDialog(
                            item = item,
                            serverUrl = "https://jf.example.com",
                            cacheAccountKey = "acct",
                            imageLoader = null,
                            seasons = if (loading) emptyList() else seasons,
                            selectedSeasonId = if (loading) null else "season-17",
                            episodes = emptyList(),
                            isLoading = loading,
                            canToggleWatched = true,
                            onToggleWatched = { _, _ -> true },
                            onSelectSeason = {},
                            onPlayItem = { _, _, _, _ -> },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNode(hasText("Season 17") and isSelectable()).assertDoesNotExist()
        loading = false
        waitForIdle()
        onNode(hasText("Season 17") and isSelectable()).assertIsDisplayed().assertIsSelected().assertIsFocused()
    }

    @Test
    fun jellyfinEpisodeCardExposesStartOverAlongsideResume() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val startOverLabel = runBlocking { getString(Res.string.player_start_over) }
            val resumeLabel = runBlocking { getString(Res.string.vod_resume) }

            val jfSeries = JellyfinItem(id = "ser-1", name = "Severance", type = "Series")
            val jfSeason = JellyfinItem(id = "sea-1", name = "Season 1", type = "Season")
            val jfEpisode = JellyfinItem(
                id = "ep-1",
                name = "Good News About Hell",
                type = "Episode",
                seasonNumber = 1,
                episodeNumber = 1,
                runTimeTicks = 3_600_000L * 10_000L,
                playbackPositionTicks = 600_000L * 10_000L,
            )
            val jfStartOverCalls = mutableListOf<Boolean>()

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            JellyfinDetailDialog(
                                item = jfSeries,
                                serverUrl = "https://jf.example.com",
                                cacheAccountKey = "acct",
                                imageLoader = host.getOrCreateJellyfinImageLoader(null),
                                seasons = listOf(jfSeason),
                                selectedSeasonId = "sea-1",
                                episodes = listOf(jfEpisode),
                                isLoading = false,
                                onSelectSeason = {},
                                onPlayItem = { _, _, _, startOver -> jfStartOverCalls += startOver },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            assertTrue(onAllNodesWithText(resumeLabel).fetchSemanticsNodes().isNotEmpty())
            onNodeWithText(startOverLabel).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf(true), jfStartOverCalls)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun iptvVodEpisodeCardExposesStartOverAlongsideResume() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val startOverLabel = runBlocking { getString(Res.string.player_start_over) }
            val resumeLabel = runBlocking { getString(Res.string.vod_resume) }

            val vodSeriesItem = VodCatalogItem(
                id = "vod-ser-1",
                sourceId = "src-1",
                kind = VodKind.SERIES,
                title = "Andor",
                categoryId = "cat-1",
                categoryName = "Drama",
            )
            val vodEp = VodEpisodeItem(
                id = "vod-ep-1",
                seasonNumber = 1,
                episodeNumber = 1,
                title = "Kassa",
                durationSec = 2400,
            )
            val vodDetail = VodDetailInfo(
                item = vodSeriesItem,
                seasons = mapOf(1 to listOf(vodEp)),
            )
            val vodProgress = mapOf(
                PlaybackProgressEntity.buildKey("iptv_vod", "vod-ep-1") to PlaybackProgressEntity(
                    itemKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod-ep-1"),
                    itemType = "iptv_vod",
                    itemId = "vod-ep-1",
                    title = "Kassa",
                    positionMs = 120_000L,
                    durationMs = 2_400_000L,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            val vodStartOverCalls = mutableListOf<Boolean>()

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            IptvVodDetailDialog(
                                detail = vodDetail,
                                imageLoader = host.defaultImageLoader(),
                                isLoading = false,
                                progressByKey = vodProgress,
                                onPlayMovie = {},
                                onPlayEpisode = { _, _, _, startOver -> vodStartOverCalls += startOver },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            assertTrue(onAllNodesWithText(resumeLabel).fetchSemanticsNodes().isNotEmpty())
            onNodeWithText(startOverLabel).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf(true), vodStartOverCalls)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    private fun seasonsFixture(): VodDetailInfo = VodDetailInfo(
        item = VodCatalogItem(
            id = "vod-ser-4",
            sourceId = "src-1",
            kind = VodKind.SERIES,
            title = "Dark Harbor",
            categoryId = "cat-1",
            categoryName = "Drama",
        ),
        seasons = (1..4).associateWith { season ->
            listOf(
                VodEpisodeItem(
                    id = "ep-s$season",
                    seasonNumber = season,
                    episodeNumber = 1,
                    title = "Opening $season",
                    durationSec = 2400,
                ),
            )
        },
    )

    private fun episodeProgress(itemId: String, updatedAtEpochMs: Long): Pair<String, PlaybackProgressEntity> {
        val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
        return key to PlaybackProgressEntity(
            itemKey = key,
            itemType = "iptv_vod",
            itemId = itemId,
            title = itemId,
            positionMs = 120_000L,
            durationMs = 2_400_000L,
            updatedAtEpochMs = updatedAtEpochMs,
        )
    }

    private fun assertInitialSeason(expectedSeason: Int, progress: Map<String, PlaybackProgressEntity>) = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val detail = seasonsFixture()
            var progressByKey by mutableStateOf(progress)
            val otherSeason = if (expectedSeason == 1) 2 else 1
            val expectedLabel = runBlocking { getString(Res.string.vod_season_label, expectedSeason) }
            val otherLabel = runBlocking { getString(Res.string.vod_season_label, otherSeason) }
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            IptvVodDetailDialog(
                                detail = detail,
                                imageLoader = host.defaultImageLoader(),
                                isLoading = false,
                                progressByKey = progressByKey,
                                onPlayMovie = {},
                                onPlayEpisode = { _, _, _, _ -> },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            mainClock.advanceTimeBy(300L)
            waitForIdle()
            onNode(hasText(expectedLabel) and isSelectable()).assertIsSelected().assertIsFocused()

            // Playback progress that arrives later must not undo the viewer's own choice.
            onNode(hasText(otherLabel) and isSelectable()).performClick()
            waitForIdle()
            progressByKey = progress + episodeProgress("ep-s3", updatedAtEpochMs = 99_000L)
            waitForIdle()
            onNode(hasText(otherLabel) and isSelectable()).assertIsSelected()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun iptvSeriesDetailOpensAtTheMostRecentlyWatchedSeason() = assertInitialSeason(
        expectedSeason = 4,
        progress = mapOf(episodeProgress("ep-s2", 1_000L), episodeProgress("ep-s4", 5_000L)),
    )

    @Test
    fun iptvSeriesDetailOpensAtTheFirstSeasonWithoutProgress() =
        assertInitialSeason(expectedSeason = 1, progress = emptyMap())

    @Test
    fun jellyfinPosterWithoutAYearShowsALocalizedKind() = withTestStore { _ ->
        runComposeUiTest {
            Locale.setDefault(Locale.FRENCH)
            val movieLabel = runBlocking { getString(Res.string.watchlist_kind_movie) }
            val seriesLabel = runBlocking { getString(Res.string.watchlist_kind_series) }
            assertNotEquals("Movie", movieLabel)
            assertNotEquals("Series", seriesLabel)
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.FRENCH) {
                        Row {
                            for (type in listOf("Movie", "Series")) {
                                JellyfinPosterCard(
                                    item = JellyfinItem(id = "jf-$type", name = "Titre $type", type = type),
                                    serverUrl = "https://jf.example.com",
                                    cacheAccountKey = "account",
                                    imageLoader = null,
                                    retryGeneration = 0,
                                    onClick = {},
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(movieLabel).assertExists()
            onNodeWithText(seriesLabel).assertExists()
            assertEquals(0, onAllNodesWithText("Movie").fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithText("Series").fetchSemanticsNodes().size)
        }
    }

    private fun jellyfinOnlyState(configured: Boolean) = MainUiState(
        modulesConfigured = true,
        enabledModules = EnabledAppModules(
            iptvLive = true,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = false,
            jellyfin = true,
        ),
        selectedOnDemandSourceKey = "jellyfin",
        jellyfin = JellyfinUiState(
            enabled = true,
            isConfigured = configured,
            serverUrl = "https://jf.example.com",
            serverName = "Home Jellyfin",
            username = "alex",
            views = listOf(JellyfinLibraryView(id = "v-1", name = "Movies", collectionType = "movies")),
        ),
    )

    @Test
    fun onDemandDownloadsFallbackIsNotKeptAfterASourceIsAddedButAViewerChoiceIs() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val downloads = hasText(runBlocking { getString(Res.string.vod_downloads_tab) }) and isSelectable()
            val jellyfin = hasText("Home Jellyfin", substring = true) and isSelectable()
            var state by mutableStateOf(jellyfinOnlyState(configured = false))
            var onScreen by mutableStateOf(true)
            setContent {
                val holder = rememberSaveableStateHolder()
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                if (onScreen) {
                                    holder.SaveableStateProvider("on-demand") {
                                        OnDemandScreen(state = state, viewModel = store, isPhoneCompact = false)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNode(downloads).assertIsSelected()

            onScreen = false
            waitForIdle()
            state = jellyfinOnlyState(configured = true)
            onScreen = true
            waitForIdle()
            onNode(jellyfin).assertIsSelected()

            onNode(downloads).performClick()
            waitForIdle()
            onNode(downloads).assertIsSelected()
            onScreen = false
            waitForIdle()
            onScreen = true
            waitForIdle()
            onNode(downloads).assertIsSelected()
        }
    }

    // ==================== M138 & M089 Regressions ====================

    @Test
    fun m138_vodDownloadsBodyLocalizesErrorCodesForPausedAndFailedDownloads() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val host = RecordingArtworkHost()
            val pausedStorage = sampleDownload("dl-p-storage", VodDownloadEntity.STATUS_PAUSED, title = "Paused Disk")
                .copy(errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE)
            val pausedWifi = sampleDownload("dl-p-wifi", VodDownloadEntity.STATUS_PAUSED, title = "Paused Wifi")
                .copy(errorDetail = VodDownloadManager.ERR_WIFI_REQUIRED)
            val pausedUser = sampleDownload("dl-p-user", VodDownloadEntity.STATUS_PAUSED, title = "Paused User")
                .copy(errorDetail = VodDownloadManager.ERR_USER_PAUSED)
            val failedQuota = sampleDownload("dl-f-quota", VodDownloadEntity.STATUS_FAILED, title = "Failed Quota")
                .copy(errorDetail = VodDownloadManager.ERR_QUOTA_EXCEEDED)
            val failedRaw = sampleDownload("dl-f-raw", VodDownloadEntity.STATUS_FAILED, title = "Failed Raw")
                .copy(errorDetail = "java.io.IOException: raw internal english stack")

            val storageText = runBlocking { getString(Res.string.vod_download_storage) }
            val wifiText = runBlocking { getString(Res.string.vod_download_wifi) }
            val quotaText = runBlocking { getString(Res.string.vod_download_quota) }
            val failedText = runBlocking { getString(Res.string.vod_download_failed) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 900.dp, height = 900.dp)) {
                            VodDownloadsBody(
                                downloads = listOf(pausedStorage, pausedWifi, pausedUser, failedQuota, failedRaw),
                                imageLoader = host.defaultImageLoader(),
                                state = MainUiState(),
                                onPause = {},
                                onResume = {},
                                onPlayOffline = {},
                                onDelete = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(storageText).assertIsDisplayed()
            onNodeWithText(wifiText).assertIsDisplayed()
            onNodeWithText(quotaText).assertIsDisplayed()
            assertEquals(1, onAllNodesWithText(failedText).fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithText("INSUFFICIENT_STORAGE", substring = true).fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithText("USER_PAUSED", substring = true).fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithText("raw internal english stack", substring = true).fetchSemanticsNodes().size)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun m089_tvDpadUpDownTraversesHeaderPersonFilterBannerAndBodyWithoutSkipping() = withTestStore { store ->
        runComposeUiTest {
            val host = RecordingArtworkHost()
            val clearLabel = runBlocking { getString(Res.string.common_clear) }
            val homeLabel = runBlocking { getString(Res.string.vod_home) }
            val filterText = runBlocking { getString(Res.string.vod_person_filter_active, "Nolan") }
            runBlocking {
                withTimeout(5_000L) {
                    store.uiState.first { it.startupCredentialsHydrated }
                }
            }
            store.mutableUiState.update { cur ->
                cur.copy(
                    isTvDevice = true,
                    modulesConfigured = true,
                    enabledModules = EnabledAppModules(
                        iptvLive = false,
                        sportsHub = false,
                        dvrRecordings = false,
                        iptvVod = false,
                        plex = true,
                        jellyfin = true,
                    ),
                    selectedOnDemandSourceKey = "jellyfin",
                    personFilterQuery = "Nolan",
                    plex = PlexUiState(isConfigured = true, serverName = "My Plex"),
                    jellyfin = JellyfinUiState(
                        enabled = true,
                        isConfigured = true,
                        serverUrl = "https://jf.example.com",
                        serverName = "Home Jellyfin",
                        username = "alex",
                        views = listOf(JellyfinLibraryView(id = "v-1", name = "Movies", collectionType = "movies")),
                        resumeItems = listOf(JellyfinItem(id = "jf-1", name = "Inception", type = "Movie")),
                    ),
                )
            }

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardInputModeManager,
                    LocalPlatformArtworkHost provides host,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                OnDemandScreen(
                                    state = st,
                                    viewModel = store,
                                    isPhoneCompact = false,
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(filterText).assertIsDisplayed()
            val clearPill = onNode(hasText(clearLabel) and isFocusable())
            clearPill.assertIsDisplayed().assertIsFocused()
            // Switch ComposeScene into keyboard input mode cleanly while verifying Clear's right edge clamps focus.
            clearPill.performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            clearPill.assertIsFocused()

            // Down from Clear banner enters Jellyfin body (Home tab), then Up returns directly to Clear banner!
            clearPill.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            val jfHomePill = onNode(hasText(homeLabel) and isFocusable())
            jfHomePill.assertIsFocused()

            jfHomePill.performKeyInput { pressKey(Key.DirectionUp) }
            waitForIdle()
            clearPill.assertIsFocused()

            // Up from Clear banner reaches source header, then Down returns directly to Clear banner!
            clearPill.performKeyInput { pressKey(Key.DirectionUp) }
            waitForIdle()
            val headerJfTab = onNode(hasText("Home Jellyfin", substring = true) and isFocusable())
            headerJfTab.assertIsFocused()

            headerJfTab.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            clearPill.assertIsFocused()

            // L181: Switching to Plex tab hides VodPersonFilterBanner.
            store.mutableUiState.update { it.copy(selectedOnDemandSourceKey = "plex") }
            waitForIdle()
            assertEquals(0, onAllNodesWithText(filterText).fetchSemanticsNodes().size)

            // Switching back to Jellyfin and clicking Clear resets personFilterQuery.
            store.mutableUiState.update { it.copy(selectedOnDemandSourceKey = "jellyfin") }
            waitForIdle()
            onNode(hasText(clearLabel) and isFocusable()).performClick()
            waitForIdle()
            assertEquals("", store.uiState.value.personFilterQuery)

            // Regression check: ClubhouseTextField in JellyfinLibraryBody while editing retains focus
            // when pressing DirectionLeft/DirectionRight at text boundaries instead of outer D-pad fallback stealing focus.
            val searchField = onNode(editableTextMatcher())
            searchField.requestFocus()
            waitForIdle()
            searchField.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            searchField.performTextInput("no")
            waitForIdle()
            searchField.assertIsFocused()
            // Cursor is at end of "no" with Search/Clear pills adjacent to the right: Right boundary arrow must stay in field.
            searchField.performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            searchField.assertIsFocused()
            // Cursor moves back to start ("|no"), then Left boundary arrow must also stay in field.
            searchField.performKeyInput {
                pressKey(Key.DirectionLeft)
                pressKey(Key.DirectionLeft)
                pressKey(Key.DirectionLeft)
            }
            waitForIdle()
            searchField.assertIsFocused()
        }
    }
}
