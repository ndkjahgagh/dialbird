package com.dialbird.app.data.db

import com.dialbird.app.data.config.SmbDvrConfig

internal expect fun currentEpochMillis(): Long

internal expect fun generateUuid(): String

internal expect fun computeSmbTargetId(config: SmbDvrConfig): String?
