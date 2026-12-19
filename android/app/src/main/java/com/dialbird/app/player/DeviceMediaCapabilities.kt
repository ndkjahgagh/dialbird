package com.dialbird.app.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.Spatializer
import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Background-prewarmed hardware video/audio decoder snapshot paired with dynamic HDMI/BT/Spatializer
 * queries. Shares one non-alias `MediaCodecList` scan across capability probing and Multi-View
 * decoder cap detection, while reading current display HDR, Bluetooth sink, and Spatializer state
 * dynamically on demand (HDMI/BT hotplug-safe).
 */
@UnstableApi
object DeviceMediaCapabilities {

    private val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    data class StaticCodecProbeReport(
        val videoCodecs: Set<String> = setOf("h264"),
        val hasHardwareDolbyVisionDecoder: Boolean = false,
        val supportsDvProfile10: Boolean = false,
        val supportsVvcHardware: Boolean = false,
        val supportsVc1Hardware: Boolean = false,
        val hasMediaTekVc1Quirk: Boolean = false,
        val supportsH264Hi10pHardware: Boolean = false,
        val supports10BitHdrHevc: Boolean = false,
        val supports10BitHdrAv1: Boolean = false,
        val supports10BitHdrVp9: Boolean = false,
        val supports4k60Video: Boolean = false,
        val maxAchievable4kFps: Double = 0.0,
        val supportsXheAacCodec: Boolean = false,
        val supportsIamfCodec: Boolean = false,
    )

    internal const val DYNAMIC_SNAPSHOT_TTL_MS: Long = 3_000L

    private data class CachedDynamicSnapshot(
        val snapshot: DeviceCapabilitySnapshot,
        val capturedElapsedMs: Long,
    )

    @Volatile
    private var cachedStaticReport: StaticCodecProbeReport? = null

    @Volatile
    private var cachedCodecInfos: Array<MediaCodecInfo>? = null

    @Volatile
    private var cachedDynamicSnapshot: CachedDynamicSnapshot? = null

