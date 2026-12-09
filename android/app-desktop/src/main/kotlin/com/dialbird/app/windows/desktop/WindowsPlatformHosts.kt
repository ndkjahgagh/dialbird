package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.buildJvmLanOnboardingEndpoint
import com.dialbird.app.windows.agent.DesktopDvrScheduler
import com.dialbird.app.windows.agent.DesktopDvrSchedulers
import com.dialbird.app.windows.agent.LinuxSystemdScheduler
import com.dialbird.app.windows.agent.MacOsLaunchdScheduler
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.SlotRenderFrame
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

class WindowsLocaleHost(
    private val prefs: PreferencesStore,
    private val onLanguageChanged: (String) -> Unit,
) : LocaleHost {

    override fun readStoredLanguageTag(): String =
        prefs.getString(PREF_APP_LANGUAGE).orEmpty()

    override fun writeStoredLanguageTag(normalizedTag: String) {
        prefs.edit { putString(PREF_APP_LANGUAGE, normalizedTag) }
        onLanguageChanged(normalizedTag)
    }

    override fun normalizeLanguageTag(tag: String): String =
        DialbirdLocales.normalizeTag(tag)

    override fun activeLocaleTag(): String =
        readStoredLanguageTag().ifBlank { Locale.getDefault().toLanguageTag() }

    override fun applyApplicationLocale(normalizedTag: String) {
        onLanguageChanged(normalizedTag)
    }

    override fun systemTimeZone(): TimeZone = TimeZone.currentSystemDefault()

    companion object {
        const val PREF_APP_LANGUAGE = "app_language_tag"
    }
}

