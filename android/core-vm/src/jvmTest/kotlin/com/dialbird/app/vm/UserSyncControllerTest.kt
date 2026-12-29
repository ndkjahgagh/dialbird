package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class UserSyncControllerTest {

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class ThreadRecordingUserSyncStore(
        private val delegate: InMemorySecretStore = InMemorySecretStore(),
        private val failTimestamp: Boolean = false,
    ) : UserSyncSecretStore {
        val callThreads = CopyOnWriteArrayList<Pair<String, String>>()

        override fun getUserSyncConfig(): UserSyncConfig {
            callThreads += "get" to Thread.currentThread().name
            return delegate.getUserSyncConfig()
        }

        override fun setUserSyncConfig(config: UserSyncConfig) {
            callThreads += "set" to Thread.currentThread().name
            if (failTimestamp && config.lastSyncEpochMs > 0L) error("storage offline")
            delegate.setUserSyncConfig(config)
        }

        override fun clearUserSyncConfig() {
            callThreads += "clear" to Thread.currentThread().name
            delegate.clearUserSyncConfig()
        }
    }

    private fun emptyResponse(req: Request, code: Int): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(ByteArray(0).toResponseBody(null))
            .build()

    private fun jsonResponse(req: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    @Test
    fun concurrentTestConnectionGenGuardPreventsStaleFinallyFromClearingIsTesting(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-gen-main").apply { isDaemon = true } }
        val ioExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "usersync-gen-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val secrets = InMemorySecretStore()
            secrets.setSmbDvrConfig(
                SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "media", username = "u", password = "p"),
            )
            secrets.setUserSyncConfig(
                UserSyncConfig(
                    enabled = true,
                    backend = UserSyncBackend.SMB_NAS,
                    smbRelativePath = "DialbirdSync/sync.json",
                    syncPassphrase = "strong-passphrase-123",
                ),
            )
            val callIndex = AtomicInteger(0)
            val firstEntered = CountDownLatch(1)
            val firstRelease = CountDownLatch(1)
            val secondEntered = CountDownLatch(1)
            val secondRelease = CountDownLatch(1)

            val ui = FakeUi()
            val toasts = ToastController(parent, mainImmediate = mainDispatcher)
            val controller = UserSyncController(
                parent = parent,
                ui = ui,
                dbProvider = { error("DB not needed for connection test") },
                prefs = InMemoryPreferencesStore(),
                secretProvider = secrets,
                userSyncSecretStore = secrets,
                smbSecretStore = secrets,
                toasts = toasts,
                ioDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                smbConnectionTester = {
                    if (callIndex.incrementAndGet() == 1) {
                        firstEntered.countDown()
                        firstRelease.await(5, TimeUnit.SECONDS)
                        false
                    } else {
                        secondEntered.countDown()
                        secondRelease.await(5, TimeUnit.SECONDS)
                        true
                    }
                },
                strings = KeyTokenStrings,
            )

            val firstDeferred = async(mainDispatcher) { controller.testUserSyncConnectionNow() }
            assertTrue("first test must enter tester", firstEntered.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { ui.flow.first { it.userSyncStatus.isTesting } }

            val secondDeferred = async(mainDispatcher) { controller.testUserSyncConnectionNow() }
            assertTrue("second test must enter tester", secondEntered.await(5, TimeUnit.SECONDS))

            // Let Test #1 complete and unwind its finally block while Test #2 is still running.
            firstRelease.countDown()
            assertFalse(firstDeferred.await())

            // Test #1 must NOT clear isTesting or publish testOk = false while Test #2 is still in flight.
            assertTrue("isTesting must stay true while Test #2 runs", ui.value.userSyncStatus.isTesting)
            assertNull("stale Test #1 must not publish testOk", ui.value.userSyncStatus.testOk)

            secondRelease.countDown()
            assertTrue(secondDeferred.await())
            assertFalse(ui.value.userSyncStatus.isTesting)
            assertEquals(true, ui.value.userSyncStatus.testOk)
        } finally {
            withContext(NonCancellable) {
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    @Test
    fun clearUserSyncConfigResetsLastSyncTimestampSummaryAndError(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-clear-main").apply { isDaemon = true } }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-clear-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val secrets = InMemorySecretStore()
            val configured = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/sync",
                webDavUsername = "alice",
                webDavPassword = "secret-password",
                syncPassphrase = "correct-horse-battery",
                lastSyncEpochMs = 1_700_000_000_000L,
            )
            secrets.setUserSyncConfig(configured)
            val ui = FakeUi(
                MainUiState(
                    userSyncConfig = UserSyncController.maskSecrets(configured),
                    userSyncStatus = UserSyncStatus(
                        isConfigured = true,
                        hasPassword = true,
                        hasPassphrase = true,
                        lastSyncEpochMs = 1_700_000_000_000L,
                        lastSyncSummary = "2 profiles · 5 favorites",
                        lastSyncError = "Previous transient error",
                        testOk = true,
                        testMessage = "Reachable",
                    ),
                ),
            )
            val toasts = ToastController(parent, mainImmediate = mainDispatcher)
            val controller = UserSyncController(
                parent = parent,
                ui = ui,
                dbProvider = { error("DB not needed for clear") },
                prefs = InMemoryPreferencesStore(),
                secretProvider = secrets,
                userSyncSecretStore = secrets,
                smbSecretStore = secrets,
                toasts = toasts,
                ioDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                strings = KeyTokenStrings,
            )

            withContext(mainDispatcher) { controller.clearUserSyncConfig() }
            withTimeout(5_000) { ui.flow.first { !it.userSyncStatus.isConfigured } }

            val status = ui.value.userSyncStatus
            assertFalse(status.isConfigured)
            assertFalse(status.isSyncing)
            assertFalse(status.isTesting)
            assertFalse(status.hasPassword)
            assertFalse(status.hasPassphrase)
            assertEquals(0L, status.lastSyncEpochMs)
            assertEquals("", status.lastSyncSummary)
            assertNull(status.lastSyncError)
            assertNull(status.testOk)
            assertNull(status.testMessage)
            assertEquals(UserSyncConfig(), secrets.getUserSyncConfig())
        } finally {
            withContext(NonCancellable) {
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    @Test
    fun midFlightSyncDoesNotPublishStaleStatusAfterClearUserSyncConfig() = runClearRace(blocked = false)

    @Test
    fun blockedClearDoesNotCancelAnInFlightSynchronization() = runClearRace(blocked = true)

    @Test
    fun timestampStorageFailureStillAppliesCommittedChanges() = runClearRace(blocked = false, failTimestamp = true)

    private fun runClearRace(blocked: Boolean, failTimestamp: Boolean = false): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-usersync-clear-race-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-race-main").apply { isDaemon = true } }
        val ioExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "usersync-race-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        var okClient: OkHttpClient? = null
        var controller: UserSyncController? = null
        try {
            val remoteStorage = ConcurrentHashMap<String, String>()
            val putEntered = CountDownLatch(1)
            val putRelease = CountDownLatch(1)
            val interceptor = Interceptor { chain ->
                val req = chain.request()
                val key = req.url.encodedPath
                when (req.method) {
                    "MKCOL" -> emptyResponse(req, 201)
                    "GET" -> {
                        val existing = remoteStorage[key]
                        if (existing == null) emptyResponse(req, 404) else jsonResponse(req, 200, existing)
                    }
                    "PUT" -> {
                        putEntered.countDown()
                        putRelease.await(5, TimeUnit.SECONDS)
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        remoteStorage[key] = buf.readUtf8()
                        emptyResponse(req, 201)
                    }
                    else -> emptyResponse(req, 405)
                }
            }
            val rawOkClient = OkHttpClient.Builder().addInterceptor(interceptor).build().also { okClient = it }
            val httpClient = IptvHttpClient(rawOkClient)
            val secrets = InMemorySecretStore()
            val ui = FakeUi()
            val toasts = ToastController(parent, mainImmediate = mainDispatcher)
            val applications = AtomicInteger()
            val created = UserSyncController(
                parent = parent,
                ui = ui,
                dbProvider = { db },
                prefs = InMemoryPreferencesStore(),
                secretProvider = secrets,
                userSyncSecretStore = ThreadRecordingUserSyncStore(secrets, failTimestamp),
                onSyncApplied = { applications.incrementAndGet() },
                smbSecretStore = secrets,
                toasts = toasts,
                httpClient = httpClient,
                webDavTransport = WebDavSyncTransport(httpClient),
                ioDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                strings = KeyTokenStrings,
            )
            controller = created

            assertTrue(
                created.saveUserSyncConfig(
                    config = UserSyncConfig(
                        enabled = true,
                        backend = UserSyncBackend.WEBDAV,
                        webDavBaseUrl = "https://dav.example.com/sync",
                        webDavUsername = "alice",
                    ),
                    passwordOrToken = "secret-password",
                    passphrase = "strong-passphrase-123",
                ),
            )

            if (blocked) {
                val current = checkNotNull(parent.coroutineContext[Job])
                val owners = current.children.toList()
                val before = owners.flatMap { it.children.toList() }.toSet()
                created.syncNowWithUserRemote()
                try {
                    assertTrue("sync must enter WebDAV PUT", putEntered.await(5, TimeUnit.SECONDS))
                    val sync = (owners.flatMap { it.children.toList() } - before).filter { it.isActive }
                    assertTrue(sync.isNotEmpty())
                    ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false)) }
                    withContext(mainDispatcher) { created.clearUserSyncConfig() }
                    assertTrue("blocked clear must leave the sync active", sync.all { it.isActive })
                    assertTrue(ui.value.userSyncStatus.isConfigured)
                } finally {
                    putRelease.countDown()
                }
                return@runBlocking
            }
            val syncDeferred = async(ioDispatcher) { created.syncNowWithUserRemoteAsync() }
            assertTrue("sync must enter WebDAV PUT", putEntered.await(5, TimeUnit.SECONDS))

            if (failTimestamp) {
                putRelease.countDown()
                assertTrue(syncDeferred.await() is UserSyncResult.Success)
                assertEquals(1, applications.get())
                assertEquals(0L, secrets.getUserSyncConfig().lastSyncEpochMs)
                assertTrue(ui.value.userSyncStatus.lastSyncSummary.isNotEmpty())
                assertFalse(ui.value.userSyncStatus.lastSyncError.isNullOrBlank())
                assertFalse(ui.value.userSyncStatus.isSyncing)
                return@runBlocking
            }

            // User clears sync config while the upload is mid-flight.
            withContext(mainDispatcher) { created.clearUserSyncConfig() }
            withTimeout(5_000) { ui.flow.first { !it.userSyncStatus.isConfigured } }
            putRelease.countDown()

            val result = syncDeferred.await()
            assertTrue("sync upload itself finished", result is UserSyncResult.Success)
            val status = ui.value.userSyncStatus
            assertFalse(status.isConfigured)
            assertFalse(status.isSyncing)
            assertEquals("cleared config must not retain sync timestamp", 0L, status.lastSyncEpochMs)
            assertEquals("cleared config must not retain sync summary", "", status.lastSyncSummary)
            assertNull(status.lastSyncError)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDispatcher) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDispatcher.close()
                ioDispatcher.close()
                mainExec.shutdownNow()
                ioExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun saveAndClearUserSyncConfigPerformKeystoreIoStrictlyOffMainThread(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-strict-main").apply { isDaemon = true } }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-strict-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val baseSecrets = InMemorySecretStore()
            val recordingStore = ThreadRecordingUserSyncStore(baseSecrets)
            val ui = FakeUi()
            val toasts = ToastController(parent, mainImmediate = mainDispatcher)
            val controller = UserSyncController(
                parent = parent,
                ui = ui,
                dbProvider = { error("DB not needed") },
                prefs = InMemoryPreferencesStore(),
                secretProvider = baseSecrets,
                userSyncSecretStore = recordingStore,
                smbSecretStore = baseSecrets,
                toasts = toasts,
                ioDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                strings = KeyTokenStrings,
            )

            val saved = withContext(mainDispatcher) {
                controller.saveUserSyncConfig(
                    config = UserSyncConfig(
                        enabled = true,
                        backend = UserSyncBackend.WEBDAV,
                        webDavBaseUrl = "https://dav.example.com/sync",
                        webDavUsername = "alice",
                    ),
                    passwordOrToken = "secret-password",
                    passphrase = "strong-passphrase-123",
                )
            }
            assertTrue(saved)
            val alice = controller.userSyncConfig.copy(lastSyncEpochMs = 101L)
            assertTrue(controller.saveUserSyncConfig(alice))
            assertEquals(101L, controller.userSyncStatus.lastSyncEpochMs)
            ui.update { it.copy(userSyncStatus = it.userSyncStatus.copy(lastSyncSummary = "alice")) }
            assertTrue(controller.saveUserSyncConfig(alice.copy(webDavUsername = "bob"), passwordOrToken = "new-password"))
            assertEquals(0L, controller.userSyncStatus.lastSyncEpochMs)
            assertEquals("", controller.userSyncStatus.lastSyncSummary)
            assertEquals(0L, baseSecrets.getUserSyncConfig().lastSyncEpochMs)

            withContext(mainDispatcher) {
                controller.clearUserSyncConfig()
            }
            withTimeout(5_000) { ui.flow.first { !it.userSyncStatus.isConfigured } }

            assertTrue("expected keystore calls to be recorded", recordingStore.callThreads.isNotEmpty())
            assertTrue(
                "Keystore get/set/clear must NEVER run on Main thread: ${recordingStore.callThreads}",
                recordingStore.callThreads.none { (_, threadName) -> threadName.startsWith("usersync-strict-main") },
            )
            assertTrue(
                "Keystore get/set/clear must run on IO thread: ${recordingStore.callThreads}",
                recordingStore.callThreads.all { (_, threadName) -> threadName.startsWith("usersync-strict-io") },
            )
        } finally {
            withContext(NonCancellable) {
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    @Test
    fun parentalLockedAndLockedProfilePickerBlockSaveAndClear(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-guard-main").apply { isDaemon = true } }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "usersync-guard-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val baseSecrets = InMemorySecretStore()
            val recordingStore = ThreadRecordingUserSyncStore(baseSecrets)
            val ui = FakeUi(
                MainUiState(parent = ParentRules(enabled = true, unlocked = false)),
            )
            val toasts = ToastController(parent, mainImmediate = mainDispatcher)
            val controller = UserSyncController(
                parent = parent,
                ui = ui,
                dbProvider = { error("DB not needed") },
                prefs = InMemoryPreferencesStore(),
                secretProvider = baseSecrets,
                userSyncSecretStore = recordingStore,
                smbSecretStore = baseSecrets,
                toasts = toasts,
                ioDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                strings = KeyTokenStrings,
            )

            assertFalse(
                controller.saveUserSyncConfig(
                    config = UserSyncConfig(
                        enabled = true,
                        backend = UserSyncBackend.WEBDAV,
                        webDavBaseUrl = "https://dav.example.com/sync",
                        syncPassphrase = "strong-passphrase-123",
                    ),
                ),
            )
            withContext(mainDispatcher) { controller.clearUserSyncConfig() }
            withContext(ioDispatcher) {} // Let any wrongly queued clear run before the rules change.

            // Cold-start locked profile placeholder must also block mutations.
            ui.update {
                it.copy(
                    parent = ParentRules(enabled = false),
                    activeProfile = UserProfileEntity(
                        id = ProfileController.LOCKED_PROFILE_ID,
                        name = "Locked",
                        isKidsProfile = true,
                    ),
                )
            }
            assertFalse(
                controller.saveUserSyncConfig(
                    config = UserSyncConfig(
                        enabled = true,
                        backend = UserSyncBackend.WEBDAV,
                        webDavBaseUrl = "https://dav.example.com/sync",
                        syncPassphrase = "strong-passphrase-123",
                    ),
                ),
            )
            withContext(mainDispatcher) { controller.clearUserSyncConfig() }
            withContext(ioDispatcher) {} // Let any wrongly queued clear run first.

            assertTrue("blocked callers must never touch secret store", recordingStore.callThreads.isEmpty())
        } finally {
            withContext(NonCancellable) {
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }
}
