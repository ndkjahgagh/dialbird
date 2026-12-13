package com.dialbird.app.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalPlatformExtraOssComponents
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.rememberViewportHeightDp
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A licence whose full text ships in `assets/licenses/`. Names are proper names and stay untranslated. */
enum class OssLicense(val displayName: String, val assetPath: String) {
    APACHE_2("Apache License 2.0", "licenses/Apache-2.0.txt"),
    LGPL_2_1("GNU Lesser General Public License v2.1 or later", "licenses/LGPL-2.1.txt"),
    LGPL_3("GNU Lesser General Public License v3.0 or later", "licenses/LGPL-3.0.txt"),
    GPL_2_CPE("GPL-2.0-with-classpath-exception", "licenses/THIRD-PARTY-NOTICES.txt"),
    OFL_1_1("SIL Open Font License 1.1", "licenses/OFL-IBM-Plex-Sans.txt"),
    ISC("ISC License", "licenses/THIRD-PARTY-NOTICES.txt"),
    MIT("MIT License", "licenses/THIRD-PARTY-NOTICES.txt"),
    UNICODE_ICU("Unicode / ICU License", "licenses/THIRD-PARTY-NOTICES.txt"),
    BOUNCY_CASTLE("Bouncy Castle Licence (MIT-style)", "licenses/THIRD-PARTY-NOTICES.txt"),
    BSD_3("BSD 3-Clause License", "licenses/THIRD-PARTY-NOTICES.txt"),
    ZERO_BSD("Zero-Clause BSD (0BSD)", "licenses/THIRD-PARTY-NOTICES.txt"),
}

data class OssComponent(val name: String, val license: OssLicense)

/**
 * The open-source components bundled in Dialbird and their licences (checked against each
 * artifact's published POM). Keep in sync with app/build.gradle.kts and
 * THIRD-PARTY-NOTICES.txt.
 */
object OpenSourceLicenses {
    const val NOTICES_ASSET = "licenses/THIRD-PARTY-NOTICES.txt"
    const val LGPL_3_GPL_REF_ASSET = "licenses/LGPL-3.0-GPL-reference.txt"

    /** Cross-platform KMP dependencies shared across Android and Desktop builds. */
    val sharedComponents: List<OssComponent> = listOf(
        OssComponent("IBM Plex Sans", OssLicense.OFL_1_1),
        OssComponent("AndroidX Room", OssLicense.APACHE_2),
        OssComponent("OkHttp / Okio", OssLicense.APACHE_2),
        OssComponent("Ktor (Client / Network)", OssLicense.APACHE_2),
        OssComponent("Kotlin standard library", OssLicense.APACHE_2),
        OssComponent("kotlinx.coroutines", OssLicense.APACHE_2),
        OssComponent("kotlinx.serialization", OssLicense.APACHE_2),
        OssComponent("kotlinx.datetime", OssLicense.APACHE_2),
        OssComponent("kotlinx.atomicfu", OssLicense.APACHE_2),
        OssComponent("Coil", OssLicense.APACHE_2),
        OssComponent("ZXing core", OssLicense.APACHE_2),
        OssComponent("Gson", OssLicense.APACHE_2),
        OssComponent("SMBJ / ASN-One", OssLicense.APACHE_2),
        OssComponent("SLF4J (slf4j-api; slf4j-nop on Android, slf4j-jdk14 on desktop)", OssLicense.MIT),
        OssComponent("MBassador", OssLicense.MIT),
        OssComponent("Bouncy Castle (bcprov)", OssLicense.BOUNCY_CASTLE),
        OssComponent("XZ for Java", OssLicense.ZERO_BSD),
    )

