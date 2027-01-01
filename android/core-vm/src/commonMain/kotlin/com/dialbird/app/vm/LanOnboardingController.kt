package com.dialbird.app.vm

import com.dialbird.app.LanSetupUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.LanPhoneSession
import com.dialbird.app.LocalizedCloneImportException
import com.dialbird.app.data.config.CloneClientErrorCode
import com.dialbird.app.data.config.CloneClientException
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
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
import kotlin.concurrent.Volatile

fun interface PhoneRemoteCommands {
    suspend fun execute(body: String, current: () -> Boolean): String?
}

internal fun MainUiState.phoneRemoteAllowed(profileId: String): Boolean =
    activeProfile.id == profileId && isHostForeground && !isInPictureInPictureMode &&
        !activeProfile.isKidsProfile && !isReminderPresentationBlocked &&
        !ControllerAccessPolicy.isMutationBlocked(this) && !effectiveParentRules.restricted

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
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val phoneFactory: (() -> PhoneRemoteCommands)? = null,
) : DomainController(parent) {
    private val lanLifecycleMutex = Mutex()
    private val lanSessionSeq = VmAtomicLong(0L)
    private var lanStartJob: Job? = null
    private val serverCreateLock = SynchronizedObject()
    @Volatile private var serverInstance: LanOnboardingEndpoint? = null
    @Volatile private var serverInitialized: Boolean = false
    @Volatile private var pendingLanguageTag: String? = null

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    private fun getOrCreateServer(): LanOnboardingEndpoint? {
        if (serverInitialized) return serverInstance
        return synchronized(serverCreateLock) {
            if (serverInitialized) return@synchronized serverInstance
            val initialLang = pendingLanguageTag?.takeIf { it.isNotBlank() }
                ?: platform.storedLanguageTag().ifEmpty { platform.activeLocaleTag() }
            val created = platform.createOnboardingEndpoint(
                LanOnboardingCallbacks(
                    onAddSource = { source, secrets ->
                        val st = ui.value
                        check(!ControllerAccessPolicy.isMutationBlocked(st) && !ParentalGate.effectiveRules(st.parent, st.activeProfile).restricted) {
                            str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                        }
                        val gen = serverInstance?.currentGeneration ?: 0L
                        host.persistSource(source, secrets)
                        scope.launch {
                            host.syncSingleSource(source.id)
                            delay(350L)
                            stopLanOnboardingIfGeneration(gen)
                        }
                        str(VmStringKey.SOURCE_LAN_SAVED_SYNC, source.name)
                    },
                    onImportBackupJson = { raw ->
                        val gen = serverInstance?.currentGeneration ?: 0L
                        val result = host.importBackupJson(raw)
                        scope.launch {
                            delay(350L)
                            stopLanOnboardingIfGeneration(gen)
                        }
                        result
                    },
                    onImportBackupJsonWithPassphrase = { raw, passphrase ->
                        val gen = serverInstance?.currentGeneration ?: 0L
                        val result = host.importBackupJson(raw, passphrase)
                        scope.launch {
                            delay(350L)
                            stopLanOnboardingIfGeneration(gen)
                        }
                        result
                    },
                    onTimeoutStop = {
                        scope.launch(mainImmediate) {
                            if (serverInstance?.isRunning != true) {
                                ui.update { it.copy(lanSetup = LanSetupUiState()) }
                                showToast(str(VmStringKey.ERR_LAN_TIMER_EXPIRED))
                            }
                        }
                    },
                    defaultLangTag = initialLang,
                    onExportBackupJson = { includeCreds ->
                        host.exportQuickClonePayload(includeCredentials = includeCreds)
                    },
                    onCloneTransferComplete = ::stopLanOnboardingIfGeneration,
                    onLockoutStop = {
                        scope.launch(mainImmediate) {
                            if (serverInstance?.isRunning != true) {
                                ui.update { it.copy(lanSetup = LanSetupUiState()) }
                                showToast(str(VmStringKey.ERR_LAN_PIN_LOCKED_SESSION))
                            }
                        }
                    },
                    timeZoneProvider = { host.timeZone() },
                    onConfigureJellyfin = { serverUrl, username, password ->
                        val st = ui.value
                        check(!ControllerAccessPolicy.isMutationBlocked(st) && !ParentalGate.effectiveRules(st.parent, st.activeProfile).restricted) {
                            str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                        }
                        val gen = serverInstance?.currentGeneration ?: 0L
                        val msg = host.configureJellyfin(serverUrl, username, password)
                        scope.launch {
                            delay(350L)
                            stopLanOnboardingIfGeneration(gen)
                        }
                        msg
                    },
                    onConfigureSmb = { sub ->
                        val gen = serverInstance?.currentGeneration ?: 0L
                        val msg = host.configureSmb(sub)
                        scope.launch {
                            delay(350L)
                            stopLanOnboardingIfGeneration(gen)
                        }
                        msg
                    },
                    editorHandler = editorHandlerFactory(),
                    editorHtmlProvider = { readAssetText("lan_editor.html").takeIf { it.isNotBlank() } },
                ),
            )
            pendingLanguageTag?.takeIf { it.isNotBlank() }?.let { created?.setDefaultLanguage(it) }
            serverInstance = created
            serverInitialized = true
            created
        }
    }

    /** Records [langTag] without eagerly constructing the LAN server if onboarding was never started. */
    fun setDefaultLanguage(langTag: String) {
        val existing = synchronized(serverCreateLock) {
            pendingLanguageTag = langTag
            serverInstance
        }
        existing?.setDefaultLanguage(langTag)
    }

    internal fun isLoopbackIpString(ip: String): Boolean {
        val clean = ip.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return true
        DialbirdIpUtils.parseFlexibleIpv4Literal(clean)?.let { bytes ->
            return (bytes[0].toInt() and 0xFF) == 127
        }
        DialbirdIpUtils.parseIpv6Literal(clean)?.let { bytes ->
            if ((0..14).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()) return true
            if ((0..9).all { bytes[it] == 0.toByte() } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF &&
                (bytes[12].toInt() and 0xFF) == 127
            ) return true
        }
        return false
    }

    private fun readAssetText(assetName: String): String = platform.readAssetText(assetName)

    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) = startSession(cloneShareMode, cloneIncludeCredentials, phone = false)

    fun startPhoneRemote() = startSession(cloneShareMode = false, cloneIncludeCredentials = false, phone = true)

    private fun phoneSession(profileId: String, seq: Long): LanPhoneSession {
        val commands = checkNotNull(phoneFactory).invoke()
        val page = readAssetText("lan_remote.html").also { check(it.isNotBlank()) }
        fun current(): Boolean {
            val st = ui.value
            return lanSessionSeq.get() == seq && st.lanSetup.isCompanionMode &&
                st.phoneRemoteAllowed(profileId) && serverInstance?.isRunning == true
        }
        fun revoke() {
            scope.launch(mainImmediate) {
                if (lanSessionSeq.get() == seq) stopLanOnboarding()
            }
        }
        return LanPhoneSession(
            page = page,
            pair = {
                withContext(mainImmediate) {
                    if (!current() || ui.value.activeSection != NavSection.SETTINGS || !ui.value.lanSetup.isActive) {
                        false
                    } else {
                        ui.update { it.copy(lanSetup = LanSetupUiState(isCompanionMode = true)) }
                        true
                    }
                }
            },
            command = { body ->
                if (!current()) {
                    revoke()
                    null
                } else {
                    commands.execute(body, ::current).also { if (!current()) revoke() }
                }
            },
            disconnect = ::revoke,
        )
    }

    private fun startSession(cloneShareMode: Boolean, cloneIncludeCredentials: Boolean, phone: Boolean) {
        val st = ui.value
        if (phone && (st.activeSection != NavSection.SETTINGS || !st.phoneRemoteAllowed(st.activeProfile.id))) return
        if (ControllerAccessPolicy.isMutationBlocked(st) || ParentalGate.effectiveRules(st.parent, st.activeProfile).restricted) {
            return host.openSettings()
        }
        if (st.lanSetup.isCompanionMode || st.lanSetup.isActive) stopLanOnboarding()
        val mySeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                if (!isActive || lanSessionSeq.get() != mySeq) return@withLock
                serverInstance?.stop(notifyTimeout = false)
                val ip = platform.resolveLocalLanIp()
                if (ip.isBlank() || isLoopbackIpString(ip)) {
                    showToast(str(VmStringKey.ERR_LAN_CONNECT_WIFI))
                    return@withLock
                }
                val effectiveLang = ui.value.appLanguageTag
                    .ifEmpty { pendingLanguageTag.orEmpty() }
                    .ifEmpty { platform.activeLocaleTag() }
                val endpoint = getOrCreateServer() ?: run {
                    showToast(str(VmStringKey.ERR_LAN_SERVER_OPEN_FAILED, ip))
                    return@withLock
                }
                val port = runSuspendCatching {
                    if (phone) {
                        endpoint.startPhoneRemote(scope, ip, effectiveLang, phoneSession(st.activeProfile.id, mySeq))
                    } else endpoint.start(
                        scope,
                        bindHostIp = ip,
                        langTag = effectiveLang,
                        cloneExportMode = cloneShareMode,
                        cloneIncludeCredentials = cloneShareMode && cloneIncludeCredentials,
                    )
                }.getOrNull()
                val serverGen = endpoint.currentGeneration
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    endpoint.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                val actualIp = endpoint.boundHostIp
                if (port == null || actualIp.isBlank() || isLoopbackIpString(actualIp)) {
                    endpoint.stopIfGeneration(serverGen, notifyTimeout = false)
                    showToast(str(VmStringKey.ERR_LAN_SERVER_OPEN_FAILED, ip))
                    return@withLock
                }
                val host = if (':' in actualIp) "[$actualIp]" else actualIp
                val url = "https://$host:$port"
                val qr = platform.generateQrMatrix(url, 320)
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    endpoint.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                if (phone && (!ui.value.phoneRemoteAllowed(st.activeProfile.id) ||
                        ui.value.activeSection != NavSection.SETTINGS)) {
                    endpoint.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                ui.update {
                    if (lanSessionSeq.get() != mySeq) return@update it
                    it.copy(
                        lanSetup = LanSetupUiState(
                            isCompanionMode = phone,
                            isActive = true,
                            url = url,
                            pin = endpoint.activePin,
                            certificateFingerprint = endpoint.certificateFingerprint,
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
        runSuspendCatching { platform.discoverSharingTvs() }.getOrDefault(emptyList())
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
        typedVerificationCode: String? = null,
    ): String {
        val st = ui.value
        if (ControllerAccessPolicy.isMutationBlocked(st) || ParentalGate.effectiveRules(st.parent, st.activeProfile).restricted) {
            throw LocalizedCloneImportException(str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT))
        }
        // H02: When a Security Code (SAS) is supplied (probed TV flow), enforce exact prefix match before
        // releasing the pairing PIN to the network.
        if (typedVerificationCode != null) {
            val sasResult = LanTvCloneClient.checkTypedVerificationCode(expectedFingerprintPrefix, typedVerificationCode)
            require(sasResult == com.dialbird.app.data.config.SasEntryResult.MATCH) {
                str(VmStringKey.TV_CLONE_ERR_MISMATCH)
            }
        }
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
            if (err.code == CloneClientErrorCode.SERVER_REJECTED) {
                val rawMessage = err.message?.takeIf { it.isNotBlank() }
                if (rawMessage != null) {
                    throw IllegalStateException(rawMessage, err)
                }
                throw LocalizedCloneImportException(str(VmStringKey.TV_CLONE_ERR_FAILED), err)
            }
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
                CloneClientErrorCode.SERVER_REJECTED -> str(VmStringKey.TV_CLONE_ERR_FAILED)
            }
            throw LocalizedCloneImportException(localized, err)
        }
        return this.host.importBackupJson(rawJson, allowPlaintextCredentials = true)
    }

    fun stopLanOnboarding() {
        val stopSeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = null
        ui.update { it.copy(lanSetup = LanSetupUiState()) }
        val existing = serverInstance ?: return
        scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                if (lanSessionSeq.get() == stopSeq) {
                    existing.stop(notifyTimeout = false)
                }
            }
        }
    }

    internal fun stopLanOnboardingIfGeneration(expectedGen: Long) {
        if (expectedGen <= 0L) return
        scope.launch(ioDispatcher) {
            lanLifecycleMutex.withLock {
                val endpoint = serverInstance ?: return@withLock
                if (endpoint.currentGeneration == expectedGen) {
                    val seqBeforeStop = lanSessionSeq.get()
                    endpoint.stopIfGeneration(expectedGen, notifyTimeout = false)
                    // M156: LanOnboardingServer.stopLocked() increments currentGeneration to expectedGen + 1,
                    // so re-checking currentGeneration == expectedGen after stop can never pass. Guard with
                    // lanSessionSeq + !endpoint.isRunning inside lanLifecycleMutex instead.
                    withContext(mainImmediate) {
                        if (lanSessionSeq.get() == seqBeforeStop && !endpoint.isRunning) {
                            ui.update { it.copy(lanSetup = LanSetupUiState()) }
                        }
                    }
                }
            }
        }
    }

    /** Stops the LAN onboarding server only if it was actually instantiated. */
    override fun onCleared() {
        super.onCleared()
        serverInstance?.stop(notifyTimeout = false)
    }
}
