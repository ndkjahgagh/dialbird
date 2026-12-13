package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgramDetailDialog(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    reminders: List<ReminderEntity>,
    onRecord: () -> Unit,
    onWatchLive: () -> Unit,
    onPlayCatchup: () -> Unit,
    onToggleReminder: (ReminderEntity?) -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
    showAsInspector: Boolean = false,
    allowCatchup: Boolean = true,
    isSyntheticCatchupEligible: Boolean = false,
    isFollowedProgramme: Boolean = false,
    canRecord: Boolean = true,
    onPlaySyntheticCatchup: () -> Unit = {},
    onToggleFollowProgramme: () -> Unit = {},
    onSaveCatchup: (() -> Unit)? = null,
    canFollowProgramme: Boolean = true,
    canManageReminders: Boolean = true,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    val isLive = nowSec in program.startEpochSec until program.endEpochSec
    val primaryFocus = remember { FocusRequester() }
    val isPast = program.endEpochSec <= nowSec
    val isFuture = program.startEpochSec > nowSec
    val canArchive = allowCatchup && StreamUrlResolver.isCatchupAvailable(channel, program, nowSec)
    val canSyntheticArchive = allowCatchup && !canArchive && isSyntheticCatchupEligible
    val existingReminder = reminders.firstOrNull {
        it.channelId == channel.channelId && it.triggerEpochSec == program.startEpochSec
    }
    // UI-P0-13: Guarantee initial TV focus across ALL program states (Live, Catch-Up, Future, Past),
    // including restricted profiles where Reminder scheduling is hidden.
    val focusOnWatchLive = isLive
    val focusOnCatchup = !isLive && canArchive
    val focusOnSyntheticCatchup = !isLive && !canArchive && canSyntheticArchive
    val focusOnReminder = !isLive && !canArchive && !canSyntheticArchive && isFuture && canManageReminders
    val focusOnTuneFallback = !focusOnWatchLive && !focusOnCatchup && !focusOnSyntheticCatchup && !focusOnReminder

    val timeRange = LocaleFormatters.bidiWrap(
        "${formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(program.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
        isRtl,
    )

    AdaptiveDialogScaffold(
        title = program.title.ifBlank { channel.title },
        onDismissRequest = onDismiss,
        maxWidth = if (showAsInspector) 360.dp else 520.dp,
        initialFocusRequester = primaryFocus,
        alignEnd = showAsInspector,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChannelBadgeOrLogo(channel, size = 36.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        channel.title,
                        color = DialbirdAccentText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = timeRange,
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
            if (isPast && allowCatchup && channel.hasCatchup && !canArchive && !canSyntheticArchive) {
                Text(stringResource(Res.string.guide_outside_catchup_window), color = DialbirdTextMuted)
            }
            if (program.description.isNotBlank()) {
                Text(program.description, color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = if (isTallScript) 22.sp else 19.sp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isLive) {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_watch_live_title),
                        focusRequester = if (focusOnWatchLive) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        onClick = onWatchLive,
                    )
                } else {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_tune_channel),
                        focusRequester = if (focusOnTuneFallback) primaryFocus else null,
                        selected = !isPast && !canArchive && (!isFuture || !canManageReminders),
                        accentTint = DialbirdLiveGreen,
                        onClick = onWatchLive,
                    )
                }
                if (canArchive) {
                    DialbirdActionPill(
                        label = stringResource(if (isLive) Res.string.guide_start_over_catchup else Res.string.guide_play_catchup_replay),
                        focusRequester = if (focusOnCatchup) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onPlayCatchup,
                    )
                    if (isPast && onSaveCatchup != null) {
                        DialbirdActionPill(label = stringResource(Res.string.vod_download), onClick = onSaveCatchup)
                    }
                } else if (canSyntheticArchive) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_synthetic_catchup),
                        focusRequester = if (focusOnSyntheticCatchup) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onPlaySyntheticCatchup,
                    )
                }
                if (isFuture && canManageReminders) {
                    DialbirdActionPill(
                        label = stringResource(if (existingReminder != null) Res.string.guide_cancel_reminder else Res.string.guide_set_reminder),
                        focusRequester = if (focusOnReminder) primaryFocus else null,
                        selected = existingReminder != null || focusOnReminder,
                        accentTint = DialbirdGold,
                        onClick = { onToggleReminder(existingReminder) },
                    )
                }
                if (!isPast && canRecord) {
                    DialbirdActionPill(
                        stringResource(if (isFuture) Res.string.guide_schedule_recording else Res.string.guide_record_program),
                        onClick = onRecord,
                    )
                }
                if (program.title.isNotBlank() && canFollowProgramme) {
                    DialbirdActionPill(
                        label = stringResource(if (isFollowedProgramme) Res.string.guide_following_programme else Res.string.guide_follow_programme),
                        selected = isFollowedProgramme,
                        accentTint = DialbirdAccentText,
                        onClick = onToggleFollowProgramme,
                    )
                }
                DialbirdActionPill(stringResource(Res.string.guide_channel_options), onClick = onOpenChannelOptions)
            }
        }
    }
}
