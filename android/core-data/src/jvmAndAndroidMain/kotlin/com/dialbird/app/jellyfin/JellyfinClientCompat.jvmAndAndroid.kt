package com.dialbird.app.jellyfin

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.DeviceCapabilitySnapshot
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

fun JellyfinClient(
    baseClient: OkHttpClient,
): JellyfinClient = JellyfinClient(IptvHttpClient(baseClient))

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientBase actual constructor() {
    private val selfClient: JellyfinClient get() = this as JellyfinClient

    fun probeServer(rawServerUrl: String): JellyfinPublicSystemInfo =
        runBlocking { selfClient.probeServerAsync(rawServerUrl) }

    fun probeServerCanonical(rawServerUrl: String): Pair<JellyfinPublicSystemInfo, String> =
        runBlocking { selfClient.probeServerCanonicalAsync(rawServerUrl) }

    fun isQuickConnectEnabled(rawServerUrl: String): Boolean =
        runBlocking { selfClient.isQuickConnectEnabledAsync(rawServerUrl) }

    fun initiateQuickConnect(rawServerUrl: String, deviceId: String, deviceName: String): JellyfinQuickConnectState =
        runBlocking { selfClient.initiateQuickConnectAsync(rawServerUrl, deviceId, deviceName) }

    fun pollQuickConnect(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinQuickConnectState =
        runBlocking { selfClient.pollQuickConnectAsync(rawServerUrl, secret, deviceId, deviceName) }

    fun authenticateWithQuickConnect(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinAuthResult =
        runBlocking { selfClient.authenticateWithQuickConnectAsync(rawServerUrl, secret, deviceId, deviceName) }

    fun authenticateByName(
        rawServerUrl: String,
        username: String,
        password: String,
        deviceId: String,
        deviceName: String,
    ): JellyfinAuthResult = runBlocking {
        selfClient.authenticateByNameAsync(rawServerUrl, username, password, deviceId, deviceName)
    }

    fun logout(config: JellyfinConfig, deviceName: String = "Dialbird") = runBlocking {
        selfClient.logoutAsync(config, deviceName)
    }

    fun fetchHomeFeed(
        config: JellyfinConfig,
        deviceName: String = "Dialbird",
        allowedViewPredicate: (JellyfinLibraryView) -> Boolean = { true },
        tagMultiViewHomeItems: Boolean = false,
    ): JellyfinHomeFeed = runBlocking {
        selfClient.fetchHomeFeedAsync(config, deviceName, allowedViewPredicate, tagMultiViewHomeItems)
    }

    fun fetchLibraryItems(
        config: JellyfinConfig,
        parentId: String,
        startIndex: Int = 0,
        limit: Int = 60,
        searchTerm: String = "",
        deviceName: String = "Dialbird",
    ): JellyfinItemsPage = runBlocking {
        selfClient.fetchLibraryItemsAsync(config, parentId, startIndex, limit, searchTerm, deviceName)
    }

    fun fetchSeasons(config: JellyfinConfig, seriesId: String, deviceName: String = "Dialbird"): List<JellyfinItem> =
        runBlocking { selfClient.fetchSeasonsAsync(config, seriesId, deviceName) }

    fun fetchEpisodes(
        config: JellyfinConfig,
        seriesId: String,
        seasonId: String = "",
        deviceName: String = "Dialbird",
    ): List<JellyfinItem> = runBlocking {
        selfClient.fetchEpisodesAsync(config, seriesId, seasonId, deviceName)
    }

    fun fetchItemDetail(config: JellyfinConfig, itemId: String, deviceName: String = "Dialbird"): JellyfinItem =
        runBlocking { selfClient.fetchItemDetailAsync(config, itemId, deviceName) }

    fun fetchPlaybackPlan(
        config: JellyfinConfig,
        itemId: String,
        forceTranscode: Boolean = false,
        maxBitrateOverrideBps: Int? = null,
        deviceName: String = "Dialbird",
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): JellyfinPlaybackPlan = runBlocking {
        selfClient.fetchPlaybackPlanAsync(
            config = config,
            itemId = itemId,
            forceTranscode = forceTranscode,
            maxBitrateOverrideBps = maxBitrateOverrideBps,
            deviceName = deviceName,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
        )
    }

    fun reportPlaybackStart(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) = runBlocking { selfClient.reportPlaybackStartAsync(config, plan, positionMs, isTranscoding, deviceName) }

    fun reportPlaybackProgress(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) = runBlocking { selfClient.reportPlaybackProgressAsync(config, plan, positionMs, isPaused, isTranscoding, deviceName) }

    fun reportPlaybackStopped(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) = runBlocking { selfClient.reportPlaybackStoppedAsync(config, plan, positionMs, isTranscoding, deviceName) }

    fun stopActiveTranscode(
        config: JellyfinConfig,
        playSessionId: String,
        deviceName: String = "Dialbird",
    ) = runBlocking { selfClient.stopActiveTranscodeAsync(config, playSessionId, deviceName) }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientCompanionBase actual constructor() {
    fun extractCanonicalBaseUrl(
        initialBase: String,
        finalProbeUrl: HttpUrl,
        requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
    ): String {
        val parsed = finalProbeUrl.toString().toParsedHttpUrlOrNull() ?: return initialBase
        return JellyfinClient.extractCanonicalBaseUrl(initialBase, parsed, requireHttps)
    }
}
