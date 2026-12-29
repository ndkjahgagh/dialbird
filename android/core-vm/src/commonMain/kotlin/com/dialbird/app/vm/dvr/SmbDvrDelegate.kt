package com.dialbird.app.vm.dvr

import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** SMB/NAS DVR configuration persistence, connectivity probing, and LAN submission handling. */
internal class SmbDvrDelegate(
    private val ctx: DvrSharedContext,
) {
    private var smbTestJob: Job? = null
    private val smbTestGen = VmAtomicLong(0L)

    fun cancelTest() {
        smbTestJob?.cancel()
        smbTestJob = null
        val cancelled = smbTestGen.incrementAndGet()
        ctx.ui.update { state ->
            if (cancelled == smbTestGen.get() && state.smbDvr.testing) state.copy(smbDvr = state.smbDvr.copy(testing = false))
            else state
        }
    }

    fun smbConfigToUiState(
        cfg: SmbDvrConfig,
        testing: Boolean = false,
        testResultMessage: String? = null,
        testResultOk: Boolean? = null,
    ): SmbDvrUiState = SmbDvrUiState(
        saveRevision = ctx.ui.value.smbDvr.saveRevision,
        enabled = cfg.enabled,
        host = cfg.host,
        share = cfg.share,
        subdir = cfg.subdir,
        username = cfg.username,
        hasPassword = cfg.password.isNotEmpty(),
        testing = testing,
        testResultMessage = testResultMessage,
        testResultOk = testResultOk,
        domain = cfg.domain,
        allowUnencryptedSmb2Fallback = cfg.allowUnencryptedSmb2Fallback,
    )

    fun saveSmbDvrConfig(
        enabled: Boolean,
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String,
        allowUnencryptedSmb2Fallback: Boolean,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanHost = host.trim()
        val rawShare = share.trim()
        val rawSubdir = subdir.trim()
        val cleanUser = username.trim()
        val cleanDomain = domain.trim()
        ctx.launchDvr(ctx.ioDispatcher) {
            if (cleanHost.isNotEmpty() && !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
                withContext(ctx.mainImmediate) {
                    ctx.ui.update {
                        it.copy(
                            smbDvr = it.smbDvr.copy(
                                testing = false,
                                testResultOk = false,
                                testResultMessage = ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN),
                            ),
                        )
                    }
                }
                return@launchDvr
            }
            val cleanShare = if (rawShare.isEmpty()) "" else {
                SmbRecordingStorage.sanitizeShareName(rawShare) ?: run {
                    withContext(ctx.mainImmediate) {
                        ctx.ui.update {
                            it.copy(
                                smbDvr = it.smbDvr.copy(
                                    testing = false,
                                    testResultOk = false,
                                    testResultMessage = ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE),
                                ),
                            )
                        }
                    }
                    return@launchDvr
                }
            }
            val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(rawSubdir) ?: run {
                withContext(ctx.mainImmediate) {
                    ctx.ui.update {
                        it.copy(
                            smbDvr = it.smbDvr.copy(
                                testing = false,
                                testResultOk = false,
                                testResultMessage = ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR),
                            ),
                        )
                    }
                }
                return@launchDvr
            }
            val effectiveEnabled = enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()
            val saveResult = runSuspendCatching {
                ctx.configMutex.withLock {
                    check(!ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                        ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                    }
                    val effectivePassword = if (keepExistingPassword && password.isEmpty()) {
                        val existing = runCatching { ctx.secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                        resolveSmbPasswordSafely(
                            existing = existing,
                            cleanHost = cleanHost,
                            cleanShare = cleanShare,
                            cleanUser = cleanUser,
                            cleanDomain = cleanDomain,
                            allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                            incomingPassword = password,
                        )
                    } else {
                        password
                    }
                    val cfg = SmbDvrConfig(
                        enabled = effectiveEnabled,
                        host = cleanHost,
                        share = cleanShare,
                        subdir = cleanSubdir.ifEmpty { "Dialbird" },
                        username = cleanUser,
                        password = effectivePassword,
                        domain = cleanDomain,
                        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                    )
                    ctx.secretStore.setSmbDvrConfig(cfg)
                    ctx.host.refreshActiveConfiguredSecrets()
                    cfg
                }
            }
            saveResult
                .onSuccess { nextCfg ->
                    withContext(ctx.mainImmediate) {
                        ctx.ui.update {
                            it.copy(smbDvr = smbConfigToUiState(nextCfg).copy(saveRevision = it.smbDvr.saveRevision + 1))
                        }
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    withContext(ctx.mainImmediate) {
                        ctx.ui.update {
                            it.copy(
                                smbDvr = it.smbDvr.copy(
                                    testing = false,
                                    testResultOk = false,
                                    testResultMessage = ctx.str(VmStringKey.SETTINGS_DVR_SMB_SAVE_FAILED),
                                ),
                            )
                        }
                    }
                }
        }
    }

    fun testSmbDvrConnection(
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String,
        allowUnencryptedSmb2Fallback: Boolean,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        smbTestJob?.cancel()
        val myTestGen = smbTestGen.incrementAndGet()
        ctx.ui.update { it.copy(smbDvr = it.smbDvr.copy(testing = true, testResultMessage = null, testResultOk = null)) }
        smbTestJob = ctx.launchDvr(ctx.ioDispatcher) {
            try {
                val existing = runCatching { ctx.secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                val cleanHost = host.trim()
                val cleanShare = SmbRecordingStorage.sanitizeShareName(share.trim()).orEmpty()
                val cleanUser = username.trim()
                val cleanDomain = domain.trim()
                val effectivePass = if (keepExistingPassword && password.isEmpty()) {
                    resolveSmbPasswordSafely(
                        existing = existing,
                        cleanHost = cleanHost,
                        cleanShare = cleanShare,
                        cleanUser = cleanUser,
                        cleanDomain = cleanDomain,
                        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                        incomingPassword = password,
                    )
                } else {
                    password
                }
                val candidate = SmbDvrConfig(
                    enabled = true,
                    host = cleanHost,
                    share = share.trim(),
                    subdir = subdir.trim(),
                    username = cleanUser,
                    password = effectivePass,
                    domain = cleanDomain,
                    allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                )
                val result = ctx.platform.testSmbConnection(candidate)
                val localizedDetail = if (result.ok) {
                    val sanitizedShare = SmbRecordingStorage.sanitizeShareName(candidate.share).orEmpty()
                    val cleanSub = SmbRecordingStorage.sanitizeSubdir(candidate.subdir).orEmpty().replace('\\', '/')
                    val displayPath = if (cleanSub.isNotEmpty()) "/$sanitizedShare/$cleanSub" else "/$sanitizedShare"
                    ctx.str(if (result.encrypted) VmStringKey.SMB_CONNECTED_ENCRYPTED else VmStringKey.SMB_CONNECTED_LAN, displayPath)
                } else {
                    ctx.str(localizeSmbErrorKey(result.errorCode))
                }
                if (smbTestGen.get() == myTestGen) {
                    withContext(ctx.mainImmediate) {
                        if (smbTestGen.get() == myTestGen) {
                            ctx.ui.update {
                                it.copy(
                                    smbDvr = it.smbDvr.copy(
                                        testing = false,
                                        testResultOk = result.ok,
                                        testResultMessage = localizedDetail,
                                    ),
                                )
                            }
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                if (smbTestGen.get() == myTestGen) {
                    withContext(ctx.mainImmediate) {
                        if (smbTestGen.get() == myTestGen) {
                            ctx.ui.update {
                                it.copy(
                                    smbDvr = it.smbDvr.copy(
                                        testing = false,
                                        testResultOk = false,
                                        testResultMessage = ctx.str(VmStringKey.SMB_ERR_GENERIC),
                                    ),
                                )
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + ctx.mainImmediate) {
                    if (smbTestGen.get() == myTestGen && ctx.ui.value.smbDvr.testing) {
                        ctx.ui.update { it.copy(smbDvr = it.smbDvr.copy(testing = false)) }
                    }
                }
            }
        }
    }

    fun localizeSmbErrorKey(code: String?): VmStringKey = when (code) {
        "NON_LAN_HOST" -> VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN
        "INVALID_SHARE" -> VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE
        "INVALID_SUBDIR" -> VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR
        "AUTH_FAILED" -> VmStringKey.SMB_ERR_AUTH_FAILED
        "ACCESS_DENIED" -> VmStringKey.SMB_ERR_ACCESS_DENIED
        "SHARE_NOT_FOUND" -> VmStringKey.SMB_ERR_SHARE_NOT_FOUND
        "HOST_UNRESOLVED" -> VmStringKey.SMB_ERR_HOST_UNRESOLVED
        "TIMEOUT" -> VmStringKey.SMB_ERR_TIMEOUT
        "UNREACHABLE" -> VmStringKey.SMB_ERR_UNREACHABLE
        "ENCRYPTION_REQUIRED" -> VmStringKey.SMB_ERR_ENCRYPTION_REQUIRED
        else -> VmStringKey.SMB_ERR_GENERIC
    }

    fun clearSmbDvrConfig(onCleared: (Boolean) -> Unit) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            onCleared(false)
            return
        }
        cancelTest()
        ctx.launchDvr(ctx.ioDispatcher) {
            val cleared = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    withContext(ctx.mainImmediate) { onCleared(false) }
                    return@withLock false
                }
                val ok = withContext(NonCancellable) {
                    runCatching { ctx.secretStore.clearSmbDvrConfig() }
                        .onFailure {
                            ctx.host.refreshActiveConfiguredSecrets()
                            withContext(ctx.mainImmediate) {
                                ctx.showToast(ctx.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                                onCleared(false)
                            }
                        }
                        .isSuccess
                }
                if (ok) {
                    ctx.host.refreshActiveConfiguredSecrets()
                }
                ok
            }
            if (!cleared) return@launchDvr
            withContext(ctx.mainImmediate) {
                ctx.ui.update { it.copy(smbDvr = SmbDvrUiState()) }
                onCleared(true)
            }
        }
    }

    suspend fun configureSmbFromLan(sub: WebSmbSubmission): String {
        val cleanHost = sub.host.trim()
        val cleanShare = SmbRecordingStorage.sanitizeShareName(sub.share.trim()).orEmpty()
        require(!sub.enabled || cleanHost.isNotEmpty()) { ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN) }
        require(!sub.enabled || cleanShare.isNotEmpty()) { ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE) }
        val cleanSubdir = requireNotNull(SmbRecordingStorage.sanitizeSubdir(sub.subdir)) {
            ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR)
        }.ifEmpty { "Dialbird" }
        require(cleanHost.isEmpty() || SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            ctx.str(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN)
        }
        val nextCfg = ctx.configMutex.withLock {
            check(!ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
            }
            val existingPass = if (sub.password.isEmpty()) {
                val existing = runCatching { ctx.secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                resolveSmbPasswordSafely(
                    existing = existing,
                    cleanHost = cleanHost,
                    cleanShare = cleanShare,
                    cleanUser = sub.username.trim(),
                    cleanDomain = sub.domain.trim(),
                    allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
                    incomingPassword = sub.password,
                )
            } else {
                sub.password
            }
            val cfg = SmbDvrConfig(
                enabled = sub.enabled,
                host = cleanHost,
                share = cleanShare,
                subdir = cleanSubdir,
                username = sub.username.trim(),
                password = existingPass,
                domain = sub.domain.trim(),
                allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
            )
            ctx.secretStore.setSmbDvrConfig(cfg)
            ctx.host.refreshActiveConfiguredSecrets()
            cfg
        }
        withContext(ctx.mainImmediate) {
            ctx.ui.update {
                it.copy(smbDvr = smbConfigToUiState(nextCfg).copy(saveRevision = it.smbDvr.saveRevision + 1))
            }
        }
        return ctx.str(VmStringKey.SETTINGS_SMB_SAVED_TOAST)
    }

    companion object {
        /**
         * Preserves the stored SMB password only when the endpoint, share, user, and domain are unchanged
         * and encryption requirements are not being downgraded.
         */
        fun resolveSmbPasswordSafely(
            existing: SmbDvrConfig,
            cleanHost: String,
            cleanShare: String,
            cleanUser: String,
            cleanDomain: String,
            allowUnencryptedSmb2Fallback: Boolean,
            incomingPassword: String,
        ): String {
            if (incomingPassword.isNotEmpty()) return incomingPassword
            val sameEndpoint = existing.host.equals(cleanHost, ignoreCase = true) &&
                existing.share.equals(cleanShare, ignoreCase = true) &&
                existing.username == cleanUser &&
                existing.domain == cleanDomain
            val downgradeEncryption = !existing.allowUnencryptedSmb2Fallback && allowUnencryptedSmb2Fallback
            return if (sameEndpoint && !downgradeEncryption) existing.password else ""
        }
    }
}
