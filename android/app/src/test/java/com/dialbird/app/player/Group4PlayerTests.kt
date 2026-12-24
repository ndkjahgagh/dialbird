package com.dialbird.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.RecordingDiskSpacePolicy
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

@UnstableApi
class Group4PlayerTests {

    private fun testDataSpec(position: Long = 0L): DataSpec {
        // Plain JVM tests use returnDefaultValues stubs where Uri.EMPTY is null and Uri() is package-private.
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        val spec = alloc.invoke(unsafe, DataSpec::class.java) as DataSpec
        DataSpec::class.java.getDeclaredField("position").apply { isAccessible = true }.setLong(spec, position)
        return spec
    }

    private class FakeDataSource(
        private val bytes: ByteArray,
        private val maxChunkBytes: Int = 16 * 1024,
        private val failAfterBytes: Int = Int.MAX_VALUE,
    ) : DataSource {
        var readCalls = 0
        var totalTransferred = 0L
        var lastListener: TransferListener? = null
        private var lastSpec: DataSpec? = null
        private var pos = 0
        private var remaining = 0
        private val headers = mapOf("X-Test" to listOf("1"))

        override fun addTransferListener(transferListener: TransferListener) {
            lastListener = transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            lastSpec = dataSpec
            pos = dataSpec.position.toInt()
            remaining = (bytes.size - pos).coerceAtLeast(0)
            return remaining.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readCalls++
            if (pos >= failAfterBytes) throw IOException("boom")
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val n = minOf(length, maxChunkBytes, remaining, (failAfterBytes - pos).coerceAtLeast(0))
            if (n == 0) throw IOException("boom")
            System.arraycopy(bytes, pos, buffer, offset, n)
            pos += n
            remaining -= n
            totalTransferred += n
            lastSpec?.let { lastListener?.onBytesTransferred(this, it, false, n) }
            return n
        }

        override fun getUri(): Uri? = null
        override fun getResponseHeaders(): Map<String, List<String>> = headers
        override fun close() = Unit
    }

