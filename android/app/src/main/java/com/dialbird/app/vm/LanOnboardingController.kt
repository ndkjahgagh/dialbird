package com.dialbird.app.vm

import android.app.Application
import android.graphics.Bitmap
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.R
import com.dialbird.app.data.config.CloneClientErrorCode
import com.dialbird.app.data.config.CloneClientException
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** What the LAN onboarding domain needs from the rest of MainViewModel. Never called from construction. */
interface LanHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets)
    fun syncSingleSource(sourceId: String)
    suspend fun importBackupJson(raw: String, passphrase: String? = null, allowPlaintextCredentials: Boolean = false): String
    suspend fun exportQuickClonePayload(includeCredentials: Boolean): String
    /** Captures jellyfinCredentialGen / bumps jellyfinAuthAttemptGen, then connectJellyfinFromPhone. */
    suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String
    /** configureSmbFromLan(sub) */
    suspend fun configureSmb(sub: WebSmbSubmission): String
    fun zoneId(): java.time.ZoneId
}

/** Android statics used by the LAN domain, behind a port so the controller runs on the JVM. */
interface LanPlatform {
    fun resolveLocalLanIp(): String
    fun generateQrBitmap(url: String, sizePx: Int): Bitmap?
    fun readAssetText(assetName: String): String
    /** AppLocaleContext.readStoredTag(app) */
    fun storedLanguageTag(): String
    /** DialbirdLocales.activeLocale(app).toLanguageTag() */
    fun activeLocaleTag(): String
    fun discoverSharingTvs(): List<DiscoveredCloneTv>
    fun probeServerCertificateFingerprint(host: String, port: Int): String
    fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String
}

class AndroidLanPlatform(private val app: Application) : LanPlatform {
    override fun resolveLocalLanIp(): String = LanOnboardingServer.resolveLocalLanIp(app)
    override fun generateQrBitmap(url: String, sizePx: Int): Bitmap? = LanOnboardingServer.generateQrBitmap(url, sizePx)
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
}

/**
 * LanOnboardingServer lifecycle (start/stop, generation-guarded auto-stop, timeout/lockout notices,
 * default language), the lanSetup sub-state, and client-side TV clone discovery/probe/pull.
 * Moved verbatim from MainViewModel; dispatchers are injectable with production defaults.
 */
