package com.dialbird.app.vm.core

/** Test host that stores offline downloads under [downloadsDir]. */
class JvmVodDownloadPlatformHost(
    private val downloadsDir: String? = null,
) : VodDownloadPlatformHost {
    override fun downloadsDirPath(): String? = downloadsDir?.trim()?.takeIf { it.isNotEmpty() }
}
