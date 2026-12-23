package com.dialbird.app.vm

import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncParentalRelaxation
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Self-hosted, end-to-end encrypted cross-device sync controller.
 *
 * Strictly supports only user-supplied SMB NAS or WebDAV endpoints (never developer-hosted
 * servers) and ensures all credentials/URLs are masked from UI state and error messages.
 */
class UserSyncController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val dbProvider: () -> DialbirdDatabase,
    private val prefs: com.dialbird.app.data.config.PreferencesStore,
    private val secretProvider: SourceSecretProvider,
    private val userSyncSecretStore: UserSyncSecretStore,
    private val smbSecretStore: SmbDvrSecretStore,
    private val toasts: ToastController,
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val webDavTransport: WebDavSyncTransport = WebDavSyncTransport(httpClient),
    private val onSyncApplied: suspend () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val deviceIdProvider: () -> String = { "dialbird" },
    private val smbConnectionTester: (SmbDvrConfig) -> Boolean = { cfg ->
        SmbRecordingStorage.testConnection(cfg).ok
    },
    private val strings: Strings = KeyTokenStrings,
    private val deleteDownloadFile: (String) -> Boolean = { false },
    private val syncApprovalError: suspend (String?, List<SyncParentalRelaxation>) -> String? =
        { _, _ -> strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) },
    private val profileSessionGeneration: () -> Long = { 0L },
    private val purgeProfileDownloads: (suspend (String) -> Unit)? = null,
) : DomainController(parent) {
    private val syncMutex = Mutex()
    private val configMutex = Mutex()
    private val configGen = VmAtomicLong(0L)
    private val testGen = VmAtomicLong(0L)
    private var activeSyncJob: Job? = null
    private var activeTestJob: Job? = null

    private val repository: UserSyncRepository by lazy {
        UserSyncRepository(
            db = dbProvider(),
            prefs = prefs,
            secretProvider = secretProvider,
            webDavTransport = webDavTransport,
            deleteDownloadFile = deleteDownloadFile,
            purgeProfileDownloads = purgeProfileDownloads,
            ioDispatcher = ioDispatcher,
        )
    }

    val userSyncConfig: UserSyncConfig get() = ui.value.userSyncConfig
    val userSyncStatus: UserSyncStatus get() = ui.value.userSyncStatus

    suspend fun initialize() {
        val stored = withContext(ioDispatcher) {
            configMutex.withLock {
                runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrDefault(UserSyncConfig())
            }.also { refreshActiveConfiguredSecrets(it) }
        }
        withContext(mainImmediate) {
            publishConfigAndStatus(stored)
        }
    }

    suspend fun saveUserSyncConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = null,
        passphrase: String? = null,
    ): Boolean {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
            withContext(mainImmediate) {
                toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            return false
        }
        return withContext(ioDispatcher) {
            configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
                    withContext(mainImmediate) {
                        toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                    }
                    return@withLock false
                }
                val existing = runCatching { userSyncSecretStore.getUserSyncConfig() }
                    .getOrDefault(UserSyncConfig())
                val cleanUrl = sanitizeWebDavUrl(config.webDavBaseUrl)
                val cleanUser = config.webDavUsername.trim()
                val incomingPassword = passwordOrToken?.takeIf { it.isNotEmpty() }
                    ?: config.webDavPassword.takeIf { it.isNotEmpty() }
                val resolvedPassword = when {
                    incomingPassword != null -> incomingPassword
                    cleanUrl.equals(sanitizeWebDavUrl(existing.webDavBaseUrl), ignoreCase = true) &&
                        cleanUser == existing.webDavUsername -> existing.webDavPassword
                    else -> ""
                }
                val resolvedPassphrase = passphrase?.takeIf { it.isNotEmpty() }
                    ?: config.syncPassphrase.takeIf { it.isNotEmpty() }
                    ?: existing.syncPassphrase

                val cleanSmbRelPath = config.smbRelativePath.trim()
                    .ifBlank { "DialbirdSync/dialbird-sync.json" }

                val sameRemoteAsExisting = config.backend == existing.backend &&
                    cleanUrl.equals(sanitizeWebDavUrl(existing.webDavBaseUrl), ignoreCase = true) &&
                    cleanSmbRelPath == existing.smbRelativePath
                val resolvedLastSyncEpochMs = if (sameRemoteAsExisting) {
                    maxOf(config.lastSyncEpochMs, existing.lastSyncEpochMs)
                } else {
                    config.lastSyncEpochMs
                }

                val candidate = config.copy(
                    webDavBaseUrl = cleanUrl,
                    webDavUsername = cleanUser,
                    webDavPassword = resolvedPassword,
                    smbRelativePath = cleanSmbRelPath,
                    syncPassphrase = resolvedPassphrase,
                    lastSyncEpochMs = resolvedLastSyncEpochMs,
                )

                if (candidate.enabled && candidate.backend != UserSyncBackend.NONE) {
                    if (candidate.syncPassphrase.length < 8) {
                        val msg = strings.str(VmStringKey.USER_SYNC_PASSPHRASE_SHORT)
                        withContext(mainImmediate) {
                            ui.update { cur ->
                                cur.copy(userSyncStatus = cur.userSyncStatus.copy(lastSyncError = msg, testOk = false, testMessage = msg))
                            }
                            toasts.showToast(msg)
                        }
                        return@withLock false
                    }
                    try {
                        when (candidate.backend) {
                            UserSyncBackend.WEBDAV -> {
                                webDavTransport.validateEndpoint(candidate)
                            }
                            UserSyncBackend.SMB_NAS -> {
                                val segments = webDavTransport.sanitizeRelativePath(candidate.smbRelativePath)
                                require(segments.isNotEmpty()) { strings.str(VmStringKey.USER_SYNC_SMB_PATH_REQUIRED) }
                            }
                            UserSyncBackend.NONE -> Unit
                        }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val safeErr = localizedSyncError(t.message, candidate)
                        withContext(mainImmediate) {
                            ui.update { cur ->
                                cur.copy(userSyncStatus = cur.userSyncStatus.copy(lastSyncError = safeErr, testOk = false, testMessage = safeErr))
                            }
                            toasts.showToast(safeErr)
                        }
                        return@withLock false
                    }
                }

                val savedPair = try {
                    val myGen = configGen.incrementAndGet()
                    userSyncSecretStore.setUserSyncConfig(candidate)
                    refreshActiveConfiguredSecrets(candidate)
                    myGen to candidate
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val safeErr = localizedSyncError(t.message, candidate)
                    withContext(mainImmediate) {
                        ui.update { cur ->
                            cur.copy(userSyncStatus = cur.userSyncStatus.copy(lastSyncError = safeErr, testOk = false, testMessage = safeErr))
                        }
                        toasts.showToast(safeErr)
                    }
                    return@withLock false
                }
                val (myGen, savedCandidate) = savedPair
                withContext(mainImmediate) {
                    if (configGen.get() == myGen) {
                        publishConfigAndStatus(savedCandidate, clearError = true)
                    }
                    toasts.showToast(
                        if (savedCandidate.isConfigured) strings.str(VmStringKey.USER_SYNC_SAVED)
                        else strings.str(VmStringKey.USER_SYNC_UPDATED),
                    )
                }
                true
            }
        }
    }

    fun clearUserSyncConfig() {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
            toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        activeSyncJob?.cancel()
        activeTestJob?.cancel()
        testGen.incrementAndGet()
        val myGen = configGen.incrementAndGet()
        scope.launch(ioDispatcher) {
            clearUserSyncConfigLocked(myGen)
        }
    }

    suspend fun clearUserSyncConfigAsync() {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
            withContext(mainImmediate) {
                toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            return
        }
        activeSyncJob?.cancel()
        activeTestJob?.cancel()
        testGen.incrementAndGet()
        val myGen = configGen.incrementAndGet()
        withContext(ioDispatcher) {
            clearUserSyncConfigLocked(myGen)
        }
    }

    private suspend fun clearUserSyncConfigLocked(myGen: Long) {
        try {
            configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
                    withContext(mainImmediate) {
                        toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                    }
                    return@withLock
                }
                if (configGen.get() != myGen) return@withLock
                userSyncSecretStore.clearUserSyncConfig()
                refreshActiveConfiguredSecrets(UserSyncConfig())
                withContext(mainImmediate) {
                    if (configGen.get() == myGen) {
                        publishConfigAndStatus(UserSyncConfig(), clearError = true)
                    }
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val safeErr = localizedSyncError(t.message, ui.value.userSyncConfig)
            withContext(mainImmediate) {
                toasts.showToast(safeErr)
            }
        }
    }

    fun testUserSyncConnection() {
        activeTestJob?.cancel()
        activeTestJob = scope.launch {
            testUserSyncConnectionNow()
        }
    }

    suspend fun testUserSyncConnectionNow(): Boolean {
        val myGen = testGen.incrementAndGet()
        val cfg = withContext(ioDispatcher) {
            configMutex.withLock {
                runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrDefault(UserSyncConfig())
            }
        }
        if (testGen.get() != myGen) return false
        if (!cfg.isConfigured) {
            val msg = strings.str(VmStringKey.USER_SYNC_UNCONFIGURED)
            withContext(mainImmediate) {
                if (testGen.get() == myGen) {
                    ui.update { cur ->
                        cur.copy(
                            userSyncStatus = cur.userSyncStatus.copy(
                                isTesting = false,
                                testOk = false,
                                testMessage = msg,
                            ),
                        )
                    }
                }
            }
            return false
        }

        withContext(mainImmediate) {
            if (testGen.get() == myGen) {
                ui.update { cur ->
                    cur.copy(
                        userSyncStatus = cur.userSyncStatus.copy(
                            isTesting = true,
                            testOk = null,
                            testMessage = null,
                            lastSyncError = null,
                        ),
                    )
                }
            }
        }

        return try {
            val smbCfg = if (cfg.backend == UserSyncBackend.SMB_NAS) {
                withContext(ioDispatcher) { smbSecretStore.getSmbDvrConfig() }
            } else null

            val result = withContext(ioDispatcher) {
                runSuspendCatching {
                    when (cfg.backend) {
                        UserSyncBackend.NONE -> false
                        UserSyncBackend.WEBDAV -> webDavTransport.testConnection(cfg)
                        UserSyncBackend.SMB_NAS -> {
                            if (smbCfg == null || !smbCfg.isConfigured) {
                                throw IllegalStateException("SMB NAS configuration is required for SMB sync")
                            }
                            smbConnectionTester(smbCfg)
                        }
                    }
                }
            }

            result.fold(
                onSuccess = { ok ->
                    if (testGen.get() != myGen) return@fold false
                    val msg = if (ok) strings.str(VmStringKey.USER_SYNC_REACHABLE) else strings.str(VmStringKey.USER_SYNC_UNREACHABLE)
                    withContext(mainImmediate) {
                        if (testGen.get() == myGen) {
                            ui.update { cur ->
                                cur.copy(
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isTesting = false,
                                        testOk = ok,
                                        testMessage = msg,
                                        lastSyncError = if (ok) null else msg,
                                    ),
                                )
                            }
                            toasts.showToast(msg)
                        }
                    }
                    ok
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    if (testGen.get() != myGen) return@fold false
                    val msg = localizedSyncError(err.message ?: err::class.simpleName, cfg, smbCfg)
                    withContext(mainImmediate) {
                        if (testGen.get() == myGen) {
                            ui.update { cur ->
                                cur.copy(
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isTesting = false,
                                        testOk = false,
                                        testMessage = msg,
                                        lastSyncError = msg,
                                    ),
                                )
                            }
                            toasts.showToast(msg)
                        }
                    }
                    false
                },
            )
        } finally {
            withContext(NonCancellable + mainImmediate) {
                if (testGen.get() == myGen && ui.value.userSyncStatus.isTesting) {
                    ui.update { cur -> cur.copy(userSyncStatus = cur.userSyncStatus.copy(isTesting = false)) }
                }
            }
        }
    }

    fun syncNowWithUserRemote() {
        if (activeSyncJob?.isActive == true) return
        activeSyncJob = scope.launch {
            syncNowWithUserRemoteAsync()
        }
    }

    suspend fun syncNowWithUserRemoteAsync(): UserSyncResult = withContext(ioDispatcher) { performUserSync() }

    /** Keep the displayed review identity across queued taps and concurrent sync attempts. */
    suspend fun confirmPendingParentalRelaxationSync(
        authPin: String? = null,
        reviewId: Long = ui.value.userSyncStatus.pendingParentalReviewId,
    ): UserSyncResult = withContext(ioDispatcher) {
        performUserSync(reviewId, authPin)
    }

    fun dismissPendingParentalRelaxationSync(reviewId: Long = ui.value.userSyncStatus.pendingParentalReviewId) {
        ui.update { cur ->
            // A delayed tap belongs only to the review that was on screen when it happened.
            if (cur.userSyncStatus.pendingParentalReviewId != reviewId ||
                cur.userSyncStatus.pendingParentalRelaxations.isEmpty()
            ) cur
            else cur.copy(
                userSyncStatus = cur.userSyncStatus.copy(
                    pendingParentalRelaxations = emptyList(),
                    pendingParentalReviewId = 0L,
                    lastSyncError = null,
                ),
            )
        }
    }

    private suspend fun performUserSync(reviewId: Long? = null, authPin: String? = null): UserSyncResult = syncMutex.withLock {
        val (startConfigGen, cfg) = configMutex.withLock {
            configGen.get() to runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrDefault(UserSyncConfig())
        }
        if (!cfg.isConfigured) {
            withContext(mainImmediate) {
                publishConfigAndStatus(cfg, clearError = true)
            }
            return@withLock UserSyncResult.NotConfigured
        }

        val startState = ui.value
        val session = profileSessionGeneration()
        val reliesOnParentSession = authPin.isNullOrBlank()
        fun isApprovalCurrent(): Boolean {
            val state = ui.value
            return reviewId != null && reviewId != 0L && state.userSyncStatus.pendingParentalReviewId == reviewId &&
                state.userSyncStatus.pendingParentalRelaxations.isNotEmpty() && configGen.get() == startConfigGen &&
                profileSessionGeneration() == session && state.activeProfile.id == startState.activeProfile.id &&
                !state.isProfileSelectionRequired && !state.isKidsModeRestricted &&
                (!reliesOnParentSession || (state.parent.enabled && state.parent.unlocked))
        }
        if (reviewId != null) {
            val error = if (isApprovalCurrent()) {
                syncApprovalError(authPin, startState.userSyncStatus.pendingParentalRelaxations)
            } else {
                strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
            }
            if (error != null || !isApprovalCurrent()) {
                val reason = error ?: strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                withContext(mainImmediate) { toasts.showToast(reason) }
                return@withLock UserSyncResult.Failed(reason)
            }
        }

        val smbCfg = if (cfg.backend == UserSyncBackend.SMB_NAS) {
            withContext(ioDispatcher) { smbSecretStore.getSmbDvrConfig() }
        } else null

        withContext(mainImmediate) {
            ui.update { cur ->
                cur.copy(
                    userSyncStatus = cur.userSyncStatus.copy(
                        isSyncing = true,
                        lastSyncError = null,
                    ),
                )
            }
        }

        val localParentalProtected = startState.parent.enabled ||
            startState.profiles.any { it.isKidsProfile || it.pinHash.isNotBlank() }

        val result = try {
            repository.syncNow(
                configOverride = cfg,
                smbConfigOverride = smbCfg,
                deviceId = deviceIdProvider(),
                localParentalProtected = localParentalProtected,
                allowParentalRelaxations = reviewId != null,
                displayedReviewId = reviewId,
                isApprovalCurrent = ::isApprovalCurrent,
            )
        } catch (c: CancellationException) {
            withContext(NonCancellable + mainImmediate) {
                ui.update { cur ->
                    cur.copy(userSyncStatus = cur.userSyncStatus.copy(isSyncing = false))
                }
            }
            throw c
        } catch (t: Throwable) {
            UserSyncResult.Failed(localizedSyncError(t.message ?: t::class.simpleName, cfg, smbCfg))
        }

        var applyFailure: String? = null
        try {
            when (result) {
                is UserSyncResult.NotConfigured -> {
                    withContext(mainImmediate) {
                        ui.update { cur ->
                            cur.copy(
                                userSyncStatus = cur.userSyncStatus.copy(
                                    isSyncing = false,
                                    isConfigured = false,
                                ),
                            )
                        }
                    }
                }
                is UserSyncResult.Success -> {
                    val updatedCfg = configMutex.withLock {
                        val latest = runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrNull()
                        if (latest == null) {
                            null
                        } else if (configGen.get() != startConfigGen || latest != cfg) {
                            if (!latest.isConfigured) {
                                // User cleared or disabled sync mid-flight; preserve that without clobbering.
                                latest
                            } else {
                                val sameRemote = latest.backend == cfg.backend &&
                                    latest.webDavBaseUrl == cfg.webDavBaseUrl &&
                                    latest.smbRelativePath == cfg.smbRelativePath
                                val next = if (sameRemote) {
                                    latest.copy(lastSyncEpochMs = maxOf(latest.lastSyncEpochMs, result.syncedAtEpochMs))
                                } else {
                                    latest
                                }
                                if (next != latest) {
                                    userSyncSecretStore.setUserSyncConfig(next)
                                }
                                next
                            }
                        } else {
                            val next = latest.copy(lastSyncEpochMs = maxOf(latest.lastSyncEpochMs, result.syncedAtEpochMs))
                            userSyncSecretStore.setUserSyncConfig(next)
                            next
                        }
                    }
                    val profileCount = result.mergedPayload.profiles.count { !it.deleted }
                    val favCount = result.mergedPayload.favorites.count { !it.deleted }
                    val summary = strings.str(VmStringKey.USER_SYNC_COUNTS, profileCount, favCount)
                    try {
                        onSyncApplied()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        applyFailure = strings.str(VmStringKey.USER_SYNC_RESTART_REQUIRED)
                        withContext(mainImmediate) { toasts.showToast(checkNotNull(applyFailure)) }
                    }
                    val sameRemote = updatedCfg != null && updatedCfg.isConfigured &&
                        updatedCfg.backend == cfg.backend &&
                        updatedCfg.webDavBaseUrl == cfg.webDavBaseUrl &&
                        updatedCfg.smbRelativePath == cfg.smbRelativePath
                    withContext(mainImmediate) {
                        ui.update { cur ->
                            when {
                                updatedCfg != null && !updatedCfg.isConfigured -> cur.copy(
                                    userSyncConfig = maskSecrets(updatedCfg),
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isSyncing = false,
                                        isConfigured = false,
                                        hasPassword = updatedCfg.webDavPassword.isNotEmpty(),
                                        hasPassphrase = updatedCfg.syncPassphrase.isNotEmpty(),
                                        lastSyncEpochMs = 0L,
                                        lastSyncSummary = "",
                                        lastSyncError = null,
                                        testOk = null,
                                        testMessage = null,
                                        pendingParentalRelaxations = emptyList(),
                                        pendingParentalReviewId = 0L,
                                    ),
                                )
                                updatedCfg != null -> cur.copy(
                                    userSyncConfig = maskSecrets(updatedCfg),
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isSyncing = false,
                                        isConfigured = true,
                                        hasPassword = updatedCfg.webDavPassword.isNotEmpty(),
                                        hasPassphrase = updatedCfg.syncPassphrase.isNotEmpty(),
                                        lastSyncEpochMs = if (sameRemote) {
                                            maxOf(updatedCfg.lastSyncEpochMs, result.syncedAtEpochMs)
                                        } else {
                                            updatedCfg.lastSyncEpochMs
                                        },
                                        lastSyncSummary = if (sameRemote) summary else cur.userSyncStatus.lastSyncSummary,
                                        lastSyncError = applyFailure,
                                        pendingParentalRelaxations = emptyList(),
                                        pendingParentalReviewId = 0L,
                                    ),
                                )
                                else -> cur.copy(
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isSyncing = false,
                                        lastSyncEpochMs = result.syncedAtEpochMs,
                                        lastSyncSummary = summary,
                                        lastSyncError = applyFailure,
                                        pendingParentalRelaxations = emptyList(),
                                        pendingParentalReviewId = 0L,
                                    ),
                                )
                            }
                        }
                    }
                }
                is UserSyncResult.ParentalConfirmationRequired -> {
                    val detail = strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                    withContext(mainImmediate) {
                        if (configGen.get() != startConfigGen || profileSessionGeneration() != session ||
                            ui.value.activeProfile.id != startState.activeProfile.id
                        ) return@withContext
                        ui.update { cur ->
                            // A dismissed review must not reappear after a delayed confirmation.
                            if (reviewId != null && cur.userSyncStatus.pendingParentalReviewId != reviewId) return@update cur
                            cur.copy(
                                userSyncStatus = cur.userSyncStatus.copy(
                                    isSyncing = false,
                                    lastSyncError = detail,
                                    pendingParentalRelaxations = result.relaxations,
                                    pendingParentalReviewId = result.reviewId,
                                ),
                            )
                        }
                        toasts.showToast(detail)
                    }
                }
                is UserSyncResult.Failed -> {
                    val safeErr = localizedSyncError(result.reason, cfg, smbCfg)
                    withContext(mainImmediate) {
                        ui.update { cur ->
                            if (configGen.get() != startConfigGen && !cur.userSyncStatus.isConfigured) {
                                cur.copy(userSyncStatus = cur.userSyncStatus.copy(isSyncing = false))
                            } else {
                                cur.copy(
                                    userSyncStatus = cur.userSyncStatus.copy(
                                        isSyncing = false,
                                        lastSyncError = safeErr,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            if (ui.value.userSyncStatus.isSyncing) {
                withContext(NonCancellable + mainImmediate) {
                    ui.update { cur ->
                        if (cur.userSyncStatus.isSyncing) {
                            cur.copy(userSyncStatus = cur.userSyncStatus.copy(isSyncing = false))
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        applyFailure?.let { UserSyncResult.Failed(it) } ?: result
    }

    fun recordFavoriteChange(profileId: String, channelId: String, deleted: Boolean) {
        runCatching { repository.recordFavoriteChange(profileId, channelId, deleted) }
    }

    fun recordFavoritesChanged(profileId: String, channelIds: Collection<String>, deleted: Boolean) {
        if (channelIds.isEmpty()) return
        runCatching { repository.recordFavoritesChanged(profileId, channelIds, deleted) }
    }

    fun recordRestoreCommitBatch(
        profileIds: Collection<String> = emptyList(),
        favorites: Collection<Pair<String, String>> = emptyList(),
        channelPrefIds: Collection<String> = emptyList(),
        resetChannelPrefIds: Collection<String> = emptyList(),
        groupPrefKeys: Collection<String> = emptyList(),
    ) {
        runCatching {
            repository.recordRestoreCommitBatch(
                profileIds = profileIds,
                favorites = favorites,
                channelPrefIds = channelPrefIds,
                resetChannelPrefIds = resetChannelPrefIds,
                groupPrefKeys = groupPrefKeys,
            )
        }
    }

    fun hasSyncedBefore(): Boolean {
        if (ui.value.userSyncStatus.lastSyncEpochMs > 0L) return true
        return runCatching { repository.loadTombstones().lastSuccessfulUploadEpochMs > 0L }.getOrDefault(false)
    }

    fun recordSourceProgressRemoved(rows: List<com.dialbird.app.data.db.PlaybackProgressEntity>) {
        runCatching { repository.recordSourceProgressRemoved(rows) }
    }

    fun recordProgressDeleted(profileId: String, itemKey: String, previousUpdatedAtMs: Long = 0L) {
        runCatching { repository.recordProgressDeleted(profileId, itemKey, previousUpdatedAtMs = previousUpdatedAtMs) }
    }

    fun progressDeletedAtMs(profileId: String, itemKey: String): Long =
        runCatching { repository.progressDeletedAtMs(profileId, itemKey) }.getOrDefault(0L)

    fun recordProfileChange(profileId: String, deleted: Boolean) {
        runCatching { repository.recordProfileChange(profileId, deleted) }
    }

    fun recordChannelPrefUpdated(channelId: String) {
        runCatching { repository.recordChannelPrefUpdated(channelId) }
    }

    fun recordChannelPrefDeleted(channelId: String) {
        runCatching { repository.recordChannelPrefDeleted(channelId) }
    }

    fun recordGroupPrefUpdated(groupKey: String) {
        runCatching { repository.recordGroupPrefUpdated(groupKey) }
    }

    fun recordGroupPrefsUpdated(groupKeys: Collection<String>) {
        if (groupKeys.isEmpty()) return
        runCatching { repository.recordGroupPrefsUpdated(groupKeys) }
    }

    fun recordChannelPrefsUpdated(channelIds: Collection<String>) {
        if (channelIds.isEmpty()) return
        runCatching { repository.recordChannelPrefsUpdated(channelIds) }
    }

    fun recordChannelPrefsDeleted(channelIds: Collection<String>) {
        if (channelIds.isEmpty()) return
        runCatching { repository.recordChannelPrefsDeleted(channelIds) }
    }

    fun recordFavoriteChanges(
        profileId: String,
        addedChannelIds: Collection<String>,
        removedChannelIds: Collection<String>,
    ) {
        if (addedChannelIds.isEmpty() && removedChannelIds.isEmpty()) return
        runCatching { repository.recordFavoriteChanges(profileId, addedChannelIds, removedChannelIds) }
    }

    fun recordModulesChanged(modules: com.dialbird.app.data.config.EnabledAppModules) {
        runCatching { repository.recordModulesChanged(modules) }
    }

    private fun refreshActiveConfiguredSecrets(userSyncConfig: UserSyncConfig) {
        runCatching {
            StreamUrlResolver.refreshConfiguredSecrets(secretProvider, userSyncConfig = userSyncConfig)
        }
    }

    private fun publishConfigAndStatus(config: UserSyncConfig, clearError: Boolean = false) {
        runCatching { repository.setSyncConfiguredHint(config.isConfigured) }
        ui.update { cur ->
            val configured = config.isConfigured
            cur.copy(
                userSyncConfig = maskSecrets(config),
                userSyncStatus = if (!configured) {
                    cur.userSyncStatus.copy(
                        isSyncing = false,
                        isTesting = false,
                        isConfigured = false,
                        hasPassword = config.webDavPassword.isNotEmpty(),
                        hasPassphrase = config.syncPassphrase.isNotEmpty(),
                        lastSyncEpochMs = 0L,
                        lastSyncSummary = "",
                        lastSyncError = null,
                        pendingParentalRelaxations = emptyList(),
                        pendingParentalReviewId = 0L,
                        testOk = null,
                        testMessage = null,
                    )
                } else {
                    cur.userSyncStatus.copy(
                        isConfigured = true,
                        hasPassword = config.webDavPassword.isNotEmpty(),
                        hasPassphrase = config.syncPassphrase.isNotEmpty(),
                        lastSyncEpochMs = maxOf(cur.userSyncStatus.lastSyncEpochMs, config.lastSyncEpochMs),
                        lastSyncError = if (clearError) null else cur.userSyncStatus.lastSyncError,
                        pendingParentalRelaxations = if (clearError) emptyList() else cur.userSyncStatus.pendingParentalRelaxations,
                        pendingParentalReviewId = if (clearError) 0L else cur.userSyncStatus.pendingParentalReviewId,
                        testOk = if (clearError) null else cur.userSyncStatus.testOk,
                        testMessage = if (clearError) null else cur.userSyncStatus.testMessage,
                    )
                },
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        testGen.incrementAndGet()
        activeSyncJob?.cancel()
        activeTestJob?.cancel()
    }

    private fun localizedSyncError(raw: String?, config: UserSyncConfig, smbConfig: SmbDvrConfig? = null) =
        redactSyncError(raw, config, smbConfig).ifBlank { strings.str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH) }

    companion object {
        private val URL_IN_TEXT_RE = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

        fun sanitizeWebDavUrl(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return ""
            val parsed = clean.toParsedHttpUrlOrNull()
                ?: return clean.substringBefore('?').substringBefore('#').trimEnd('/')
            return parsed.newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .trimEnd('/')
        }

        fun maskSecrets(config: UserSyncConfig): UserSyncConfig =
            config.copy(
                webDavBaseUrl = sanitizeWebDavUrl(config.webDavBaseUrl),
                webDavPassword = "",
                syncPassphrase = "",
            )

        fun redactSyncError(
            raw: String?,
            config: UserSyncConfig,
            smbConfig: SmbDvrConfig? = null,
        ): String {
            var out = raw?.trim().orEmpty()
            if (out.isEmpty()) return ""
            out = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(out)
            out = URL_IN_TEXT_RE.replace(out, "[redacted-url]")
            val secrets = listOfNotNull(
                config.webDavBaseUrl.takeIf { it.length >= 4 },
                config.webDavUsername.takeIf { it.length >= 2 },
                config.webDavPassword.takeIf { it.length >= 2 },
                config.syncPassphrase.takeIf { it.length >= 2 },
                smbConfig?.host?.takeIf { it.length >= 3 },
                smbConfig?.username?.takeIf { it.length >= 2 },
                smbConfig?.password?.takeIf { it.length >= 2 },
            ).distinct()
            for (secret in secrets) {
                out = out.replace(secret, "***")
            }
            return out.take(240)
        }
    }
}
