package com.dialbird.app.vm.jellyfin

import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlin.concurrent.Volatile

/**
 * Shared dependencies, generation counters, mutexes, client cache, and policy helpers for the
 * decomposed Jellyfin domain delegates.
 */
internal class JellyfinControllerContext(
    val scope: CoroutineScope,
    val ui: UiStateAccess,
    val host: JellyfinHost,
    val playback: PlaybackHost,
    val platform: JellyfinPlatform,
    val secretStore: JellyfinSecretStore,
    val configMutex: Mutex,
    val toasts: ToastController,
    val strings: Strings,
    val clientFactory: () -> JellyfinClient,
    val ioDispatcher: CoroutineDispatcher,
    val mainImmediate: CoroutineDispatcher,
    val prefs: PreferencesStore?,
    val dbProvider: (() -> DialbirdDatabase)? = null,
    val serverDiscovery: suspend () -> List<JellyfinDiscoveredServer> = { JellyfinClient.discoverServersAsync() },
) {
    val clientLock = SynchronizedObject()
    @Volatile var jellyfinHomeStale: Boolean = false
    var jellyfinPlaybackPlanJob: Job? = null
    var jellyfinEpisodeQueueJob: Job? = null

    val jellyfinPlaybackPlanGen = VmAtomicLong(0L)
    val jellyfinSessionGen = VmAtomicLong(0L)
    val jellyfinCredentialGen = VmAtomicLong(0L)
    val jellyfinAuthAttemptGen = VmAtomicLong(0L)

    val jellyfinReportMutex = Mutex()
    val stoppedJellyfinSessions = LinkedHashSet<String>()
    private val retiredSessions = LinkedHashSet<String>()

    /** Call under [jellyfinReportMutex]. False when the session was already stopped. */
    fun markSessionStopped(playSessionId: String): Boolean {
        if (!stoppedJellyfinSessions.add(playSessionId)) return false
        if (stoppedJellyfinSessions.size > 32) stoppedJellyfinSessions.remove(stoppedJellyfinSessions.first())
        return true
    }

    /** A session opened by a user who is being replaced. Its late reports must not be sent as the next user. */
    fun setSessionRetired(playSessionId: String, retired: Boolean) {
        if (playSessionId.isBlank()) return
        synchronized(clientLock) {
            if (!retired) {
                retiredSessions.remove(playSessionId)
            } else {
                if (retiredSessions.size >= 32) retiredSessions.iterator().let { it.next(); it.remove() }
                retiredSessions.add(playSessionId)
            }
        }
    }

    fun isSessionRetired(playSessionId: String): Boolean = synchronized(clientLock) { playSessionId in retiredSessions }

    var jellyfinBackgroundResumePosMs: Long = PlaybackConstants.TIME_UNSET
    @Volatile var jellyfinClientInstance: JellyfinClient? = null
    @Volatile private var activeServerIdValue: String = ""

    /** Verified Jellyfin server ID of the currently configured session (P03). */
    val activeServerId: String
        get() = activeServerIdValue

    internal fun updateActiveServerId(serverId: String) {
        activeServerIdValue = serverId.trim()
    }

    fun getOrCreateJellyfinClient(): JellyfinClient =
        jellyfinClientInstance ?: synchronized(clientLock) {
            jellyfinClientInstance ?: clientFactory().also { jellyfinClientInstance = it }
        }

    fun jellyfinDeviceName(): String {
        val model = platform.deviceModel().orEmpty().trim()
        return if (model.isNotEmpty()) "Dialbird ($model)" else "Dialbird Android"
    }

    fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState {
        activeServerIdValue = if (cfg.isConfigured) cfg.serverId.trim() else ""
        return prev.copy(
            enabled = cfg.enabled,
            isConfigured = cfg.isConfigured,
            serverId = if (cfg.isConfigured) cfg.serverId.trim() else "",
            serverUrl = cfg.serverUrl,
            serverName = cfg.serverName,
            username = cfg.username,
            userId = cfg.userId,
            maxStreamingBitrateBps = cfg.maxStreamingBitrateBps,
        )
    }

    fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) {
        if (!cfg.isConfigured) {
            activeServerIdValue = ""
            platform.clearJellyfinArtworkAuth()
            return
        }
        if (cfg.serverId.isNotBlank()) {
            activeServerIdValue = cfg.serverId.trim()
        }
        val origin = cfg.serverUrl.trim().toParsedHttpUrlOrNull() ?: run {
            platform.clearJellyfinArtworkAuth()
            return
        }
        val authHeader = JellyfinClient.buildAuthorizationHeader(
            deviceName = jellyfinDeviceName(),
            deviceId = cfg.deviceId.ifBlank { "dialbird" },
            token = cfg.accessToken,
        )
        platform.setJellyfinArtworkAuth(origin, authHeader)
    }

    fun jellyfinServerOrigin(): ParsedHttpUrl? {
        val url = ui.value.jellyfin.serverUrl.trim()
        if (!ui.value.jellyfin.isConfigured || url.isEmpty()) return null
        return url.toParsedHttpUrlOrNull()
    }

    fun allowsViewOrItem(
        viewName: String,
        state: MainUiState = ui.value,
        contentRating: String? = ParentalGate.CATEGORY_ONLY_RATING,
    ): Boolean {
        val effectiveRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        return ParentalGate.allowsVodCategory(viewName, effectiveRules, contentRating = contentRating) &&
            ProfileController.allowsVodCategory(viewName, state.activeProfile)
    }

    fun scrubErrorMessage(raw: String?, fallbackKey: VmStringKey): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return str(fallbackKey)
        return PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(clean)
            .take(240)
            .ifBlank { str(fallbackKey) }
    }

    fun showToast(msg: String) = toasts.showToast(msg)
    fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
}