    /** Dependencies bundled by the Android player. Both platforms include the complete license text set. */
    val androidComponents: List<OssComponent> = listOf(
        OssComponent("AndroidX (Core, AppCompat, Activity, Lifecycle, WorkManager, Biometric, MediaRouter, TV Provider, Window, Security Crypto, ProfileInstaller)", OssLicense.APACHE_2),
        OssComponent("Jetpack Compose (UI, Foundation, Material 3)", OssLicense.APACHE_2),
        OssComponent("AndroidX Media3 (ExoPlayer, HLS, DASH, Extractor, OkHttp, UI, Session, FFmpeg decoder JNI)", OssLicense.APACHE_2),
        OssComponent("Tink", OssLicense.APACHE_2),
        OssComponent("libmpv & libplacebo (LGPL build)", OssLicense.LGPL_2_1),
        OssComponent("FFmpeg 9.0.1 (LGPL-only shared libraries; LGPL-3.0 + GPL reference)", OssLicense.LGPL_3),
        OssComponent("ExoplayerHdrUtils & libdovi", OssLicense.MIT),
        OssComponent("libass-android (ass-media / ass-kt)", OssLicense.MIT),
        OssComponent("libass (ISC, bundled with libmpv / libass-android)", OssLicense.ISC),
        OssComponent("Protocol Buffers (lite)", OssLicense.BSD_3),
    )

    /** Default Android component inventory (shared + Android-specific). */
    val components: List<OssComponent> = sharedComponents + androidComponents

    /** Resolves the active platform's component list without mixing Android-only entries into Desktop notices. */
    fun activeComponents(extraComponents: List<OssComponent>): List<OssComponent> =
        if (extraComponents.isNotEmpty()) sharedComponents + extraComponents else components

    /** Components grouped by licence, in [OssLicense] declaration order. */
    fun byLicense(items: List<OssComponent> = components): List<Pair<OssLicense, List<OssComponent>>> =
        OssLicense.entries.mapNotNull { lic ->
            items.filter { it.license == lic }.takeIf { it.isNotEmpty() }?.let { lic to it }
        }

    /** Distinct licence text assets derived strictly from [items] (notices file last). */
    fun textAssetsFor(items: List<OssComponent>, includeLgpl3GplReference: Boolean = false): List<String> {
        val assets = items.map { it.license.assetPath }.toMutableList()
        if (includeLgpl3GplReference && items.any { it.license == OssLicense.LGPL_3 }) {
            assets += LGPL_3_GPL_REF_ASSET
        }
        assets += NOTICES_ASSET
        return assets.distinct().sortedBy { if (it == NOTICES_ASSET) 1 else 0 }
    }

    /** Distinct Android licence text assets in display order (notices file last). */
    fun textAssets(): List<String> =
        textAssetsFor(components, includeLgpl3GplReference = true)
}

private val LicensesInsetShape = RoundedCornerShape(10.dp)

/**
 * TV D-pad friendly scrolling: the body is a single focusable with a visible focus ring; DPAD
 * UP/DOWN scroll it in 160 px steps and only fall through to focus search at the ends, so the
 * header/close button and the pills stay reachable.
 */
private fun Modifier.tvScrollableBody(
    tv: Boolean,
    scrollState: ScrollState,
    scope: CoroutineScope,
    focused: Boolean,
    focusColor: Color,
    onFocused: (Boolean) -> Unit,
): Modifier =
    this
        .clip(LicensesInsetShape)
        .border(
            width = if (tv && focused) 2.dp else 0.dp,
            color = if (tv && focused) focusColor else Color.Transparent,
            shape = LicensesInsetShape,
        )
        .padding(if (tv) 6.dp else 0.dp)
        .then(
            if (tv) {
                Modifier
                    .onFocusChanged { onFocused(it.isFocused) }
                    .focusable()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            ev.isDpadDownKey() -> if (scrollState.value < scrollState.maxValue) {
                                scope.launch { scrollState.animateScrollTo((scrollState.value + 160).coerceAtMost(scrollState.maxValue)) }
                                true
                            } else false
                            ev.isDpadUpKey() -> if (scrollState.value > 0) {
                                scope.launch { scrollState.animateScrollTo((scrollState.value - 160).coerceAtLeast(0)) }
                                true
                            } else false
                            ev.isPageDownKey() -> {
                                scope.launch { scrollState.animateScrollTo((scrollState.value + 640).coerceAtMost(scrollState.maxValue)) }
                                true
                            }
                            ev.isPageUpKey() -> {
                                scope.launch { scrollState.animateScrollTo((scrollState.value - 640).coerceAtLeast(0)) }
                                true
                            }
                            else -> false
                        }
                    }
            } else Modifier
        )
        .verticalScroll(scrollState)

