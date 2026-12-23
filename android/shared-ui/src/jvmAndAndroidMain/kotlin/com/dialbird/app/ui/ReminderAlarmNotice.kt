package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Warns that reminders can be late while Android refuses exact alarms, with a button to the permission
 * screen. Shows nothing on other platforms or once access is granted. The reminders themselves are set
 * again as exact alarms by the permission broadcast and by the check on every return to the app.
 */
@Composable
internal fun ReminderAlarmNotice(sdkInt: Int = PlatformSystemInfo.sdkInt) {
    if (sdkInt < 31) return
    val platformUi = LocalDialbirdPlatformUi.current
    var refused by remember(platformUi) { mutableStateOf(!platformUi.hasExactAlarmPermission()) }
    var settingsUnavailable by remember { mutableStateOf(false) }
    PlatformLifecycleObserver(onResume = { refused = !platformUi.hasExactAlarmPermission() })
    val openAlarmSettings = rememberPlatformExactAlarmSettingsLauncher(
        onReturned = { refused = !platformUi.hasExactAlarmPermission() },
        onUnavailable = { settingsUnavailable = true },
    )
    if (!refused) return
    val body = stringResource(Res.string.reminder_exact_body)
    DialbirdInfoCard(
        title = stringResource(Res.string.reminder_exact_title),
        body = if (settingsUnavailable) "$body ${stringResource(Res.string.recordings_alarm_settings_fallback)}" else body,
        actionLabel = stringResource(Res.string.recordings_open_android_settings),
        onAction = { openAlarmSettings() },
    )
}
