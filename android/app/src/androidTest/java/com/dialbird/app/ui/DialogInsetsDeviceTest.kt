package com.dialbird.app.ui

import android.os.Build
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.R)
class DialogInsetsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lateVisibleBarsOnFirstFocusedDrawAreHiddenWithoutFightingLaterChanges() =
        verifyBarTransfer(restoreDelayMs = 0)

    @Test
    fun fullBarRestoreAfterAnInitiallyHiddenFrameIsRecovered() =
        verifyBarTransfer(restoreDelayMs = 420)

    private fun verifyBarTransfer(restoreDelayMs: Long) {
        val status = WindowInsetsCompat.Type.statusBars()
        val navigation = WindowInsetsCompat.Type.navigationBars()
        val keepAwake = mutableStateOf(false)
        var restored: View? = null
        compose.setContent {
            Dialog(
                onDismissRequest = {},
                properties = DialogProperties(
                    securePolicy = SecureFlagPolicy.SecureOn,
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                ),
            ) {
                PlatformDialogDecorEffect()
                PlatformDialogWindowEffect(secure = true, keepScreenOn = keepAwake.value, immersiveBars = true)
                Box(Modifier.fillMaxSize())
                val decor = LocalView.current.rootView
                val focused = LocalWindowInfo.current.isWindowFocused
                DisposableEffect(decor, focused) {
                    // Reproduce a late visibility change after focus without surrendering
                    // control of the bars. The IME can arrive without granting new bar bits.
                    val restore = Runnable {
                        checkNotNull(ViewCompat.getWindowInsetsController(decor)).show(status or navigation)
                        decor.postOnAnimation { restored = decor }
                    }
                    val pending = if (focused && restored == null) decor.doOnPreDraw {
                        if (restoreDelayMs == 0L) restore.run() else decor.postDelayed(restore, restoreDelayMs)
                    } else null
                    onDispose {
                        pending?.removeListener()
                        decor.removeCallbacks(restore)
                    }
                }
            }
        }
        compose.waitUntil(8_000L) {
            compose.runOnIdle {
                val view = restored ?: return@runOnIdle false
                val insets = ViewCompat.getRootWindowInsets(view) ?: return@runOnIdle false
                view.hasWindowFocus() && !insets.isVisible(status) && !insets.isVisible(navigation)
            }
        }
        val hasStatusBar = compose.runOnIdle {
            val decor = checkNotNull(restored)
            val flags = (decor.layoutParams as WindowManager.LayoutParams).flags
            assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
            insets.getInsetsIgnoringVisibility(status).top > 0
        }
        // A television with no status bar cannot exercise a user reveal.
        if (!hasStatusBar) return
        compose.runOnIdle {
            // A later reveal with unchanged focus must survive a playback update.
            checkNotNull(ViewCompat.getWindowInsetsController(checkNotNull(restored))).show(status)
        }
        compose.waitUntil(8_000L) {
            compose.runOnIdle { ViewCompat.getRootWindowInsets(checkNotNull(restored))?.isVisible(status) == true }
        }
        compose.runOnIdle { keepAwake.value = true }
        compose.runOnIdle {
            val decor = checkNotNull(restored)
            val flags = (decor.layoutParams as WindowManager.LayoutParams).flags
            assertTrue(flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
            assertTrue(ViewCompat.getRootWindowInsets(decor)?.isVisible(status) == true)
        }
    }
}
