package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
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
import com.dialbird.app.ui.PlatformDialogWindowEffect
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
    val shortViewport = rememberViewportHeightDp() < 480
    val sasCode = remember(lanSetup.certificateFingerprint) {
        LanTvCloneClient.formatVisualVerificationCode(lanSetup.certificateFingerprint)
    }

    // P1-19: AdaptiveDialogScaffold provides window-focus-aware frame-retry TV focus and pinned footer.
    AdaptiveDialogScaffold(
        title = stringResource(if (lanSetup.isCloneShareMode) Res.string.tv_clone_share_title else Res.string.source_lan_title),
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
                    onClick = onDismiss,
                )
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        // Recessed PIN + SAS verification card for instant 10-foot TV legibility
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

        val setupQrDesc = stringResource(Res.string.a11y_setup_qr)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            val shortWide = shortViewport && maxWidth >= 460.dp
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
                if (!lanSetup.isCloneShareMode && lanSetup.url.isNotBlank()) {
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
                    qrImage()
                    verification()
                }
            }
        }
    }
}
