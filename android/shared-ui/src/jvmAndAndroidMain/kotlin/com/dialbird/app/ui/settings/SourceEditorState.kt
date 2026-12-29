package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.clubhouseFieldColors
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.datetime.toKotlinTimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.time.ZoneId
import java.util.Locale

/** Jellyfin live TV is not here: it is added with its own switch, and its channels come from the signed-in server. */
internal val SOURCE_EDITOR_TYPES = listOf(
    SourceType.DISPATCHARR,
    SourceType.XTREAM,
    SourceType.M3U_PLAYLIST,
    SourceType.STALKER,
    SourceType.HDHOMERUN,
)

/** Catch-up offset applies to provider types with catch-up archives (not OTA tuners or Dispatcharr). */
internal fun sourceHasCatchupOffset(type: SourceType): Boolean =
    type != SourceType.HDHOMERUN && type != SourceType.DISPATCHARR && type != SourceType.JELLYFIN_LIVE

internal val SOURCE_PRIORITY_OPTIONS = listOf(0, 10, 20, 30)
internal val SourceDialogShape = RoundedCornerShape(16.dp)
internal val SourceInsetShape = RoundedCornerShape(10.dp)
internal val SourceQrFrameShape = RoundedCornerShape(12.dp)

data class SourceEditorTarget(
    val existing: PlaylistSourceEntity?,
    val presetType: SourceType,
)

internal fun defaultSourceNameRes(type: SourceType): StringResource = when (type) {
    SourceType.STALKER -> Res.string.source_default_name_stalker
    SourceType.XTREAM -> Res.string.source_default_name_xtream
    SourceType.M3U_PLAYLIST -> Res.string.source_default_name_m3u
    SourceType.HDHOMERUN -> Res.string.source_default_name_hdhomerun
    SourceType.DISPATCHARR -> Res.string.source_type_dispatcharr
    SourceType.JELLYFIN_LIVE -> Res.string.source_type_jellyfin_live
}

@Composable
fun editorFieldColors() = clubhouseFieldColors()

