package com.dialbird.app.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.view.Display
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Background-prewarmed hardware video decoder snapshot paired with dynamic HDMI/audio queries.
 * Shares one `MediaCodecList` scan across capability probing and Multi-View decoder cap detection,
 * while reading current display HDR and audio passthrough state dynamically on demand (HDMI hotplug-safe).
 */
@UnstableApi
object DeviceMediaCapabilities {

    data class Snapshot(
        val videoCodecs: Set<String>,
        val supportsDolbyVisionDisplay: Boolean,
        val passthroughAudioCodecs: Set<String>,
    ) {
        fun directPlayVideoCodecs(): List<String> {
            val ordered = listOf("h264", "hevc", "vp9", "vp8", "av1", "mpeg2video")
            val filtered = ordered.filter { it in videoCodecs }
            return if (filtered.isNotEmpty()) filtered else listOf("h264", "hevc", "vp9")
        }

        fun directPlayAudioCodecs(ffmpegAudioAvailable: Boolean): List<String> {
            val out = LinkedHashSet<String>()
            out.addAll(listOf("aac", "mp3", "flac", "opus", "vorbis", "pcm"))
            out.addAll(passthroughAudioCodecs)
            if (ffmpegAudioAvailable) {
                out.addAll(listOf("ac3", "eac3", "dts", "truehd"))
            }
            return out.toList()
        }
    }

    private val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var cachedVideoCodecs: Set<String>? = null

    @Volatile
    private var cachedCodecInfos: Array<MediaCodecInfo>? = null

    fun prewarm(context: Context) {
        if (cachedVideoCodecs != null) return
        val appCtx = context.applicationContext
        prewarmScope.launch {
            runCatching {
                DeviceProfile.tier(appCtx)
                probeStaticVideoCodecs(appCtx)
                MultiViewBudgetPolicy.probeRecommendedDecoderCap(appCtx)
            }
        }
    }

    internal fun getCodecInfos(): Array<MediaCodecInfo> {
        cachedCodecInfos?.let { return it }
        synchronized(this) {
            cachedCodecInfos?.let { return it }
            val infos = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            }.getOrDefault(emptyArray())
            cachedCodecInfos = infos
            return infos
        }
    }

    private fun probeStaticVideoCodecs(appCtx: Context): Set<String> {
        cachedVideoCodecs?.let { return it }
        synchronized(this) {
            cachedVideoCodecs?.let { return it }
            val tier = DeviceProfile.tier(appCtx)
            val allowSwAdvancedCodecs = tier == DeviceMemoryTier.HIGH
            val videoCodecs = LinkedHashSet<String>().apply { add("h264") }
            for (info in getCodecInfos()) {
                if (info.isEncoder) continue
                val isHw = info.isHardwareAccelerated
                for (type in info.supportedTypes) {
                    when (type.lowercase()) {
                        MimeTypes.VIDEO_H264 -> videoCodecs.add("h264")
                        MimeTypes.VIDEO_H265 -> if (isHw || allowSwAdvancedCodecs) videoCodecs.add("hevc")
                        MimeTypes.VIDEO_VP9 -> if (isHw || tier != DeviceMemoryTier.LOW) videoCodecs.add("vp9")
                        MimeTypes.VIDEO_VP8 -> if (isHw || tier != DeviceMemoryTier.LOW) videoCodecs.add("vp8")
                        MimeTypes.VIDEO_AV1 -> if (isHw) videoCodecs.add("av1")
                        MimeTypes.VIDEO_MPEG2 -> if (isHw) videoCodecs.add("mpeg2video")
                    }
                }
            }
            cachedVideoCodecs = videoCodecs
            return videoCodecs
        }
    }

    @Suppress("DEPRECATION")
    fun supportsDolbyVisionDisplay(context: Context): Boolean = runCatching {
        val dm = context.applicationContext.getSystemService(DisplayManager::class.java)
        val hdrTypes = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities?.supportedHdrTypes
        hdrTypes?.any { it == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION } == true
    }.getOrDefault(false)

    fun get(context: Context): Snapshot {
        val appCtx = context.applicationContext
        val videoCodecs = probeStaticVideoCodecs(appCtx)
        val supportsDv = supportsDolbyVisionDisplay(appCtx)
        val passthroughAudio = runCatching {
            val caps = AudioCapabilities.getCapabilities(appCtx)
            extractPassthroughCodecs(caps)
        }.getOrDefault(emptySet())
        return Snapshot(
            videoCodecs = videoCodecs,
            supportsDolbyVisionDisplay = supportsDv,
            passthroughAudioCodecs = passthroughAudio,
        )
    }

    fun buildAudioCapabilitiesSignature(caps: AudioCapabilities, maxChannels: Int = 8): Int =
        buildAudioCapabilitiesSignature(caps::supportsEncoding, maxChannels)

    internal fun buildAudioCapabilitiesSignature(supportsEncoding: (Int) -> Boolean, maxChannels: Int = 8): Int {
        var sig = maxChannels
        val encodings = intArrayOf(
            AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3,
            AudioFormat.ENCODING_E_AC3_JOC,
            AudioFormat.ENCODING_DTS,
            AudioFormat.ENCODING_DTS_HD,
            AudioFormat.ENCODING_DOLBY_TRUEHD,
            AudioFormat.ENCODING_AC4,
            AudioFormat.ENCODING_IEC61937,
        )
        for (i in encodings.indices) {
            if (supportsEncoding(encodings[i])) {
                sig = sig or (1 shl (i + 5))
            }
        }
        return sig
    }

    internal fun extractPassthroughCodecs(caps: AudioCapabilities): Set<String> {
        val out = LinkedHashSet<String>()
        if (caps.supportsEncoding(AudioFormat.ENCODING_AC3)) out.add("ac3")
        if (caps.supportsEncoding(AudioFormat.ENCODING_E_AC3) ||
            caps.supportsEncoding(AudioFormat.ENCODING_E_AC3_JOC)
        ) {
            out.add("eac3")
        }
        if (caps.supportsEncoding(AudioFormat.ENCODING_DTS) ||
            caps.supportsEncoding(AudioFormat.ENCODING_DTS_HD)
        ) {
            out.add("dts")
        }
        if (caps.supportsEncoding(AudioFormat.ENCODING_DOLBY_TRUEHD)) {
            out.add("truehd")
        }
        return out
    }
}
