package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import kotlinx.coroutines.launch
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.rememberViewportHeightDp
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun LanSetupModal(
    lanSetup: LanSetupUiState,
    onDismiss: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val doneFocus = remember { FocusRequester() }
    val bodyFocus = remember { FocusRequester() }
    val bodyScroll = rememberScrollState()
    val scrollable = bodyScroll.canScrollForward || bodyScroll.canScrollBackward
    val scrollScope = rememberCoroutineScope()
    val lineStep = with(LocalDensity.current) { 80.dp.toPx() }
    val shortViewport = rememberViewportHeightDp() < 480
    val sasCode = remember(lanSetup.certificateFingerprint) {
        LanTvCloneClient.formatVisualVerificationCode(lanSetup.certificateFingerprint)
    }

    // P1-19: AdaptiveDialogScaffold provides window-focus-aware frame-retry TV focus and pinned footer.
    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(when {
            lanSetup.isCompanionMode -> Res.string.phone_remote_start
            lanSetup.isCloneShareMode -> Res.string.tv_clone_share_title
            else -> Res.string.source_lan_title
        }),
        onDismissRequest = onDismiss,
        maxWidth = if (shortViewport) 720.dp else 540.dp,
        initialFocusRequester = doneFocus,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.source_lan_done_stop),
                    selected = true,
                    focusRequester = doneFocus,
                    modifier = Modifier.onPreviewKeyEvent { event ->
                        event.type == KeyEventType.KeyDown && event.isDpadUpKey() &&
                            scrollable && bodyFocus.requestFocus()
                    },
                    onClick = onDismiss,
                )
            }
        },
    ) {
        // A Dialog can be shorter than the host composition. Reserve enough room to read
        // the complete fingerprint by scrolling the PIN as well on short windows.
        val pinScrolls = rememberViewportHeightDp() < 360 * LocalDensity.current.fontScale
        val pinCard: @Composable () -> Unit = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SourceInsetShape)
                    .background(DialbirdObsidian)
                    .border(1.dp, DialbirdAccentText.copy(alpha = 0.55f), SourceInsetShape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(Res.string.source_lan_pin, LocaleFormatters.bidiWrap(lanSetup.pin, isRtl)),
                    color = DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (lanSetup.isCloneShareMode && sasCode.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.tv_clone_sas_code_label, LocaleFormatters.bidiWrap(sasCode, isRtl)),
                        color = DialbirdLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        if (!pinScrolls) pinCard()

        val setupQrDesc = stringResource(Res.string.a11y_setup_qr)
        var bodyFocused by remember { mutableStateOf(false) }
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .focusRequester(bodyFocus)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val forward = event.isDpadDownKey() || event.isPageDownKey()
                    if (!forward && !event.isDpadUpKey() && !event.isPageUpKey()) return@onPreviewKeyEvent false
                    if (forward && !bodyScroll.canScrollForward) return@onPreviewKeyEvent doneFocus.requestFocus()
                    if (!forward && !bodyScroll.canScrollBackward) return@onPreviewKeyEvent false
                    val page = event.isPageDownKey() || event.isPageUpKey()
                    val pageStep = bodyScroll.viewportSize * 0.9f
                    val step = if (page) pageStep else minOf(lineStep, pageStep)
                    scrollScope.launch { bodyScroll.scrollBy(if (forward) step else -step) }
                    true
                }
                .onFocusChanged { bodyFocused = it.isFocused }
                .focusable(enabled = scrollable)
                .border(2.dp, if (bodyFocused) DialbirdAccentText else Color.Transparent, SourceInsetShape)
                .padding(6.dp)
                .verticalScroll(bodyScroll),
        ) {
            val shortWide = shortViewport && !pinScrolls && maxWidth >= 460.dp
            val qrImage: @Composable () -> Unit = {
                lanSetup.qrMatrix?.let { matrix ->
                    Box(
                        modifier = Modifier
                            .clip(SourceQrFrameShape)
                            .background(Color.White)
                            .border(1.dp, DialbirdCardDivider, SourceQrFrameShape)
                            .padding(10.dp),
                    ) {
                        QrMatrixCanvas(
                            matrix = matrix,
                            contentDescription = setupQrDesc,
                            modifier = Modifier.size(if (shortWide) 144.dp else 192.dp),
                        )
                    }
                }
            }
            val verification: @Composable () -> Unit = {
                Text(
                    LocaleFormatters.bidiWrap(lanSetup.url, isRtl),
                    color = DialbirdAccentText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (!lanSetup.isCompanionMode && !lanSetup.isCloneShareMode && lanSetup.url.isNotBlank()) {
                    Text(
                        stringResource(Res.string.source_lan_editor_hint, LocaleFormatters.bidiWrap("${lanSetup.url}/editor", isRtl)),
                        color = DialbirdLiveGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Text(
                    stringResource(
                        when {
                            lanSetup.isCompanionMode -> Res.string.phone_remote_how
                            lanSetup.isCloneShareMode && lanSetup.cloneIncludesCredentials -> Res.string.tv_clone_share_instructions_creds
                            lanSetup.isCloneShareMode -> Res.string.tv_clone_share_instructions_sanitized
                            else -> Res.string.source_lan_instructions
                        },
                    ),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
                Text(
                    LocaleFormatters.bidiWrap(lanSetup.certificateFingerprint, isRtl),
                    color = DialbirdWhite,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            if (shortWide) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    qrImage()
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        verification()
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pinScrolls) pinCard()
                    if (lanSetup.qrMatrix != null) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            qrImage()
                        }
                    }
                    verification()
                }
            }
        }
    }
}
