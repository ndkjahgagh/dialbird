package com.dialbird.app.data.ingest

/**
 * Resolved connection settings for one Dispatcharr source. Dispatcharr is the single source of truth for
 * channels, numbering, names, groups, logos, EPG mapping, failover and connection limits; Dialbird follows it.
 */
data class DispatcharrConfig(
    /** Normalized base URL, e.g. "http://192.168.1.50:9191" or "https://tv.example.com/dispatcharr" (no trailing '/'). */
    val baseUrl: String,
    /** Optional Dispatcharr channel profile (ignored in XC mode, where the Dispatcharr user selects it). */
    val profile: String = "",
    /** Optional Dispatcharr XC username (both or neither with [password]). */
    val username: String = "",
    /** Optional Dispatcharr XC password. */
    val password: String = "",
) {
    val usesXcAuth: Boolean get() = username.isNotBlank() && password.isNotBlank()

    override fun toString(): String =
        "DispatcharrConfig(profileSet=${profile.isNotBlank()}, xc=$usesXcAuth)"

    companion object
}

enum class DispatcharrAuthMode { NONE, XC }

enum class DispatcharrProbeError {
    INVALID_URL,
    UNREACHABLE,
    TIMEOUT,
    NOT_DISPATCHARR,
    AUTH_REQUIRED,
    FORBIDDEN,
    PROFILE_NOT_FOUND,
    EMPTY_PLAYLIST,

    /** Dialbird refused the request: strict HTTPS mode is on and XC credentials would go over http. */
    HTTPS_REQUIRED,

    /** Dialbird refused the request: a non-private host name resolved to a private-LAN address (use the IP). */
    LAN_ADDRESS_BLOCKED,
}

enum class DispatcharrDvrPrivilege {
    UNKNOWN,
    NONE,
    VIEW,
    MANAGE,
}

enum class DispatcharrRecordingStatus {
    SCHEDULED,
    RECORDING,
    COMPLETED,
    FAILED,
    STOPPED,
    UNKNOWN,
}

data class DispatcharrDvrCapability(
    val authenticated: Boolean = false,
    val privilege: DispatcharrDvrPrivilege = DispatcharrDvrPrivilege.UNKNOWN,
    val userLevel: Int? = null,
    val errorMessage: String = "",
)

data class DispatcharrServerChannel(
    val id: Int,
    val uuid: String = "",
    val channelNumber: String = "",
    val name: String = "",
    val tvgId: String = "",
)

data class DispatcharrServerRecording(
    val id: Long,
    val channelId: Int,
    val channelName: String = "",
    val title: String = "",
    val startEpochSec: Long = 0L,
    val endEpochSec: Long = 0L,
    val status: DispatcharrRecordingStatus = DispatcharrRecordingStatus.UNKNOWN,
    val errorMessage: String = "",
    val fileUrl: String = "",
    val sourceId: String = "",
    val sourceName: String = "",
    /** Local account identity at publication, never supplied by the server. */
    val accountScope: String = "",
    /** Optional client-generated booking correlation ID persisted in custom_properties (D01). */
    val clientRequestId: String = "",
) {
    override fun toString(): String =
        "DispatcharrServerRecording(id=$id, channelId=$channelId, status=$status, sourceId=$sourceId, hasFileUrl=${fileUrl.isNotBlank()})"
}

data class DispatcharrProbeResult(
    val ok: Boolean,
    val version: String = "",
    val friendlyName: String = "",
    /** Raw (unclamped) TunerCount, null if discover.json failed. */
    val tunerCount: Int? = null,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    val authMode: DispatcharrAuthMode = DispatcharrAuthMode.NONE,
    val normalizedBaseUrl: String = "",
    val error: DispatcharrProbeError? = null,
    val dvrPrivilege: DispatcharrDvrPrivilege? = null,
    val dvrError: String? = null,
)

data class DiscoveredDispatcharr(
    val baseUrl: String,
    val friendlyName: String,
    val version: String,
    val tunerCount: Int?,
)
