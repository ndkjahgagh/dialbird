package com.dialbird.app.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.dialbird.app.ui.onboarding.FamilyDemo
import java.io.File
import java.io.IOException

/** Does not construct the main view model, provider player pool, Cast or a network data source. */
@Composable
fun OfflineFamilyDemo(onExit: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val platform = remember(context) { FamilyDemoPlatform(context) }
    val surface = remember {
        @Composable { player: PlatformSavedRecordingPlayer, modifier: Modifier ->
            AndroidPlatformSavedVideoSurface(player, modifier)
        }
    }
    CompositionLocalProvider(
        LocalDialbirdPlatformUi provides platform,
        LocalSavedRecordingPlayerFactory provides null,
        LocalPlatformSavedVideoSurface provides surface,
    ) {
        FamilyDemo(onExit)
    }
}

private class FamilyDemoPlatform(private val context: Context) : PlatformUiBridge {
    // runDemoClip owns the temporary file, releases the player and deletes the file on exit.
    override fun createDemoClipFile(): File =
        File.createTempFile("dialbird-demo-", ".mp4", context.cacheDir)

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun createDemoPlayer(
        file: File,
        factory: SavedRecordingPlayerFactory?,
    ): PlatformSavedRecordingPlayer {
        require(file.parentFile == context.cacheDir && file.name.startsWith("dialbird-demo-") && file.extension == "mp4")
        val path = file.absolutePath
        val local = ResolvingDataSource.Factory(FileDataSource.Factory()) { spec ->
            val uri = spec.uri
            if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.path != path) {
                throw IOException("Only the bundled family clip is available")
            }
            spec
        }
        val player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(ProgressiveMediaSource.Factory(local))
            .setUsePlatformDiagnostics(false)
            .build()
        return AndroidSavedRecordingPlayer(player)
    }
}
