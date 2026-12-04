package com.dialbird.app.data.db

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.SmbRecordingStorage
import java.util.UUID

internal actual fun currentEpochMillis(): Long = System.currentTimeMillis()

internal actual fun generateUuid(): String = UUID.randomUUID().toString()

internal actual fun computeSmbTargetId(config: SmbDvrConfig): String? =
    SmbRecordingStorage.computeTargetId(config)
