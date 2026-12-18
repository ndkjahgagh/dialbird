package com.dialbird.app.player

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.io.File

object DeviceProfile {
    private const val MIB = 1024L * 1024L

    @Volatile
    private var cachedTier: DeviceMemoryTier? = null

    fun computeTier(totalRamBytes: Long, memoryClassMb: Int): DeviceMemoryTier {
        val totalRamTier = when {
            totalRamBytes <= 0L || totalRamBytes < 1_536L * MIB -> DeviceMemoryTier.LOW
            totalRamBytes < 3_072L * MIB -> DeviceMemoryTier.STANDARD
            else -> DeviceMemoryTier.HIGH
        }
        val heapClassTier = when {
            memoryClassMb <= 0 || memoryClassMb < 192 -> DeviceMemoryTier.LOW
            memoryClassMb < 384 -> DeviceMemoryTier.STANDARD
            else -> DeviceMemoryTier.HIGH
        }
        return if (totalRamTier.ordinal <= heapClassTier.ordinal) totalRamTier else heapClassTier
    }

    fun tier(context: Context): DeviceMemoryTier {
        cachedTier?.let { return it }
        val computed = runCatching {
            val am = context.applicationContext.getSystemService(ActivityManager::class.java)
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val heapMb = am?.memoryClass ?: 128
            computeTier(memInfo.totalMem, heapMb)
        }.getOrDefault(DeviceMemoryTier.LOW)
        cachedTier = computed
        return computed
    }

    /** SQLite `PRAGMA cache_size` value (negative = KiB, 0 = keep SQLite default). */
    fun sqliteCacheSizeKb(tier: DeviceMemoryTier): Int = when (tier) {
        DeviceMemoryTier.LOW -> -4_000
        DeviceMemoryTier.STANDARD -> -16_000
        DeviceMemoryTier.HIGH -> -32_000
    }

    fun sqliteCacheSizeKb(context: Context): Int = sqliteCacheSizeKb(tier(context))

    /**
     * SQLite `PRAGMA mmap_size` value in bytes.
     * Skips mmap (`0L`) on 32-bit processes (e.g. `armeabi-v7a`) where virtual address space is tight.
     */
    fun sqliteMmapSizeBytes(
        tier: DeviceMemoryTier,
        is64BitProcess: Boolean = Process.is64Bit(),
    ): Long {
        if (!is64BitProcess) return 0L
        return when (tier) {
            DeviceMemoryTier.LOW -> 0L
            DeviceMemoryTier.STANDARD -> 67_108_864L // 64 MiB
            DeviceMemoryTier.HIGH -> 134_217_728L // 128 MiB
        }
    }

    fun sqliteMmapSizeBytes(context: Context): Long = sqliteMmapSizeBytes(tier(context))

    /** Coil RAM cache cap: 10% of `Runtime.maxMemory()`, clamped to tier cap and >= 8 MiB. */
    fun coilMemoryCacheBytes(
        tier: DeviceMemoryTier,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): Int {
        val tierCap = when (tier) {
            DeviceMemoryTier.LOW -> 16L * MIB
            DeviceMemoryTier.STANDARD -> 32L * MIB
            DeviceMemoryTier.HIGH -> 48L * MIB
        }
        val tenPercent = if (maxHeapBytes > 0L) maxHeapBytes / 10L else tierCap
        return minOf(tenPercent, tierCap).coerceIn(8L * MIB, 48L * MIB).toInt()
    }

    fun coilMemoryCacheBytes(context: Context): Int = coilMemoryCacheBytes(tier(context))

    /** Media3 forward sample buffer ceiling: 22% of `Runtime.maxMemory()`, clamped to tier cap. */
    fun media3ForwardBufferCapBytes(
        tier: DeviceMemoryTier,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): Int {
        val tierCap = when (tier) {
            DeviceMemoryTier.LOW -> 20L * MIB
            DeviceMemoryTier.STANDARD -> 40L * MIB
            DeviceMemoryTier.HIGH -> 64L * MIB
        }
        val heapBudget = if (maxHeapBytes > 0L) {
            (maxHeapBytes / 100L) * 22L + ((maxHeapBytes % 100L) * 22L) / 100L
        } else {
            tierCap
        }
        return minOf(heapBudget, tierCap).coerceIn(10L * MIB, 64L * MIB).toInt()
    }

    fun media3ForwardBufferCapBytes(context: Context): Int = media3ForwardBufferCapBytes(tier(context))

    /** Media3 live back-buffer ceiling: 18% of `Runtime.maxMemory()`, clamped to tier cap. */
    fun media3BackBufferCapBytes(
        tier: DeviceMemoryTier,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): Int {
        val tierCap = when (tier) {
            DeviceMemoryTier.LOW -> 16L * MIB
            DeviceMemoryTier.STANDARD -> 32L * MIB
            DeviceMemoryTier.HIGH -> 48L * MIB
        }
        val heapBudget = if (maxHeapBytes > 0L) {
            (maxHeapBytes / 100L) * 18L + ((maxHeapBytes % 100L) * 18L) / 100L
        } else {
            tierCap
        }
        return minOf(heapBudget, tierCap).coerceIn(8L * MIB, 48L * MIB).toInt()
    }

    fun media3BackBufferCapBytes(context: Context): Int = media3BackBufferCapBytes(tier(context))

    /**
     * Storage-budgeted VOD/image disk cache cap: `min(maxCapBytes, 5% usableSpace)` when free
     * space is >= 200 MiB, otherwise `0L` so low-storage TV sticks are never starved.
     */
    fun budgetedDiskCacheBytes(
        cacheDir: File,
        maxCapBytes: Long,
        minFreeBytes: Long = 200L * MIB,
    ): Long = runCatching {
        var existingDir: File? = cacheDir
        while (existingDir != null && !existingDir.exists()) {
            existingDir = existingDir.parentFile
        }
        val usable = (existingDir ?: cacheDir).usableSpace
        if (usable < minFreeBytes) return@runCatching 0L
        minOf(maxCapBytes, usable / 20L).coerceAtLeast(0L)
    }.getOrDefault(0L)

    /** Best-effort open file-descriptor count from `/proc/self/fd` (call off Main thread). */
    fun openFdCount(): Int = runCatching {
        File("/proc/self/fd").list()?.size ?: -1
    }.getOrDefault(-1)

    /** True when open file descriptors approach typical Android per-process soft limits (1024). */
    fun isFdPressureHigh(threshold: Int = 768): Boolean {
        val count = openFdCount()
        return count >= threshold
    }

    val isLowRamHint: Boolean
        get() = cachedTier == DeviceMemoryTier.LOW
}
