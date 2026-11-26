package com.dialbird.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.PairingTls
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PairingTlsTest {
    @Test fun androidKeystoreIdentityMatchesTheDisplayedCertificateFingerprint() = runBlocking {
        val (server, expectedFingerprint) = PairingTls.createServer()
        server.use {
            val loopback = InetAddress.getLoopbackAddress()
            server.bind(InetSocketAddress(loopback, 0))
            server.soTimeout = 5000
            val serve = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    (socket as SSLSocket).startHandshake()
                    socket.getOutputStream().write(42)
                }
            }
            val ctx = pinnedContext(expectedFingerprint)
            ctx.socketFactory.createSocket(loopback, server.localPort).use { socket ->
                socket.soTimeout = 5000
                (socket as SSLSocket).startHandshake()
                assertEquals(42, socket.getInputStream().read())
            }
            serve.await()
        }
    }
    @Test fun failedSaveReturnsAnErrorAndAllowsAnotherSubmission() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val host = LanOnboardingServer.resolveLocalLanIp(context)
        assumeTrue("Pairing requires a LAN interface", host.isNotBlank() && host != "127.0.0.1" && host != "::1")
        val attempts = AtomicInteger()
        val server = LanOnboardingServer(
            onAddSource = { source, secrets ->
                if (source.sourceType == "STALKER") {
                    assertEquals("https://portal.example/c/", secrets.portalUrl)
                    assertEquals("00:1A:79:00:00:01", secrets.portalMac)
                    assertEquals("", secrets.xtreamBaseUrl)
                }
                if (attempts.incrementAndGet() == 1) throw IOException("Simulated persistence failure")
                "Saved"
            },
            onImportBackupJson = { error("Unexpected restore") },
        )
        val port = server.start(this, port = 0, bindHostIp = host)
        try {
            val client = pinnedContext(server.certificateFingerprint)
            val playlist = """{"preset":"m3u","playlistUrl":"https://example.invalid/catalog.m3u"}"""
            val portal = """{"preset":"stalker","portalUrl":"https://portal.example/c/","portalMac":"00:1A:79:00:00:01"}"""
            fun submit(payload: String): Int = client.socketFactory.createSocket(host, port).use { socket ->
                socket.soTimeout = 5_000
                val body = payload.toByteArray(Charsets.UTF_8)
                val headers = listOf("POST /api/source HTTP/1.1", "Host: $host:$port",
                    "X-Setup-Pin: ${server.activePin}", "Content-Type: application/json",
                    "Content-Length: ${body.size}", "Connection: close", "", "").joinToString("\r\n")
                socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(body); flush() }
                socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
            }
            assertEquals(503, submit(playlist))
            assertEquals(200, submit(playlist))
            assertEquals(400, submit(portal.replace("00:1A:79:00:00:01", "invalid")))
            assertEquals(200, submit(portal))
            assertEquals(3, attempts.get())
        } finally {
            server.stop(notifyTimeout = false)
        }
    }

    private fun pinnedContext(expectedFingerprint: String): SSLContext {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
                if (fingerprint != expectedFingerprint) throw CertificateException("Unexpected pairing identity")
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
    }
}