class WindowsStorePlatformHost(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
    private val defaults: JvmStorePlatformHost = JvmStorePlatformHost(),
    private val onModulesChanged: (EnabledAppModules) -> Unit = {},
    private val dbProvider: (() -> DialbirdDatabase)? = null,
    private val onShutdownJellyfinImageLoader: () -> Unit = {},
    private val outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
) : StorePlatformHost by defaults {

    override fun createSyncRepository(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
    ): SyncRepository = SyncRepository(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        guideHealthStore = GuideHealthStore(File(paths.rootDir, GuideHealthStore.FILE_NAME)),
    )

    private val startNs = System.nanoTime()
    val bootSessionToken: Int = SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1

    @Volatile
    var lastEnabledModules: EnabledAppModules = EnabledAppModules()
        private set

    override fun isTvDevice(): Boolean = false

    override fun supportsHandheldPip(): Boolean = false

    override fun appVersionName(): String = "3.4.1"

    override fun elapsedRealtimeMs(): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    override fun savedStateGetString(key: String): String? =
        prefs.getString("saved_state_$key")

    override fun savedStateSetString(key: String, value: String?) {
        prefs.edit {
            if (value == null) remove("saved_state_$key")
            else putString("saved_state_$key", value)
        }
    }

    override fun savedStateGetStringList(key: String): List<String>? {
        val raw = prefs.getString("saved_state_list_$key") ?: return null
        return raw.split('\u0001').filter { it.isNotEmpty() }
    }

    override fun savedStateSetStringList(key: String, value: List<String>?) {
        prefs.edit {
            if (value == null) remove("saved_state_list_$key")
            else putString("saved_state_list_$key", value.joinToString("\u0001"))
        }
    }

    override fun formatVerifiedBadge(stats: VerifiedStreamStats): String =
        VerifiedStreamStatsFormatter.formatBadge(stats)

    override fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(
        videoCodecs = setOf("h264", "hevc", "vp9", "vp8", "av1", "mpeg2video"),
        supportsDolbyVisionDisplay = false,
        passthroughAudioCodecs = setOf("ac3", "eac3", "dts", "dts-hd", "truehd"),
    )

    override fun shutdownJellyfinImageLoader() = onShutdownJellyfinImageLoader()

    override fun hasPersistedReadUriPermission(uriString: String): Boolean {
        val f = runCatching {
            if (uriString.startsWith("file:", ignoreCase = true)) File(java.net.URI(uriString)) else File(uriString)
        }.getOrNull() ?: return false
        return f.exists() && f.canRead()
    }

    override suspend fun reconcileAlarmsAndRecordings() {
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) return
        withContext(Dispatchers.IO) {
            try {
                val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir))
                val providedDb = dbProvider?.invoke()
                val activeDb = providedDb ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                val now = System.currentTimeMillis()
                val dueSchedules = LinkedHashMap<String, Long>()
                val futureSchedules = LinkedHashMap<String, Long>()
                try {
                    val dao = activeDb.recordingDao()
                    val pending = dao.pending()
                    for (rec in pending) {
                        when (rec.status) {
                            Recording.ACTIVE -> {
                                if (WindowsRecordingStorage.isRecordingLockHeld(paths, rec.id)) {
                                    continue
                                }
                                val smbCfg = creds.getSmbDvrConfig()
                                val hasLocal = WindowsRecordingStorage.localMediaBytes(rec, paths, prefs) >= Recording.MIN_VALID_TS_BYTES
                                val hasSmb = rec.smbRelativePath?.let { rel ->
                                    smbCfg.isConfigured && rec.matchesSmbConfig(smbCfg) &&
                                        (runCatching { SmbRecordingStorage.recordingByteSize(smbCfg, rel) }.getOrNull() ?: 0L) >= Recording.MIN_VALID_TS_BYTES
                                } ?: false
                                val updated = if (hasLocal || hasSmb) {
                                    dao.transitionWithCode(
                                        id = rec.id,
                                        expected = Recording.ACTIVE,
                                        next = Recording.PARTIAL,
                                        detail = "Recovered partial recording after restart.",
                                        detailCode = RecordingDetailCodes.INTERRUPTED,
                                    )
                                } else {
                                    dao.transitionWithCode(
                                        id = rec.id,
                                        expected = Recording.ACTIVE,
                                        next = Recording.FAILED,
                                        detail = "Recording was interrupted before capturing media.",
                                        detailCode = RecordingDetailCodes.INTERRUPTED,
                                    )
                                }
                                if (updated == 0) continue
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                runCatching { scheduler.deleteRecordingTask(rec.id) }
                            }
                            Recording.SCHEDULED -> {
                                if (rec.endMs <= now) {
                                    val updated = dao.transitionWithCode(
                                        id = rec.id,
                                        expected = Recording.SCHEDULED,
                                        next = Recording.FAILED,
                                        detail = "Scheduled recording window elapsed while PC was offline.",
                                        detailCode = RecordingDetailCodes.MISSED_WINDOW,
                                    )
                                    if (updated == 0) continue
                                    WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                    runCatching { scheduler.deleteRecordingTask(rec.id) }
                                } else if (rec.startMs <= now + 5_000L) {
                                    dueSchedules[rec.id] = rec.startMs
                                } else {
                                    futureSchedules[rec.id] = rec.startMs
                                }
                            }
                        }
                    }
                } finally {
                    if (providedDb == null) {
                        runCatching { activeDb.close() }
                    }
                }
                val desiredSchedules = LinkedHashMap<String, Long>(futureSchedules.size + dueSchedules.size).apply {
                    putAll(futureSchedules)
                    putAll(dueSchedules)
                }
                val reconcileRes = runCatching {
                    scheduler.reconcileRecordingTasks(
                        desiredSchedules = desiredSchedules,
                        wakeToRun = true,
                    )
                }.onFailure { err ->
                    System.err.println(
                        "DVR scheduler reconcileRecordingTasks failed: ${schedulerFailureReason(err)}",
                    )
                }.getOrNull()
                if (reconcileRes != null && reconcileRes.failedTaskIds.isNotEmpty()) {
                    System.err.println(
                        "DVR scheduler reconcileRecordingTasks reported failures for: ${reconcileRes.failedTaskIds.joinToString(", ")}",
                    )
                }
                // Hand off due captures to out-of-process dvr-agent rather than running capture in the UI process.
                for (id in dueSchedules.keys) {
                    if (!WindowsTaskScheduler.isValidRecordingId(id)) continue
                    val runRes = runCatching {
                        scheduler.runTaskNow(scheduler.recordingTaskName(id))
                    }.getOrElse { Result.failure(it) }
                    if (runRes.isFailure) {
                        val err = runRes.exceptionOrNull()
                        val errMsg = err?.let(::schedulerFailureReason) ?: "unknown error"
                        System.err.println(
                            "DVR scheduler failed to run due task for recording $id ($errMsg); attempting out-of-process launch.",
                        )
                        val launched = runCatching { launchDueRecordingOutOfProcess(id) }.getOrDefault(false)
                        if (!launched) {
                            markDueRecordingLaunchFailure(id, errMsg)
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                System.err.println(
                    "DVR alarm/recording reconciliation failed: ${schedulerFailureReason(t)}",
                )
            }
        }
    }

    private fun launchDueRecordingOutOfProcess(recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) return true
        outOfProcessRecordingLauncher?.let { launcher ->
            return launcher(recordingId)
        }
        val (command, baseArgs) = resolveNativeAgentCommandForFallback() ?: return false
        val cmd = ArrayList<String>(baseArgs.size + 3).apply {
            add(command)
            addAll(baseArgs)
            add("--record")
            add(recordingId)
        }
        return runCatching {
            paths.ensureDirectories()
            val logFile = File(paths.dvrLogsDir, "agent-fallback-$recordingId.log")
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                .start()
            runCatching { proc.outputStream.close() }
            val exitedEarly = proc.waitFor(50L, TimeUnit.MILLISECONDS)
            !exitedEarly || proc.exitValue() == 0
        }.onFailure { err ->
            System.err.println(
                "Out-of-process DVR agent fallback launch failed for $recordingId: ${schedulerFailureReason(err)}",
            )
        }.getOrDefault(false)
    }

    private fun resolveNativeAgentCommandForFallback(): Pair<String, List<String>>? = runCatching {
        val targetScheduler = when (scheduler) {
            is WindowsTaskScheduler, is LinuxSystemdScheduler, is MacOsLaunchdScheduler -> scheduler
            else -> DesktopDvrSchedulers.forCurrentOs(paths)
        }
        when (targetScheduler) {
            is WindowsTaskScheduler -> targetScheduler.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            is LinuxSystemdScheduler -> targetScheduler.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            is MacOsLaunchdScheduler -> targetScheduler.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            else -> null
        }
    }.getOrNull()

    private fun schedulerFailureReason(error: Throwable): String =
        PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(error.message.orEmpty())
            .take(160).ifBlank { error.javaClass.simpleName }

    private suspend fun markDueRecordingLaunchFailure(recordingId: String, reason: String?) {
        val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: "OS scheduler refused task start"
        val providedDb = dbProvider?.invoke()
        val activeDb = providedDb ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val transitioned = activeDb.recordingDao().transitionWithCode(
                id = recordingId,
                expected = Recording.SCHEDULED,
                next = Recording.FAILED,
                detail = "Scheduled recording failed to start ($cleanReason).",
                detailCode = RecordingDetailCodes.INTERRUPTED,
            )
            if (transitioned == 0) return
            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recordingId)
            runCatching { scheduler.deleteRecordingTask(recordingId) }
        } finally {
            if (providedDb == null) {
                runCatching { activeDb.close() }
            }
        }
    }

    override fun hydrateStrictHttpsPref(): Boolean =
        StreamUrlResolver.hydrateStrictHttpsPref(prefs)

    override fun syncStrictHttpsPref(enabled: Boolean) {
        prefs.edit { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, enabled) }
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(enabled)
    }

    override fun clearLiveTimeshiftCache() {
        runCatching { File(paths.cacheDir, "mpv-cache").deleteRecursively() }
        runCatching { File(paths.cacheDir, "mpv-saved-cache").deleteRecursively() }
    }

    override fun onEnabledAppModulesChanged(modules: EnabledAppModules) {
        lastEnabledModules = modules
        prefs.edit {
            putBoolean("module_iptv_live_enabled", modules.iptvLive)
            putBoolean("module_sports_enabled", modules.effectiveSports)
            putBoolean("module_dvr_enabled", modules.effectiveDvr)
            putBoolean("module_plex_enabled", modules.plex)
        }
        if (!modules.plex) {
            IptvHttpClient.clearPlexArtworkAuth()
        }
        onModulesChanged(modules)
    }
}

