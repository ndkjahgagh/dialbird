package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WaveP31B2CoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    // ==================== M77: IPTV VOD resume rebuilds custom UA/Referer & handles blank Stalker ref ====================

    @Test
    fun m77_resumeVodDownloadUsesIptvResolverAndFailsGracefullyOnBlankStalkerRef() = runBlocking {
        val db = newInMemoryDb()
        val tempDir = Files.createTempDirectory("wave_p31b2_m77_").toFile()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep31b2-m77")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: VodDownloadController? = null
        try {
            val seenUa = java.util.concurrent.CopyOnWriteArrayList<String>()
            val seenHeaders = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = tempDir.absolutePath.toPath(),
                ioDispatcher = Dispatchers.IO,
                usableSpaceBytesProvider = { -1L },
                streamOpener = { url, ua, hdrs, _ ->
                    seenUa += ua
                    seenHeaders += hdrs
                    HttpBufferedResponse(
                        source = Buffer().write(ByteArray(32) { 0x61 }),
                        code = 200,
                        finalUrl = url,
                        contentLength = 32L,
                    )
                },
            )
            val uiFlow = MutableStateFlow(MainUiState())
            val uiAccess = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) {
                    uiFlow.update(transform)
                }
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = uiAccess,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(),
                platform = VodDownloadPlatformHost.NoOp,
                toasts = ToastController(scope, mainDisp),
                playback = object : com.dialbird.app.vm.core.PlaybackHost {
                    override val activeTarget: ActivePlaybackTarget? = null
                    override fun isSinglePlayerOpen() = false
                    override fun closeSinglePlayer() = Unit
                    override fun openChannelInSinglePlayer(channel: com.dialbird.app.data.db.ChannelEntity, gameId: String?) = Unit
                    override fun slot0PositionMs(): Long? = null
                    override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
                },
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = mgr,
                iptvResumeRequestResolver = { entry ->
                    if (entry.downloadId == "dl_custom_ua") {
                        ResolvedPlaybackRequest(
                            url = "https://cdn.example.com/movie.mp4",
                            userAgent = "CustomProviderUA/9.0",
                            headers = mapOf("Referer" to "https://portal.example.com/"),
                        )
                    } else {
                        null
                    }
                },
            ).also { controller = it }

            // 1) IPTV row with resolver -> sends custom UA & Referer and completes
            mgr.enqueue("dl_custom_ua", sourceId = "src1", itemKind = "iptv_movie", itemId = "m1", title = "CustomUA", streamRef = "https://cdn.example.com/movie.mp4")
            db.vodDownloadDao().updateProgress("dl_custom_ua", 0L, 32L, VodDownloadEntity.STATUS_PAUSED, "", 1L)
            withContext(mainDisp) { ctrl.resumeVodDownload("dl_custom_ua") }
            withTimeout(5_000L) {
                while (db.vodDownloadDao().getById("dl_custom_ua")?.status != VodDownloadEntity.STATUS_COMPLETED) {
                    delay(10)
                }
            }
            assertEquals(listOf("CustomProviderUA/9.0"), seenUa.toList())
            assertEquals("https://portal.example.com/", seenHeaders.single()["Referer"])

            // 2) Stalker row with blank streamRef and null resolver -> explicit user-friendly message
            mgr.enqueue("dl_stalker_cold", sourceId = "src_stk", itemKind = "iptv_movie", itemId = "s1", title = "StalkerFilm", streamRef = "")
            db.vodDownloadDao().updateProgress("dl_stalker_cold", 0L, -1L, VodDownloadEntity.STATUS_PAUSED, "", 1L)
            withContext(mainDisp) { ctrl.resumeVodDownload("dl_stalker_cold") }
            withTimeout(5_000L) {
                while (db.vodDownloadDao().getById("dl_stalker_cold")?.status != VodDownloadEntity.STATUS_FAILED) {
                    delay(10)
                }
            }
            val failedStalker = db.vodDownloadDao().getById("dl_stalker_cold")!!
            assertTrue(failedStalker.errorDetail.contains("Open the title in On Demand"))
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
            )
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
