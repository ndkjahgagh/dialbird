package com.dialbird.app.vm.core

import android.app.Application
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale

class AndroidLanPlatform(private val app: Application) : LanPlatform {
    override fun resolveLocalLanIp(): String = LanOnboardingServer.resolveLocalLanIp(app)
    override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? =
        LanOnboardingServer.generateQrMatrix(url, sizePx)
    override fun readAssetText(assetName: String): String =
        app.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
    override fun storedLanguageTag(): String = AppLocaleContext.readStoredTag(app)
    override fun activeLocaleTag(): String = DialbirdLocales.activeLocale(app).toLanguageTag()
    override fun discoverSharingTvs(): List<DiscoveredCloneTv> = LanTvCloneClient.discoverSharingTvs()
    override fun probeServerCertificateFingerprint(host: String, port: Int): String =
        LanTvCloneClient.probeServerCertificateFingerprint(host, port)
    override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String =
        LanTvCloneClient.pullBackupJson(
            host = host,
            port = port,
            pin = pin,
            expectedFingerprintPrefix = expectedFingerprintPrefix,
        )
    override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint =
        buildJvmLanOnboardingEndpoint(callbacks)
}
