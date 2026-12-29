package com.dialbird.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.TsExtractor

@OptIn(UnstableApi::class)
private class WholeFrameOutput(private val output: ExtractorOutput) : ForwardingExtractorOutput(output) {
    private val video = mutableMapOf<Int, AvcAccessUnitOutput>()

    override fun track(id: Int, type: Int): TrackOutput {
        if (type != C.TRACK_TYPE_VIDEO) return super.track(id, type)
        return video.getOrPut(id) { AvcAccessUnitOutput(output.track(id, type)) }
    }

    fun reset() = video.values.forEach { it.reset() }
}

@OptIn(UnstableApi::class)
internal class WholeFrameTsExtractor(ts: TsExtractor) : ForwardingExtractor(ts) {
    private var frames: WholeFrameOutput? = null

    override fun init(output: ExtractorOutput) = super.init(WholeFrameOutput(output).also { frames = it })

    override fun seek(position: Long, timeUs: Long) {
        frames?.reset()
        super.seek(position, timeUs)
    }
}

@OptIn(UnstableApi::class)
internal class WholeFrameHlsExtractorFactory(private val base: HlsExtractorFactory) : HlsExtractorFactory by base {
    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId,
    ): HlsMediaChunkExtractor = WholeFrameChunkExtractor(
        base.createExtractor(
            uri, format, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId,
        ),
    )
}

@OptIn(UnstableApi::class)
private class WholeFrameChunkExtractor(private val base: HlsMediaChunkExtractor) : HlsMediaChunkExtractor by base {
    private var frames: WholeFrameOutput? = null

    override fun init(extractorOutput: ExtractorOutput) =
        base.init(WholeFrameOutput(extractorOutput).also { frames = it })

    override fun onTruncatedSegmentParsed() {
        frames?.reset()
        base.onTruncatedSegmentParsed()
    }

    override fun recreate(): HlsMediaChunkExtractor = WholeFrameChunkExtractor(base.recreate())
}

/**
 * Media3's AVC reader with access-unit detection can mark both leading non-picture
 * NAL units and the first slice as sample boundaries. The extra decoder inputs can saturate
 * a grid and stop some decoders. Keep detection for feeds without AUDs. Join only proven header ranges to
 * the adjacent picture, without copying payloads or inferring boundaries from PTS.
 */
@OptIn(UnstableApi::class)
internal class AvcAccessUnitOutput(output: TrackOutput) : ForwardingTrackOutput(output) {
    private val prefix = BooleanArray(3)
    // The reader writes ahead of sampleMetadata. A bounded history also covers split
    // start codes. If the start is no longer present, leave the sample unchanged.
    private val positions = LongArray(32) { -1L }
    private val types = IntArray(positions.size)
    private var cursor = 0
    private var written = 0L
    private var pendingEnd = -1L
    private var pendingSize = 0
    private var inspect = true // The first data may precede format().

    fun reset() {
        NalUnitUtil.clearPrefixFlags(prefix)
        positions.fill(-1L)
        written = 0L
        pendingSize = 0
        pendingEnd = -1L
    }

    override fun format(format: Format) {
        inspect = format.sampleMimeType == MimeTypes.VIDEO_H264 && format.drmInitData == null
        if (!inspect) reset()
        super.format(format)
    }

    // MP4 samples arrive this way and are already whole.
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int {
        inspect = false
        return super.sampleData(input, length, allowEndOfInput)
    }

    // H264Reader writes elementary stream bytes through this overload.
    override fun sampleData(data: ParsableByteArray, length: Int) {
        if (inspect) {
            val from = data.position
            val limit = from + length
            var at = from
            while (at < limit) {
                val start = NalUnitUtil.findNalUnit(data.data, at, limit, prefix)
                if (start == limit) break
                val header = start + 3
                // Match H264Reader's treatment of the optional leading zero,
                // including a three-byte prefix carried over from a prior packet.
                val boundary = if (start > from && data.data[start - 1] == 0.toByte()) start - 1 else start
                positions[cursor] = written + (boundary - from)
                types[cursor] = data.data[header].toInt() and 0x1f
                cursor = (cursor + 1) % positions.size
                at = header + 1
            }
            written += length
        }
        super.sampleData(data, length)
    }

    private fun isPrefix(type: Int): Boolean = when (type) {
        NalUnitUtil.H264_NAL_UNIT_TYPE_AUD, NalUnitUtil.H264_NAL_UNIT_TYPE_SEI,
        NalUnitUtil.H264_NAL_UNIT_TYPE_SPS, NalUnitUtil.H264_NAL_UNIT_TYPE_PPS,
        12 -> true // H.264 filler data
        else -> false
    }

    private fun isHeaderRange(start: Long, end: Long): Boolean {
        var index = cursor
        var hasSuccessor = false
        repeat(positions.size) {
            index = (index + positions.size - 1) % positions.size
            val pos = positions[index]
            if (pos < start) return false
            if (pos > end) return@repeat
            val type = types[index]
            if (pos == end) {
                hasSuccessor = isPrefix(type) || type == NalUnitUtil.H264_NAL_UNIT_TYPE_IDR ||
                    type == NalUnitUtil.H264_NAL_UNIT_TYPE_NON_IDR ||
                    type == NalUnitUtil.H264_NAL_UNIT_TYPE_PARTITION_A
            } else {
                if (!isPrefix(type)) return false
                if (pos == start) return hasSuccessor
            }
        }
        return false
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val end = written - offset
        val start = end - size
        val clear = inspect && cryptoData == null && flags and C.BUFFER_FLAG_ENCRYPTED == 0
        val extra = if (clear && pendingEnd == start && size <= Int.MAX_VALUE - pendingSize) pendingSize else 0
        pendingSize = 0
        if (clear && start >= 0 && size > 0 && isHeaderRange(start, end)) {
            pendingSize = size + extra
            pendingEnd = end
            return
        }
        super.sampleMetadata(timeUs, flags, size + extra, offset, cryptoData)
    }
}
