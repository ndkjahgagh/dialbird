package com.dialbird.app.data.ingest

import com.dialbird.app.data.mapping.MappedChannelCandidate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HdHomeRunDiscoverInfo(
    @SerialName("FriendlyName") val friendlyName: String = "HDHomeRun",
    @SerialName("ModelNumber") val modelNumber: String = "",
    @SerialName("FirmwareVersion") val firmwareVersion: String = "",
    @SerialName("DeviceID") val deviceId: String = "",
    @SerialName("TunerCount") val tunerCount: Int = 2,
    @SerialName("BaseURL") val baseUrl: String = "",
    @SerialName("LineupURL") val lineupUrl: String = "",
)

@Serializable
data class HdHomeRunLineupEntry(
    @SerialName("GuideNumber") val guideNumber: String = "",
    @SerialName("GuideName") val guideName: String = "",
    @SerialName("URL") val url: String = "",
    @SerialName("HD") val hd: Int = 0,
    @SerialName("Favorite") val favorite: Int = 0,
    @SerialName("DRM") val drm: Int = 0,
)

data class DiscoveredHdHomeRunTuner(
    val host: String,
    val friendlyName: String,
    val modelNumber: String,
    val deviceId: String,
    val tunerCount: Int,
    /** True when the discover.json FriendlyName identifies a Dispatcharr HDHomeRun emulation. */
    val looksLikeDispatcharr: Boolean = false,
    /** discover.json BaseURL as reported by the device (informational only). */
    val baseUrl: String = "",
)

data class HdHomeRunLineupResult(
    val info: HdHomeRunDiscoverInfo,
    val candidates: List<MappedChannelCandidate>,
    val skippedDrmCount: Int,
    val discoverVerified: Boolean = true,
)