    @Test
    fun b1_readAheadDataSourceMatchesBytesAndBatchesTinyReads() {
        val data = Random(42).nextBytes(256 * 1024)
        val upstream = FakeDataSource(data, maxChunkBytes = 16 * 1024)
        val reader = ReadAheadDataSource(upstream)
        var heard = 0L
        reader.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                heard += bytesTransferred
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        })
        assertEquals(mapOf("X-Test" to listOf("1")), reader.responseHeaders)
        reader.open(testDataSpec())
        val out = ByteArray(data.size)
        var off = 0
        var step = 1
        while (off < data.size) {
            val n = reader.read(out, off, minOf(step, data.size - off))
            assertTrue(n > 0)
            off += n
            step = (step % 5) + 1
        }
        assertArrayEquals(data, out)
        assertEquals(C.RESULT_END_OF_INPUT, reader.read(ByteArray(4), 0, 4))
        assertEquals(C.RESULT_END_OF_INPUT, reader.read(ByteArray(4), 0, 4))
        assertEquals(data.size.toLong(), heard)
        assertTrue("Expected batched upstream reads, got ${upstream.readCalls}", upstream.readCalls <= 20)
        reader.close()
    }

    @Test
    fun b1_readAheadShortFillReopenAndIoExceptionPropagation() {
        val data = ByteArray(100) { it.toByte() }
        val shortUpstream = FakeDataSource(data, maxChunkBytes = 10)
        val reader = ReadAheadDataSource(shortUpstream)
        reader.open(testDataSpec())
        val one = ByteArray(1)
        assertEquals(1, reader.read(one, 0, 1))
        assertEquals(0.toByte(), one[0])
        assertEquals(1, shortUpstream.readCalls)

        reader.open(testDataSpec(50L))
        assertEquals(1, reader.read(one, 0, 1))
        assertEquals(50.toByte(), one[0])

        val failing = ReadAheadDataSource(FakeDataSource(data, maxChunkBytes = 8, failAfterBytes = 8))
        failing.open(testDataSpec())
        val first = ByteArray(8)
        assertEquals(8, failing.read(first, 0, 8))
        var threw = false
        try {
            failing.read(first, 0, 8)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun b2_hdr10RetryCanChangeSkipsDoviProfiles5And8() {
        val dv8 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.08.03").build()
        val dv5 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.05.03").build()
        val dv7 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.07.06").build()
        val dvUnknown = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build()
        val hdr10Plus = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setLabel("4K HDR10+")
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        val hdr10 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        val sdrMislabelled = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setLabel("HDR10+")
            .build()

        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(dv8))
        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(dv5))
        assertTrue(HdrBitstreamRewriters.hdr10RetryCanChange(dv7))
        assertTrue(HdrBitstreamRewriters.hdr10RetryCanChange(dvUnknown))
        assertTrue(HdrBitstreamRewriters.hdr10RetryCanChange(hdr10Plus))
        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(hdr10))
        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(sdrMislabelled))
        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(null))
    }

    @Test
    fun p02_05_cookieJarReplacesParentDomainCookieAcrossSiblingHosts() {
        val jar = DialbirdMediaSourceFactory.DialbirdInMemoryPlaybackCookieJar()
        val aUrl = "https://a.example.test/stream".toHttpUrl()
        val bUrl = "https://b.example.test/stream".toHttpUrl()
        val future = System.currentTimeMillis() + 60_000L
        val oldCookie = Cookie.Builder().name("tok").value("old").domain("example.test").path("/").expiresAt(future).build()
        val newCookie = Cookie.Builder().name("tok").value("new").domain("example.test").path("/").expiresAt(future).build()
        jar.saveFromResponse(aUrl, listOf(oldCookie))
        jar.saveFromResponse(bUrl, listOf(newCookie))
        val loaded = jar.loadForRequest(aUrl)
        assertEquals(1, loaded.size)
        assertEquals("new", loaded.single().value)

        val deleted = Cookie.Builder().name("tok").value("").domain("example.test").path("/").expiresAt(0L).build()
        jar.saveFromResponse(aUrl, listOf(deleted))
        assertTrue(jar.loadForRequest(bUrl).isEmpty())
    }

    @Test
    fun rd10_cookieJarHandlesIntraResponseDuplicateSetCookieLastWins() {
        val jar = DialbirdMediaSourceFactory.DialbirdInMemoryPlaybackCookieJar()
        val url = "https://cdn.example.test/stream".toHttpUrl()
        val future = System.currentTimeMillis() + 60_000L
        val first = Cookie.Builder().name("sid").value("first").domain("cdn.example.test").path("/").expiresAt(future).build()
        val second = Cookie.Builder().name("sid").value("second").domain("cdn.example.test").path("/").expiresAt(future).build()
        jar.saveFromResponse(url, listOf(first, second))
        val loaded = jar.loadForRequest(url)
        assertEquals(1, loaded.size)
        assertEquals("second", loaded.single().value)

        val deleteFirst = Cookie.Builder().name("sid").value("third").domain("cdn.example.test").path("/").expiresAt(future).build()
        val expireSecond = Cookie.Builder().name("sid").value("").domain("cdn.example.test").path("/").expiresAt(0L).build()
        jar.saveFromResponse(url, listOf(deleteFirst, expireSecond))
        assertTrue(jar.loadForRequest(url).isEmpty())
    }

    @Test
    fun plex01_mpvDohRouterPreservesPlexTokenForFallbackOriginSubtitle() {
        val lanAddr = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50))
        val publicAddr = InetAddress.getByAddress(byteArrayOf(93, 12, 20, 30))
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "evil.example.com" -> listOf(publicAddr)
                else -> listOf(lanAddr)
            }
        }
        val received = CopyOnWriteArrayList<Request>()
        val upstream = OkHttpClient.Builder().dns(fakeDns).addInterceptor { chain ->
            val req = chain.request()
            received.add(req)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/vtt")
                .body("WEBVTT".toResponseBody())
                .build()
        }.build()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        try {
            val proxyLoadReq = ResolvedPlaybackRequest(
                url = "http://127.0.0.1:45678/stream/1",
                userAgent = "DialbirdTest/1.0",
                headers = emptyMap(),
                allowPrivateLan = true,
            )
            val fallbackMainReq = ResolvedPlaybackRequest(
                url = "http://192.168.1.50:32400/library/parts/1/file.mkv",
                userAgent = "DialbirdTest/1.0",
                headers = mapOf("X-Plex-Token" to "secret-tok"),
                allowPrivateLan = true,
            )
            val plexSub = ExternalSubtitleConfig(
                url = "http://192.168.1.50:32400/library/streams/9.vtt",
                mimeType = "text/vtt",
                language = "en",
                label = "English",
            )
            val foreignSub = ExternalSubtitleConfig(
                url = "https://evil.example.com/evil.vtt",
                mimeType = "text/vtt",
                language = "en",
                label = "Evil",
            )
            MpvDohRouter(fakeDns) { MpvProxyFixture.withUpstream(upstream) }.use { router ->
                val session = router.register(
                    request = proxyLoadReq,
                    subtitles = listOf(plexSub, foreignSub),
                    dohEnabled = false,
                    subtitleMainRequest = fallbackMainReq,
                )
                assertTrue(session != null)
                session!!.use { s ->
                    assertTrue(s.request.headers.isEmpty())
                    val routedPlexSub = s.subtitles.first { it.label == "English" }
                    val routedForeignSub = s.subtitles.first { it.label == "Evil" }
                    assertTrue("Expected LAN PMS subtitle to route through proxy, got ${routedPlexSub.url}", routedPlexSub.url.startsWith("http://127.0.0.1:"))
                    assertTrue("Expected public foreign subtitle to route through proxy, got ${routedForeignSub.url}", routedForeignSub.url.startsWith("http://127.0.0.1:"))
                    client.newCall(Request.Builder().url(routedPlexSub.url).build()).execute().use { resp ->
                        assertEquals(200, resp.code)
                    }
                    client.newCall(Request.Builder().url(routedForeignSub.url).build()).execute().use { resp ->
                        assertEquals(200, resp.code)
                    }
                    assertEquals("secret-tok", received.first { it.url.host == "192.168.1.50" }.header("X-Plex-Token"))
                    assertEquals(null, received.first { it.url.host == "evil.example.com" }.header("X-Plex-Token"))
                }
            }
        } finally {
            client.connectionPool.evictAll()
            upstream.connectionPool.evictAll()
        }
    }

    @Test
    fun p09_08_liveCaptureDefaultsToShared512MiBStopThreshold() {
        assertEquals(512L * 1024L * 1024L, RecordingDiskSpacePolicy.DEFAULT_STOP_THRESHOLD_BYTES)
        val tmpDir = kotlin.io.path.createTempDirectory("lc_thresh").toFile()
        try {
            val capture = LiveCapture(
                dir = tmpDir,
                request = com.dialbird.app.data.config.ResolvedPlaybackRequest(
                    url = "http://127.0.0.1/live.ts",
                    userAgent = "DialbirdTest/1.0",
                ),
                endMs = System.currentTimeMillis() + 60_000L,
            )
            val field = LiveCapture::class.java.getDeclaredField("stopThresholdBytes").apply { isAccessible = true }
            assertEquals(512L * 1024L * 1024L, field.getLong(capture))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
