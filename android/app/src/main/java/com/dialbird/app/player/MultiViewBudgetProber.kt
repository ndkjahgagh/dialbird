package com.dialbird.app.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build

@Volatile
private var cachedDecoderCap: Int? = null

private fun probeHardwareDecoderInstances(
    codecs: Array<MediaCodecInfo>,
    mimeType: String,
): Int = runCatching {
    codecs
        .filter { info ->
            !info.isEncoder &&
                info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
        .maxOfOrNull { info ->
            runCatching {
                info.getCapabilitiesForType(mimeType).maxSupportedInstances
            }.getOrDefault(0)
        } ?: 0
}.getOrDefault(0)

/**
 * Probes device hardware video decoder instance count (AVC, HEVC, AV1) + system memory to pick a
 * safe default Multi-View decoder cap (`1..4`) tailored to low-RAM boxes vs flagship shields/phones.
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

        when {
            hardwareDecoderCap == 1 -> 1
            memInfo.totalMem > 0L && totalGiB < 2.6 -> 2
            hardwareDecoderCap >= 4 && totalGiB >= 3.8 -> 4
            hardwareDecoderCap >= 3 && totalGiB >= 2.8 -> 3
            totalGiB >= 5.5 && hardwareDecoderCap == 0 -> 3
            else -> 2
        }.let { base ->
            val isFireTv = Build.MODEL.orEmpty().startsWith("AFT", ignoreCase = true)
            if (isFireTv && memInfo.totalMem > 0L && totalGiB < 3.0) {
                base.coerceAtMost(2)
            } else {
                base
            }
        }.coerceIn(1, 4)
    }
    cachedDecoderCap = computed
    return computed
}
