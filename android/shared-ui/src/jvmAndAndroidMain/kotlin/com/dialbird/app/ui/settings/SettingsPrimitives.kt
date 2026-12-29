package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.dialbirdSwitchColors

internal val SettingsCardShape = RoundedCornerShape(16.dp)
internal val SettingsInsetShape = RoundedCornerShape(10.dp)
internal val SettingsSwitchRingShape = RoundedCornerShape(20.dp)

/**
 * Attaches the Settings Search [androidx.compose.foundation.relocation.BringIntoViewRequester]
 * and temporary search-arrival highlight ring for [target] (P1-11).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.settingTargetAnchor(target: SettingTarget): Modifier {
    val bringIntoView = LocalSettingBringIntoViewRequesters.current[target]
    val highlighted = LocalHighlightedSettingTarget.current == target
    return this
        .then(if (bringIntoView != null) Modifier.bringIntoViewRequester(bringIntoView) else Modifier)
        .then(
            if (highlighted) {
                val shape = if (target == SettingTarget.HiddenChannels) SettingsCardShape else SettingsInsetShape
                Modifier.border(2.dp, DialbirdGold, shape)
            } else {
                Modifier
            },
        )
}

@Composable
internal fun SettingsCard(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SettingsCardShape)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.7f), SettingsCardShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = DialbirdWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(subtitle, color = DialbirdTextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OptionChipGroup(
    title: String,
    subtitle: String? = null,
    isRadioGroup: Boolean = true,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .then(if (focusRequester == null) Modifier else Modifier.focusRequester(focusRequester).focusGroup())
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, color = DialbirdTextSubtle, fontSize = 12.sp)
        }
        FlowRow(
            modifier = if (isRadioGroup) Modifier.selectableGroup() else Modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            content()
        }
    }
}

@Composable
internal fun SourceErrorCalloutBox(
    text: String,
    borderAlpha: Float = 0.38f,
    maxLines: Int = 6,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DialbirdRose.copy(alpha = 0.10f))
            .border(1.dp, DialbirdRose.copy(alpha = borderAlpha), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            color = DialbirdRose,
            fontSize = 12.sp,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    handleTvConfirmKey: Boolean = false,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val okArmed = remember { BooleanArray(1) }
    val keyMod = if (handleTvConfirmKey) {
        Modifier.onPreviewKeyEvent { ev ->
            if (!enabled || !ev.isConfirmKeyPress()) return@onPreviewKeyEvent false
            when (ev.type) {
                KeyEventType.KeyDown -> {
                    if (ev.dialbirdRepeatCount == 0) okArmed[0] = true
                    true
                }
                KeyEventType.KeyUp -> {
                    val fire = okArmed[0] && !ev.dialbirdIsCanceled
                    okArmed[0] = false
                    if (fire) onCheckedChange(!checked)
                    true
                }
                else -> false
            }
        }
    } else {
        Modifier
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(SettingsInsetShape)
            .background(if (focused) DialbirdCardSurfaceFocused else DialbirdDrawerBlack)
            .border(
                width = if (focused) 2.dp else 0.75.dp,
                color = if (focused) ClubhouseFocus else DialbirdBorderSubtle.copy(alpha = 0.45f),
                shape = SettingsInsetShape,
            )
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) okArmed[0] = false
            }
            .then(keyMod)
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = indication,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = if (enabled) DialbirdWhite else DialbirdTextMuted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = DialbirdTextSubtle, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = dialbirdSwitchColors())
    }
}
