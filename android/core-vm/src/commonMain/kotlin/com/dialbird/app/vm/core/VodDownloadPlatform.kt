package com.dialbird.app.vm.core

/**
 * Platform adapter for offline VOD downloads (target directory path, optional foreground
 * service / notification progress hook, and local file deletion fallback).
 */
interface VodDownloadPlatformHost {
    /** Android supplies a process owner. Other hosts keep controller-scoped transfers. */
    val transferRegistry: com.dialbird.app.vm.VodTransferRegistry? get() = null

    /** Directory path where offline VOD `.part` and completed media files are stored, or `null` if unavailable. */
    fun downloadsDirPath(): String? = null

    /** Optional hook invoked whenever the number of active downloads changes. */
    fun onDownloadActiveChanged(activeCount: Int, activeTitle: String?) {}

    /** Optional platform fallback to delete a downloaded file outside okio. */
    fun deleteLocalFile(path: String): Boolean = false

    /** Returns true if current network is unmetered / Wi-Fi / Ethernet. */
    fun isWifiConnected(): Boolean = true

    /** Optional offline downloads storage quota in bytes (`0L` = unlimited). */
    fun maxOfflineStorageBytes(): Long = 0L

    companion object {
        val NoOp: VodDownloadPlatformHost = NoOpVodDownloadPlatformHost
    }
}

private object NoOpVodDownloadPlatformHost : VodDownloadPlatformHost

/** Default JVM/Desktop implementation storing offline downloads under [downloadsDir] when provided. */
class JvmVodDownloadPlatformHost(
    private val downloadsDir: String? = null,
) : VodDownloadPlatformHost {
    override fun downloadsDirPath(): String? = downloadsDir?.trim()?.takeIf { it.isNotEmpty() }
}
