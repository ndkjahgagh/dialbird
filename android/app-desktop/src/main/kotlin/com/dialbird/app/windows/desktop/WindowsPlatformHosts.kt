package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.buildJvmLanOnboardingEndpoint
import com.dialbird.app.windows.agent.WindowsDvrExecutor
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.datetime.TimeZone
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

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
    private val scheduler: WindowsTaskScheduler = WindowsTaskScheduler(paths),
    private val defaults: JvmStorePlatformHost = JvmStorePlatformHost(),
) : StorePlatformHost by defaults {

    private val startMs = System.currentTimeMillis()

    override fun isTvDevice(): Boolean = false

    override fun supportsHandheldPip(): Boolean = false

    override fun appVersionName(): String = "1.0.0-win"

    override fun elapsedRealtimeMs(): Long = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)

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
        passthroughAudioCodecs = setOf("ac3", "eac3"),
    )

    override fun hasPersistedReadUriPermission(uriString: String): Boolean {
        val f = runCatching {
            if (uriString.startsWith("file:", ignoreCase = true)) File(java.net.URI(uriString)) else File(uriString)
        }.getOrNull() ?: return false
        return f.exists() && f.canRead()
    }

    override suspend fun reconcileAlarmsAndRecordings() {
        runCatching {
            WindowsDvrExecutor(paths).recoverInterruptedAndReschedule(scheduler = scheduler, showToast = false)
        }
    }

    override fun clearLiveTimeshiftCache() {
        runCatching { File(paths.cacheDir, "mpv-cache").deleteRecursively() }
        runCatching { File(paths.cacheDir, "mpv-saved-cache").deleteRecursively() }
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
            val candidate = ifaces
                .filter { !it.isLoopback && it.isUp && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr.isSiteLocalAddress }
            if (candidate != null) return candidate.hostAddress
        }
        return "127.0.0.1"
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
