package com.dialbird.app.vm.core

import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import java.time.ZoneId

/** What the LAN onboarding domain needs from DialbirdStore. Never called from construction. */
interface LanHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets)
    fun syncSingleSource(sourceId: String)
    suspend fun importBackupJson(raw: String, passphrase: String? = null, allowPlaintextCredentials: Boolean = false): String
    suspend fun exportQuickClonePayload(includeCredentials: Boolean): String
    suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String
    suspend fun configureSmb(sub: WebSmbSubmission): String
    fun zoneId(): ZoneId
}

/** Platform statics used by the LAN domain, behind a port so the controller runs in KMP/JVM. */
interface LanPlatform {
    fun resolveLocalLanIp(): String
    fun generateQrMatrix(url: String, sizePx: Int): QrMatrix?
    fun readAssetText(assetName: String): String
    fun storedLanguageTag(): String
    fun activeLocaleTag(): String
    fun discoverSharingTvs(): List<DiscoveredCloneTv>
    fun probeServerCertificateFingerprint(host: String, port: Int): String
    fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String
}
