package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * JVM tests for [IptvVodController]. No test reaches the network: sources are M3U playlists
 * whose blank URL yields an empty catalogue, or whose content:// URL fails immediately because
 * the repository has no Android Context.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IptvVodControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakePlayback : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        var singleOpen = false
        var closes = 0
        val castPredicates = mutableListOf<(ActivePlaybackTarget?) -> Boolean>()
        override fun isSinglePlayerOpen() = singleOpen
        override fun closeSinglePlayer() { closes++ }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = fail("unexpected")
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) {
            castPredicates += predicate
        }
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val ui: FakeUi,
        val playback: FakePlayback,
        val secrets: InMemorySecretStore,
        val persisted: MutableList<Boolean>,
        val repos: MutableList<IptvVodRepository>,
        val vod: IptvVodController,
    )

    private fun source(id: String = "s1", playlistUrl: String = "") = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = "M3U_PLAYLIST",
        classificationMode = "RAW_PROVIDER_SMART_FILTER",
    ) to SourceSecrets(playlistUrl = playlistUrl)

    private fun TestScope.env(
        enabled: Boolean = true,
        parent: ParentRules = ParentRules(),
        sources: List<Pair<PlaylistSourceEntity, SourceSecrets>> = listOf(source()),
        iptvVod: IptvVodUiState = IptvVodUiState(),
        activeSection: NavSection = NavSection.TV_GUIDE,
        httpClient: IptvHttpClient? = null,
        enabledModules: EnabledAppModules = EnabledAppModules(),
    ): Env {
        val ui = FakeUi(
            MainUiState(
                iptvVodEnabled = enabled,
                enabledModules = enabledModules,
                parent = parent,
                sources = sources.map { it.first },
                iptvVod = iptvVod,
                activeSection = activeSection,
            ),
        )
        val secrets = InMemorySecretStore().apply { sources.forEach { (s, sec) -> setSecrets(s.id, sec) } }
        val playback = FakePlayback()
        val persisted = mutableListOf<Boolean>()
        val repos = mutableListOf<IptvVodRepository>()
        val vod = IptvVodController(
            parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher),
            ui = ui,
            playback = playback,
            secretStore = secrets,
            strings = FakeStrings,
            persistEnabled = { persisted += it },
            repoFactory = { IptvVodRepository(httpClient ?: IptvHttpClient()).also { repos += it } },
            ioDispatcher = dispatcher,
        )
        return Env(ui, playback, secrets, persisted, repos, vod)
    }


    /** SyncRequests / OkHttp may hop to background threads, so drain the test scheduler while checking [cond]. */
    private fun TestScope.awaitUntil(cond: () -> Boolean) {
        val deadlineNs = System.nanoTime() + 5_000_000_000L
        while (true) {
            advanceUntilIdle()
            if (cond()) return
            if (System.nanoTime() > deadlineNs) fail("condition not met within 5 s")
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L)
        }
    }

    private fun item(id: String = "i1", sourceId: String = "s1", categoryId: String = "c1", categoryName: String = "") =
        VodCatalogItem(id = id, sourceId = sourceId, kind = VodKind.MOVIE, title = id, categoryId = categoryId, categoryName = categoryName)

    // ---- enabled toggle ----

    @Test fun disablingPersistsClearsStateClosesVodPlaybackAndLeavesVodSection() = runTest(dispatcher) {
        val e = env(
            iptvVod = IptvVodUiState(selectedSourceId = "s1", searchQuery = "x"),
            activeSection = NavSection.VOD_LIBRARY,
        )
        e.vod.getOrCreateIptvVodRepo()
        e.playback.activeTarget = ActivePlaybackTarget.IptvVodItem(item())
        e.vod.setIptvVodEnabled(false)
        assertEquals(listOf(false), e.persisted)
        assertEquals(1, e.playback.closes)
        assertEquals(1, e.playback.castPredicates.size)
        assertTrue(e.playback.castPredicates[0](ActivePlaybackTarget.IptvVodItem(item())))
        assertFalse(e.playback.castPredicates[0](null))
        assertNull(e.vod.repo)
        val st = e.ui.value
        assertFalse(st.iptvVodEnabled)
        assertEquals(IptvVodUiState(), st.iptvVod)
        assertEquals(NavSection.TV_GUIDE, st.activeSection)
    }

    @Test fun disablingWithNonVodTargetDoesNotClosePlayer() = runTest(dispatcher) {
        val e = env()
        e.vod.setIptvVodEnabled(false)
        assertEquals(0, e.playback.closes)
        assertEquals(1, e.playback.castPredicates.size)
    }

    @Test fun enablingPersistsAndKeepsStateAndSection() = runTest(dispatcher) {
        val vodState = IptvVodUiState(selectedSourceId = "s1", searchQuery = "q")
        val e = env(enabled = false, iptvVod = vodState, activeSection = NavSection.VOD_LIBRARY)
        e.vod.setIptvVodEnabled(true)
        assertEquals(listOf(true), e.persisted)
        assertEquals(0, e.playback.closes)
        assertTrue(e.playback.castPredicates.isEmpty())
        assertTrue(e.ui.value.iptvVodEnabled)
        assertEquals(vodState, e.ui.value.iptvVod)
        assertEquals(NavSection.VOD_LIBRARY, e.ui.value.activeSection)
    }

    @Test fun disablingLastEnabledModuleRestoresIptvLiveViaEnsureValidSelection() = runTest(dispatcher) {
        val e = env(
            enabled = true,
            activeSection = NavSection.VOD_LIBRARY,
        )
        e.ui.update {
            it.copy(
                enabledModules = EnabledAppModules(
                    iptvLive = false,
                    sportsHub = false,
                    dvrRecordings = false,
                    iptvVod = true,
                    plex = false,
                    jellyfin = false,
                ),
            )
        }
        e.vod.setIptvVodEnabled(false)
        assertFalse(e.ui.value.iptvVodEnabled)
        assertFalse(e.ui.value.enabledModules.iptvVod)
        assertTrue(e.ui.value.enabledModules.iptvLive)
        assertEquals(NavSection.TV_GUIDE, e.ui.value.activeSection)
    }

    // ---- source / kind / categories ----

    @Test fun selectSourceIgnoredWhenDisabledLockedOrUnknown() = runTest(dispatcher) {
        val disabled = env(enabled = false)
        disabled.vod.selectIptvVodSource("s1")
        val locked = env(parent = ParentRules(enabled = true, lockReplays = true))
        locked.vod.selectIptvVodSource("s1")
        val unknown = env()
        unknown.vod.selectIptvVodSource("nope")
        advanceUntilIdle()
        for (e in listOf(disabled, locked, unknown)) {
            assertEquals(IptvVodUiState(), e.ui.value.iptvVod)
            assertTrue(e.repos.isEmpty())
        }
    }

    @Test fun cancellingQueuedCategoryItemAndDetailRequestsClearsTheirLoadingFlags() = runTest(dispatcher) {
        val categories = env()
        categories.vod.selectIptvVodSource("s1")
        assertTrue(categories.ui.value.iptvVod.isLoadingCategories)
        categories.vod.onCleared()

        val items = env(iptvVod = IptvVodUiState(selectedSourceId = "s1"))
        items.vod.selectIptvVodCategory("c1", "Movies")
        items.vod.openIptvVodDetail(item(categoryName = "Movies"))
        assertTrue(items.ui.value.iptvVod.isLoadingItems)
        assertTrue(items.ui.value.iptvVod.isLoadingDetail)
        items.vod.onCleared()
        advanceUntilIdle()

        assertFalse(categories.ui.value.iptvVod.isLoadingCategories)
        assertFalse(items.ui.value.iptvVod.isLoadingItems)
        assertFalse(items.ui.value.iptvVod.isLoadingDetail)
    }

    @Test fun selectSourceLoadsCategoriesAndCachesRepo() = runTest(dispatcher) {
        val e = env(iptvVod = IptvVodUiState(selectedKind = VodKind.SERIES, searchQuery = "old"))
        e.vod.selectIptvVodSource("s1")
        // Synchronous part: state reset keeps the kind and shows the spinner.
        assertEquals("s1", e.ui.value.selectedOnDemandSourceKey)
        assertEquals(
            IptvVodUiState(selectedSourceId = "s1", selectedKind = VodKind.SERIES, isLoadingCategories = true),
            e.ui.value.iptvVod,
        )
        awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
        val vod = e.ui.value.iptvVod
        assertFalse(vod.isLoadingCategories)
        assertTrue(vod.categories.isEmpty())
        assertNull(vod.selectedCategoryId)
        assertNull(vod.errorMessage)
        assertEquals(1, e.repos.size)
        e.vod.selectIptvVodSource("s1")
        awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
        assertEquals(1, e.repos.size)
        assertSame(e.repos[0], e.vod.repo)
    }

    @Test fun categoryLoadFailureSurfacesErrorMessage() = runTest(dispatcher) {
        val e = env(sources = listOf(source(playlistUrl = "content://x/y.m3u")))
        e.vod.selectIptvVodSource("s1")
        awaitUntil { e.ui.value.iptvVod.errorMessage != null }
        val vod = e.ui.value.iptvVod
        assertFalse(vod.isLoadingCategories)
        assertEquals("Local M3U playlist access is unavailable on this device", vod.errorMessage)
    }

    @Test fun categoryResultDroppedWhenLockedWhileLoading() = runTest(dispatcher) {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.40"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                started.countDown()
                released.await(5, TimeUnit.SECONDS)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"js":{"token":"tok-1"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val stalkerSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Stalker",
            sourceType = SourceType.STALKER.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(portalUrl = "https://vod.example.invalid/portal.php", portalMac = "00:1A:79:12:34:56")
        try {
            val e = env(sources = listOf(stalkerSrc), httpClient = IptvHttpClient(mockOkHttp))
            e.vod.selectIptvVodSource("s1")
            advanceUntilIdle()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            e.ui.update { it.copy(parent = ParentRules(enabled = true, lockReplays = true)) }
            released.countDown()
            awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
            assertFalse(e.ui.value.iptvVod.isLoadingCategories)
            assertNull(e.ui.value.iptvVod.errorMessage)
            assertTrue(e.ui.value.iptvVod.categories.isEmpty())
        } finally {
            released.countDown()
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun selectKindResetsBrowseStateAndReloads() = runTest(dispatcher) {
        val e = env(
            iptvVod = IptvVodUiState(
                selectedSourceId = "s1",
                categories = listOf(VodCategory("c1", "News", VodKind.MOVIE)),
                selectedCategoryId = "c1",
                items = listOf(item()),
                currentPage = 3,
                hasMorePages = true,
                truncated = true,
                searchQuery = "q",
                errorMessage = "old",
                selectedDetail = VodDetailInfo(item()),
            ),
        )
        e.vod.selectIptvVodKind(VodKind.SERIES)
        assertEquals(
            IptvVodUiState(selectedSourceId = "s1", selectedKind = VodKind.SERIES, isLoadingCategories = true),
            e.ui.value.iptvVod,
        )
        awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
        assertFalse(e.ui.value.iptvVod.isLoadingCategories)
    }

    @Test fun selectKindFallsBackToFirstVodCapableSource() = runTest(dispatcher) {
        val e = env()
        e.vod.selectIptvVodKind(VodKind.SERIES)
        assertEquals("s1", e.ui.value.iptvVod.selectedSourceId)
        awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
    }

    @Test fun loadCategoriesForceRefreshPublicEntryPoint() = runTest(dispatcher) {
        val e = env()
        e.vod.loadIptvVodCategoriesInternal(source().first, VodKind.MOVIE, forceRefresh = true)
        awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
        assertFalse(e.ui.value.iptvVod.isLoadingCategories)
        assertEquals(1, e.repos.size)
    }

    // ---- category / search / paging ----

    @Test fun selectCategoryLoadsFirstPage() = runTest(dispatcher) {
        val e = env(iptvVod = IptvVodUiState(selectedSourceId = "s1", items = listOf(item()), currentPage = 4, hasMorePages = true))
        e.vod.selectIptvVodCategory("c1", "News")
        val vod = e.ui.value.iptvVod
        assertEquals("c1", vod.selectedCategoryId)
        assertTrue(vod.items.isEmpty())
        assertEquals(1, vod.currentPage)
        assertTrue(vod.isLoadingItems)
        awaitUntil { !e.ui.value.iptvVod.isLoadingItems }
        val after = e.ui.value.iptvVod
        assertFalse(after.isLoadingItems)
        assertEquals(1, after.currentPage)
        assertFalse(after.hasMorePages)
        assertNull(after.errorMessage)
    }

    @Test fun selectCategoryBlockedByParentalGroupOrMissingSource() = runTest(dispatcher) {
        val blocked = env(
            parent = ParentRules(enabled = true, groups = setOf("Adult")),
            iptvVod = IptvVodUiState(selectedSourceId = "s1"),
        )
        blocked.vod.selectIptvVodCategory("c9", "adult")
        val noSource = env()
        noSource.vod.selectIptvVodCategory("c1", "News")
        advanceUntilIdle()
        assertNull(blocked.ui.value.iptvVod.selectedCategoryId)
        assertNull(noSource.ui.value.iptvVod.selectedCategoryId)
        assertTrue(blocked.repos.isEmpty())
        assertTrue(noSource.repos.isEmpty())
    }

    @Test fun itemPageFailureSurfacesErrorMessage() = runTest(dispatcher) {
        val e = env(
            sources = listOf(source(playlistUrl = "content://x/y.m3u")),
            iptvVod = IptvVodUiState(selectedSourceId = "s1"),
        )
        e.vod.selectIptvVodCategory("c1", "News")
        awaitUntil { e.ui.value.iptvVod.errorMessage != null }
        assertFalse(e.ui.value.iptvVod.isLoadingItems)
        assertEquals("Local M3U playlist access is unavailable on this device", e.ui.value.iptvVod.errorMessage)
    }

    @Test fun searchQueryStoredEvenWithoutCategory() = runTest(dispatcher) {
        val e = env(iptvVod = IptvVodUiState(selectedSourceId = "s1"))
        e.vod.updateIptvVodSearchQuery("abc")
        advanceUntilIdle()
        assertEquals("abc", e.ui.value.iptvVod.searchQuery)
        assertTrue(e.repos.isEmpty())
    }

    @Test fun searchQueryReloadsSelectedCategory() = runTest(dispatcher) {
        val e = env(
            iptvVod = IptvVodUiState(
                selectedSourceId = "s1",
                categories = listOf(VodCategory("c1", "News", VodKind.MOVIE)),
                selectedCategoryId = "c1",
            ),
        )
        e.vod.updateIptvVodSearchQuery("abc")
        awaitUntil { !e.ui.value.iptvVod.isLoadingItems }
        assertEquals("abc", e.ui.value.iptvVod.searchQuery)
        assertEquals(1, e.repos.size)
    }

    @Test fun searchIgnoredWhenLocked() = runTest(dispatcher) {
        val e = env(parent = ParentRules(enabled = true, lockReplays = true))
        e.vod.updateIptvVodSearchQuery("abc")
        assertEquals("", e.ui.value.iptvVod.searchQuery)
    }

    @Test fun loadMoreRequiresMorePagesAndNotLoading() = runTest(dispatcher) {
        val base = IptvVodUiState(
            selectedSourceId = "s1",
            categories = listOf(VodCategory("c1", "News", VodKind.MOVIE)),
            selectedCategoryId = "c1",
        )
        val noMore = env(iptvVod = base.copy(hasMorePages = false))
        noMore.vod.loadMoreIptvVodItems()
        val loading = env(iptvVod = base.copy(hasMorePages = true, isLoadingItems = true))
        loading.vod.loadMoreIptvVodItems()
        advanceUntilIdle()
        assertTrue(noMore.repos.isEmpty())
        assertTrue(loading.repos.isEmpty())
        assertEquals(1, noMore.ui.value.iptvVod.currentPage)
    }

    @Test fun loadMoreFetchesNextPageAndAppends() = runTest(dispatcher) {
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.40"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val action = chain.request().url.queryParameter("action").orEmpty()
                val jsonBody = when (action) {
                    "handshake" -> """{"js":{"token":"tok-1"}}"""
                    "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                    "get_ordered_list" -> """{"js":{"data":[{"id":"b","name":"Movie B","cmd":"ffmpeg https://vod.example.invalid/b.mp4"},{"id":"c","name":"Movie C","cmd":"ffmpeg https://vod.example.invalid/c.mp4"}],"total_items":"3","max_page_items":"2"}}"""
                    else -> """{"js":{}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(jsonBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val stalkerSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Stalker",
            sourceType = SourceType.STALKER.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(portalUrl = "https://vod.example.invalid/portal.php", portalMac = "00:1A:79:12:34:56")
        try {
            val existing = item("a", categoryName = "News")
            val e = env(
                sources = listOf(stalkerSrc),
                iptvVod = IptvVodUiState(
                    selectedSourceId = "s1",
                    categories = listOf(VodCategory("c1", "News", VodKind.MOVIE)),
                    selectedCategoryId = "c1",
                    items = listOf(existing),
                    currentPage = 1,
                    hasMorePages = true,
                ),
                httpClient = IptvHttpClient(mockOkHttp),
            )
            e.vod.loadMoreIptvVodItems()
            assertTrue(e.ui.value.iptvVod.isLoadingItems)
            awaitUntil { !e.ui.value.iptvVod.isLoadingItems }
            val vod = e.ui.value.iptvVod
            assertFalse(vod.isLoadingItems)
            assertEquals(2, vod.currentPage)
            assertEquals(listOf("a", "st_vod:s1:b", "st_vod:s1:c"), vod.items.map { it.id })
            assertFalse(vod.hasMorePages)
        } finally {
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    // ---- detail ----

    @Test fun resolveCategoryNameFallbacks() = runTest(dispatcher) {
        val e = env()
        val named = item(categoryName = "Direct")
        assertEquals("Direct", e.vod.resolveVodCategoryName(named, e.ui.value))
        val fromDetail = MainUiState(iptvVod = IptvVodUiState(selectedDetail = VodDetailInfo(item(categoryName = "Detail"))))
        assertEquals("Detail", e.vod.resolveVodCategoryName(item(), fromDetail))
        val fromCats = MainUiState(iptvVod = IptvVodUiState(categories = listOf(VodCategory("c1", "Cat", VodKind.MOVIE))))
        assertEquals("Cat", e.vod.resolveVodCategoryName(item(), fromCats))
        val fromSelected = MainUiState(
            iptvVod = IptvVodUiState(categories = listOf(VodCategory("c7", "Sel", VodKind.MOVIE)), selectedCategoryId = "c7"),
        )
        assertEquals("", e.vod.resolveVodCategoryName(item(categoryId = "zz"), fromSelected))
        assertEquals("Sel", e.vod.resolveVodCategoryName(item(categoryId = ""), fromSelected))
        val mixedCategories = fromSelected.iptvVod.copy(
            selectedSourceId = "s1",
            categories = fromSelected.iptvVod.categories + VodCategory("c1", "Restricted", VodKind.MOVIE),
            selectedDetail = VodDetailInfo(item(sourceId = "s2", categoryName = "Wrong source")),
        )
        assertEquals("Restricted", e.vod.resolveVodCategoryName(item(), MainUiState(iptvVod = mixedCategories)))
        assertEquals("", e.vod.resolveVodCategoryName(item(sourceId = "s3"), MainUiState(iptvVod = mixedCategories)))
        assertEquals("", e.vod.resolveVodCategoryName(item(categoryId = "zz"), MainUiState()))
    }

    @Test fun openDetailNormalizesCategoryAndLoads() = runTest(dispatcher) {
        val e = env(iptvVod = IptvVodUiState(categories = listOf(VodCategory("c1", "Cat", VodKind.MOVIE))))
        e.vod.openIptvVodDetail(item())
        val pending = e.ui.value.iptvVod
        assertTrue(pending.isLoadingDetail)
        assertEquals("Cat", pending.selectedDetail?.item?.categoryName)
        awaitUntil { !e.ui.value.iptvVod.isLoadingDetail }
        val vod = e.ui.value.iptvVod
        assertFalse(vod.isLoadingDetail)
        assertNotNull(vod.selectedDetail)
        assertEquals("i1", vod.selectedDetail?.item?.id)
        assertEquals("Cat", vod.selectedDetail?.item?.categoryName)
    }

    @Test fun openDetailBlockedByParentalGroup() = runTest(dispatcher) {
        val e = env(parent = ParentRules(enabled = true, groups = setOf("Adult")))
        e.vod.openIptvVodDetail(item(categoryName = "Adult"))
        advanceUntilIdle()
        assertNull(e.ui.value.iptvVod.selectedDetail)
        assertTrue(e.repos.isEmpty())
    }

    @Test fun dismissDetailCancelsPendingLoad() = runTest(dispatcher) {
        val e = env()
        e.vod.openIptvVodDetail(item(categoryName = "Cat"))
        assertTrue(e.ui.value.iptvVod.isLoadingDetail)
        e.vod.dismissIptvVodDetail()
        assertNull(e.ui.value.iptvVod.selectedDetail)
        assertFalse(e.ui.value.iptvVod.isLoadingDetail)
        advanceUntilIdle()
        assertNull(e.ui.value.iptvVod.selectedDetail)
    }

    // ---- cross-domain entry points ----

    @Test fun cancelJobsForRestrictionDropsPendingLoad() = runTest(dispatcher) {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.40"))
            },
        ).newBuilder()
            .eventListener(
                object : okhttp3.EventListener() {
                    override fun canceled(call: okhttp3.Call) {
                        released.countDown()
                    }
                },
            )
            .addInterceptor { chain ->
                started.countDown()
                released.await(5, TimeUnit.SECONDS)
                if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"js":{"token":"tok-1"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val stalkerSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Stalker",
            sourceType = SourceType.STALKER.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(portalUrl = "https://vod.example.invalid/portal.php", portalMac = "00:1A:79:12:34:56")
        try {
            val e = env(sources = listOf(stalkerSrc), httpClient = IptvHttpClient(mockOkHttp))
            e.vod.selectIptvVodSource("s1")
            advanceUntilIdle()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            e.vod.cancelJobsForRestriction()
            released.countDown()
            awaitUntil { !e.ui.value.iptvVod.isLoadingCategories }
            assertFalse(e.ui.value.iptvVod.isLoadingCategories)
            assertNull(e.ui.value.iptvVod.errorMessage)
            e.vod.clearRepoCacheForRestriction()
            assertSame(e.repos[0], e.vod.repo)
        } finally {
            released.countDown()
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun resetForDisabledClosesOnlyOpenVodPlayerAndDropsRepo() = runTest(dispatcher) {
        val e = env()
        e.vod.getOrCreateIptvVodRepo()
        e.playback.activeTarget = ActivePlaybackTarget.IptvVodItem(item())
        e.vod.resetForDisabled()
        assertEquals(0, e.playback.closes)
        assertNull(e.vod.repo)
        assertEquals(1, e.playback.castPredicates.size)
        e.playback.singleOpen = true
        e.vod.resetForDisabled()
        assertEquals(1, e.playback.closes)
        e.vod.getOrCreateIptvVodRepo()
        assertEquals(2, e.repos.size)
    }

    @Test fun clearSourceCacheAndOnClearedAreSafeWithoutRepo() = runTest(dispatcher) {
        val e = env()
        e.vod.clearSourceCache("s1")
        e.vod.clearRepoCacheForRestriction()
        e.vod.onCleared()
        assertTrue(e.repos.isEmpty())
        e.vod.getOrCreateIptvVodRepo()
        e.vod.clearSourceCache("s1")
        e.vod.onCleared()
        assertNull(e.vod.repo)
    }

    @Test fun clearingASourceStopsItsRunningLoadAndTheNextLoadUsesTheNewAccount() = runTest(dispatcher) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            if (url.host == "old.example.com") {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val body = if (url.queryParameter("action") == "get_vod_categories") {
                """[{"category_id":"c1","category_name":"${url.host}","parent_id":0}]"""
            } else {
                "[]"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val old = SourceSecrets(xtreamBaseUrl = "https://old.example.com", xtreamUsername = "u", xtreamPassword = "p")
        val xtream = PlaylistSourceEntity(
            id = "s1", name = "Xtream", sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        )
        try {
            val e = env(sources = listOf(xtream to old), httpClient = IptvHttpClient(http))
            e.vod.selectIptvVodSource("s1")
            awaitUntil { started.count == 0L }
            assertTrue(e.ui.value.iptvVod.isLoadingCategories)

            e.vod.clearSourceCache("another-source")
            assertTrue("another source's load keeps running", e.ui.value.iptvVod.isLoadingCategories)

            e.secrets.setSecrets("s1", old.copy(xtreamBaseUrl = "https://new.example.com"))
            e.vod.clearSourceCache("s1")
            assertFalse(e.ui.value.iptvVod.isLoadingCategories)
            release.countDown()

            e.vod.selectIptvVodSource("s1")
            awaitUntil { e.ui.value.iptvVod.let { it.categories.isNotEmpty() && !it.isLoadingItems } }
            assertEquals(listOf("new.example.com"), e.ui.value.iptvVod.categories.map { it.name })
        } finally {
            release.countDown()
            http.dispatcher.executorService.shutdownNow()
        }
    }

    // ---- M100 & L207 regressions ----

    @Test fun openSavedItemLoadsXtreamItemPast2500WithoutSelectedSourceAndOpensDetail() = runTest(dispatcher) {
        val vodCatalogJson = buildString {
            append('[')
            for (i in 1..2_600) {
                if (i > 1) append(',')
                append("""{"stream_id":$i,"name":"Movie #$i","container_extension":"mp4","category_id":"c1"}""")
            }
            append(']')
        }
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.41"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val action = chain.request().url.queryParameter("action").orEmpty()
                val body = when (action) {
                    "get_vod_streams" -> vodCatalogJson
                    "get_vod_info" -> """{"info":{"plot":"Deep catalog plot"},"movie_data":{"container_extension":"mkv"}}"""
                    else -> "[]"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val xtreamSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(xtreamBaseUrl = "https://vod.example.invalid", xtreamUsername = "u", xtreamPassword = "p")
        val otherSrc = source(id = "s2")
        try {
            // Cold start: iptvVod.selectedSourceId is null, yet saved item must still open.
            val cold = env(
                sources = listOf(xtreamSrc, otherSrc),
                iptvVod = IptvVodUiState(selectedSourceId = null),
                httpClient = IptvHttpClient(mockOkHttp),
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
            )
            cold.vod.openSavedItem("s1", "xc_vod:s1:2600", VodKind.MOVIE, "Movie #2600")
            awaitUntil { cold.ui.value.iptvVod.selectedDetail != null && !cold.ui.value.iptvVod.isLoadingDetail }
            val coldDetail = cold.ui.value.iptvVod.selectedDetail
            assertNotNull(coldDetail)
            assertEquals("xc_vod:s1:2600", coldDetail!!.item.id)
            assertEquals("Deep catalog plot", coldDetail.plot)
            assertEquals("mkv", coldDetail.item.containerExt)
            assertNull(cold.ui.value.iptvVod.errorMessage)

            // Another VOD source selected: opening saved item from s1 must still succeed.
            val crossSource = env(
                sources = listOf(xtreamSrc, otherSrc),
                iptvVod = IptvVodUiState(selectedSourceId = "s2"),
                httpClient = IptvHttpClient(mockOkHttp),
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
            )
            crossSource.vod.openSavedItem("s1", "2600", VodKind.MOVIE, "Movie #2600")
            awaitUntil { crossSource.ui.value.iptvVod.selectedDetail != null && !crossSource.ui.value.iptvVod.isLoadingDetail }
            assertEquals("xc_vod:s1:2600", crossSource.ui.value.iptvVod.selectedDetail?.item?.id)
        } finally {
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun openSavedItemDropsStaleResultWhenUserSwitchesSourceInFlightAndSurfacesMissingError() = runTest(dispatcher) {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val returnEmpty = java.util.concurrent.atomic.AtomicBoolean(false)
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.42"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val action = chain.request().url.queryParameter("action").orEmpty()
                if (action == "get_vod_streams") {
                    started.countDown()
                    released.await(5, TimeUnit.SECONDS)
                }
                val body = when {
                    returnEmpty.get() -> "[]"
                    action == "get_vod_streams" -> """[{"stream_id":77,"name":"Film 77","container_extension":"mp4","category_id":"c1"}]"""
                    else -> """{"info":{},"movie_data":{}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val xtreamSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(xtreamBaseUrl = "https://vod.example.invalid", xtreamUsername = "u", xtreamPassword = "p")
        val otherSrc = source(id = "s2")
        try {
            val e = env(
                sources = listOf(xtreamSrc, otherSrc),
                iptvVod = IptvVodUiState(selectedSourceId = "s1"),
                httpClient = IptvHttpClient(mockOkHttp),
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
            )
            e.vod.openSavedItem("s1", "xc_vod:s1:77", VodKind.MOVIE, "Film 77")
            advanceUntilIdle()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // User switches to s2 while s1 lookup is in flight.
            e.vod.selectIptvVodSource("s2")
            released.countDown()
            awaitUntil { !e.ui.value.iptvVod.isLoadingCategories && !e.ui.value.iptvVod.isLoadingDetail }
            assertNull(e.ui.value.iptvVod.selectedDetail)

            // Missing item surfaces error and clears loading state.
            returnEmpty.set(true)
            e.vod.openSavedItem("s1", "xc_vod:s1:999", VodKind.MOVIE, "Missing")
            awaitUntil { e.ui.value.iptvVod.errorMessage != null }
            assertFalse(e.ui.value.iptvVod.isLoadingDetail)
            assertEquals(VmStringKey.VOD_ERR_LOAD_FAILED.name, e.ui.value.iptvVod.errorMessage)
        } finally {
            released.countDown()
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun cancellingCategoryLoadViaCategoryTapClearsIsLoadingCategoriesImmediately() = runTest(dispatcher) {
        val catStarted = CountDownLatch(1)
        val catReleased = CountDownLatch(1)
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.43"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val action = chain.request().url.queryParameter("action").orEmpty()
                if (action == "handshake") {
                    catStarted.countDown()
                    catReleased.await(5, TimeUnit.SECONDS)
                }
                val body = when (action) {
                    "handshake" -> """{"js":{"token":"tok-1"}}"""
                    "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                    "get_ordered_list" -> """{"js":{"data":[],"total_items":"0","max_page_items":"10"}}"""
                    else -> """{"js":[]}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val stalkerSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Stalker",
            sourceType = SourceType.STALKER.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(portalUrl = "https://vod.example.invalid/portal.php", portalMac = "00:1A:79:12:34:56")
        try {
            val e = env(sources = listOf(stalkerSrc), httpClient = IptvHttpClient(mockOkHttp))
            e.vod.selectIptvVodSource("s1")
            advanceUntilIdle()
            assertTrue(catStarted.await(5, TimeUnit.SECONDS))
            assertTrue(e.ui.value.iptvVod.isLoadingCategories)

            // Tapping a category supersedes the in-flight category load and clears isLoadingCategories synchronously.
            e.vod.selectIptvVodCategory("c1", "Movies")
            assertFalse("isLoadingCategories must clear synchronously when superseded", e.ui.value.iptvVod.isLoadingCategories)
            assertTrue(e.ui.value.iptvVod.isLoadingItems)
            // Cancelling before the replacement item job completes must still leave both flags false.
            e.vod.onCleared()
            catReleased.countDown()
            advanceUntilIdle()
            assertFalse(e.ui.value.iptvVod.isLoadingCategories)
            assertFalse(e.ui.value.iptvVod.isLoadingItems)
        } finally {
            catReleased.countDown()
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun refreshKeepsTheSelectedCategoryWhileItStillExists() = runTest(dispatcher) {
        var movieCategories = listOf("c1", "c2", "c3")
        val itemRequests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.44"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url
                fun categories(ids: List<String>) =
                    ids.joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"Name $it","parent_id":0}""" }
                val body = when (url.queryParameter("action")) {
                    "get_vod_categories" -> categories(movieCategories)
                    "get_series_categories" -> categories(listOf("s9", "c1"))
                    "get_vod_streams" -> {
                        itemRequests += url.queryParameter("category_id").orEmpty()
                        """[{"stream_id":1,"name":"Movie","container_extension":"mp4","category_id":"c1"}]"""
                    }
                    else -> "[]"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val xtreamSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        ) to SourceSecrets(xtreamBaseUrl = "https://vod.example.invalid", xtreamUsername = "u", xtreamPassword = "p")
        try {
            val e = env(
                sources = listOf(xtreamSrc),
                httpClient = IptvHttpClient(mockOkHttp),
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
            )
            fun idle() = e.ui.value.iptvVod.let { it.categories.isNotEmpty() && !it.isLoadingCategories && !it.isLoadingItems }
            fun refresh() {
                e.vod.clearSourceCache("s1")
                e.ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingCategories = true)) }
                e.vod.loadIptvVodCategoriesInternal(xtreamSrc.first, VodKind.MOVIE, forceRefresh = true)
            }
            e.vod.selectIptvVodSource("s1")
            awaitUntil { idle() }
            assertEquals("c1", e.ui.value.iptvVod.selectedCategoryId)

            e.vod.selectIptvVodCategory("c3", "Name c3")
            awaitUntil { idle() }
            itemRequests.clear()
            refresh()
            awaitUntil { idle() }
            assertEquals("c3", e.ui.value.iptvVod.selectedCategoryId)
            assertEquals(listOf("c3"), itemRequests.distinct())

            movieCategories = listOf("c1", "c2")
            refresh()
            awaitUntil { idle() }
            assertEquals("a category the provider removed falls back to the first", "c1", e.ui.value.iptvVod.selectedCategoryId)

            e.vod.selectIptvVodKind(VodKind.SERIES)
            awaitUntil { idle() }
            assertEquals("a new kind starts at its own first category", "s9", e.ui.value.iptvVod.selectedCategoryId)
        } finally {
            mockOkHttp.dispatcher.executorService.shutdownNow()
        }
    }
}
