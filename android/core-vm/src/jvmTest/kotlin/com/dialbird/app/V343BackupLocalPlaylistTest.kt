package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VmStringKey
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * D-03 review: a restored backup is untrusted input. A local-playlist reference naming another machine (UNC path,
 * `file://host/...`) must be rejected WITHOUT probing the file system (which would open an SMB session and offer the
 * user's NTLM credentials to that host), and the probe for ordinary local paths must not run on the caller's thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class V343BackupLocalPlaylistTest {
    private val mainThreadName = "dialbird-v343-backup-main"
    private val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, mainThreadName).apply { isDaemon = true } }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()
    private val ioThreadPrefix = "dialbird-v343-backup-io-"
    private val ioCounter = AtomicInteger(0)
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, ioThreadPrefix + ioCounter.incrementAndGet()).apply { isDaemon = true }
    }
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
        runCatching { ioDispatcher.close() }
        ioExecutor.shutdownNow()
    }

    private class IdleEngine : PlaybackEngine {
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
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
    }

    /**
     * Records every local-document probe (and its thread) instead of touching the file system. [chosen] stands for the
     * references the user picked or typed in the source editor on this device (and that are still readable).
     */
    private class ProbeRecordingHost(
        private val chosen: Set<String> = emptySet(),
        private val delegate: StorePlatformHost = JvmStorePlatformHost(),
    ) : StorePlatformHost by delegate {
        val probes = CopyOnWriteArrayList<Pair<String, String>>()
        val choiceChecks = CopyOnWriteArrayList<String>()
        override fun hasPersistedReadUriPermission(uriString: String): Boolean {
            probes += uriString to Thread.currentThread().name
            return uriString in chosen
        }
        override fun hasRecordedLocalDocumentChoice(uriString: String): Boolean {
            choiceChecks += uriString
            return uriString in chosen
        }
    }

    private fun backupWithPlaylist(playlistUrl: String, passphrase: String): String {
        val source = PlaylistSourceEntity(
            id = "src_local_m3u",
            name = "Local list",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val secrets = InMemorySecretStore().apply { setSecrets(source.id, SourceSecrets(playlistUrl = playlistUrl)) }
        return ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = listOf(source),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
        ), passphrase)
    }

    private fun withStore(
        chosen: Set<String> = emptySet(),
        block: suspend (DialbirdStore, ProbeRecordingHost) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v343-backup-local-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val offlineClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw IOException("Offline test") }.build()
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("modules_configured", true)
                    putBoolean("onboarding_completed", true)
                }
            }
            val host = ProbeRecordingHost(chosen)
            val created = DialbirdStore(
                httpClient = IptvHttpClient(offlineClient),
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                playbackEngine = IdleEngine(),
                storePlatform = host,
                espnFetcher = EspnFetcher { _, _, _, _, _ ->
                    EspnFetchSnapshot(
                        scoreboardEventsByLeague = emptyMap(),
                        teamSchedules = emptyMap(),
                        allEvents = emptyList(),
                        scoresStale = false,
                        lastSuccessEpochSec = 0.0,
                    )
                },
                mainImmediate = testDispatcher,
                ioDispatcher = ioDispatcher,
            )
            store = created
            block(created, host)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parentScope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
                )
            } finally {
                offlineClient.shutdownForTest()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun backupWithRemoteSharePlaylistIsRejectedWithoutProbingTheShare() = withStore { store, host ->
        val passphrase = "backup-passphrase-99"
        for (remote in listOf(
            "\\\\192.168.1.50\\share\\x.m3u",
            "file://192.168.1.50/share/x.m3u",
            "file:////192.168.1.50/share/x.m3u",
            // Percent-encoded separators decode to the same UNC path inside File(URI) / Paths.get(URI).
            "file:///%5C%5C192.168.1.50%5Cshare%5Cx.m3u",
            "file://%5C%5C192.168.1.50/share/x.m3u",
            "file:%2F%2F192.168.1.50/share/x.m3u",
            "file:/%2F%2F192.168.1.50/share/x.m3u",
        )) {
            val backup = backupWithPlaylist(remote, passphrase)
            val err = assertFailsWith<Exception>(remote) {
                withContext(testDispatcher) { store.importBackupJson(backup, passphrase = passphrase) }
            }
            assertEquals(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC.name, err.message, remote)
        }
        assertTrue(host.probes.isEmpty(), "remote shares must never reach the file-system probe: ${host.probes}")
    }

    @Test
    fun backupLocalPlaylistProbeRunsOnTheIoDispatcher() = withStore { store, host ->
        val passphrase = "backup-passphrase-99"
        val local = "C:\\Users\\me\\Playlists\\list.m3u"
        val backup = backupWithPlaylist(local, passphrase)
        val err = assertFailsWith<Exception> {
            withContext(testDispatcher) { store.importBackupJson(backup, passphrase = passphrase) }
        }
        assertEquals(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC.name, err.message)
        assertEquals(listOf(local), host.probes.map { it.first })
        assertTrue(host.probes.all { it.second.startsWith(ioThreadPrefix) }, "probe must run on the IO dispatcher: ${host.probes}")
    }

    @Test
    fun networkSharePlaylistTheUserChoseOnThisDeviceCanBeRestored() {
        val chosenShare = "\\\\192.168.1.50\\share\\list.m3u"
        withStore(chosen = setOf(chosenShare)) { store, host ->
            val passphrase = "backup-passphrase-99"
            // Another share (or the same share spelled differently) is still refused without any probe.
            for (other in listOf("\\\\192.168.1.51\\share\\list.m3u", "file://192.168.1.50/share/list.m3u")) {
                val err = assertFailsWith<Exception>(other) {
                    withContext(testDispatcher) { store.importBackupJson(backupWithPlaylist(other, passphrase), passphrase = passphrase) }
                }
                assertEquals(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC.name, err.message, other)
            }
            assertTrue(host.probes.isEmpty(), "unchosen shares must never reach the file-system probe: ${host.probes}")
            // The share the user typed in the source editor passes, and is only then resolved (off the main thread).
            withContext(testDispatcher) { store.importBackupJson(backupWithPlaylist(chosenShare, passphrase), passphrase = passphrase) }
            assertEquals(listOf(chosenShare), host.probes.map { it.first })
            assertTrue(host.probes.all { it.second.startsWith(ioThreadPrefix) }, "probe must run on the IO dispatcher: ${host.probes}")
            assertTrue(chosenShare in host.choiceChecks)
        }
    }
}