    internal var monotonicClockMsProvider: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    }

    /** Clears the short-TTL dynamic display/audio/BT snapshot (e.g., on HDMI/BT hotplug). */
    fun invalidateDynamicCache() {
        cachedDynamicSnapshot = null
    }

    internal fun resetDynamicCacheForTest() {
        cachedDynamicSnapshot = null
        monotonicClockMsProvider = {
            runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }
    }

    internal fun getOrComputeCachedSnapshot(
        compute: () -> DeviceCapabilitySnapshot,
    ): DeviceCapabilitySnapshot {
        val nowMs = monotonicClockMsProvider()
        val cached = cachedDynamicSnapshot
        if (cached != null && (nowMs - cached.capturedElapsedMs) in 0L until DYNAMIC_SNAPSHOT_TTL_MS) {
            return cached.snapshot
        }
        val fresh = compute()
        cachedDynamicSnapshot = CachedDynamicSnapshot(fresh, nowMs)
        return fresh
    }

    fun prewarm(context: Context) {
        if (cachedStaticReport != null) return
        val appCtx = context.applicationContext
        prewarmScope.launch {
            runCatching {
                DeviceProfile.tier(appCtx)
                probeStaticCodecReport(appCtx)
                MultiViewBudgetPolicy.probeRecommendedDecoderCap(appCtx)
                DialbirdAudioCapabilities.probeDirectAudioCapabilities(
                    context = appCtx,
                    audioAttributes = DialbirdAudioCapabilities.mediaMovieAudioAttributes,
                    verifyAudioTrackProbe = true,
                )
                DialbirdAudioCapabilities.probeDirectAudioCapabilities(
                    context = appCtx,
                    verifyAudioTrackProbe = true,
                )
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

    internal fun shouldInspectCodecInfo(info: MediaCodecInfo): Boolean {
        if (info.isEncoder) return false
        if (Build.VERSION.SDK_INT >= 29 && info.isAlias) return false
        return true
    }

    // On Pie reuse the same software codec names used by single-player recovery.
    internal fun isHardwareCodec(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !IptvPlayerPool.isSoftwareCodec(info.name, softwareOnlyFlag = false)

    internal fun isVc1MimeType(mimeType: String): Boolean =
        mimeType.equals("video/wvc1", ignoreCase = true) ||
            mimeType.equals("video/vc1", ignoreCase = true) ||
            mimeType.equals(MimeTypes.VIDEO_VC1, ignoreCase = true)

    internal fun isVvcMimeType(mimeType: String): Boolean =
        mimeType.equals("video/vvc", ignoreCase = true) ||
            mimeType.equals(MimeTypes.VIDEO_H266, ignoreCase = true)

    internal fun isMediaTekVc1DecoderName(codecName: String): Boolean {
        val lower = codecName.lowercase(Locale.US)
        return "mtk" in lower || "mediatek" in lower
    }

    internal fun crossCheckDolbyVisionSupport(
        displayReportsDv: Boolean,
        hasNonAliasHwDvDecoder: Boolean,
    ): Boolean = displayReportsDv && hasNonAliasHwDvDecoder

    internal fun probeStaticCodecReport(appCtx: Context): StaticCodecProbeReport {
        cachedStaticReport?.let { return it }
        synchronized(this) {
            cachedStaticReport?.let { return it }
            val tier = DeviceProfile.tier(appCtx)
            val allowSwAdvancedCodecs = tier == DeviceMemoryTier.HIGH
            val videoCodecs = LinkedHashSet<String>().apply { add("h264") }

            var hasHwDv = false
            var supportsDvP10 = false
            var supportsVvcHw = false
            var supportsVc1Hw = false
            var hasMtkVc1Quirk = false
            var supportsHi10pHw = false
            var supports10BitHevc = false
            var supports10BitAv1 = false
            var supports10BitVp9 = false
            var supports4k60 = false
            var max4kFps = 0.0
            var supportsXheAac = false
            var supportsIamfCodec = false

            for (info in getCodecInfos()) {
                if (!shouldInspectCodecInfo(info)) continue
                val isHw = isHardwareCodec(info)
                for (rawType in info.supportedTypes) {
                    val type = rawType.lowercase(Locale.US)
                    when {
                        type == MimeTypes.VIDEO_H264 -> {
                            videoCodecs.add("h264")
                            if (isHw) {
                                runCatching {
                                    val caps = info.getCapabilitiesForType(rawType)
                                    if (caps.profileLevels.any {
                                            it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
                                        }
                                    ) {
                                        supportsHi10pHw = true
                                    }
                                    val vc = caps.videoCapabilities
                                    if (vc != null) {
                                        if (vc.areSizeAndRateSupported(3840, 2160, 60.0)) {
                                            supports4k60 = true
                                        }
                                        val rate = vc.getAchievableFrameRatesFor(3840, 2160)?.upper ?: 0.0
                                        if (rate > max4kFps) max4kFps = rate
                                    }
                                }
                            }
                        }

                        type == MimeTypes.VIDEO_H265 -> {
                            if (isHw || allowSwAdvancedCodecs) videoCodecs.add("hevc")
                            if (isHw) {
                                runCatching {
                                    val caps = info.getCapabilitiesForType(rawType)
                                    for (pl in caps.profileLevels) {
                                        if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                                        ) {
                                            supports10BitHevc = true
                                            break
                                        }
                                    }
                                    val vc = caps.videoCapabilities
                                    if (vc != null) {
                                        if (vc.areSizeAndRateSupported(3840, 2160, 60.0)) {
                                            supports4k60 = true
                                        }
                                        val rate = vc.getAchievableFrameRatesFor(3840, 2160)?.upper ?: 0.0
                                        if (rate > max4kFps) max4kFps = rate
                                    }
                                }
                            }
                        }

                        type == MimeTypes.VIDEO_VP9 -> {
                            if (isHw || tier != DeviceMemoryTier.LOW) videoCodecs.add("vp9")
                            if (isHw) {
                                runCatching {
                                    val caps = info.getCapabilitiesForType(rawType)
                                    for (pl in caps.profileLevels) {
                                        if (pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR10Plus
                                        ) {
                                            supports10BitVp9 = true
                                            break
                                        }
                                    }
                                }
                            }
                        }

                        type == MimeTypes.VIDEO_VP8 -> {
                            if (isHw || tier != DeviceMemoryTier.LOW) videoCodecs.add("vp8")
                        }

                        type == MimeTypes.VIDEO_AV1 -> {
                            if (isHw) {
                                videoCodecs.add("av1")
                                runCatching {
                                    val caps = info.getCapabilitiesForType(rawType)
                                    for (pl in caps.profileLevels) {
                                        if (pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
                                        ) {
                                            supports10BitAv1 = true
                                            break
                                        }
                                    }
                                    val vc = caps.videoCapabilities
                                    if (vc != null) {
                                        if (vc.areSizeAndRateSupported(3840, 2160, 60.0)) {
                                            supports4k60 = true
                                        }
                                        val rate = vc.getAchievableFrameRatesFor(3840, 2160)?.upper ?: 0.0
                                        if (rate > max4kFps) max4kFps = rate
                                    }
                                }
                            }
                        }

                        type == MimeTypes.VIDEO_MPEG2 -> {
                            if (isHw) videoCodecs.add("mpeg2video")
                        }

                        type == MimeTypes.VIDEO_DOLBY_VISION -> {
                            if (isHw) {
                                hasHwDv = true
                                if (Build.VERSION.SDK_INT >= 33) {
                                    runCatching {
                                        val caps = info.getCapabilitiesForType(rawType)
                                        if (caps.profileLevels.any {
                                                it.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvav110
                                            }
                                        ) {
                                            supportsDvP10 = true
                                        }
                                    }
                                }
                            }
                        }

                        isVvcMimeType(rawType) -> {
                            if (isHw) {
                                supportsVvcHw = true
                                videoCodecs.add("vvc")
                            }
                        }

                        isVc1MimeType(rawType) -> {
                            if (isHw) {
                                supportsVc1Hw = true
                                videoCodecs.add("vc1")
                                if (isMediaTekVc1DecoderName(info.name)) {
                                    hasMtkVc1Quirk = true
                                }
                            }
                        }

                        type == "audio/x-hx-aac" -> {
                            supportsXheAac = true
                        }

                        type == MimeTypes.AUDIO_AAC -> {
                            runCatching {
                                val caps = info.getCapabilitiesForType(rawType)
                                if (caps.profileLevels.any {
                                        it.profile == MediaCodecInfo.CodecProfileLevel.AACObjectXHE
                                    }
                                ) {
                                    supportsXheAac = true
                                }
                            }
                        }

                        type == MimeTypes.AUDIO_IAMF || type == "audio/iamf" -> {
                            supportsIamfCodec = true
                        }
                    }
                }
            }

            val report = StaticCodecProbeReport(
                videoCodecs = videoCodecs,
                hasHardwareDolbyVisionDecoder = hasHwDv,
                supportsDvProfile10 = supportsDvP10,
                supportsVvcHardware = supportsVvcHw,
                supportsVc1Hardware = supportsVc1Hw,
                hasMediaTekVc1Quirk = hasMtkVc1Quirk,
                supportsH264Hi10pHardware = supportsHi10pHw,
                supports10BitHdrHevc = supports10BitHevc,
                supports10BitHdrAv1 = supports10BitAv1,
                supports10BitHdrVp9 = supports10BitVp9,
                supports4k60Video = supports4k60,
                maxAchievable4kFps = max4kFps,
                supportsXheAacCodec = supportsXheAac,
                supportsIamfCodec = supportsIamfCodec,
            )
            cachedStaticReport = report
            return report
        }
    }

    @Suppress("DEPRECATION")
    fun supportsDolbyVisionDisplay(context: Context): Boolean = runCatching {
        val appCtx = context.applicationContext
        val dm = appCtx.getSystemService(DisplayManager::class.java)
        val hdrTypes = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities?.supportedHdrTypes
        val displayDv = hdrTypes?.any { it == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION } == true
        val hasHwDv = probeStaticCodecReport(appCtx).hasHardwareDolbyVisionDecoder
        crossCheckDolbyVisionSupport(displayDv, hasHwDv)
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    fun supportsHdr10PlusDisplay(context: Context): Boolean = runCatching {
        val dm = context.applicationContext.getSystemService(DisplayManager::class.java)
        val hdrTypes = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities?.supportedHdrTypes
        hdrTypes?.any { it == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS } == true
    }.getOrDefault(false)

    fun supportsSpatializer(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 32) return false
        return runCatching {
            val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return@runCatching false
            val spatializer = am.spatializer
            spatializer.isAvailable &&
                spatializer.isEnabled &&
                spatializer.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
        }.getOrDefault(false)
    }

    fun canSpatializeMultichannelPcm(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 32) return false
        return runCatching {
            val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return@runCatching false
            val spatializer = am.spatializer
            if (!spatializer.isAvailable || !spatializer.isEnabled ||
                spatializer.immersiveAudioLevel == Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
            ) {
                return@runCatching false
            }
            val attrs = AudioAttributes.DEFAULT.audioAttributesV21.audioAttributes
            val pcm51 = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                .build()
            spatializer.canBeSpatialized(attrs, pcm51)
        }.getOrDefault(false)
    }

    fun shouldSkipClientStereoDownmixForSpatializer(
        context: Context,
        isTvDevice: Boolean,
    ): Boolean = !isTvDevice && canSpatializeMultichannelPcm(context)

    fun supportsVvcHardware(context: Context): Boolean =
        probeStaticCodecReport(context.applicationContext).supportsVvcHardware

    fun supportsVc1Hardware(context: Context): Boolean =
        probeStaticCodecReport(context.applicationContext).supportsVc1Hardware

    fun hasMediaTekVc1Quirk(context: Context): Boolean =
        probeStaticCodecReport(context.applicationContext).hasMediaTekVc1Quirk

    fun supportsH264Hi10pHardware(context: Context): Boolean =
        probeStaticCodecReport(context.applicationContext).supportsH264Hi10pHardware

    fun supportsDvProfile10(context: Context): Boolean =
        probeStaticCodecReport(context.applicationContext).supportsDvProfile10

    fun get(context: Context): DeviceCapabilitySnapshot = getOrComputeCachedSnapshot {
        val appCtx = context.applicationContext
        val report = probeStaticCodecReport(appCtx)
        val supportsDv = supportsDolbyVisionDisplay(appCtx)
        val supportsHdr10Plus = supportsHdr10PlusDisplay(appCtx)
        val supportsSpatializer = supportsSpatializer(appCtx)
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(appCtx)
        val passthroughAudio = if (btActive) {
            emptySet()
        } else {
            runCatching {
                val caps = AudioCapabilities.getCapabilities(appCtx)
                val direct = DialbirdAudioCapabilities.probeDirectAudioCapabilities(
                    appCtx,
                    verifyAudioTrackProbe = false,
                )
                val out = extractPassthroughCodecs(
                    supportsEncoding = { enc -> caps.supportsEncoding(enc) || enc in direct.encodings },
                    bluetoothAudioActive = false,
                )
                out
            }.getOrDefault(emptySet())
        }
        DeviceCapabilitySnapshot(
            videoCodecs = report.videoCodecs,
            supportsDolbyVisionDisplay = supportsDv,
            passthroughAudioCodecs = passthroughAudio,
            supportsSpatializer = supportsSpatializer,
            supportsHdr10PlusDisplay = supportsHdr10Plus,
            supportsVvcHardware = report.supportsVvcHardware,
            supportsVc1Hardware = report.supportsVc1Hardware,
            supportsDvProfile10 = report.supportsDvProfile10,
            bluetoothAudioActive = btActive,
        )
    }

    fun buildAudioCapabilitiesSignature(
        caps: AudioCapabilities,
        maxChannels: Int = 8,
        bluetoothAudioActive: Boolean = false,
    ): Int = buildAudioCapabilitiesSignature(
        supportsEncoding = caps::supportsEncoding,
        maxChannels = maxChannels,
        bluetoothAudioActive = bluetoothAudioActive,
    )

    internal fun buildAudioCapabilitiesSignature(
        supportsEncoding: (Int) -> Boolean,
        maxChannels: Int = 8,
        bluetoothAudioActive: Boolean = false,
    ): Int {
        var sig = maxChannels.coerceIn(0, 31)
        if (bluetoothAudioActive) {
            sig = sig or (1 shl 30)
        }
        val encodings = ArrayList<Int>(20).apply {
            add(AudioFormat.ENCODING_AC3)
            add(AudioFormat.ENCODING_E_AC3)
            add(AudioFormat.ENCODING_E_AC3_JOC)
            add(AudioFormat.ENCODING_DTS)
            add(AudioFormat.ENCODING_DTS_HD)
            add(AudioFormat.ENCODING_DOLBY_TRUEHD)
            add(AudioFormat.ENCODING_AC4)
            add(AudioFormat.ENCODING_IEC61937)
            for (enc in DialbirdAudioCapabilities.mpeghEncodings()) add(enc)
            DialbirdAudioCapabilities.dtsUhdP2EncodingOrNull()?.let { add(it) }
            for (enc in DialbirdAudioCapabilities.iamfEncodings()) add(enc)
        }
        for (i in encodings.indices) {
            if (i + 5 >= 30) break
            if (supportsEncoding(encodings[i])) {
                sig = sig or (1 shl (i + 5))
            }
        }
        return sig
    }

    internal fun extractPassthroughCodecs(caps: AudioCapabilities): Set<String> =
        extractPassthroughCodecs(caps::supportsEncoding, bluetoothAudioActive = false)

    internal fun extractPassthroughCodecs(
        supportsEncoding: (Int) -> Boolean,
        bluetoothAudioActive: Boolean = false,
    ): Set<String> {
        if (bluetoothAudioActive) return emptySet()
        val out = LinkedHashSet<String>()
        if (supportsEncoding(AudioFormat.ENCODING_AC3)) out.add("ac3")
        if (supportsEncoding(AudioFormat.ENCODING_E_AC3) ||
            supportsEncoding(AudioFormat.ENCODING_E_AC3_JOC)
        ) {
            out.add("eac3")
        }
        if (supportsEncoding(AudioFormat.ENCODING_DTS) ||
            supportsEncoding(AudioFormat.ENCODING_DTS_HD)
        ) {
            out.add("dts")
        }
        if (supportsEncoding(AudioFormat.ENCODING_DOLBY_TRUEHD)) {
            out.add("truehd")
        }
        if (supportsEncoding(AudioFormat.ENCODING_AC4)) {
            out.add("ac4")
        }
        if (DialbirdAudioCapabilities.mpeghEncodings().any(supportsEncoding)) {
            out.add("mpegh")
        }
        val dtsUhd = DialbirdAudioCapabilities.dtsUhdP2EncodingOrNull()
        if ((dtsUhd != null && supportsEncoding(dtsUhd)) || supportsEncoding(C.ENCODING_DTS_UHD_P2)) {
            out.add("dts-uhd-p2")
        }
        if (DialbirdAudioCapabilities.iamfEncodings().any(supportsEncoding)) {
            out.add("iamf")
        }
        return out
    }
}
