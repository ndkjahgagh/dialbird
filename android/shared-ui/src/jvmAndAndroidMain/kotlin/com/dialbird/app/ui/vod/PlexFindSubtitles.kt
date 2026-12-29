package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.PlexController.SubtitleOffer
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

internal data class PlexSubtitleOption<T>(
    val payload: T,
    val stableKey: String,
    val provider: String,
    val title: String,
    val language: String,
    val codec: String,
    val forced: Boolean,
    val hearingImpaired: Boolean,
)

internal fun defaultSubtitleLanguageCode(locale: Locale): String =
    runCatching { locale.getISO3Language() }
        .getOrDefault("")
        .lowercase(Locale.ROOT)
        .filter { it in 'a'..'z' }
        .take(3)
        .ifEmpty { "eng" }

internal fun <T> assignStableSubtitleKeys(
    items: List<T>,
    domainKeyOf: (T) -> String,
): List<Pair<String, T>> {
    val seenCounts = HashMap<String, Int>(items.size)
    return items.map { item ->
        val base = domainKeyOf(item)
        val count = (seenCounts[base] ?: 0) + 1
        seenCounts[base] = count
        val stableKey = if (count == 1) base else "$base#$count"
        stableKey to item
    }
}

private fun toSubtitleOptions(offers: List<SubtitleOffer>): List<PlexSubtitleOption<SubtitleOffer>> =
    assignStableSubtitleKeys(offers) { offer ->
        val m = offer.match
        listOf(
            m.ratingKey,
            m.provider,
            m.language,
            m.codec,
            m.forced.toString(),
            m.hearingImpaired.toString(),
            m.title,
        ).joinToString("|") { "${it.length}:$it" }
    }.map { (stableKey, offer) ->
        val m = offer.match
        PlexSubtitleOption(
            payload = offer,
            stableKey = stableKey,
            provider = m.provider,
            title = m.title,
            language = m.language,
            codec = m.codec,
            forced = m.forced,
            hearingImpaired = m.hearingImpaired,
        )
    }

@Composable
internal fun PlexFindSubtitles(
    store: DialbirdStore,
    item: PlexMediaItem,
    partId: Long?,
    revision: Int,
    onAdded: (PlexMediaItem, Long) -> Unit,
) = key(item.ratingKey, partId, revision) {
    var open by remember { mutableStateOf(false) }
    val triggerFocus = remember { FocusRequester() }
    val title = stringResource(Res.string.plex_sub_find)
    RestoreFocusOnOverlayDismiss(
        overlayOpen = open,
        restoreTarget = triggerFocus,
        enabled = LocalIsTvDevice.current,
    )
    DialbirdActionPill(label = title, focusRequester = triggerFocus, onClick = { open = true })
    if (open) {
        PlexSubtitleDialogCore(
            title = title,
            onSearch = { language, forced, sdh ->
                toSubtitleOptions(store.plexController.findSubtitles(item, language, forced, sdh))
            },
            onAttach = { offer ->
                store.plexController.addSubtitle(item, partId, offer)
            },
            onAdded = onAdded,
            onDismiss = { open = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> PlexSubtitleDialogCore(
    title: String,
    onSearch: suspend (language: String, forced: Boolean, sdh: Boolean) -> List<PlexSubtitleOption<T>>,
    onAttach: suspend (T) -> Pair<PlexMediaItem, Long>,
    onAdded: (PlexMediaItem, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    var language by remember(activeLocale.toLanguageTag()) {
        mutableStateOf(defaultSubtitleLanguageCode(activeLocale))
    }
    var forced by remember { mutableStateOf(false) }
    var sdh by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<StringResource?>(null) }
    var offers by remember(language, forced, sdh) { mutableStateOf(emptyList<PlexSubtitleOption<T>>()) }
    var pick by remember(offers) { mutableStateOf<PlexSubtitleOption<T>?>(null) }
    var restoreSearchFocus by remember { mutableStateOf(false) }
    val forcedLabel = stringResource(Res.string.plex_track_forced)

    LaunchedEffect(pick, busy) {
        if (busy) return@LaunchedEffect
        if (pick != null) {
            restoreSearchFocus = true
            withFrameNanos { }
            runCatching { confirmFocus.requestFocus() }
        } else if (restoreSearchFocus) {
            restoreSearchFocus = false
            withFrameNanos { }
            runCatching { focus.requestFocus() }
        }
    }

    fun describe(option: PlexSubtitleOption<T>) = listOf(
        option.provider,
        option.title,
        option.language,
        option.codec,
        if (option.forced) forcedLabel else "",
        if (option.hearingImpaired) "SDH" else "",
    ).filter { it.isNotBlank() }.joinToString(" · ")

    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onDismiss,
        dismissEnabled = !busy,
        maxWidth = 550.dp,
        initialFocusRequester = focus,
        footer = {
            DialbirdActionPill(
                label = stringResource(Res.string.common_cancel),
                enabled = !busy,
                onClick = {
                    if (busy) return@DialbirdActionPill
                    if (pick != null) pick = null else onDismiss()
                },
            )
        },
    ) {
        val chosen = pick
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (busy) {
                item(key = "loading", contentType = "loading") {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(Res.string.common_loading), color = DialbirdWhite)
                }
            } else if (chosen == null) {
                item(key = "search", contentType = "search") {
                    ClubhouseTextField(
                        value = language,
                        onValueChange = { value ->
                            language = value.lowercase(Locale.ROOT).filter { it in 'a'..'z' }.take(3)
                        },
                        label = { Text(stringResource(Res.string.common_language)) },
                        placeholder = { Text("eng, spa, fra", color = DialbirdTextMuted) },
                        singleLine = true,
                        forceLtr = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(label = forcedLabel, selected = forced, selectable = true, role = Role.Checkbox, onClick = { forced = !forced })
                        DialbirdActionPill(label = "SDH", selected = sdh, selectable = true, role = Role.Checkbox, onClick = { sdh = !sdh })
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_search),
                            focusRequester = focus,
                            enabled = language.length in 2..3,
                            onClick = {
                                if (!busy) {
                                    restoreSearchFocus = true
                                    busy = true
                                    message = null
                                    scope.launch {
                                        val result = runSuspendCatching {
                                            onSearch(language, forced, sdh)
                                        }
                                        offers = result.getOrNull().orEmpty()
                                        message = when {
                                            result.isFailure -> Res.string.plex_sub_unavailable
                                            offers.isEmpty() -> Res.string.player_no_subtitles
                                            else -> null
                                        }
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
                message?.let { status ->
                    item(key = "status", contentType = "status") {
                        Text(
                            stringResource(status), color = DialbirdWhite,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                itemsIndexed(offers, key = { _, offer -> "offer_${offer.stableKey}" }, contentType = { _, _ -> "offer" }) { index, offer ->
                    DialbirdActionPill(
                        label = "${index + 1} · " + describe(offer),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pick = offer },
                    )
                }
            } else {
                item(key = "confirm", contentType = "confirm") {
                    Text(stringResource(Res.string.plex_sub_confirm), color = DialbirdWhite)
                    Text(describe(chosen), color = DialbirdWhite)
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_confirm),
                        focusRequester = confirmFocus,
                        onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch {
                                    val result = runSuspendCatching { onAttach(chosen.payload) }
                                    busy = false
                                    result.onSuccess { (media, id) ->
                                        onDismiss()
                                        onAdded(media, id)
                                    }.onFailure {
                                        // Preserve search offers so the user can retry or pick another match.
                                        pick = null
                                        message = Res.string.plex_sub_unavailable
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}
