package com.dialbird.app.vm.core

import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.datetime.TimeZone

class LanOnboardingCallbacks(
    val onAddSource: suspend (PlaylistSourceEntity, SourceSecrets) -> String,
    val onImportBackupJson: suspend (String) -> String,
    val onImportBackupJsonWithPassphrase: suspend (String, String?) -> String,
    val onTimeoutStop: () -> Unit,
    val defaultLangTag: String,
    val onExportBackupJson: suspend (Boolean) -> String,
    val onLockoutStop: () -> Unit,
    val timeZoneProvider: () -> TimeZone,
    val onConfigureJellyfin: suspend (String, String, String) -> String,
    val onConfigureSmb: suspend (WebSmbSubmission) -> String,
    val editorHandler: LanPlaylistEditorHandler?,
    /** Editor page HTML, or null when the platform does not bundle it (the `/editor` route then answers 404). */
    val editorHtmlProvider: () -> String?,
    val onCloneTransferComplete: (Long) -> Unit = {},
)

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
    fun timeZone(): TimeZone
}

/** Platform statics used by the LAN domain, behind a port so the controller runs in KMP/JVM/Apple. */
interface LanPlatform {
    fun resolveLocalLanIp(): String
    fun generateQrMatrix(url: String, sizePx: Int): QrMatrix?
    fun readAssetText(assetName: String): String
    fun storedLanguageTag(): String
    fun activeLocaleTag(): String
    fun discoverSharingTvs(): List<DiscoveredCloneTv>
    fun probeServerCertificateFingerprint(host: String, port: Int): String
    fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String
    fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint? = null
}