@Composable
internal fun SourceFormSection(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SourceInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SourceInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UserAgentPresetRow(
    currentUserAgent: String,
    includeDefaultOption: Boolean,
    firstChipFocusRequester: FocusRequester? = null,
    chipFocusModifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelectUserAgent: (String) -> Unit,
) {
    val trimmed = currentUserAgent.trim()
    val matchedId = UserAgentPresets.matchingPreset(trimmed)?.id
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (includeDefaultOption) {
            DialbirdActionPill(
                label = stringResource(Res.string.source_ua_preset_default),
                selected = trimmed.isEmpty(),
                selectable = true,
                enabled = enabled,
                accentTint = DialbirdGold,
                focusRequester = firstChipFocusRequester,
                modifier = chipFocusModifier,
            ) { onSelectUserAgent("") }
        }
        UserAgentPresets.PRESETS.forEachIndexed { idx, preset ->
            val requester = if (!includeDefaultOption && idx == 0) firstChipFocusRequester else null
            DialbirdActionPill(
                label = preset.label,
                selected = matchedId == preset.id,
                selectable = true,
                enabled = enabled,
                accentTint = DialbirdGold,
                focusRequester = requester,
                modifier = chipFocusModifier,
            ) { onSelectUserAgent(preset.userAgent) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    rejection: SourceFieldRejection? = null,
    colors: androidx.compose.material3.TextFieldColors = editorFieldColors(),
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    forceLtr: Boolean = false,
) {
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(rejection) {
        if (rejection != null) {
            withFrameNanos { }
            reveal.bringIntoView()
        }
    }
    ClubhouseTextField(
        value = value,
        onValueChange = { next ->
            if (next != value) rejection?.onEdited?.invoke()
            onValueChange(next)
        },
        modifier = modifier.bringIntoViewRequester(reveal),
        enabled = enabled,
        singleLine = singleLine,
        label = label,
        placeholder = placeholder,
        supportingText = if (rejection == null) supportingText else {
            {
                Text(
                    rejection.message, color = DialbirdRose, fontSize = 12.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        },
        isError = isError || rejection != null,
        errorMessage = rejection?.message,
        colors = colors,
        keyboardOptions = keyboardOptions,
        visualTransformation = visualTransformation,
        forceLtr = forceLtr,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.followEditorFocus(width: Dp, height: Dp): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, width, height) {
        if (focused) {
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    return this.bringIntoViewRequester(requester).onFocusChanged { focused = it.hasFocus }
}

// Android TV's pivot can scroll a visible field and its caret to competing positions.
// Use the default minimum displacement for the editor, including the IME and error reveal.
@OptIn(ExperimentalFoundationApi::class)
private object SourceFormScrollSpec : BringIntoViewSpec

// Keep the same field composition during rotation so the focused editor and IME survive.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceFormLayout(sideActions: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(
        modifier = modifier,
        content = { CompositionLocalProvider(LocalBringIntoViewSpec provides SourceFormScrollSpec, content = content) },
    ) { children, bounds ->
        val width = bounds.maxWidth
        val height = bounds.maxHeight
        val gap = 8.dp.roundToPx()
        val actionWidth = if (sideActions) (width / 3).coerceAtLeast(1) else width
        val minBodyHeight = if (sideActions) 0 else minOf(96.dp.roundToPx(), height / 2)
        val maxActionHeight = if (sideActions) {
            height.coerceAtLeast(1)
        } else {
            (height - minBodyHeight - gap).coerceAtLeast(minOf(height, 56.dp.roundToPx())).coerceAtLeast(1)
        }
        val actions = children[1].measure(Constraints(minWidth = actionWidth, maxWidth = actionWidth, maxHeight = maxActionHeight))
        val bodyWidth = if (sideActions) (width - actions.width - gap).coerceAtLeast(0) else width
        val bodyHeight = if (sideActions) height else (height - actions.height - gap).coerceAtLeast(0)
        val fields = children[0].measure(Constraints.fixed(bodyWidth, bodyHeight))
        layout(width, height) {
            fields.placeRelative(0, 0)
            if (sideActions) actions.placeRelative(width - actions.width, (height - actions.height) / 2)
            else actions.placeRelative(0, height - actions.height)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceExpirySection(
    existing: PlaylistSourceEntity?,
    sourceType: SourceType,
    manualExpiryDate: String,
    enabled: Boolean,
    onManualExpiryDateChange: (String) -> Unit,
    onOpenDatePicker: () -> Unit,
    activeZoneId: ZoneId,
    activeLocale: Locale,
    isTvEditor: Boolean,
    viewportWidth: Dp,
    viewportHeight: Dp,
) {
    val palette = LocalDialbirdColors.current
    val activeKotlinZone = remember(activeZoneId) { activeZoneId.toKotlinTimeZone() }
    val todayLocal = remember(activeKotlinZone) {
        kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis())
            .toLocalDateTime(activeKotlinZone).date
    }
    SourceFormSection {
        Text(stringResource(Res.string.source_expiry_section_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        val providerExpirySec = existing?.accountExpiryEpochSec?.takeIf { it > 0L && sourceType == SourceType.XTREAM }
        if (providerExpirySec != null) {
            val providerFormatted = remember(providerExpirySec, activeZoneId, activeLocale) {
                LocaleFormatters.formatFullDate(
                    epochMillis = providerExpirySec * 1000L,
                    zoneId = activeZoneId,
                    locale = activeLocale,
                )
            }
            Text(
                text = stringResource(
                    if (manualExpiryDate.isBlank()) Res.string.source_expiry_provider_auto_note
                    else Res.string.source_expiry_provider_override_note,
                    providerFormatted,
                ),
                color = DialbirdTextSubtle,
                fontSize = 12.sp,
            )
        }
        val trimmedExpiryPreview = manualExpiryDate.trim()
        val parsedExpiryPreview = remember(trimmedExpiryPreview, activeKotlinZone) {
            if (trimmedExpiryPreview.isEmpty()) null
            else SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(trimmedExpiryPreview, activeKotlinZone)
        }
        val expiryInvalid = trimmedExpiryPreview.isNotEmpty() && parsedExpiryPreview == null
        SourceTextField(
            value = manualExpiryDate,
            onValueChange = onManualExpiryDateChange,
            enabled = enabled,
            label = { Text(stringResource(Res.string.source_expiry_date_label)) },
            placeholder = { Text(stringResource(Res.string.source_expiry_date_placeholder), color = DialbirdTextSubtle, fontSize = 13.sp) },
            isError = expiryInvalid,
            supportingText = {
                when {
                    trimmedExpiryPreview.isEmpty() -> {
                        Text(stringResource(Res.string.source_expiry_date_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                    }
                    parsedExpiryPreview != null -> {
                        // Read live minute ticker only when an active expiry date preview is rendered (P2-01).
                        val minuteClockSec = LocalMinuteClockEpoch.current / 1000L
                        val previewStatus = SourceExpiryPolicy.classify(parsedExpiryPreview, nowEpochSec = minuteClockSec)
                        val formattedPreview = LocaleFormatters.formatFullDate(
                            epochMillis = parsedExpiryPreview * 1000L,
                            zoneId = activeZoneId,
                            locale = activeLocale,
                        )
                        val previewColor = when (previewStatus) {
                            SourceExpiryStatus.EXPIRED -> DialbirdRose
                            SourceExpiryStatus.EXPIRING_SOON -> palette.warning
                            else -> DialbirdLiveGreen
                        }
                        val previewRes = when (previewStatus) {
                            SourceExpiryStatus.EXPIRED -> Res.string.source_expiry_expired
                            SourceExpiryStatus.EXPIRING_SOON -> Res.string.source_expiry_expires_soon
                            else -> Res.string.source_expiry_expires
                        }
                        Text(stringResource(previewRes, formattedPreview), color = previewColor, fontSize = 12.sp)
                    }
                    else -> {
                        Text(stringResource(Res.string.source_err_expiry_date), color = DialbirdRose, fontSize = 12.sp)
                    }
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            singleLine = true,
            forceLtr = true,
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        )
        val preset30d = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, days = 30) }
        val preset90d = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, days = 90) }
        val preset6m = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, months = 6) }
        val preset1y = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, months = 12) }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!isTvEditor) {
                DialbirdActionPill(
                    stringResource(Res.string.source_expiry_pick_date),
                    enabled = enabled,
                    onClick = onOpenDatePicker,
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_30d),
                selected = trimmedExpiryPreview == preset30d,
                enabled = enabled,
            ) { onManualExpiryDateChange(preset30d) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_90d),
                selected = trimmedExpiryPreview == preset90d,
                enabled = enabled,
            ) { onManualExpiryDateChange(preset90d) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_6m),
                selected = trimmedExpiryPreview == preset6m,
                enabled = enabled,
            ) { onManualExpiryDateChange(preset6m) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_1y),
                selected = trimmedExpiryPreview == preset1y,
                enabled = enabled,
            ) { onManualExpiryDateChange(preset1y) }
            if (manualExpiryDate.isNotBlank()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    accentTint = DialbirdRose,
                    enabled = enabled,
                ) { onManualExpiryDateChange("") }
            }
        }
    }
}
