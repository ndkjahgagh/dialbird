package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.forgetCachedCompanionServerIdentity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Resetting pairing from the desktop app must take effect in a companion server that is already running. */
class CompanionPairingResetTest {

    private fun withServer(block: (WindowsPlatformPaths, LanDvrCompanionServer) -> Unit) {
        val tempDir = Files.createTempDirectory("dialbird-pairing-reset-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        )
        try {
            runBlocking { seedCompanionOwner(paths) }
            block(paths, server)
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    private fun statusCode(client: OkHttpClient, base: String, bearer: String): Int = client.newCall(
        Request.Builder().url("$base/api/dvr/status").header("Authorization", "Bearer $bearer").get().build(),
    ).execute().use { it.code }

    private fun pairCode(client: OkHttpClient, base: String, secret: String): Int = client.newCall(
        Request.Builder()
            .url("$base/api/dvr/pair")
            .post("""{"label":"Phone","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
            .build(),
    ).execute().use { it.code }

    @Test
    fun resetFromAnotherStoreRevokesDevicesAndOldSecretInRunningServer() = withServer { paths, server ->
        val base = "https://127.0.0.1:${server.start()}"
        val client = createPinnedClient(server.fingerprint)
        val oldSecret = server.pairingSecret()
        val bearer = pairBearerToken(client, base, oldSecret)
        assertEquals(200, statusCode(client, base, bearer))

        // The desktop app uses its own store instance over the same vault file.
        val newSecret = WindowsTlsKeyStore(paths.asDesktopPaths()).rotateCompanionPairingSecret(clearClients = true)

        assertNotEquals(oldSecret, newSecret)
        assertEquals(401, statusCode(client, base, bearer))
        assertEquals(403, pairCode(client, base, oldSecret))
        val fresh = pairBearerToken(client, base, newSecret)
        assertEquals(200, statusCode(client, base, fresh))
        assertEquals(401, statusCode(client, base, bearer))
    }

    @Test
    fun runningServerNoticesAReplacedTlsKeyVaultAndServesTheNewIdentityAfterARestart() = withServer { paths, server ->
        server.start()
        val oldFingerprint = server.fingerprint
        assertTrue(server.isIdentityCurrent())
        val desktopPaths = paths.asDesktopPaths()
        val tlsKeys = desktopPaths.tlsKeysFile
        val appStore = WindowsTlsKeyStore(desktopPaths)
        assertFalse("A readable key vault must be kept", appStore.replaceUnreadableTlsKeyVault())

        tlsKeys.writeText("not a vault")
        assertTrue("An unreadable vault alone must not interrupt a running server", server.isIdentityCurrent())
        assertTrue(appStore.replaceUnreadableTlsKeyVault())
        appStore.registerGlobally()
        forgetCachedCompanionServerIdentity()
        PairingTls.loadOrCreateCompanionServerIdentity()

        assertFalse(server.isIdentityCurrent())
        assertEquals("not a vault", tlsKeys.parentFile.listFiles()!!.single { ".unreadable." in it.name }.readText())
        LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        ).use { restarted ->
            val base = "https://127.0.0.1:${restarted.start()}"
            assertNotEquals(oldFingerprint, restarted.fingerprint)
            assertTrue(restarted.isIdentityCurrent())
            val client = createPinnedClient(restarted.fingerprint)
            assertEquals(200, statusCode(client, base, pairBearerToken(client, base, restarted.pairingSecret())))
        }
    }

    @Test
    fun daemonRestartsTheServerAndItsAdvertisementWhenTheIdentityChanges() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val events = CopyOnWriteArrayList<String>()
        val firstIsCurrent = AtomicBoolean(true)
        val starts = AtomicInteger(0)
        val readvertised = CompletableDeferred<Unit>()
        try {
            val handles = DvrAgentRunner.startDaemonSession(
                scope = scope,
                companionFactory = {
                    val id = starts.incrementAndGet()
                    object : DvrAgentRunner.DaemonCompanionHandle {
                        override val fingerprint = "FP$id"
                        override fun start(): Int = 44993.also { events.add("start:$id") }
                        override fun close() {
                            events.add("close:$id")
                        }
                        override fun isIdentityCurrent(): Boolean = id != 1 || firstIsCurrent.get()
                    }
                },
                mdnsFactory = { _, fingerprint ->
                    object : DvrAgentRunner.DaemonMdnsHandle {
                        override fun start() {
                            events.add("mdns:$fingerprint")
                            if (fingerprint == "FP2") readvertised.complete(Unit)
                        }
                        override fun close() {
                            events.add("mdns-close:$fingerprint")
                        }
                    }
                },
                recoverAction = {},
                identityCheckMs = 10L,
            )
            assertEquals("FP1", handles.companion?.fingerprint)
            firstIsCurrent.set(false)
            withTimeout(5_000L) { readvertised.await() }
            assertEquals(listOf("start:1", "mdns:FP1", "mdns-close:FP1", "close:1", "start:2", "mdns:FP2"), events.toList())
            assertEquals("FP2", handles.companion?.fingerprint)

            handles.mdns?.close()
            handles.companion?.close()
            assertEquals(listOf("mdns-close:FP2", "close:2"), events.takeLast(2))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resetEndsAStreamThatIsAlreadyPlaying() = withServer { paths, server ->
        val length = 96L * 1024L * 1024L
        val recDir = paths.dvrRecordingDir("rec_reset_1").apply { mkdirs() }
        val media = File(recDir, "part-000.ts")
        media.writeBytes(ByteArray(376) { idx -> if (idx % 188 == 0) 0x47 else 0x22 })
        RandomAccessFile(media, "rw").use { it.setLength(length) }
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            runBlocking {
                db.recordingDao().upsert(
                    Recording(
                        id = "rec_reset_1",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Ch 1",
                        groupKey = "News",
                        feedKey = "ch1",
                        title = "Long Recording",
                        startMs = 1_000L,
                        endMs = 2_000L,
                        status = Recording.COMPLETE,
                    ),
                )
            }
        } finally {
            db.close()
        }
        val base = "https://127.0.0.1:${server.start()}"
        val client = createPinnedClient(server.fingerprint)
        val bearer = pairBearerToken(client, base, server.pairingSecret())

        client.newCall(
            Request.Builder()
                .url("$base/api/dvr/recordings/rec_reset_1/stream")
                .header("Authorization", "Bearer $bearer")
                .get()
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val input = resp.body!!.byteStream()
            val buffer = ByteArray(64 * 1024)
            var received = input.read(buffer).toLong()
            assertTrue(received > 0L)

            WindowsTlsKeyStore(paths.asDesktopPaths()).rotateCompanionPairingSecret(clearClients = true)

            // Reading at about 6 MB/s keeps the transfer going far longer than the one-second revocation check.
            try {
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    received += read
                    Thread.sleep(10L)
                }
            } catch (_: IOException) {
                // The server closed the connection before the advertised length was sent.
            }
            assertTrue("A revoked device received the whole recording", received < length)
        }
    }

    @Test
    fun pairingThatOverlapsAResetIsRefused() = withServer { paths, _ ->
        val store = WindowsTlsKeyStore(paths.asDesktopPaths())
        val checkedSecret = store.getOrCreateCompanionPairingSecret()
        val device = PairedCompanionClient(
            clientId = "phone-1",
            label = "Phone",
            certSha256Fingerprint = null,
            bearerToken = "token-1",
            createdAtMs = 1L,
        )

        val newSecret = store.rotateCompanionPairingSecret(clearClients = true)

        assertFalse(store.upsertPairedClient(device, requiredPairingSecret = checkedSecret))
        assertTrue(store.listPairedClients().isEmpty())
        assertTrue(store.upsertPairedClient(device, requiredPairingSecret = newSecret))
        assertEquals(listOf(device), store.listPairedClients())
    }
}
