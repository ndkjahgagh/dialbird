package com.dialbird.app.vm

import com.dialbird.app.LanSetupUiState
import com.dialbird.app.data.config.CloneClientErrorCode
import com.dialbird.app.data.config.CloneClientException
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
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
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    private val lanOnboardingServer: LanOnboardingServer by lazy {
        LanOnboardingServer(
            onAddSource = { source, secrets ->
                check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                val gen = lanOnboardingServer.currentGeneration
                host.persistSource(source, secrets)
                scope.launch {
                    host.syncSingleSource(source.id)
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                str(VmStringKey.SOURCE_LAN_SAVED_SYNC, source.name)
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
                        showToast(str(VmStringKey.ERR_LAN_TIMER_EXPIRED))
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
                        showToast(str(VmStringKey.ERR_LAN_PIN_LOCKED_SESSION))
                    }
                }
            },
            zoneIdProvider = { host.zoneId() },
            onConfigureJellyfin = { serverUrl, username, password ->
                check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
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
                    showToast(str(VmStringKey.ERR_LAN_CONNECT_WIFI))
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
                    showToast(str(VmStringKey.ERR_LAN_SERVER_OPEN_FAILED, ip))
                    return@withLock
                }
                val host = if (':' in actualIp) "[$actualIp]" else actualIp
                val url = "https://$host:$port"
                val qr = platform.generateQrMatrix(url, 320)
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
                            qrMatrix = qr,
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
                CloneClientErrorCode.INVALID_HOST -> str(VmStringKey.TV_CLONE_ERR_HOST)
                CloneClientErrorCode.INVALID_PORT -> str(VmStringKey.TV_CLONE_ERR_PORT)
                CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(VmStringKey.TV_CLONE_ERR_MISMATCH)
                else -> str(VmStringKey.TV_CLONE_ERR_NETWORK)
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
        check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT) }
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
                CloneClientErrorCode.INVALID_HOST -> str(VmStringKey.TV_CLONE_ERR_HOST)
                CloneClientErrorCode.INVALID_PORT -> str(VmStringKey.TV_CLONE_ERR_PORT)
                CloneClientErrorCode.INVALID_PIN -> str(VmStringKey.TV_CLONE_ERR_PIN)
                CloneClientErrorCode.INVALID_FINGERPRINT ->
                    str(VmStringKey.TV_CLONE_ERR_FINGERPRINT, LanTvCloneClient.MIN_FINGERPRINT_HEX_CHARS)
                CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(VmStringKey.TV_CLONE_ERR_MISMATCH)
                CloneClientErrorCode.RESPONSE_TOO_LARGE -> str(VmStringKey.TV_CLONE_ERR_TOO_LARGE)
                CloneClientErrorCode.EMPTY_RESPONSE -> str(VmStringKey.TV_CLONE_ERR_EMPTY)
                CloneClientErrorCode.NETWORK_ERROR -> str(VmStringKey.TV_CLONE_ERR_NETWORK)
                CloneClientErrorCode.SERVER_REJECTED ->
                    err.message?.takeIf { it.isNotBlank() } ?: str(VmStringKey.TV_CLONE_ERR_FAILED)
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