/**
 * Desktop [PlexSecretStore] backed by [DesktopCredentialStore] (DPAPI on Windows,
 * AES-256-GCM vault on macOS & Linux).
 */
class WindowsPlexSecretStore(
    private val credentialStore: DesktopCredentialStore,
) : PlexSecretStore by credentialStore {
    constructor(paths: DesktopPlatformPaths) : this(DesktopCredentialStore(paths))
    constructor(paths: WindowsPlatformPaths) : this(DesktopCredentialStore(paths.asDesktopPaths()))
}

/**
 * Cross-OS desktop [PlexPlatform] bridging Plex client metadata, artwork authentication,
 * and native Windows UNC SMB share readability checks cleanly on [Dispatchers.IO].
 */
class WindowsPlexPlatform(
    private val storePlatform: StorePlatformHost,
    private val osProvider: () -> DesktopOs = { detectDesktopOs() },
    private val uncReadableProbe: (String) -> Boolean = { uncPath ->
        if (detectDesktopOs() != DesktopOs.WINDOWS) {
            false
        } else {
            val file = File(uncPath)
            file.exists() && file.canRead()
        }
    },
) : PlexPlatform {

    override fun clearPlexArtworkAuth() = IptvHttpClient.clearPlexArtworkAuth()

    override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) =
        IptvHttpClient.setPlexArtworkAuth(origin.toString(), token)

    override fun platformName(): String = when (osProvider()) {
        DesktopOs.WINDOWS -> "Windows"
        DesktopOs.MACOS -> "macOS"
        DesktopOs.LINUX -> "Linux"
    }

    override fun platformVersion(): String = System.getProperty("os.version").orEmpty()

    override fun deviceModel(): String? = runCatching {
        System.getenv("COMPUTERNAME")?.trim()?.takeIf { it.isNotEmpty() }
            ?: java.net.InetAddress.getLocalHost().hostName?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull() ?: "Dialbird Desktop"

    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val uncPath = buildValidatedUncProbePath(
            host = host.ifBlank { config.smbHostOverride },
            shareName = shareName,
            relativePath = relativePath,
        ) ?: return@withContext false
        runCatching { uncReadableProbe(uncPath) }.getOrDefault(false)
    }

    companion object {
        private val FORBIDDEN_UNC_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
        private val DRIVE_LETTER_PREFIX = Regex("""^[A-Za-z]:.*""")

        internal fun buildValidatedUncProbePath(
            host: String,
            shareName: String,
            relativePath: String,
        ): String? {
            val cleanHost = host.trim().trimEnd('.')
            if (cleanHost.isEmpty() || ':' in cleanHost || '/' in cleanHost || '\\' in cleanHost || '@' in cleanHost) {
                return null
            }
            if (cleanHost.any { it.isWhitespace() || it.code < 0x20 || it == '\u007F' }) return null
            if (!LanHostAddressPolicy.isAllowedLanHostString(cleanHost)) return null

            val trimmedShare = shareName.trim()
            if (trimmedShare.isEmpty() || trimmedShare.length > 80) return null
            if (trimmedShare == "." || trimmedShare == ".." || ".." in trimmedShare) return null
            if ('/' in trimmedShare || '\\' in trimmedShare) return null
            if (DRIVE_LETTER_PREFIX.matches(trimmedShare) || FORBIDDEN_UNC_CHARS.containsMatchIn(trimmedShare)) return null
            val cleanShare = SmbRecordingStorage.sanitizeShareName(trimmedShare) ?: return null

            val rawRel = relativePath.trim()
            if (rawRel.isEmpty()) {
                return "\\\\$cleanHost\\$cleanShare"
            }
            if (rawRel.any { it.code < 0x20 || it == '\u007F' }) return null
            val parts = rawRel.split('/', '\\').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return "\\\\$cleanHost\\$cleanShare"
            val cleanParts = ArrayList<String>(parts.size)
            for (rawPart in parts) {
                val part = rawPart.trim()
                if (part.isEmpty() || part == "." || part == ".." || ".." in part) return null
                if (DRIVE_LETTER_PREFIX.matches(part)) return null
                if (part.length > 255 || FORBIDDEN_UNC_CHARS.containsMatchIn(part)) return null
                cleanParts.add(part)
            }
            return "\\\\$cleanHost\\$cleanShare\\${cleanParts.joinToString("\\")}"
        }
    }
}

