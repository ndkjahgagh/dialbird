package com.dialbird.app.player

import kotlinx.serialization.Serializable

@Serializable
data class VerifiedStreamStats(
    val width: Int,
    val height: Int,
    val fps: Int,
    val hdrFormat: String = "SDR",
    val titleHash: Int,
    val observedAtMs: Long,
)
