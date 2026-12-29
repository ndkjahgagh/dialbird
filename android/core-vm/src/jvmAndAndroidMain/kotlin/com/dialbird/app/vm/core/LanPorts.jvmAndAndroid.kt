package com.dialbird.app.vm.core

import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanOnboardingServer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.ZoneId

/** Builds the JVM/Android HTTPS [LanOnboardingEndpoint] over KtorCIO / NanoHTTPD [LanOnboardingServer]. */
fun buildJvmLanOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint =
    LanOnboardingServer(
        onAddSource = callbacks.onAddSource,
        onImportBackupJson = callbacks.onImportBackupJson,
        onImportBackupJsonWithPassphrase = callbacks.onImportBackupJsonWithPassphrase,
        onTimeoutStop = callbacks.onTimeoutStop,
        defaultLangTag = callbacks.defaultLangTag,
        onExportBackupJson = callbacks.onExportBackupJson,
        onCloneTransferComplete = callbacks.onCloneTransferComplete,
        onLockoutStop = callbacks.onLockoutStop,
        zoneIdProvider = {
            val tzId = callbacks.timeZoneProvider().id
            runCatching { ZoneId.of(tzId) }.getOrElse { ZoneId.systemDefault() }
        },
        onConfigureJellyfin = callbacks.onConfigureJellyfin,
        onConfigureSmb = callbacks.onConfigureSmb,
        editorHandler = callbacks.editorHandler,
        editorHtmlProvider = callbacks.editorHtmlProvider,
    )

/** OkHttp [HttpUrl] bridge for JVM/Android artwork loaders consuming [DialbirdStore.jellyfinServerOrigin]. */
fun DialbirdStore.jellyfinServerHttpOrigin(): HttpUrl? =
    jellyfinServerOrigin()?.toString()?.toHttpUrlOrNull()
