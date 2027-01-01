package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegDecoderException
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class FfmpegAudioDecoderRemediationTest {

    private class FakeFfmpegAudioDecoder(
        format: Format,
        outputFloat: Boolean = false,
        var nativeChannels: Int = 2,
        var nativeSampleRate: Int = 48_000,
        var nextDecodeResultBytes: Int = 1920,
        var nextResetContext: Long = 0x2222L,
    ) : FfmpegAudioDecoder(format, 2, 2, 4096, outputFloat) {

        val resetCalls = AtomicInteger(0)
        var lastInputSize: Int = -1
        var lastInputPosition: Int = -1
        var lastInputBytes: ByteArray = ByteArray(0)

        override fun isNativeLibraryAvailable(): Boolean = true

        override fun resolveNativeCodecName(mimeType: String): String =
            if (mimeType == MimeTypes.AUDIO_AC3) "ac3" else "aac"

        override fun initializeNativeContext(
            codecName: String,
            extraData: ByteArray?,
            outputFloat: Boolean,
            sampleRate: Int,
            channelCount: Int,
        ): Long = 0x1111L

        override fun releaseNativeContext(context: Long) = Unit

        override fun configureInitialInputBufferSize(initialInputBufferSize: Int) = Unit

        override fun createInputBuffer(): DecoderInputBuffer =
            DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

        override fun resetNativeContext(context: Long, extraData: ByteArray?): Long {
            resetCalls.incrementAndGet()
            return nextResetContext
        }

        override fun decodeNative(
            context: Long,
            inputData: ByteBuffer,
            inputSize: Int,
            decoderOutputBuffer: SimpleDecoderOutputBuffer,
            outputData: ByteBuffer,
            outputSize: Int,
        ): Int {
            lastInputPosition = inputData.position()
            lastInputSize = inputSize
            val copy = ByteArray(inputSize.coerceAtLeast(0))
            val dup = inputData.duplicate()
            if (copy.isNotEmpty() && dup.remaining() >= copy.size) {
                dup.get(copy)
            }
            lastInputBytes = copy
            return nextDecodeResultBytes
        }

        override fun getNativeChannelCount(context: Long): Int = nativeChannels

        override fun getNativeSampleRate(context: Long): Int = nativeSampleRate

        fun decodeDirect(
            inputBuffer: DecoderInputBuffer,
            outputBuffer: SimpleDecoderOutputBuffer,
            reset: Boolean = false,
        ): FfmpegDecoderException? = super.decode(inputBuffer, outputBuffer, reset)
    }

    private fun ac3Format(channels: Int = 2, sampleRate: Int = 48_000): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(channels)
            .setSampleRate(sampleRate)
            .build()

    private fun makeInputBuffer(payload: ByteArray, leadingOffset: Int = 0): DecoderInputBuffer {
        val raw = ByteBuffer.allocate(leadingOffset + payload.size)
        for (i in 0 until leadingOffset) {
            raw.put(0x7F.toByte())
        }
        raw.put(payload)
        raw.position(leadingOffset)
        raw.limit(leadingOffset + payload.size)
        return DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL).apply {
            data = raw
            timeUs = 1_000_000L
        }
    }

    private fun makeStandaloneOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer { }

    @Test
    fun steadyFramesShareSnapshotsAndTransitionsStayBoundToTheirOwnBuffer() {
        val decoder = FakeFfmpegAudioDecoder(ac3Format())
        fun decode(buffer: SimpleDecoderOutputBuffer, reset: Boolean = false): FfmpegAudioDecoder.OutputPcmFormat {
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(1)), buffer, reset))
            return checkNotNull(decoder.getOutputFormatForBuffer(buffer.data))
        }
        try {
            val first = makeStandaloneOutputBuffer()
            val second = makeStandaloneOutputBuffer()
            val original = decode(first)
            repeat(256) { assertSame(original, decode(second)) }
            decoder.nativeChannels = 6
            val transition = decode(second)
            assertTrue(transition.formatChanged)
            assertSame(original, decoder.getOutputFormatForBuffer(first.data))
            val steady = decode(first)
            assertFalse(steady.formatChanged)
            assertEquals(6, steady.channelCount)
            assertSame(transition, decoder.getOutputFormatForBuffer(second.data))
            assertSame(steady, decode(first))
            assertNotSame(steady, decode(first, reset = true))
            assertNull(decoder.getOutputFormatForBuffer(second.data))
        } finally {
            decoder.release()
        }
    }

    @Test
    fun releasingAPooledBufferRemovesItsPcmIdentity() {
        val decoder = FakeFfmpegAudioDecoder(ac3Format())
        try {
            val input = checkNotNull(decoder.dequeueInputBuffer())
            input.ensureSpaceForWrite(1)
            input.data!!.put(1.toByte())
            input.flip()
            decoder.queueInputBuffer(input)
            val deadline = System.nanoTime() + 5_000_000_000L
            var output = decoder.dequeueOutputBuffer()
            while (output == null && System.nanoTime() < deadline) {
                Thread.sleep(1)
                output = decoder.dequeueOutputBuffer()
            }
            val frame = checkNotNull(output)
            val bytes = checkNotNull(frame.data)
            assertEquals(2, decoder.getOutputFormatForBuffer(bytes)?.channelCount)
            frame.release()
            assertNull(decoder.getOutputFormatForBuffer(bytes))
        } finally {
            decoder.release()
        }
    }

    @Test
    fun initialOutputBufferSizeIsAlignedFor16BitAndFloatMultichannelPcm() {
        assertEquals(65280, FfmpegAudioDecoder.INITIAL_OUTPUT_BUFFER_SIZE_16BIT)
        assertEquals(130560, FfmpegAudioDecoder.INITIAL_OUTPUT_BUFFER_SIZE_32BIT)
        for (frameBytes in listOf(2, 4, 6, 8, 12, 16, 24, 32)) {
            assertEquals(
                "16-bit initial buffer size must divide evenly by $frameBytes",
                0,
                FfmpegAudioDecoder.INITIAL_OUTPUT_BUFFER_SIZE_16BIT % frameBytes,
            )
            assertEquals(
                "32-bit float initial buffer size must divide evenly by $frameBytes",
                0,
                FfmpegAudioDecoder.INITIAL_OUTPUT_BUFFER_SIZE_32BIT % frameBytes,
            )
        }

        val pcm16 = FakeFfmpegAudioDecoder(ac3Format(), outputFloat = false)
        val pcmFloat = FakeFfmpegAudioDecoder(ac3Format(), outputFloat = true)
        try {
            assertEquals(65280, pcm16.outputBufferSize)
            assertEquals(130560, pcmFloat.outputBufferSize)
        } finally {
            pcm16.release()
            pcmFloat.release()
        }
    }

    @Test
    fun nonZeroInputBufferPositionSlicesBeforeNativeDecode() {
        val payload = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        val inputWithOffset = makeInputBuffer(payload, leadingOffset = 5)
        val normalized = FfmpegAudioDecoder.normalizeInputBuffer(inputWithOffset.data!!)
        assertEquals(0, normalized.position())
        assertEquals(payload.size, normalized.remaining())

        val decoder = FakeFfmpegAudioDecoder(ac3Format())
        try {
            val outBuf = makeStandaloneOutputBuffer()
            val err = decoder.decodeDirect(inputWithOffset, outBuf, reset = false)
            assertNull(err)
            assertEquals(0, decoder.lastInputPosition)
            assertEquals(payload.size, decoder.lastInputSize)
            assertArrayEquals(payload, decoder.lastInputBytes)
        } finally {
            decoder.release()
        }
    }

    @Test
    fun resetClearsHasOutputFormatLatchAndAllowsCleanReestablishment() {
        val decoder = FakeFfmpegAudioDecoder(
            format = ac3Format(channels = 6, sampleRate = 48_000),
            nativeChannels = 6,
            nativeSampleRate = 48_000,
        )
        try {
            val out1 = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(1, 2, 3, 4)), out1, reset = false))
            assertTrue(decoder.hasOutputFormat())
            assertEquals(6, decoder.channelCount)
            assertEquals(48_000, decoder.sampleRate)
            assertNotNull(decoder.getOutputFormatForBuffer(out1.data))

            // Reset with an empty decode (0 bytes) must clear hasOutputFormat and stale buffer entries.
            decoder.nextDecodeResultBytes = 0
            val outReset = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(1, 2)), outReset, reset = true))
            assertEquals(1, decoder.resetCalls.get())
            assertFalse(decoder.hasOutputFormat())
            assertNull(decoder.getOutputFormatForBuffer(out1.data))

            // Next valid frame after reset establishes the new 2.0 44.1 kHz format cleanly.
            decoder.nativeChannels = 2
            decoder.nativeSampleRate = 44_100
            decoder.nextDecodeResultBytes = 1024
            val outAfterReset = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(5, 6, 7, 8)), outAfterReset, reset = false))
            assertTrue(decoder.hasOutputFormat())
            assertEquals(2, decoder.channelCount)
            assertEquals(44_100, decoder.sampleRate)
            assertEquals(0, decoder.formatChangeCount)
            val pcmFmt = decoder.getOutputFormatForBuffer(outAfterReset.data)
            assertNotNull(pcmFmt)
            assertEquals(2, pcmFmt!!.channelCount)
            assertEquals(44_100, pcmFmt.sampleRate)
            assertFalse(pcmFmt.formatChanged)
        } finally {
            decoder.release()
        }
    }

    @Test
    fun midStreamAc3StereoToSurroundSwitchUpdatesDecoderAndReconfiguresAudioSink() {
        val configuredFormats = ArrayList<Format>()
        val handledBuffers = ArrayList<ByteBuffer>()
        val recordingSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java),
        ) { _, method, args ->
            when (method.name) {
                "supportsFormat" -> true
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "configure" -> {
                    val arg0 = args!![0]
                    if (arg0 is Format) {
                        configuredFormats.add(arg0)
                    } else if (arg0 is AudioSink.AudioSinkConfig) {
                        configuredFormats.add(arg0.format)
                    }
                    null
                }
                "handleBuffer" -> {
                    handledBuffers.add(args!![0] as ByteBuffer)
                    true
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as AudioSink

        val renderer = object : FfmpegAudioRenderer(null, null, recordingSink) {
            override fun isLibraryAvailable(): Boolean = true
            override fun librarySupportsFormat(mimeType: String): Boolean = true
            fun trackedSink(): AudioSink = getFormatTrackingAudioSink()
            fun bindDecoder(dec: FfmpegAudioDecoder) = bindDecoderForFormatTracking(dec)
            fun buildOutputFormat(dec: FfmpegAudioDecoder): Format = getOutputFormat(dec)
        }

        val decoder = FakeFfmpegAudioDecoder(
            format = ac3Format(channels = 2, sampleRate = 48_000),
            nativeChannels = 2,
            nativeSampleRate = 48_000,
            nextDecodeResultBytes = 1536,
        )
        try {
            // Frame 1: 2.0 stereo commercial at 48 kHz
            val bufStereo = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(1, 2, 3, 4)), bufStereo))
            assertEquals(2, decoder.channelCount)
            assertEquals(48_000, decoder.sampleRate)
            assertEquals(0, decoder.formatChangeCount)

            // Frame 2 (pipelined before frame 1 drains): switches to 5.1 surround at 48 kHz
            decoder.nativeChannels = 6
            decoder.nativeSampleRate = 48_000
            val bufSurround = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(5, 6, 7, 8)), bufSurround))
            assertEquals(6, decoder.channelCount)
            assertEquals(48_000, decoder.sampleRate)
            assertEquals(1, decoder.formatChangeCount)

            // Per-buffer metadata stays accurate even when both buffers are simultaneously in flight.
            assertEquals(2, decoder.getOutputFormatForBuffer(bufStereo.data)!!.channelCount)
            assertEquals(6, decoder.getOutputFormatForBuffer(bufSurround.data)!!.channelCount)
            assertTrue(decoder.getOutputFormatForBuffer(bufSurround.data)!!.formatChanged)

            // Frame 3: switches back to 2.0 stereo at 44.1 kHz
            decoder.nativeChannels = 2
            decoder.nativeSampleRate = 44_100
            val bufBackStereo = makeStandaloneOutputBuffer()
            assertNull(decoder.decodeDirect(makeInputBuffer(byteArrayOf(9, 10, 11, 12)), bufBackStereo))
            assertEquals(2, decoder.channelCount)
            assertEquals(44_100, decoder.sampleRate)
            assertEquals(2, decoder.formatChangeCount)

            // Drive the renderer's format-tracking AudioSink across the 2.0 -> 5.1 -> 2.0/44.1k transitions.
            val trackedSink = renderer.trackedSink()
            renderer.bindDecoder(decoder)
            val initialFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setChannelCount(2)
                .setSampleRate(48_000)
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .build()
            trackedSink.configure(initialFormat, 0, null)
            assertEquals(1, configuredFormats.size)

            // Draining stereo buffer requires no reconfiguration.
            assertTrue(trackedSink.handleBuffer(bufStereo.data!!, 1_000_000L, 1))
            assertEquals(1, configuredFormats.size)

            // Draining 5.1 buffer seamlessly reconfigures AudioSink to 6 channels / 48 kHz.
            assertTrue(trackedSink.handleBuffer(bufSurround.data!!, 1_032_000L, 1))
            assertEquals(2, configuredFormats.size)
            assertEquals(6, configuredFormats[1].channelCount)
            assertEquals(48_000, configuredFormats[1].sampleRate)
            assertEquals(C.ENCODING_PCM_16BIT, configuredFormats[1].pcmEncoding)

            // Retrying the same 5.1 buffer must NOT re-trigger configure.
            assertTrue(trackedSink.handleBuffer(bufSurround.data!!, 1_032_000L, 1))
            assertEquals(2, configuredFormats.size)

            // Draining 2.0 / 44.1 kHz buffer seamlessly reconfigures AudioSink again.
            assertTrue(trackedSink.handleBuffer(bufBackStereo.data!!, 1_064_000L, 1))
            assertEquals(3, configuredFormats.size)
            assertEquals(2, configuredFormats[2].channelCount)
            assertEquals(44_100, configuredFormats[2].sampleRate)
            assertEquals(4, handledBuffers.size)

            val outputFormat = renderer.buildOutputFormat(decoder)
            assertEquals(2, outputFormat.channelCount)
            assertEquals(44_100, outputFormat.sampleRate)

            // Also verify Media3 1.11.1's AudioSinkConfig configure() overload triggers mid-stream reconfigure.
            trackedSink.reset()
            configuredFormats.clear()
            trackedSink.configure(AudioSink.AudioSinkConfig.Builder(initialFormat).build())
            assertEquals(1, configuredFormats.size)
            assertTrue(trackedSink.handleBuffer(bufSurround.data!!, 1_096_000L, 1))
            assertEquals(2, configuredFormats.size)
            assertEquals(6, configuredFormats[1].channelCount)
            assertEquals(48_000, configuredFormats[1].sampleRate)
        } finally {
            decoder.release()
        }
    }
}
