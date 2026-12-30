package com.dialbird.app.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.OpenableColumns
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import androidx.compose.runtime.remember
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.dialbird.app.data.config.LocalPlaylistReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.dialbird.app.BuildConfig
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainActivity
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.cast.CastCredentialWarningDialog
import com.dialbird.app.cast.CastMiniControllerBar
import com.dialbird.app.cast.CastRemotePlayerOverlay
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.DialbirdCastButton
import com.dialbird.app.data.config.ParentalBiometricKey
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.RecordingScheduler
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import kotlin.math.roundToInt

tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

/** Own only overrides made during this playback session. Other window owners may intervene. */
internal class WindowBrightnessSession {
    private var original: Float? = null
    private var applied: Float? = null

    fun beginOrUpdate(current: Float, next: Float) {
        if (current != applied) original = current
        applied = next
    }

    fun restore(current: Float): Float? {
        val result = original.takeIf { current == applied }
        original = null
        applied = null
        return result
    }

    companion object {
        // OEM settings outside Android's published 8-bit range have no portable denominator.
        fun systemFraction(level: Int): Float =
            if (level in 0..255) (level / 255f).coerceAtLeast(0.05f) else 0.5f
    }
}

class AndroidPlatformUiBridge(
    context: Context,
    private val hostActivity: Activity?,
    private val viewModel: MainViewModel,
) : PlatformUiBridge {
    private val appContext: Context = context.applicationContext
    override fun createDemoClipFile(): java.io.File =
        java.io.File.createTempFile("dialbird-demo-", ".mp4", appContext.cacheDir)

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val brightness = WindowBrightnessSession()

    override val versionName: String = BuildConfig.VERSION_NAME
    override val supportsSavedPip: Boolean get() = (hostActivity as? MainActivity)?.supportsSavedPip() == true
    override fun setSavedPipPlayer(player: PlatformSavedRecordingPlayer, attached: Boolean) {
        (hostActivity as? MainActivity)?.setSavedPipPlayer(player, attached)
    }

    override fun enterSavedPip() {
        (hostActivity as? MainActivity)?.enterPip()
    }

    override fun activeLocale(): Locale = DialbirdLocales.activeLocale(appContext)

    override fun copyToClipboard(label: String, text: String, sensitive: Boolean): Boolean {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(label, text).apply {
            if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        return try {
            cm.setPrimaryClip(clip)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun readClipboardText(): String = runCatching {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runCatching ""
        val clip = cm.primaryClip ?: return@runCatching ""
        if (clip.itemCount <= 0) return@runCatching ""
        clip.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
    }.getOrDefault("")

    // Only SAF `content://` documents with a persisted read grant qualify. Android sync reads local playlists
    // exclusively through the ContentResolver (AndroidSyncRepository), so a typed `file:` URI or filesystem path
    // could never be read and must not be accepted as a "local document" (it used to pass unconditionally).
    override fun hasPersistedReadPermission(uriString: String): Boolean {
        if (!isGrantableDocumentReference(uriString)) return false
        val parsed = runCatching { uriString.trim().toUri() }.getOrNull() ?: return false
        return runCatching {
            appContext.contentResolver.persistedUriPermissions.any { it.uri == parsed && it.isReadPermission }
        }.getOrDefault(false)
    }

    override fun playlistDocumentName(uriString: String): String? =
        queryPlaylistDocumentName(appContext, uriString)

    override fun takePersistableReadPermission(uriString: String): Boolean {
        if (!isGrantableDocumentReference(uriString)) return false
        val parsed = runCatching { uriString.trim().toUri() }.getOrNull() ?: return false
        return runCatching {
            appContext.contentResolver.takePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    /** G01: Opens the read-only SAF directory picker for Local Media (separate from writable DVR SAF). */
    fun launchLocalMediaFolderPicker(onResult: (String?) -> Unit) {
        val act = hostActivity as? MainActivity
        if (act == null || act.isDestroyed || act.isFinishing) {
            onResult(null)
            return
        }
        act.launchLocalMediaFolderPicker(onResult)
    }

    /** G01: Opens the read-only SAF single-file picker for Local Media (no sibling or write grant). */
    fun launchLocalMediaFilePicker(onResult: (String?) -> Unit) {
        val act = hostActivity as? MainActivity
        if (act == null || act.isDestroyed || act.isFinishing) {
            onResult(null)
            return
        }
        act.launchLocalMediaFilePicker(onResult)
    }

    /** G01: True iff [uriString] is authorized by a persisted read-only SAF tree or exact file grant. */
    fun hasGrantedLocalMediaReadUri(uriString: String): Boolean =
        com.dialbird.app.player.MpvStreamSecurity.isGrantedSafReadUri(appContext, uriString)

    /** G01: Persists a strictly read-only SAF URI grant for Local Media. */
    fun takeReadOnlyLocalMediaPermission(uriString: String): Boolean =
        com.dialbird.app.player.MpvStreamSecurity.takeReadOnlySafPermission(appContext, uriString)

    override fun sharePlainText(title: String, text: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, title).apply {
            if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (hostActivity ?: appContext).startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    override fun openExternalUrl(url: String): Boolean {
        val validated = validateExternalHttpUrl(url) ?: return false
        val parsed = runCatching { validated.toUri() }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || parsed.host.isNullOrBlank()) {
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (hostActivity ?: appContext).startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        /**
         * Only SAF `content://` documents can carry a (persisted) read grant that Android sync can use; typed `file:`
         * URIs and filesystem paths are never treated as readable local documents.
         */
        internal fun isGrantableDocumentReference(uriString: String): Boolean =
            uriString.isNotBlank() && LocalPlaylistReference.isContentUri(uriString)

        /** For display only. Retain the original granted URI for all reads and permissions. */
        internal fun queryPlaylistDocumentName(context: Context, uriString: String): String? {
            if (!isGrantableDocumentReference(uriString)) return null
            return try {
                context.contentResolver.query(
                    uriString.toUri(), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
                )?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column < 0 || !cursor.moveToFirst()) return@use null
                    // Do not allow provider-supplied newlines or direction overrides to disguise a suffix.
                    cursor.getString(column)?.filterNot {
                        it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
                    }?.trim()?.takeIf { it.isNotEmpty() }
                }
            } catch (_: RuntimeException) {
                // The grant may disappear between selection and display.
                null
            }
        }

        internal fun validateExternalHttpUrl(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            val javaUri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
            if (javaUri.isOpaque || javaUri.host.isNullOrBlank()) return null
            val httpUrl = trimmed.toHttpUrlOrNull() ?: return null
            val scheme = httpUrl.scheme.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return null
            if (httpUrl.host.isBlank()) return null
            return httpUrl.toString()
        }
    }

    override fun copyPlaybackDetails(store: DialbirdStore) {
        viewModel.copyPlaybackDetails(appContext)
    }

    override fun openCurrentStreamInExternalPlayer(store: DialbirdStore) {
        val activity = hostActivity as? MainActivity
        activity?.captureExternalPlayerLaunchTarget(store, channel = null)
        // Do not pass hostActivity into ViewModel coroutines (APP-P1-9): MainViewModel resolves
        // off-main and emits an ExternalPlayerLaunchEvent collected by the active started Activity.
        viewModel.requestOpenCurrentStreamInExternalPlayer()
    }

    override fun openChannelInExternalPlayer(store: DialbirdStore, channel: ChannelEntity) {
        val activity = hostActivity as? MainActivity
        activity?.captureExternalPlayerLaunchTarget(store, channel = channel)
        viewModel.requestOpenChannelInExternalPlayer(channel)
    }

    override fun hasExactAlarmPermission(): Boolean = RecordingScheduler.hasExactAccess(appContext)

    override fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun isBiometricParentalAvailable(): Boolean {
        val act = (hostActivity as? FragmentActivity)?.takeIf { !it.isDestroyed } ?: return false
        return runCatching {
            BiometricManager.from(act).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                BiometricManager.BIOMETRIC_SUCCESS
        }.getOrDefault(false)
    }

    override fun launchBiometricPrompt(
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onKeyInvalidated: () -> Unit,
        onFailure: (String?) -> Unit,
        onCancelled: () -> Unit,
    ) {
        val localized = AppLocaleContext.wrap(appContext)
        val unavailableMsg = localized.getString(R.string.parental_biometric_unavailable)
        val openFailedMsg = localized.getString(R.string.parental_biometric_failed_open)
        val act = (hostActivity as? FragmentActivity)?.takeIf { !it.isDestroyed && !it.isFinishing } ?: run {
            onFailure(unavailableMsg)
            return
        }
        act.lifecycleScope.launch {
            val decision = withContext(Dispatchers.IO) {
                ParentalBiometricKey.resolvePromptCipher()
            }
            if (act.isDestroyed || act.isFinishing) {
                onFailure(unavailableMsg)
                return@launch
            }
            when (decision) {
                ParentalBiometricKey.PromptCipherDecision.DisableBiometric -> {
                    onKeyInvalidated()
                    onFailure(unavailableMsg)
                }
                ParentalBiometricKey.PromptCipherDecision.TransientFailure -> {
                    onFailure(unavailableMsg)
                }
                is ParentalBiometricKey.PromptCipherDecision.Ready -> {
                    val promptInfo = BiometricPrompt.PromptInfo.Builder()
                        .setTitle(title)
                        .setSubtitle(subtitle)
                        .setNegativeButtonText(localized.getString(R.string.parental_biometric_negative))
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                        .build()
                    val prompt = BiometricPrompt(
                        act,
                        ContextCompat.getMainExecutor(act),
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                val cipher = result.cryptoObject?.cipher
                                act.lifecycleScope.launch {
                                    val verified = withContext(Dispatchers.IO) {
                                        val ok = ParentalBiometricKey.verifyAuthenticatedCipher(cipher)
                                        if (!ok) {
                                            ParentalBiometricKey.deleteKey()
                                        }
                                        ok
                                    }
                                    if (verified) {
                                        onSuccess()
                                    } else {
                                        onKeyInvalidated()
                                        onFailure(unavailableMsg)
                                    }
                                }
                            }

                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                val cancelled = errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                    errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                    errorCode == BiometricPrompt.ERROR_CANCELED
                                if (cancelled) {
                                    // H57: Notify caller so ParentPinDialog clears busy state instead of freezing.
                                    onCancelled()
                                } else {
                                    onFailure(errString.toString().takeIf { it.isNotBlank() } ?: openFailedMsg)
                                }
                            }
                        },
                    )
                    runCatching {
                        prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(decision.cipher))
                    }.onFailure {
                        onFailure(openFailedMsg)
                    }
                }
            }
        }
    }

    override fun getScreenBrightnessFraction(): Float {
        val winBri = hostActivity?.window?.attributes?.screenBrightness ?: -1f
        if (winBri >= 0f) return winBri.coerceIn(0.02f, 1f)
        val sys = runCatching {
            Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        return WindowBrightnessSession.systemFraction(sys)
    }

    override fun setScreenBrightnessFraction(fraction: Float) {
        if (!fraction.isFinite()) return
        val clamped = fraction.coerceIn(0.02f, 1f)
        hostActivity?.window?.let { win ->
            val attrs = win.attributes
            brightness.beginOrUpdate(attrs.screenBrightness, clamped)
            attrs.screenBrightness = clamped
            win.attributes = attrs
        }
    }

    override fun restoreScreenBrightness() {
        hostActivity?.window?.let { win ->
            val attrs = win.attributes
            val restored = brightness.restore(attrs.screenBrightness) ?: return
            attrs.screenBrightness = restored
            win.attributes = attrs
        }
    }

    override fun getMediaVolumeFraction(): Float {
        val am = audioManager ?: return 0.5f
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
    }

    override fun setMediaVolumeFraction(fraction: Float) {
        val am = audioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetVol = (fraction.coerceIn(0f, 1f) * maxVol).roundToInt().coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
    }

    override fun readAssetText(assetPath: String): String =
        runCatching {
            appContext.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")

    override suspend fun prefillMultipartTimeline(timeline: MultipartTimeline, uriStrings: List<String>) {
        withContext(Dispatchers.IO) {
            super@AndroidPlatformUiBridge.prefillMultipartTimeline(timeline, uriStrings)
            if (uriStrings.size < 2) return@withContext
            for ((index, raw) in uriStrings.withIndex()) {
                ensureActive()
                if (!raw.startsWith("content:", ignoreCase = true)) continue
                val duration = runCatching {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(appContext, raw.toUri())
                        retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    } finally {
                        retriever.release()
                    }
                }.getOrNull()
                if (duration != null) timeline.updatePartDuration(index, duration)
            }
        }
    }
}

class AndroidPlatformArtworkHost(
    context: Context,
) : PlatformArtworkHost {
    private val appContext: Context = context.applicationContext

    override fun defaultImageLoader(): ImageLoader = SingletonImageLoader.get(appContext)

    override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader? =
        AndroidArtworkLoaders.jellyfinImageLoader(appContext, allowedOrigin)

    override fun evictJellyfinDiskCacheKeysAsync(keys: Collection<String>) {
        AndroidArtworkLoaders.evictJellyfinDiskCacheKeysAsync(appContext, keys)
    }
}

internal enum class CastArtworkSource { DEFAULT, JELLYFIN, NONE }

internal fun castArtworkSource(url: String, protected: Boolean, origin: HttpUrl?): CastArtworkSource {
    if (url.isBlank()) return CastArtworkSource.NONE
    if (!protected) return CastArtworkSource.DEFAULT
    val image = url.toHttpUrlOrNull() ?: return CastArtworkSource.NONE
    if (origin == null || !IptvHttpClient.sameOrigin(image, origin)) return CastArtworkSource.NONE
    return CastArtworkSource.JELLYFIN
}

internal data class CastRemoteState(
    val cast: CastSessionUiState,
    val jellyfinPlayback: Boolean,
    val server: String,
    val sessionRevision: Int,
)

internal fun castRemoteState(state: com.dialbird.app.MainUiState): CastRemoteState {
    val jellyfin = state.singlePlayer.isJellyfinPlayback
    return CastRemoteState(
        cast = state.cast,
        jellyfinPlayback = jellyfin,
        server = if (jellyfin && state.jellyfin.isConfigured) state.jellyfin.serverUrl else "",
        sessionRevision = if (jellyfin) state.jellyfin.sessionRevision else 0,
    )
}

class AndroidCastUiDelegate(
    private val viewModel: MainViewModel,
) : CastUiDelegate {
    @Composable
    override fun ToolbarBadge(
        castState: CastSessionUiState,
        onClick: () -> Unit,
        modifier: Modifier,
    ) {
        DialbirdCastButton(
            castState = castState,
            onClick = onClick,
            modifier = modifier,
        )
    }

    @Composable
    override fun MiniBar(
        store: DialbirdStore,
        onOpenRemote: () -> Unit,
        modifier: Modifier,
    ) {
        val cast = remember(store) {
            store.uiState.map { it.cast }.distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = null).value ?: return
        CastMiniControllerBar(
            castState = cast,
            onOpenRemote = onOpenRemote,
            onTogglePlayPause = { store.toggleCastPlayPause() },
            onDisconnect = { store.disconnectCast() },
            modifier = modifier,
        )
    }

    @Composable
    override fun RemotePlayerOverlay(
        store: DialbirdStore,
        channelTitle: String,
        channelSubtitle: String,
        logoUrl: String,
        isLive: Boolean,
        hasFeedOptions: Boolean,
        feedOptionsCount: Int,
        onOpenRoutePicker: () -> Unit,
        onOpenMiniGuide: () -> Unit,
        onOpenRecents: () -> Unit,
        onOpenBroadcastPicker: () -> Unit,
        onOpenSleepTimer: () -> Unit,
        onCloseToMiniController: () -> Unit,
    ) {
        val state = remember(store) {
            store.uiState.map(::castRemoteState).distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = null).value ?: return
        val host = rememberPlatformArtworkHost()
        val artwork = logoUrl.ifBlank { state.cast.activeArtworkUrl }.trim()
        val loader = remember(store, host, artwork, state.jellyfinPlayback, state.server, state.sessionRevision) {
            val origin = if (state.server.isNotBlank()) store.jellyfinServerHttpOrigin() else null
            when (castArtworkSource(artwork, state.jellyfinPlayback, origin)) {
                CastArtworkSource.DEFAULT -> host.defaultImageLoader()
                CastArtworkSource.JELLYFIN -> host.getOrCreateJellyfinImageLoader(origin)
                CastArtworkSource.NONE -> null
            }
        }
        CastRemotePlayerOverlay(
            castState = state.cast,
            progressFlow = viewModel.castProgress,
            channelTitle = channelTitle,
            channelSubtitle = channelSubtitle,
            logoUrl = artwork,
            artworkLoader = loader,
            hasFeedOptions = hasFeedOptions,
            feedOptionsCount = feedOptionsCount,
            onOpenRoutePicker = onOpenRoutePicker,
            onTogglePlayPause = { store.toggleCastPlayPause() },
            onSeekRelative = { delta -> store.seekCastRelative(delta) },
            onSeekTo = { targetMs -> store.seekCastTo(targetMs) },
            onAdjustVolume = { delta -> store.adjustCastVolume(delta) },
            onSetVolume = { vol -> store.setCastVolume(vol) },
            onToggleMute = { store.toggleCastMute() },
            onZapChannel = { delta -> store.zapChannel(delta) },
            onOpenMiniGuide = onOpenMiniGuide,
            onOpenRecents = onOpenRecents,
            onOpenBroadcastPicker = onOpenBroadcastPicker,
            onOpenSleepTimer = onOpenSleepTimer,
            onPlayLocally = { store.playCastTargetLocally() },
            onDisconnect = { store.disconnectCast() },
            onCloseToMiniController = onCloseToMiniController,
        )
    }

    @Composable
    override fun CredentialWarningDialog(
        onCancel: () -> Unit,
        onContinue: () -> Unit,
    ) {
        CastCredentialWarningDialog(
            onCancel = onCancel,
            onContinue = onContinue,
        )
    }
}
