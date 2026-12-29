package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/** Available before a profile or any online service starts, even in an adult session. */
@Composable
fun FamilyPrivacy(onDismiss: () -> Unit) {
    PrivacyPolicyContent(allowContact = false, onDismiss = onDismiss)
}

@Composable
fun PrivacyPolicyDialog(state: MainUiState, onDismiss: () -> Unit) {
    PrivacyPolicyContent(allowContact = canContactSupport(state), onDismiss = onDismiss)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrivacyPolicyContent(allowContact: Boolean, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val tv = LocalIsTvDevice.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val policyAddress = stringResource(Res.string.privacy_policy_url)
    val contactAddress = "$policyAddress#contact"
    var browserUnavailable by remember { mutableStateOf(false) }
    var scrollFocused by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val qrMatrix by produceState<QrMatrix?>(initialValue = null, tv, policyAddress, allowContact) {
        value = if (allowContact && tv) {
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
                    focusableContainer = true,
                )
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(Res.string.settings_privacy_effective),
                color = DialbirdAccentText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (PlatformSystemInfo.sdkInt > 0) {
                PolicyParagraph(stringResource(Res.string.family_support_offline))
            }
            PolicyHeading(stringResource(Res.string.settings_privacy_h1))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b1))
            PolicyHeading(stringResource(Res.string.settings_privacy_h2))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b2))
            PolicyHeading(stringResource(Res.string.settings_privacy_h3))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b3))
            PolicyHeading(stringResource(Res.string.settings_privacy_h4))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b4))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b5))
            PolicyHeading(stringResource(Res.string.settings_privacy_h5))
            PolicyParagraph(stringResource(Res.string.settings_privacy_b6))
            if (PlatformSystemInfo.sdkInt > 0) {
                PolicyParagraph(stringResource(Res.string.family_support_data))
            }
            // Both URLs lead to the same contact form. Keep the entire policy readable offline.
            if (!allowContact) {
                PolicyParagraph(stringResource(Res.string.family_support_parent_help))
                return@Column
            }
            val displayAddress = LocaleFormatters.bidiWrap(contactAddress, isRtl)
            val resolvedQr = qrMatrix
            if (tv && resolvedQr != null) {
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    if (maxWidth >= 400.dp * LocalDensity.current.fontScale) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PolicyQrCode(resolvedQr, policyAddress)
                            PolicyQrDetails(displayAddress, Modifier.weight(1f))
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PolicyQrDetails(displayAddress)
                            PolicyQrCode(resolvedQr, policyAddress)
                        }
                    }
                }
            } else {
                Text(displayAddress, color = DialbirdAccentText)
            }
            if (!tv) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.settings_privacy_open_public)) {
                        browserUnavailable = runCatching { uriHandler.openUri(policyAddress) }.isFailure
                    }
                    DialbirdActionPill(stringResource(Res.string.settings_privacy_contact), selected = true) {
                        browserUnavailable = runCatching { uriHandler.openUri(contactAddress) }.isFailure
                    }
                }
                if (browserUnavailable) {
                    Text(
                        stringResource(Res.string.settings_privacy_browser_unavailable),
                        color = DialbirdRose,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

@Composable
private fun PolicyHeading(title: String) {
    Text(
        title,
        modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        color = DialbirdWhite,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
    )
}

@Composable
private fun PolicyParagraph(body: String) {
    Text(body, color = DialbirdTextMuted, fontSize = 15.sp, lineHeight = 23.sp)
}

@Composable
private fun PolicyQrDetails(address: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.settings_privacy_qr_hint), color = DialbirdWhite, fontWeight = FontWeight.SemiBold)
        Text(address, color = DialbirdAccentText, fontSize = 14.sp, lineHeight = 20.sp)
    }
}

@Composable
private fun PolicyQrCode(matrix: QrMatrix, address: String) {
    QrMatrixCanvas(
        matrix = matrix,
        contentDescription = address,
        modifier = Modifier.size(160.dp).background(Color.White, RoundedCornerShape(10.dp)).padding(6.dp),
    )
}
