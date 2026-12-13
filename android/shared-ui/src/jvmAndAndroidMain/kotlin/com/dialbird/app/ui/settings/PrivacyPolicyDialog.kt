package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@Composable
fun PrivacyPolicyDialog(onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val tv = LocalIsTvDevice.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val policyAddress = stringResource(Res.string.privacy_policy_url)
    val contactAddress = "$policyAddress#contact"
    var browserUnavailable by remember { mutableStateOf(false) }
    var scrollFocused by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val qrMatrix by produceState<QrMatrix?>(initialValue = null, tv, policyAddress) {
        value = if (tv) {
            withContext(Dispatchers.Default) {
                LanOnboardingServer.generateQrMatrix(policyAddress, 220)
            }
        } else {
            null
        }
    }
    // UI-P2-09 & P1-25: Shared dp-scaled TV/keyboard scrollable body with single Close button in header.
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_privacy_title),
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        autoFocusCloseOnTv = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .dialbirdKeyScrollable(
                    scrollableState = scrollState,
                    focused = scrollFocused,
                    onFocused = { scrollFocused = it },
                    focusableContainer = tv,
                )
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(Res.string.settings_privacy_effective), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h1), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b1), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h2), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b2), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h3), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b3), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h4), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b4), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_b5), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h5), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b6), color = DialbirdTextMuted)
            Text(LocaleFormatters.bidiWrap(contactAddress, isRtl), color = DialbirdAccentText)
            val resolvedQr = qrMatrix
            if (tv && resolvedQr != null) {
                Text(stringResource(Res.string.settings_privacy_qr_hint), color = DialbirdTextMuted, fontSize = 12.sp)
                QrMatrixCanvas(
                    matrix = resolvedQr,
                    contentDescription = policyAddress,
                    modifier = Modifier.size(160.dp).background(Color.White).padding(6.dp),
                )
            } else if (!tv) {
                DialbirdActionPill(stringResource(Res.string.settings_privacy_open_public)) {
                    browserUnavailable = runCatching { uriHandler.openUri(policyAddress) }.isFailure
                }
                DialbirdActionPill(stringResource(Res.string.settings_privacy_contact)) {
                    browserUnavailable = runCatching { uriHandler.openUri(contactAddress) }.isFailure
                }
                if (browserUnavailable) {
                    Text(stringResource(Res.string.settings_privacy_browser_unavailable), color = DialbirdTextMuted)
                }
            }
        }
    }
}
