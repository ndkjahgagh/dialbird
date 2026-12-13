package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.vm.PlexController.SubtitleOffer
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlexFindSubtitles(
    store: DialbirdStore, item: PlexMediaItem, partId: Long?, revision: Int,
    onAdded: (PlexMediaItem, Long) -> Unit,
) = key(item.ratingKey, partId, revision) {
    var open by remember { mutableStateOf(false) }
    val title = stringResource(Res.string.plex_sub_find)
    DialbirdActionPill(label = title, onClick = { open = true })
    if (open) {
        PlexSubtitleDialog(store, item, partId, title, onAdded, onDismiss = { open = false })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlexSubtitleDialog(
    store: DialbirdStore,
    item: PlexMediaItem,
    partId: Long?,
    title: String,
    onAdded: (PlexMediaItem, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var language by remember { mutableStateOf(runCatching { Locale.getDefault().getISO3Language() }.getOrDefault("eng")) }
    var forced by remember { mutableStateOf(false) }
    var sdh by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<StringResource?>(null) }
    var offers by remember(language, forced, sdh) { mutableStateOf(emptyList<SubtitleOffer>()) }
    var pick by remember(offers) { mutableStateOf<SubtitleOffer?>(null) }
    val forcedLabel = stringResource(Res.string.plex_track_forced)
    fun describe(option: SubtitleOffer) = with(option.match) {
        listOf(provider, this.title, this.language, codec, if (this.forced) forcedLabel else "",
            if (hearingImpaired) "SDH" else "").filter { it.isNotBlank() }.joinToString(" · ")
    }
    AdaptiveDialogScaffold(title = title, onDismissRequest = onDismiss,
        maxWidth = 550.dp, initialFocusRequester = focus) {
        if (busy) {
            Text(stringResource(Res.string.common_loading), color = DialbirdWhite)
        } else {
            val chosen = pick
            if (chosen == null) {
                ClubhouseTextField(value = language, onValueChange = { value ->
                    language = value.lowercase().filter { it in 'a'..'z' }.take(3)
                }, label = { Text(stringResource(Res.string.common_language) + " (eng, spa, fra…)") },
                    singleLine = true, forceLtr = true, modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(label = forcedLabel, selected = forced, onClick = { forced = !forced })
                    DialbirdActionPill(label = "SDH", selected = sdh, onClick = { sdh = !sdh })
                    DialbirdActionPill(label = stringResource(Res.string.common_search),
                        focusRequester = focus, enabled = language.length in 2..3, onClick = {
                            if (!busy) {
                                busy = true
                                message = null
                                scope.launch {
                                    val result = runSuspendCatching {
                                        store.plexController.findSubtitles(item, language, forced, sdh)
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
                        })
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 216.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(offers) { index, offer ->
                        DialbirdActionPill(label = "${index + 1} · " + describe(offer), onClick = { pick = offer })
                    }
                }
            } else {
                Text(stringResource(Res.string.plex_sub_confirm), color = DialbirdWhite)
                Text(describe(chosen), color = DialbirdWhite)
                DialbirdActionPill(label = stringResource(Res.string.common_confirm), onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            val result = runSuspendCatching { store.plexController.addSubtitle(item, partId, chosen) }
                            busy = false
                            result.onSuccess { (media, id) ->
                                onDismiss()
                                onAdded(media, id)
                            }.onFailure {
                                offers = emptyList()
                                message = Res.string.plex_sub_unavailable
                            }
                        }
                    }
                })
            }
            message?.let { Text(stringResource(it), color = DialbirdWhite) }
        }
        DialbirdActionPill(label = stringResource(Res.string.common_cancel),
            onClick = { if (pick != null && !busy) pick = null else onDismiss() })
    }
}
