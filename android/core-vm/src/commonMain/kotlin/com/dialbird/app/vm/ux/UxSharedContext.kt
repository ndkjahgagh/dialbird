package com.dialbird.app.vm.ux

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UxPersonalizationHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json

/** Shared runtime dependencies for the UX personalization and diagnostics delegates. */
internal class UxSharedContext(
    val scope: CoroutineScope,
    val ui: UiStateAccess,
    val prefs: PreferencesStore,
    val dbProvider: () -> DialbirdDatabase,
    val secretStore: SourceSecretProvider,
    val tmdbSecretStore: TmdbSecretStore,
    val httpClient: IptvHttpClient,
    val host: UxPersonalizationHost,
    val toasts: ToastController,
    val strings: Strings,
    val ioDispatcher: CoroutineDispatcher,
    val defaultDispatcher: CoroutineDispatcher,
    val mainImmediate: CoroutineDispatcher,
    val nowMs: () -> Long,
    val elapsedMs: () -> Long,
) {
    val db: DialbirdDatabase get() = dbProvider()
    val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun showToast(msg: String) = toasts.showToast(msg)
    fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
}
