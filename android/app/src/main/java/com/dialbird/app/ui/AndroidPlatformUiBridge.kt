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
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.text.format.DateFormat
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.dialbird.app.BuildConfig
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.cast.CastCredentialWarningDialog
import com.dialbird.app.cast.CastMiniControllerBar
import com.dialbird.app.cast.CastRemotePlayerOverlay
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.DialbirdCastButton
import com.dialbird.app.data.config.AndroidKeyStoreBiometricBackend
import com.dialbird.app.data.config.ParentalBiometricKey
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.prefillFromUris
import okhttp3.HttpUrl
import java.util.Locale
import kotlin.math.roundToInt

tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

class AndroidPlatformUiBridge(
    context: Context,
    private val hostActivity: Activity?,
    private val viewModel: MainViewModel,
) : PlatformUiBridge {
    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val initialWindowBrightness: Float =
        hostActivity?.window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    override val versionName: String = BuildConfig.VERSION_NAME

    override fun activeLocale(): Locale = DialbirdLocales.activeLocale(appContext)

    override fun is24HourFormat(): Boolean = DateFormat.is24HourFormat(appContext)

    override fun copyToClipboard(label: String, text: String, sensitive: Boolean): Boolean {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(label, text).apply {
            if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        cm.setPrimaryClip(clip)
        return true
    }

    override fun readClipboardText(): String {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
    }

    override fun hasPersistedReadPermission(uriString: String): Boolean {
        if (uriString.isBlank()) return false
        if (uriString.startsWith("file:", ignoreCase = true)) return true
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            appContext.contentResolver.persistedUriPermissions.any { it.uri == parsed && it.isReadPermission }
        }.getOrDefault(false)
    }

    override fun takePersistableReadPermission(uriString: String): Boolean {
        if (uriString.startsWith("file:", ignoreCase = true)) return true
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            appContext.contentResolver.takePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    override fun sharePlainText(title: String, text: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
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
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (hostActivity ?: appContext).startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun copyPlaybackDetails(store: DialbirdStore) {
        viewModel.copyPlaybackDetails(appContext)
    }

    override fun openCurrentStreamInExternalPlayer(store: DialbirdStore) {
        viewModel.openCurrentStreamInExternalPlayer(hostActivity ?: appContext)
    }

    override fun openChannelInExternalPlayer(store: DialbirdStore, channel: ChannelEntity) {
        viewModel.openChannelInExternalPlayer(hostActivity ?: appContext, channel)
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
    ) {
        val localized = AppLocaleContext.wrap(appContext)
        val unavailableMsg = localized.getString(R.string.parental_biometric_unavailable)
        val openFailedMsg = localized.getString(R.string.parental_biometric_failed_open)
        val act = (hostActivity as? FragmentActivity)?.takeIf { !it.isDestroyed } ?: run {
            onFailure(unavailableMsg)
            return
        }
        when (val decision = ParentalBiometricKey.decidePromptCipher(AndroidKeyStoreBiometricBackend)) {
            ParentalBiometricKey.PromptCipherDecision.DisableBiometric -> {
                AndroidKeyStoreBiometricBackend.deleteKey()
                onKeyInvalidated()
                onFailure(unavailableMsg)
                return
            }
            ParentalBiometricKey.PromptCipherDecision.TransientFailure -> {
                onFailure(unavailableMsg)
                return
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
                            if (ParentalBiometricKey.verifyAuthenticatedCipher(result.cryptoObject?.cipher)) {
                                onSuccess()
                            } else {
                                AndroidKeyStoreBiometricBackend.deleteKey()
                                onKeyInvalidated()
                                onFailure(unavailableMsg)
                            }
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            val cancelled = errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_CANCELED
                            if (!cancelled) {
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

    override fun getScreenBrightnessFraction(): Float {
        val winBri = hostActivity?.window?.attributes?.screenBrightness ?: -1f
        if (winBri >= 0f) return winBri.coerceIn(0.02f, 1f)
        val sys = runCatching {
            Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return (sys / 255f).coerceIn(0.05f, 1f)
    }

    override fun setScreenBrightnessFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0.02f, 1f)
        hostActivity?.window?.let { win ->
            win.attributes = win.attributes.apply { screenBrightness = clamped }
        }
    }

    override fun restoreScreenBrightness() {
        hostActivity?.window?.let { win ->
            win.attributes = win.attributes.apply { screenBrightness = initialWindowBrightness }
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
        timeline.prefillFromUris(uriStrings.map(Uri::parse))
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
        val state by store.uiState.collectAsStateMultiplatform()
        CastMiniControllerBar(
            castState = state.cast,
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
        val state by store.uiState.collectAsStateMultiplatform()
        CastRemotePlayerOverlay(
            castState = state.cast,
            progressFlow = viewModel.castProgress,
            channelTitle = channelTitle,
            channelSubtitle = channelSubtitle,
            logoUrl = logoUrl,
            isLive = isLive,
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