class LanOnboardingController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: LanHost,
    private val platform: LanPlatform,
    private val toasts: ToastController,
    private val strings: Strings,
    private val editorHandlerFactory: () -> LanPlaylistEditorHandler?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
) : DomainController(parent) {
    private val lanLifecycleMutex = Mutex()
    private val lanSessionSeq = AtomicLong(0L)
    private var lanStartJob: Job? = null

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(id: Int, vararg args: Any): String = strings.str(id, *args)

    private val lanOnboardingServer: LanOnboardingServer by lazy {
        LanOnboardingServer(
            onAddSource = { source, secrets ->
                check(!ui.value.parent.restricted) { str(R.string.parental_access_required) }
                val gen = lanOnboardingServer.currentGeneration
                host.persistSource(source, secrets)
                scope.launch {
                    host.syncSingleSource(source.id)
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                str(R.string.source_lan_saved_sync, source.name)
            },
            onImportBackupJson = { raw ->
                val gen = lanOnboardingServer.currentGeneration
                val result = host.importBackupJson(raw)
                scope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                result
            },
            onImportBackupJsonWithPassphrase = { raw, passphrase ->
                val gen = lanOnboardingServer.currentGeneration
                val result = host.importBackupJson(raw, passphrase)
                scope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                result
            },
            onTimeoutStop = {
                scope.launch(mainImmediate) {
                    if (!lanOnboardingServer.isRunning) {
                        ui.update { it.copy(lanSetup = LanSetupUiState()) }
                        showToast(str(R.string.err_lan_timer_expired))
                    }
                }
            },
            defaultLangTag = platform.storedLanguageTag()
                .ifEmpty { platform.activeLocaleTag() },
            onExportBackupJson = { includeCreds ->
                val gen = lanOnboardingServer.currentGeneration
                val exported = host.exportQuickClonePayload(includeCredentials = includeCreds)
                scope.launch {
                    delay(600L)
                    stopLanOnboardingIfGeneration(gen)
                }
                exported
            },
            onLockoutStop = {
                scope.launch(mainImmediate) {
                    if (!lanOnboardingServer.isRunning) {
                        ui.update { it.copy(lanSetup = LanSetupUiState()) }
                        showToast(str(R.string.err_lan_pin_locked_session))
                    }
                }
            },
            zoneIdProvider = { host.zoneId() },
            onConfigureJellyfin = { serverUrl, username, password ->
                check(!ui.value.parent.restricted) { str(R.string.parental_access_required) }
                val gen = lanOnboardingServer.currentGeneration
                val msg = host.configureJellyfin(serverUrl, username, password)
                scope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                msg
            },
            onConfigureSmb = { sub ->
                val gen = lanOnboardingServer.currentGeneration
                val msg = host.configureSmb(sub)
                scope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                msg
            },
            editorHandler = editorHandlerFactory(),
            editorHtmlProvider = { readAssetText("lan_editor.html") },
        )
    }

    /** lanOnboardingServer.setDefaultLanguage(tag) (constructs the lazy server, as before). */
    fun setDefaultLanguage(langTag: String) {
        lanOnboardingServer.setDefaultLanguage(langTag)
    }

    internal fun isLoopbackIpString(ip: String): Boolean {
        val clean = ip.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return true
        return runCatching { java.net.InetAddress.getByName(clean).isLoopbackAddress }.getOrDefault(false)
    }

    private fun readAssetText(assetName: String): String = platform.readAssetText(assetName)

    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) {
        if (ui.value.parent.restricted) return host.openSettings()
        val mySeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                if (!isActive || lanSessionSeq.get() != mySeq) return@withLock
                val ip = platform.resolveLocalLanIp()
                if (ip.isBlank() || isLoopbackIpString(ip)) {
                    showToast(str(R.string.err_lan_connect_wifi))
                    return@withLock
                }
                val effectiveLang = ui.value.appLanguageTag
                    .ifEmpty { platform.activeLocaleTag() }
                val port = runCatching {
                    lanOnboardingServer.start(
                        scope,
                        bindHostIp = ip,
                        langTag = effectiveLang,
                        cloneExportMode = cloneShareMode,
                        cloneIncludeCredentials = cloneShareMode && cloneIncludeCredentials,
                    )
                }.getOrNull()
                val serverGen = lanOnboardingServer.currentGeneration
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                val actualIp = lanOnboardingServer.boundHostIp
                if (port == null || actualIp.isBlank() || isLoopbackIpString(actualIp)) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    showToast(str(R.string.err_lan_server_open_failed, ip))
                    return@withLock
                }
                val host = if (':' in actualIp) "[$actualIp]" else actualIp
                val url = "https://$host:$port"
                val qr = platform.generateQrBitmap(url, 320)
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                ui.update {
                    it.copy(
                        lanSetup = LanSetupUiState(
                            isActive = true,
                            url = url,
                            pin = lanOnboardingServer.activePin,
                            certificateFingerprint = lanOnboardingServer.certificateFingerprint,
                            qrBitmap = qr,
                            isCloneShareMode = cloneShareMode,
                            cloneIncludesCredentials = cloneShareMode && cloneIncludeCredentials,
                        )
                    )
                }
            }
        }
    }

    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = withContext(ioDispatcher) {
        runCatching { platform.discoverSharingTvs() }.getOrDefault(emptyList())
    }

    suspend fun probeLanCloneFingerprint(host: String, port: Int): String {
        return try {
            withContext(ioDispatcher) {
                platform.probeServerCertificateFingerprint(host, port)
            }
        } catch (err: CloneClientException) {
            val localized = when (err.code) {
                CloneClientErrorCode.INVALID_HOST -> str(R.string.tv_clone_err_host)
                CloneClientErrorCode.INVALID_PORT -> str(R.string.tv_clone_err_port)
                CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(R.string.tv_clone_err_mismatch)
                else -> str(R.string.tv_clone_err_network)
            }
            throw IllegalStateException(localized, err)
        }
    }

    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String {
        check(!ui.value.parent.restricted) { str(R.string.parental_unlock_before_export) }
        val rawJson = try {
            withContext(ioDispatcher) {
                platform.pullBackupJson(
                    host = host,
                    port = port,
                    pin = pin,
                    expectedFingerprintPrefix = expectedFingerprintPrefix,
                )
            }
        } catch (err: CloneClientException) {
            val localized = when (err.code) {
                CloneClientErrorCode.INVALID_HOST -> str(R.string.tv_clone_err_host)
                CloneClientErrorCode.INVALID_PORT -> str(R.string.tv_clone_err_port)
                CloneClientErrorCode.INVALID_PIN -> str(R.string.tv_clone_err_pin)
                CloneClientErrorCode.INVALID_FINGERPRINT ->
                    str(R.string.tv_clone_err_fingerprint, LanTvCloneClient.MIN_FINGERPRINT_HEX_CHARS)
                CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(R.string.tv_clone_err_mismatch)
                CloneClientErrorCode.RESPONSE_TOO_LARGE -> str(R.string.tv_clone_err_too_large)
                CloneClientErrorCode.EMPTY_RESPONSE -> str(R.string.tv_clone_err_empty)
                CloneClientErrorCode.NETWORK_ERROR -> str(R.string.tv_clone_err_network)
                CloneClientErrorCode.SERVER_REJECTED ->
                    err.message?.takeIf { it.isNotBlank() } ?: str(R.string.tv_clone_err_failed)
            }
            throw IllegalStateException(localized, err)
        }
        return this.host.importBackupJson(rawJson, allowPlaintextCredentials = true)
    }

    fun stopLanOnboarding() {
        val stopSeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = null
        ui.update { it.copy(lanSetup = LanSetupUiState()) }
        scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                if (lanSessionSeq.get() == stopSeq) {
                    lanOnboardingServer.stop(notifyTimeout = false)
                }
            }
        }
    }

    private fun stopLanOnboardingIfGeneration(expectedGen: Long) {
        if (expectedGen <= 0L) return
        scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                if (lanOnboardingServer.currentGeneration == expectedGen) {
                    lanOnboardingServer.stopIfGeneration(expectedGen, notifyTimeout = false)
                    withContext(mainImmediate) {
                        if (lanOnboardingServer.currentGeneration == expectedGen && !lanOnboardingServer.isRunning) {
                            ui.update { it.copy(lanSetup = LanSetupUiState()) }
                        }
                    }
                }
            }
        }
    }

    /** Unconditional: constructs the lazy server if needed and stops it, exactly as the VM did. */
    override fun onCleared() {
        lanOnboardingServer.stop(notifyTimeout = false)
    }
}
