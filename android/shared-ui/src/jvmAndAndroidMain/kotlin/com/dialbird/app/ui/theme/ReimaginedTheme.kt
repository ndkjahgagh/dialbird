package com.dialbird.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import com.dialbird.app.data.config.PreferencesStore

enum class DisplayPanel { LED, OLED }

@Immutable
data class ReimaginedColors(
    val canvas: Color,
    val card: Color,
    val text: Color,
    val secondary: Color,
    val action: Color,
    val focus: Color,
    val brand: Color,
    val onAction: Color = Color(0xFF171104),
)

private val oledNight = ReimaginedColors(
    Color.Black, Color(0xFF14171D), Color(0xFFF2F3F5), Color(0xFFABB1BA),
    Color(0xFFFFB82F), Color(0xFFFFBD3E), Color(0xFFF8AA18),
)
private val ledNight = ReimaginedColors(
    Color(0xFF10151D), Color(0xFF1B222D), Color(0xFFF6F8FB), Color(0xFFAEB7C4),
    Color(0xFFFFBA2D), Color(0xFFFFBE3A), Color(0xFFFFB313),
)
private val ledDay = ReimaginedColors(
    Color(0xFFF4F6F8), Color.White, Color(0xFF121823), Color(0xFF4F5A69),
    Color(0xFFFFBB30), Color(0xFF975100), Color(0xFFB96800),
)
private val oledDay = ReimaginedColors(
    Color(0xFFE7E8E8), Color(0xFFF0F1F2), Color(0xFF12171C), Color(0xFF4F5A69),
    Color(0xFFFFB631), Color(0xFF975100), Color(0xFFA85D00),
)
private val charcoal = oledNight.copy(canvas = Color(0xFF0B0E0D))

internal fun displayColors(dark: Boolean, panel: DisplayPanel, lowSmear: Boolean): ReimaginedColors =
    when {
        dark && lowSmear -> charcoal
        dark && panel == DisplayPanel.OLED -> oledNight
        dark -> ledNight
        panel == DisplayPanel.OLED -> oledDay
        else -> ledDay
    }

/** These device choices deliberately stay out of the profile and sync payload. */
@Stable
class AppearancePreferences internal constructor(
    private val prefs: PreferencesStore,
    preview: Boolean,
) {
    private companion object {
        const val ENABLED = "device_ui_reimagined"
        const val PANEL = "device_ui_display_panel"
    }

    var enabled by mutableStateOf(prefs.getBoolean(ENABLED, preview))
        private set
    var panel by mutableStateOf(DisplayPanel.entries.firstOrNull { it.name == prefs.getString(PANEL) })
        private set

    fun chooseLayout(reimagined: Boolean) {
        if (enabled != reimagined && prefs.edit { putBoolean(ENABLED, reimagined) }) enabled = reimagined
    }

    fun choosePanel(value: DisplayPanel?) {
        if (panel != value && prefs.edit { putString(PANEL, value?.name.orEmpty()) }) panel = value
    }

    fun panelFor(dark: Boolean): DisplayPanel =
        panel ?: if (dark) DisplayPanel.OLED else DisplayPanel.LED
}

@Composable
fun rememberAppearance(prefs: PreferencesStore, preview: Boolean): AppearancePreferences =
    remember(prefs, preview) { AppearancePreferences(prefs, preview) }

val LocalReimagined = compositionLocalOf { false }
val LocalReimaginedColors = compositionLocalOf { oledNight }
internal val LocalAppearance = compositionLocalOf<AppearancePreferences?> { null }
val LocalTopNavigation = compositionLocalOf<FocusRequester?> { null }

internal fun DialbirdPalette.reimagined(colors: ReimaginedColors): DialbirdPalette {
    val raised = if (isDark) Color(0xFF262D38) else Color(0xFFDDE3E9)
    val border = if (isDark) Color(0xFF343C47) else Color(0xFFC8CED6)
    return copy(
        canvas = colors.canvas,
        drawer = colors.canvas,
        card = colors.card,
        cardFocused = raised,
        pillIdle = if (isDark) Color(0xFF202630) else Color(0xFFE0E5EB),
        pillTextIdle = colors.text,
        textPrimary = colors.text,
        textMuted = colors.secondary,
        textSubtle = colors.secondary,
        accent = colors.action,
        accentText = if (isDark) colors.action else colors.focus,
        onAccent = colors.onAction,
        borderSubtle = border,
        cardDivider = border,
        fieldOutline = if (isDark) Color(0xFF747F90) else Color(0xFF707986),
        focusRing = colors.focus,
        overlayCard = Color(0xED10151D),
        overlayCardFocused = Color(0xFF323947),
        overlayPillIdle = Color(0xEB202630),
        overlayText = oledNight.text,
        overlayTextMuted = oledNight.secondary,
        overlayBorder = Color(0xFF697281),
    )
}
