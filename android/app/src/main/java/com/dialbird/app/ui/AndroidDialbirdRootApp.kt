package com.dialbird.app.ui

import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.dialbird.app.MainViewModel

@Composable
internal fun ProvideAndroidPlatformUi(
    viewModel: MainViewModel,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    val platformBridge = remember(context, activity, viewModel) {
        AndroidPlatformUiBridge(context = context, hostActivity = activity, viewModel = viewModel)
    }
    val artworkHost = remember(context) {
        AndroidPlatformArtworkHost(context)
    }
    val castUi = remember(viewModel) {
        AndroidCastUiDelegate(viewModel)
    }
    val playerFactory = remember(viewModel, context) {
        object : SavedRecordingPlayerFactory {
            override fun create(
                channelId: String?,
                smbRelativePath: String,
                expectedTargetId: String,
                isGrowingProvider: () -> Boolean,
                httpHeaders: Map<String, String>,
                allowedHttpOriginBaseUrl: String?,
            ): PlatformSavedRecordingPlayer = AndroidSavedRecordingPlayer(
                viewModel.createSavedRecordingPlayer(
                    channelId = channelId,
                    smbRelativePath = smbRelativePath.ifBlank { null },
                    expectedTargetId = expectedTargetId.ifBlank { null },
                    isGrowingProvider = isGrowingProvider,
                    httpHeaders = httpHeaders,
                    allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
                ),
                appContext = context.applicationContext,
            )

            override fun createForSplitGrowing(
                channelId: String?,
                smbRelativePath: String,
                expectedTargetId: String,
                isGrowingProvider: () -> Boolean,
                isExternalPartGrowingProvider: () -> Boolean,
                httpHeaders: Map<String, String>,
                allowedHttpOriginBaseUrl: String?,
            ): PlatformSavedRecordingPlayer = AndroidSavedRecordingPlayer(
                viewModel.createSavedRecordingPlayer(
                    channelId = channelId,
                    smbRelativePath = smbRelativePath.ifBlank { null },
                    expectedTargetId = expectedTargetId.ifBlank { null },
                    isGrowingProvider = isGrowingProvider,
                    isExternalPartGrowingProvider = isExternalPartGrowingProvider,
                    httpHeaders = httpHeaders,
                    allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
                ),
                appContext = context.applicationContext,
            )
        }
    }
    val videoSurfaceRenderer = remember(viewModel) {
        @Composable { slotId: Int,
                       aspectMode: com.dialbird.app.player.VideoAspectMode,
                       useTextureView: Boolean,
                       isOverlaySurface: Boolean,
                       onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
                       modifier: androidx.compose.ui.Modifier ->
            AndroidPlatformVideoSurface(
                viewModel = viewModel,
                slotId = slotId,
                aspectMode = aspectMode,
                useTextureView = useTextureView,
                isOverlaySurface = isOverlaySurface,
                onBoundsChanged = onBoundsChanged,
                modifier = modifier,
            )
        }
    }
    val savedVideoSurfaceRenderer = remember {
        @Composable { player: PlatformSavedRecordingPlayer, modifier: androidx.compose.ui.Modifier ->
            AndroidPlatformSavedVideoSurface(player = player, modifier = modifier)
        }
    }
    val subtitleOverlayRenderer = remember {
        @Composable { cues: List<com.dialbird.app.player.TextCue>,
                      captionStyle: com.dialbird.app.data.config.CaptionStylePrefs,
                      systemCaptionStyleEnabled: Boolean,
                      modifier: androidx.compose.ui.Modifier ->
            AndroidPlatformSubtitleOverlay(
                cues = cues,
                captionStyle = captionStyle,
                systemCaptionStyleEnabled = systemCaptionStyleEnabled,
                modifier = modifier,
            )
        }
    }

    CompositionLocalProvider(
        LocalDialbirdPlatformUi provides platformBridge,
        LocalPlatformArtworkHost provides artworkHost,
        LocalCastUiSlot provides castUi,
        LocalSavedRecordingPlayerFactory provides playerFactory,
        LocalPlatformVideoSurface provides videoSurfaceRenderer,
        LocalPlatformSavedVideoSurface provides savedVideoSurfaceRenderer,
        LocalPlatformSubtitleOverlay provides subtitleOverlayRenderer,
        content = content,
    )
}

@Composable
fun DialbirdRootApp(
    viewModel: MainViewModel,
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (Rect?) -> Unit = {},
) {
    ProvideAndroidPlatformUi(viewModel = viewModel) {
        DialbirdRootApp(
            viewModel = viewModel.store,
            onEnterPip = onEnterPip,
            onRotatePlayback = onRotatePlayback,
            onVideoBoundsChange = { bounds ->
                onVideoBoundsChange(
                    bounds?.let { Rect(it.left, it.top, it.right, it.bottom) },
                )
            },
        )
    }
}