/** Settings -> Help -> Open-source licences. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenSourceLicensesDialog(onDismiss: () -> Unit) {
    var openAsset by remember { mutableStateOf<String?>(null) }
    val asset = openAsset
    if (asset != null) {
        LicenseTextDialog(assetPath = asset, onBack = { openAsset = null })
        return
    }
    val tv = LocalIsTvDevice.current
    val extraComponents = LocalPlatformExtraOssComponents.current
    val activeComponents = remember(extraComponents) { OpenSourceLicenses.activeComponents(extraComponents) }
    val groupedByLicense = remember(activeComponents) { OpenSourceLicenses.byLicense(activeComponents) }
    val assetPaths = remember(activeComponents) {
        OpenSourceLicenses.textAssetsFor(
            items = activeComponents,
            includeLgpl3GplReference = true,
        )
    }
    val scrollState = rememberScrollState()
    val scrollScope = rememberCoroutineScope()
    var bodyFocused by remember { mutableStateOf(false) }
    val focusRing = ClubhouseFocus
    val maxBodyHeight = (rememberViewportHeightDp() * 0.55f).dp
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_licenses_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        autoFocusCloseOnTv = true,
    ) {
        Text(stringResource(Res.string.settings_licenses_intro), color = DialbirdTextMuted, fontSize = 13.sp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .heightIn(max = maxBodyHeight)
                .tvScrollableBody(tv, scrollState, scrollScope, bodyFocused, focusRing) { bodyFocused = it },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((license, items) in groupedByLicense) {
                Text(
                    license.displayName,
                    color = DialbirdGold,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 6.dp).semantics { heading() },
                )
                for (c in items) {
                    Text("• ${c.name}", color = DialbirdWhite, fontSize = 13.sp, style = TextStyle(textDirection = TextDirection.Ltr))
                }
            }
        }
        Text(stringResource(Res.string.settings_licenses_view_text), color = DialbirdTextMuted, fontSize = 12.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (path in assetPaths) {
                DialbirdActionPill(licenseAssetTitle(path)) { openAsset = path }
            }
        }
    }
}

@Composable
private fun licenseAssetTitle(assetPath: String): String = when (assetPath) {
    OpenSourceLicenses.NOTICES_ASSET -> stringResource(Res.string.settings_licenses_notices)
    OpenSourceLicenses.LGPL_3_GPL_REF_ASSET -> stringResource(Res.string.settings_licenses_gpl_ref)
    else -> OssLicense.entries.firstOrNull { it.assetPath == assetPath }?.displayName
        ?: stringResource(Res.string.settings_licenses_title)
}

@Composable
private fun LicenseTextDialog(assetPath: String, onBack: () -> Unit) {
    val platformUi = LocalDialbirdPlatformUi.current
    val tv = LocalIsTvDevice.current
    val scrollState = rememberScrollState()
    val scrollScope = rememberCoroutineScope()
    var bodyFocused by remember { mutableStateOf(false) }
    val bodyFocus = remember { FocusRequester() }
    val focusRing = ClubhouseFocus
    val maxBodyHeight = (rememberViewportHeightDp() * 0.65f).dp
    val text by produceState<String?>(initialValue = null, assetPath, platformUi) {
        value = withContext(Dispatchers.IO) {
            runCatching { platformUi.readAssetText(assetPath) }.getOrDefault("")
        }
    }
    val title = licenseAssetTitle(assetPath)
    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onBack,
        maxWidth = 720.dp,
        initialFocusRequester = if (tv) bodyFocus else null,
    ) {
        val loaded = text
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .heightIn(max = maxBodyHeight)
                .focusRequester(bodyFocus)
                .tvScrollableBody(tv, scrollState, scrollScope, bodyFocused, focusRing) { bodyFocused = it },
        ) {
            when {
                loaded == null -> Text(stringResource(Res.string.settings_licenses_loading), color = DialbirdTextMuted)
                loaded.isEmpty() -> Text(stringResource(Res.string.settings_licenses_unavailable), color = DialbirdTextMuted)
                else -> Text(
                    loaded,
                    color = DialbirdWhite,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    style = TextStyle(textDirection = TextDirection.Ltr),
                )
            }
        }
        Text(stringResource(Res.string.settings_licenses_scroll_hint), color = DialbirdTextMuted, fontSize = 12.sp)
    }
}
