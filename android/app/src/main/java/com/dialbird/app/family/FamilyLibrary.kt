package com.dialbird.app.family

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dialbird.app.R
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.FamilyMark
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.LocalDialbirdColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun FamilyLibrary(onPlayDemo: () -> Unit, onAdultAction: () -> Unit, onPrivacy: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var clips by remember { mutableStateOf(emptyList<FamilyClip>()) }
    // One preview per approved local snapshot (at most FAMILY_LIMIT). Keep the cache
    // across a player round-trip and release it when clips change or this page leaves.
    val covers = remember(clips) { mutableMapOf<FamilyClip, ImageBitmap>() }
    var selected by remember { mutableStateOf<FamilyClip?>(null) }
    var returnSlot by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    LaunchedEffect(context) { clips = FamilyMedia.list(context) }
    val active = selected
    if (active != null) {
        FamilyPlayer(active) { selected = null }
        return
    }

    val selectedSlot = returnSlot.takeIf { slot -> clips.any { it.slot == slot } } ?: 0
    val focus = initialLibraryFocus(selectedSlot)
    LibraryPage(R.string.family_lib_title, scroll) {
        Text(stringResource(R.string.family_lib_intro), color = LocalDialbirdColors.current.textMuted)
        VideoTile(null, covers, if (selectedSlot == 0) focus else null, onPlayDemo)
        for (clip in clips) key(clip.file) {
            VideoTile(clip, covers, if (selectedSlot == clip.slot) focus else null) {
                returnSlot = clip.slot
                selected = clip
            }
        }
        if (clips.isEmpty()) {
            Text(stringResource(R.string.family_lib_empty), color = LocalDialbirdColors.current.textMuted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DialbirdActionPill(stringResource(R.string.family_lib_privacy), modifier = Modifier.weight(1f), onClick = onPrivacy)
            DialbirdActionPill(stringResource(R.string.family_lib_parent), modifier = Modifier.weight(1f), onClick = onAdultAction)
        }
    }
}

// This composable is mounted only after the host has verified the adult action.
@Composable
fun ManageFamilyLibrary(canManage: () -> Boolean = { true }, onDone: () -> Unit) {
    BackHandler { onDone() }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val focus = initialLibraryFocus()
    var clips by remember { mutableStateOf(emptyList<FamilyClip>()) }
    // One preview per approved local snapshot (at most FAMILY_LIMIT). Keep the cache
    // across a player round-trip and release it when clips change or this page leaves.
    val covers = remember(clips) { mutableMapOf<FamilyClip, ImageBitmap>() }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableIntStateOf(0) }

    suspend fun change(success: Int, action: suspend () -> List<FamilyClip>) {
        busy = true
        notice = 0
        try {
            clips = action()
            notice = success
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            notice = R.string.family_lib_failed
        } finally {
            busy = false
        }
    }
    LaunchedEffect(context) { change(0) { FamilyMedia.list(context) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && canManage()) {
            scope.launch { change(R.string.family_lib_added) { FamilyMedia.add(context, uri) } }
        }
    }
    val palette = LocalDialbirdColors.current
    LibraryPage(R.string.family_lib_manage, rememberScrollState()) {
        Text(stringResource(R.string.family_lib_instructions), color = palette.textMuted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DialbirdActionPill(
                stringResource(R.string.family_lib_add), selected = true, modifier = Modifier.weight(1f),
                enabled = !busy && clips.size < FAMILY_LIMIT,
            ) {
                try {
                    picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "video/mp4"
                        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } catch (_: Exception) {
                    notice = R.string.family_lib_no_picker
                }
            }
            DialbirdActionPill(
                stringResource(R.string.family_lib_done), focusRequester = focus, modifier = Modifier.weight(1f),
                onClick = onDone,
            )
        }
        val status = when {
            busy -> R.string.family_lib_busy
            notice != 0 -> notice
            else -> 0
        }
        if (status != 0) {
            Text(
                stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (status == R.string.family_lib_failed || status == R.string.family_lib_no_picker) palette.error else palette.accentText,
            )
        }
        for (clip in clips) key(clip.file) {
            Row(
                Modifier.fillMaxWidth().background(palette.card, RoundedCornerShape(16.dp)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Cover(clip, covers)
                Text(stringResource(R.string.family_lib_number, clip.slot), Modifier.weight(1f), color = palette.textPrimary)
                DialbirdActionPill(
                    stringResource(R.string.family_lib_remove),
                    contentDescription = stringResource(R.string.family_lib_remove_number, clip.slot),
                    enabled = !busy,
                ) {
                    scope.launch {
                        change(R.string.family_lib_removed) { FamilyMedia.remove(context, clip) }
                        focus.requestFamilyFocus()
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryPage(title: Int, scroll: androidx.compose.foundation.ScrollState, content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalDialbirdColors.current
    Box(
        Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(scroll).padding(vertical = 24.dp, horizontal = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FamilyMark(Modifier.size(38.dp))
                Text(
                    stringResource(title), modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.textPrimary, fontWeight = FontWeight.Bold,
                )
            }
            content()
        }
    }
}

@Composable
private fun VideoTile(
    clip: FamilyClip?,
    covers: MutableMap<FamilyClip, ImageBitmap>,
    focus: FocusRequester?,
    onClick: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    DialbirdDoubleRingCard(
        modifier = Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) { role = Role.Button }
            .then(if (focus != null) Modifier.focusRequester(focus) else Modifier),
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cover(clip, covers)
            Column(Modifier.weight(1f)) {
                Text(
                    if (clip == null) stringResource(R.string.family_lib_sample) else stringResource(R.string.family_lib_number, clip.slot),
                    fontWeight = FontWeight.Bold, color = palette.textPrimary, style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    familyTime(clip?.seconds ?: 15), color = palette.textMuted, style = MaterialTheme.typography.bodyMedium,
                )
            }
            DialbirdPlayGlyph(palette.accentText, 20.dp)
        }
    }
}

@Composable
private fun Cover(clip: FamilyClip?, covers: MutableMap<FamilyClip, ImageBitmap>) {
    val colors = LocalDialbirdColors.current
    var image by remember(clip) { mutableStateOf(clip?.let(covers::get)) }
    LaunchedEffect(clip) {
        if (clip != null && image == null) {
            FamilyMedia.thumbnail(clip)?.asImageBitmap()?.let { frame ->
                covers[clip] = frame
                image = frame
            }
        }
    }
    Box(
        Modifier.width(82.dp).aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp)).background(colors.canvas),
        contentAlignment = Alignment.Center,
    ) {
        val frame = image
        if (frame == null) {
            FamilyMark(Modifier.size(30.dp))
        } else {
            Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun initialLibraryFocus(target: Any = Unit): FocusRequester {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus, target) {
        focus.requestFamilyFocus()
    }
    return focus
}

internal fun familyTime(seconds: Int): String {
    val minutes = seconds / 60
    val hours = minutes / 60
    val prefix = if (hours > 0) "$hours:" + (minutes % 60).toString().padStart(2, '0') else "$minutes"
    return prefix + ":" + (seconds % 60).toString().padStart(2, '0')
}
