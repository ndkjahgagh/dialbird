package com.dialbird.app.player

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.Locale

@Volatile
private var cachedDecoderCap: Int? = null

internal fun isSingleVdecTvCodecList(
    codecNames: Collection<String>,
    totalGiB: Double,
    isTv: Boolean,
): Boolean {
    if (!isTv) return false
    val hasSingleVdecVendor = codecNames.any { name ->
        val lower = name.lowercase(Locale.US)
        lower.startsWith("c2.mtk.") ||
            lower.startsWith("omx.mtk.") ||
            lower.startsWith("c2.mediatek.") ||
            lower.startsWith("c2.amlogic.") ||
            lower.startsWith("omx.amlogic.")
    }
    return hasSingleVdecVendor && (totalGiB <= 0.0 || totalGiB < 3.5)
}

/**
 * `P0-09`: True on devices whose probed Multi-View hardware decoder cap is `<= 2` (such as
 * MediaTek MT9689 Google TVs with a single VDEC block), enabling secondary-tile temporal
 * decimation and conservative 2-tile defaults.
 */
internal fun isConstrainedMultiViewSoc(context: Context): Boolean =
    MultiViewBudgetPolicy.probeRecommendedDecoderCap(context) <= 2

private fun isNonAliasHardwareDecoder(info: MediaCodecInfo): Boolean =
    DeviceMediaCapabilities.shouldInspectCodecInfo(info) && DeviceMediaCapabilities.isHardwareCodec(info)

private fun probeHardwareDecoderInstances(
    codecs: Array<MediaCodecInfo>,
    mimeType: String,
): Int = runCatching {
    codecs
        .filter { info ->
            isNonAliasHardwareDecoder(info) &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
        .maxOfOrNull { info ->
            val matchedType = info.supportedTypes.firstOrNull { it.equals(mimeType, ignoreCase = true) } ?: return@maxOfOrNull 0
            runCatching {
                info.getCapabilitiesForType(matchedType).maxSupportedInstances
            }.getOrDefault(0)
        } ?: 0
}.getOrDefault(0)

@RequiresApi(29)
internal fun computeThroughputTileCapForPerformancePoints(
    points: List<MediaCodecInfo.VideoCapabilities.PerformancePoint>?,
): Int {
    if (points.isNullOrEmpty()) return 4
    // 4 tiles of 720p60 / mixed 1080p+720p require roughly 4K30-4K60 aggregate macroblock throughput.
    if (points.any { it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint.UHD_60) }) {
        return 4
    }
    val threeTileFloor = MediaCodecInfo.VideoCapabilities.PerformancePoint(1920, 1080, 90)
    val qhd60 = MediaCodecInfo.VideoCapabilities.PerformancePoint(2560, 1440, 60)
    if (points.any {
            it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint.UHD_30) ||
                it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint.FHD_120) ||
                it.covers(threeTileFloor) ||
                it.covers(qhd60)
        }
    ) {
        return 3
    }
    // Single 1080p60 or lower cannot safely sustain 3-4 concurrent live video decoders.
    return 2
}

private fun probeHardwareThroughputTileCap(
    codecs: Array<MediaCodecInfo>,
    mimeType: String,
): Int = runCatching {
    // Performance points were added in Q. On Pie the hardware, RAM and Fire TV caps still apply.
    if (Build.VERSION.SDK_INT < 29) return@runCatching 4
    val matching = codecs.filter { info ->
        isNonAliasHardwareDecoder(info) &&
            info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
    }
    if (matching.isEmpty()) return@runCatching 4
    var bestCap = 0
    var sawPoints = false
    for (info in matching) {
        val matchedType = info.supportedTypes.firstOrNull { it.equals(mimeType, ignoreCase = true) } ?: continue
        val points = runCatching {
            info.getCapabilitiesForType(matchedType).videoCapabilities?.supportedPerformancePoints
        }.getOrNull()
        if (!points.isNullOrEmpty()) {
            sawPoints = true
            bestCap = maxOf(bestCap, computeThroughputTileCapForPerformancePoints(points))
        }
    }
    if (sawPoints) bestCap.coerceIn(2, 4) else 4
}.getOrDefault(4)

/**
 * Probes non-alias device hardware video decoder instance count + `PerformancePoint` aggregate
 * throughput (AVC, HEVC, AV1) + system memory to pick a safe default Multi-View decoder cap (`1..4`)
 * tailored to low-RAM boxes vs flagship shields/phones.
 */
fun MultiViewBudgetPolicy.probeRecommendedDecoderCap(context: Context): Int {
    cachedDecoderCap?.let { return it }
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val isLowRam = am?.isLowRamDevice == true
    val memInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
    val totalGiB = memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
    val computed = if (isLowRam || (memInfo.totalMem > 0L && totalGiB < 1.8)) {
        1
    } else {
        val codecs = DeviceMediaCapabilities.getCodecInfos()
        val hwAvcInstances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_AVC)
        val hwHevcInstances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_HEVC)
        val hwAv1Instances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_AV1)
        val hardwareDecoderCap = computeHardwareDecoderCap(hwAvcInstances, hwHevcInstances, hwAv1Instances)

        val avcThroughputCap = probeHardwareThroughputTileCap(codecs, MediaFormat.MIMETYPE_VIDEO_AVC)
        val hevcThroughputCap = probeHardwareThroughputTileCap(codecs, MediaFormat.MIMETYPE_VIDEO_HEVC)
        val throughputTileCap = minOf(avcThroughputCap, hevcThroughputCap)
        val isTv = runCatching {
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true
        }.getOrDefault(false)
        val hwVideoCodecNames = codecs
            .filter { info ->
                isNonAliasHardwareDecoder(info) &&
                    info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) }
            }
            .map { it.name }

        when {
            hardwareDecoderCap == 1 -> 1
            hardwareDecoderCap == 2 -> 2
            memInfo.totalMem > 0L && totalGiB < 2.6 -> 2
            isSingleVdecTvCodecList(hwVideoCodecNames, totalGiB, isTv) -> 2
            hardwareDecoderCap >= 4 && totalGiB >= 3.8 -> 4
            hardwareDecoderCap >= 3 && totalGiB >= 2.8 -> 3
            totalGiB >= 5.5 && hardwareDecoderCap == 0 -> 3
            else -> 2
        }.let { base ->
            val cappedByThroughput = if (base > 2) minOf(base, throughputTileCap) else base
            val isFireTv = Build.MODEL.orEmpty().startsWith("AFT", ignoreCase = true)
            if (isFireTv && memInfo.totalMem > 0L && totalGiB < 3.0) {
                cappedByThroughput.coerceAtMost(2)
            } else {
                cappedByThroughput
            }
        }.coerceIn(1, 4)
    }
    cachedDecoderCap = computed
    return computed
}
