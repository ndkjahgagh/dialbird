package com.dialbird.app

import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanPhoneSession
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.store.LanPhoneRemote
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanPhoneRemoteTest {
    private val game = ChannelEntity("private-id", "provider", "https://example.invalid/stream", title = "Game A")
    private val other = game.copy(channelId = "second-private-id", title = "Game B")
    private val source = PlaylistSourceEntity("provider", "Hidden source name", "M3U_PLAYLIST", "RAW_PROVIDER_SMART_FILTER")

    private fun DialbirdStore.seed() {
        val hidden = game.copy(channelId = "hidden", title = "Game Secret")
        uiStateHolder.update {
            it.copy(
                sources = listOf(source),
                activeSection = NavSection.SETTINGS,
                visibleChannels = listOf(game, other, hidden),
                allEnabledChannels = listOf(game, other, hidden),
                channelPrefs = mapOf("hidden" to ChannelPrefEntity("hidden", hidden = true)),
                isHostForeground = true, showOnboardingOverlay = false, showProfilePicker = false,
            )
        }
    }

    private fun DialbirdStore.watch(engine: StoreTestPlaybackEngine, ch: ChannelEntity, gen: Long) {
        activeTarget = ActivePlaybackTarget.LiveChannel(ch, emptyList(), 0, null, null)
        singlePlayback.activePlaybackOwnerProfileId = uiState.value.activeProfile.id
        uiStateHolder.update { it.copy(singlePlayer = ActivePlaybackState(
            isSinglePlayerOpen = true, activeChannelId = ch.channelId, activeSourceId = ch.sourceId, title = ch.title,
        )) }
        engine.seedSlotState(PlayerSlotState(
            slotId = 0, channelId = ch.channelId, prepGen = gen, isPlaying = true, playWhenReady = true,
            status = SlotPlaybackStatus.READY,
            audioTracks = listOf(MediaTrackOption(0, 0, "English", "en", false, 1, trackId = "private-track")),
        ))
    }

    @Test fun searchIsReadOnlyAndCannotLeakOrTuneStaleResults() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        store.seed()
        val remote = LanPhoneRemote(store)
        val request = """{"op":"search","q":"game"}"""
        val before = store.uiState.value
        val text = checkNotNull(remote.execute(request) { true })
        assertEquals(before.activeSection, store.uiState.value.activeSection)
        assertTrue(engine.openCalls.isEmpty())
        assertFalse(text.contains("private-id") || text.contains("provider") || text.contains("example.invalid"))
        assertFalse(text.contains("Game Secret"))
        val data = Json.parseToJsonElement(text).jsonObject
        val rows = data.getValue("rows").jsonArray
        assertEquals(2, rows.size)
        val handle = rows.first().jsonObject.getValue("handle")
        val version = data.getValue("version")
        store.uiStateHolder.update { it.copy(catalogRevision = it.catalogRevision + 1) }
        val tune = """{"op":"tune","version":$version,"handle":$handle}"""
        assertTrue(checkNotNull(remote.execute(tune) { true }).contains("stale"))
        assertTrue(engine.openCalls.isEmpty())
        store.uiStateHolder.update { it.copy(parent = ParentRules(enabled = true, unlocked = false)) }
        assertNull(remote.execute(request) { true })
    }

    @Test fun guideFavoritesAndVisibilityInvalidateHandlesEvenWithoutCatalogReload() =
        runIsolatedStoreTest { store, _, engine, _, _, _ ->
            store.seed()
            val remote = LanPhoneRemote(store)
            suspend fun result(body: String) = Json.parseToJsonElement(checkNotNull(remote.execute(body) { true })).jsonObject
            suspend fun search() = result("""{"op":"search","q":"Game A"}""")
            suspend fun poll() = result("""{"op":"state"}""")
            val initial = search()
            assertEquals("false", initial.getValue("canAdd").jsonPrimitive.content)
            val version = initial.getValue("version")
            val handle = initial.getValue("rows").jsonArray.first().jsonObject.getValue("handle")
            val add = result("""{"op":"add","version":$version,"handle":$handle}""")
            assertEquals("unavailable", add.getValue("error").jsonPrimitive.content)
            assertTrue(store.uiState.value.multiView.tileChannels.isEmpty())
            store.uiStateHolder.update { it.copy(epgRevision = it.epgRevision + 1) }
            val changed = poll()
            assertFalse(initial.getValue("catalog") == changed.getValue("catalog"))
            val tune = result("""{"op":"tune","version":$version,"handle":$handle}""")
            assertEquals("false", tune.getValue("ok").jsonPrimitive.content)
            assertTrue(engine.openCalls.isEmpty())
            val beforeFavorite = search()
            store.uiStateHolder.update { it.copy(favoriteChannelIds = setOf(game.channelId)) }
            assertFalse(beforeFavorite.getValue("catalog") == poll().getValue("catalog"))
            val beforeHide = search()
            store.uiStateHolder.update {
                it.copy(channelPrefs = it.channelPrefs + (game.channelId to ChannelPrefEntity(game.channelId, hidden = true)))
            }
            assertFalse(beforeHide.getValue("catalog") == poll().getValue("catalog"))
            assertTrue(search().getValue("rows").jsonArray.isEmpty())
        }

    @Test fun delayedPauseCannotTargetANewGameOrNewPreparation() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        store.seed()
        store.watch(engine, game, 1L)
        val remote = LanPhoneRemote(store)
        suspend fun state() = Json.parseToJsonElement(checkNotNull(remote.execute("""{"op":"state"}""") { true })).jsonObject
        val first = state()
        assertEquals("Game A", first.getValue("now").jsonPrimitive.content)
        assertFalse(first.toString().contains("private-track"))
        val version = first.getValue("version")
        val pause = """{"op":"pause","version":$version}"""
        store.watch(engine, game, 2L)
        assertTrue(checkNotNull(remote.execute(pause) { true }).contains("stale"))
        store.watch(engine, other, 3L)
        assertTrue(checkNotNull(remote.execute(pause) { true }).contains("stale"))
        assertTrue(engine.slots.value.getValue(0).isPlaying)
        val current = state().getValue("version")
        remote.execute("""{"op":"audio","index":0,"version":$current}""") { true }
        assertEquals(TrackType.AUDIO to "private-track", engine.trackCalls.last())
        remote.execute("""{"op":"pause","version":$current}""") { true }
        assertTrue(store.uiState.value.singlePlayer.isPaused)
        store.uiStateHolder.update { it.copy(activeProfile = it.activeProfile.copy(id = "another")) }
        assertNull(remote.execute("""{"op":"state"}""") { true })
    }

    private class Platform : LanPlatform, LanOnboardingEndpoint {
        override var isRunning = false
        override var currentGeneration = 0L
        override val boundHostIp = "192.168.1.10"
        override val activePin = "123456"
        override val certificateFingerprint = "00"
        lateinit var session: LanPhoneSession
        override fun resolveLocalLanIp() = boundHostIp
        override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
        override fun readAssetText(assetName: String) = if (assetName == "lan_remote.html") "remote" else "editor"
        override fun storedLanguageTag() = "en"
        override fun activeLocaleTag() = "en"
        override fun discoverSharingTvs(): List<DiscoveredCloneTv> = emptyList()
        override fun probeServerCertificateFingerprint(host: String, port: Int) = ""
        override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String) = ""
        override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint = this
        override fun setDefaultLanguage(langTag: String) = Unit
        override fun start(scope: CoroutineScope, port: Int, bindHostIp: String?, langTag: String?,
            cloneExportMode: Boolean, cloneIncludeCredentials: Boolean): Int {
            currentGeneration++
            isRunning = true
            return port
        }
        override fun startPhoneRemote(scope: CoroutineScope, bindHostIp: String, langTag: String, session: LanPhoneSession): Int {
            this.session = session
            return start(scope, 8888, bindHostIp, langTag, false, false)
        }
        override fun stop(notifyTimeout: Boolean) { isRunning = false; currentGeneration++ }
        override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
            if (currentGeneration == expectedGen) stop(notifyTimeout)
        }
    }

    @Test fun onlyPairedPhoneSurvivesNavigationAndDisconnectDoesNotStopPlayback() {
        val platform = Platform()
        runIsolatedStoreTest(lanPlatform = platform) { store, _, engine, _, _, _ ->
            store.seed()
            store.startLanOnboarding()
            assertTrue(awaitCondition { store.uiState.value.lanSetup.isActive })
            store.selectSection(NavSection.TV_GUIDE)
            assertTrue(awaitCondition { !platform.isRunning })
            store.selectSection(NavSection.SETTINGS)
            store.startPhoneRemote()
            assertTrue(awaitCondition { store.uiState.value.lanSetup.isActive })
            val session = platform.session
            assertEquals("remote", session.page)
            assertTrue(session.pair())
            assertEquals("", store.uiState.value.lanSetup.pin)
            store.selectSection(NavSection.TV_GUIDE)
            assertTrue(platform.isRunning)
            val rows = Json.parseToJsonElement(checkNotNull(session.command("""{"op":"search","q":"Game A"}"""))).jsonObject
            val handle = rows.getValue("rows").jsonArray.first().jsonObject.getValue("handle")
            val version = rows.getValue("version")
            // Tune resolves the stream asynchronously. Exercise that actual open instead of
            // replacing its slot with a synthetic playing slot that can race the pending open.
            engine.autoEmitReadyOnOpen = true
            val result = checkNotNull(session.command("""{"op":"tune","version":$version,"handle":$handle}"""))
            assertEquals("true", Json.parseToJsonElement(result).jsonObject.getValue("ok").jsonPrimitive.content)
            assertTrue("TV must start the requested stream", awaitCondition {
                engine.slots.value[0]?.let { it.channelId == game.channelId && it.isPlaying } == true
            })
            assertEquals(game.channelId, store.uiState.value.singlePlayer.activeChannelId)
            val generation = engine.slots.value.getValue(0).prepGen
            session.disconnect()
            assertTrue(awaitCondition { !platform.isRunning })
            assertNull(session.command("""{"op":"state"}"""))
            assertEquals(generation, engine.slots.value.getValue(0).prepGen)
            assertTrue(engine.slots.value.getValue(0).isPlaying)
            assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        }
    }
}
