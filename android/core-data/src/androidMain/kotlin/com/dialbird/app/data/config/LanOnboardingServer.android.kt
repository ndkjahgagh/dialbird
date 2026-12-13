package com.dialbird.app.data.config

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.dialbird.app.data.net.DialbirdIpUtils
import java.net.Inet4Address
import java.util.Locale

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class LanOnboardingServerCompanionBase {
    fun resolveLocalLanIp(context: Context): String {
        var ulaFallback: String? = null
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                @Suppress("DEPRECATION")
                val candidateNets = buildList {
                    cm.activeNetwork?.let(::add)
                    cm.allNetworks.forEach { if (it !in this) add(it) }
                }
                for (net in candidateNets) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                    val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    if (!isLanTransport) continue
                    val lp: LinkProperties? = cm.getLinkProperties(net)
                    val linkIp = lp?.linkAddresses
                        ?.mapNotNull { it.address as? Inet4Address }
                        ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                        ?.let(LanOnboardingServer::canonicalizeLanIp)
                    if (!linkIp.isNullOrBlank()) return linkIp
                    if (ulaFallback == null) {
                        ulaFallback = lp?.linkAddresses
                            ?.map { it.address }
                            ?.firstOrNull(LanOnboardingServer::isEligibleUlaIpv6)
                            ?.let(LanOnboardingServer::canonicalizeLanIp)
                            ?.takeIf { it.isNotBlank() }
                    }
                }
            }
        }
        val ifaceIp = LanOnboardingServer.resolveLocalLanIp(initialUlaFallback = ulaFallback)
        if (!ifaceIp.isNullOrBlank() && ifaceIp != "127.0.0.1") {
            return ifaceIp
        }
        @Suppress("DEPRECATION")
        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                val bytes = byteArrayOf(
                    (ipInt and 0xff).toByte(),
                    ((ipInt shr 8) and 0xff).toByte(),
                    ((ipInt shr 16) and 0xff).toByte(),
                    ((ipInt shr 24) and 0xff).toByte(),
                )
                if (DialbirdIpUtils.isAllowedLanAddressBytes(bytes)) {
                    return String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ipInt and 0xff,
                        (ipInt shr 8) and 0xff,
                        (ipInt shr 16) and 0xff,
                        (ipInt shr 24) and 0xff,
                    )
                }
            }
        }
        return ifaceIp ?: "127.0.0.1"
    }

    fun generateQrBitmap(content: String, sizePx: Int = 360): Bitmap? {
        val qr = LanOnboardingServer.generateQrMatrix(content, sizePx) ?: return null
        return runCatching {
            val bits = qr.bits
            val pixels = IntArray(qr.width * qr.height) { idx ->
                if (bits[idx]) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(pixels, qr.width, qr.height, Bitmap.Config.ARGB_8888)
        }.getOrNull()
    }
}