class WindowsSourceSyncPlatform(
    private val playbackActiveProvider: () -> Boolean,
    private val runningRecordingsProvider: () -> Boolean,
) : SourceSyncPlatform {
    override fun cancelReminderAlarm(reminderId: String) = Unit
    override fun clearVodReplayCache() = Unit
    override fun clearStartupCache() = Unit
    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        false to StartupCacheStats()
    override fun schedulePeriodicSync(
        intervalHours: Int,
        enabled: Boolean,
        allowMetered: Boolean?,
        forceUpdate: Boolean,
    ) = Unit

    override fun hasInternetCapability(): Boolean = true
    override fun isActiveNetworkMetered(): Boolean = false
    override fun isPlaybackActiveOrRecent(): Boolean = playbackActiveProvider()
    override fun hasRunningRecordings(): Boolean = runningRecordingsProvider()
}

class WindowsLanPlatform(
    private val localeHost: LocaleHost,
    private val assetReader: (String) -> String,
) : LanPlatform {

    override fun resolveLocalLanIp(): String {
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { !it.isLoopback && it.isUp && !it.isVirtual }
            val physical = ifaces
                .filter { !isVirtualOrTunnelInterface(it) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr.isSiteLocalAddress && !addr.isLinkLocalAddress }
            if (physical != null) return physical.hostAddress
            val fallback = ifaces
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr.isSiteLocalAddress && !addr.isLinkLocalAddress }
            if (fallback != null) return fallback.hostAddress
        }
        return "127.0.0.1"
    }

    private fun isVirtualOrTunnelInterface(iface: NetworkInterface): Boolean {
        val label = "${iface.name} ${iface.displayName}".lowercase(Locale.ROOT)
        return VIRTUAL_IFACE_TOKENS.any { it in label }
    }

    private companion object {
        private val VIRTUAL_IFACE_TOKENS = listOf(
            "vethernet",
            "hyper-v",
            "wsl",
            "docker",
            "vmware",
            "virtualbox",
            "vbox",
            "tailscale",
            "zerotier",
            "wireguard",
            "utun",
            "tun",
            "tap",
            "virbr",
            "veth",
            "br-",
            "hamachi",
            "npcap",
        )
    }

    override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = BooleanArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] = matrix.get(x, y)
            }
        }
        QrMatrix(width = matrix.width, height = matrix.height, bits = pixels)
    }.getOrNull()

    override fun readAssetText(assetName: String): String = assetReader(assetName)

    override fun storedLanguageTag(): String = localeHost.readStoredLanguageTag()

    override fun activeLocaleTag(): String = localeHost.activeLocaleTag()

    override fun discoverSharingTvs(): List<DiscoveredCloneTv> =
        runCatching { LanTvCloneClient.discoverSharingTvs(timeoutMs = 1_800) }.getOrDefault(emptyList())

    override fun probeServerCertificateFingerprint(host: String, port: Int): String =
        LanTvCloneClient.probeServerCertificateFingerprint(host, port)

    override fun pullBackupJson(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String = LanTvCloneClient.pullBackupJson(
        host = host,
        port = port,
        pin = pin,
        expectedFingerprintPrefix = expectedFingerprintPrefix,
    )

    override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint =
        buildJvmLanOnboardingEndpoint(callbacks)
}

