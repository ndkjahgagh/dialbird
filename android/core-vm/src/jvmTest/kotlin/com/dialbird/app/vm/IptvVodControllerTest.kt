package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
    ): Env {
        val ui = FakeUi(
            MainUiState(
                iptvVodEnabled = enabled,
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
            parent = CoroutineScope(SupervisorJob() + dispatcher),
            ui = ui,
            playback = playback,
            secretStore = secrets,
            strings = FakeStrings,
            persistEnabled = { persisted += it },
            repoFactory = { IptvVodRepository(null).also { repos += it } },
            ioDispatcher = dispatcher,
        )
        return Env(ui, playback, secrets, persisted, repos, vod)
    }


    /** SyncRequests.run hops to the real Dispatchers.IO, so drain the test scheduler and wait in real time. */
    private fun TestScope.awaitUntil(cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            advanceUntilIdle()
            if (cond()) return
            if (System.currentTimeMillis() > deadline) fail("condition not met within 5 s")
            Thread.sleep(5)
        }
    }

    /** For negative checks: give any in-flight IO work time to land, then drain the scheduler. */
    private fun TestScope.settle() {
        repeat(20) {
            advanceUntilIdle()
            Thread.sleep(5)
        }
        advanceUntilIdle()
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

    // ---- source / kind / categories ----

    @Test fun selectSourceIgnoredWhenDisabledLockedOrUnknown() = runTest(dispatcher) {
        val disabled = env(enabled = false)
        disabled.vod.selectIptvVodSource("s1")
        val locked = env(parent = ParentRules(enabled = true, lockReplays = true))
        locked.vod.selectIptvVodSource("s1")
        val unknown = env()
        unknown.vod.selectIptvVodSource("nope")
        settle()
        for (e in listOf(disabled, locked, unknown)) {
            assertEquals(IptvVodUiState(), e.ui.value.iptvVod)
            assertTrue(e.repos.isEmpty())
        }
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
        assertEquals("Local M3U playlist requires an Android Context", vod.errorMessage)
    }

    @Test fun categoryResultDroppedWhenLockedWhileLoading() = runTest(dispatcher) {
        val e = env(sources = listOf(source(playlistUrl = "content://x/y.m3u")))
        e.vod.selectIptvVodSource("s1")
        e.ui.update { it.copy(parent = ParentRules(enabled = true, lockReplays = true)) }
        settle()
        assertTrue(e.ui.value.iptvVod.isLoadingCategories)
        assertNull(e.ui.value.iptvVod.errorMessage)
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
        settle()
    }

    @Test fun loadCategoriesForceRefreshPublicEntryPoint() = runTest(dispatcher) {
        val e = env()
        e.vod.loadIptvVodCategoriesInternal(source().first, VodKind.MOVIE, forceRefresh = true)
        settle()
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
        settle()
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
        assertEquals("Local M3U playlist requires an Android Context", e.ui.value.iptvVod.errorMessage)
    }

    @Test fun searchQueryStoredEvenWithoutCategory() = runTest(dispatcher) {
        val e = env(iptvVod = IptvVodUiState(selectedSourceId = "s1"))
        e.vod.updateIptvVodSearchQuery("abc")
        settle()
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
        settle()
        assertTrue(noMore.repos.isEmpty())
        assertTrue(loading.repos.isEmpty())
        assertEquals(1, noMore.ui.value.iptvVod.currentPage)
    }

    @Test fun loadMoreFetchesNextPageAndAppends() = runTest(dispatcher) {
        val existing = item("a", categoryName = "News")
        val e = env(
            iptvVod = IptvVodUiState(
                selectedSourceId = "s1",
                categories = listOf(VodCategory("c1", "News", VodKind.MOVIE)),
                selectedCategoryId = "c1",
                items = listOf(existing),
                currentPage = 1,
                hasMorePages = true,
            ),
        )
        e.vod.loadMoreIptvVodItems()
        assertTrue(e.ui.value.iptvVod.isLoadingItems)
        awaitUntil { !e.ui.value.iptvVod.isLoadingItems }
        val vod = e.ui.value.iptvVod
        assertFalse(vod.isLoadingItems)
        assertEquals(2, vod.currentPage)
        assertEquals(listOf(existing), vod.items)
        assertFalse(vod.hasMorePages)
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
        assertEquals("Sel", e.vod.resolveVodCategoryName(item(categoryId = "zz"), fromSelected))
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
        settle()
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
        settle()
        assertNull(e.ui.value.iptvVod.selectedDetail)
    }

    // ---- cross-domain entry points ----

    @Test fun cancelJobsForRestrictionDropsPendingLoad() = runTest(dispatcher) {
        val e = env(sources = listOf(source(playlistUrl = "content://x/y.m3u")))
        e.vod.selectIptvVodSource("s1")
        e.vod.cancelJobsForRestriction()
        settle()
        assertTrue(e.ui.value.iptvVod.isLoadingCategories)
        assertNull(e.ui.value.iptvVod.errorMessage)
        e.vod.clearRepoCacheForRestriction()
        assertSame(e.repos[0], e.vod.repo)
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

}
