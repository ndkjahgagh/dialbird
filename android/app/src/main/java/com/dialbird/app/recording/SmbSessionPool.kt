package com.dialbird.app.recording

import android.os.Looper
import com.dialbird.app.data.config.SmbDvrConfig

internal fun isRunningOnAndroidMainThread(): Boolean = runCatching {
    Looper.getMainLooper()?.let { Looper.myLooper() === it } == true
}.getOrDefault(false)

typealias SmbReadAheadBuffer = com.dialbird.app.data.smb.SmbReadAheadBuffer
typealias SmbReadSession = com.dialbird.app.data.smb.SmbReadSession
typealias SmbSessionPool = com.dialbird.app.data.smb.SmbSessionPool

internal fun openDefaultSmbReadSession(config: SmbDvrConfig, relativePath: String): SmbReadSession =
    com.dialbird.app.data.smb.openDefaultSmbReadSession(config, relativePath)