/**
 * Cross-OS desktop [VodDownloadPlatformHost] storing offline VOD `.part` and completed
 * media files inside [downloadsDir].
 */
class DesktopVodDownloadPlatformHost(
    private val downloadsDir: File,
) : VodDownloadPlatformHost {
    override fun downloadsDirPath(): String {
        if (!downloadsDir.exists()) {
            downloadsDir.mkdirs()
        }
        return downloadsDir.absolutePath
    }

    override fun deleteLocalFile(path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return false
        val rootPath = runCatching { downloadsDir.canonicalFile.toPath() }.getOrNull() ?: return false
        val targetFile = runCatching { File(trimmed).canonicalFile }.getOrNull() ?: return false
        if (!targetFile.toPath().startsWith(rootPath)) return false
        return targetFile.isFile && targetFile.delete()
    }
}

/**
 * Desktop [PlaybackEngine] wrapper over [LibMpvPlaybackEngine] that advertises
 * [supportsJellyfinFfmpegAudio] = `true` to match Desktop's bundled LGPL FFmpeg/`libmpv` decoding.
 */
class DesktopPlaybackEngine(
    val delegate: LibMpvPlaybackEngine,
) : PlaybackEngine by delegate {
    override fun supportsJellyfinFfmpegAudio(): Boolean = true

    fun frameFlow(slotId: Int): StateFlow<SlotRenderFrame?> = delegate.frameFlow(slotId)
    fun setSurfaceViewportSize(slotId: Int, widthPx: Int, heightPx: Int) =
        delegate.setSurfaceViewportSize(slotId, widthPx, heightPx)
    fun getSlotMute(slotId: Int): Boolean = delegate.getSlotMute(slotId)
    fun setSlotMute(slotId: Int, muted: Boolean) = delegate.setSlotMute(slotId, muted)
}

/**
 * Builds the Desktop [EspnFetcher] backed by [EspnClient] while strictly honoring
 * `enabledModules.effectiveSports` gating so disabled Sports modules issue zero ESPN requests.
 */
fun createDesktopEspnFetcher(
    httpClient: IptvHttpClient,
    isSportsModuleEnabled: () -> Boolean,
    delegateFactory: () -> EspnFetcher = { LazyEspnFetcher { EspnClient(httpClient) } },
): EspnFetcher {
    val lazyDelegate = lazy(delegateFactory)
    return EspnFetcher { myTeams, targetScoreboard, allScoreboards, forceRefresh, enabledLeagues ->
        if (!isSportsModuleEnabled()) {
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )
        } else {
            lazyDelegate.value.fetchMyTeamsAndLeague(
                myTeams = myTeams,
                targetScoreboard = targetScoreboard,
                allScoreboards = allScoreboards,
                forceRefresh = forceRefresh,
                enabledLeagues = enabledLeagues,
            )
        }
    }
}
