package com.dialbird.app.data.db

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.datetime.Clock

internal actual fun currentEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()

internal actual fun generateUuid(): String = PlatformCrypto.generateUuid()

internal actual fun computeSmbTargetId(config: SmbDvrConfig): String? =
    SmbRecordingStorage.computeTargetId(config)
