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
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.RecordingDiskSpacePolicy
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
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
