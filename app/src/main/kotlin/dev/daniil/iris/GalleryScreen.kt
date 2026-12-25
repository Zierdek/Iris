package dev.daniil.iris

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.daniil.iris.core.CameraPhoto

@Composable
fun GalleryScreen(gallery: Gallery, onClose: () -> Unit) {
    val state by gallery.state.collectAsStateWithLifecycle()

    LaunchedEffect(gallery) { gallery.open() }
    BackHandler { if (state.selected.isNotEmpty() && state.transfer == null) gallery.clearSelection() else onClose() }
    val askToNotify = rememberNotificationPermission()

    state.saveNew?.let { SaveNewDialog(it, gallery, beforeSaving = askToNotify) }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.statusBarsPadding().fillMaxWidth().padding(PaddingValues(start = 20.dp, end = 8.dp)),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (state.selected.isEmpty()) state.total?.let { "$it on the card" } ?: "Photos"
                    else "${state.selected.size} selected",
                    style = MaterialTheme.typography.titleLarge,
                )
                Row {
                    if (state.total != null && state.transfer == null && !state.writingLocations) {
                        TextButton(onClick = gallery::lookForNew) { Text("Save new") }
                    }
                    TextButton(onClick = onClose) { Text("Close") }
                }
            }
        },
        bottomBar = { SaveBar(state, gallery, beforeSaving = askToNotify) },
    ) { insets ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(110.dp),
            modifier = Modifier.padding(insets).fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
                // The last cell came into view: fetch the next page.
                if (index == state.photos.size - 1) LaunchedEffect(state.photos.size) { gallery.loadMore() }
                PhotoCell(photo, gallery, selected = photo.id in state.selected, saved = photo.isSaved(state.saved))
            }
        }
    }
}

private fun CameraPhoto.isSaved(saved: Set<String>) =
    listOfNotNull(jpegUrl, rawUrl, videoUrl).any { fileName(it) in saved }

@Composable
private fun PhotoCell(photo: CameraPhoto, gallery: Gallery, selected: Boolean, saved: Boolean) {
    // produceState runs while the cell is visible and is cancelled when you scroll past it,
    // so a fast scroll does not leave a queue of thumbnails nobody wants any more.
    val image by produceState<ImageBitmap?>(null, photo.id) {
        value = photo.thumbnailUrl?.let { gallery.thumbnail(it) }
    }
    val frame = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier = Modifier
            .aspectRatio(4f / 3f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { gallery.toggle(photo) },
    ) {
        image?.let {
            Image(it, contentDescription = photo.id, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        if (selected) Box(Modifier.fillMaxSize().border(4.dp, frame))
        val kind = when {
            photo.isVideo -> "▶ Video"
            photo.rawUrl != null -> "RAW"
            else -> null
        }
        val label = listOfNotNull(kind, "saved".takeIf { saved }).joinToString(" · ")
        if (label.isNotEmpty()) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.7f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun SaveBar(state: GalleryState, gallery: Gallery, beforeSaving: () -> Unit) {
    val transfer = state.transfer
    if (transfer == null && state.selected.isEmpty() && state.message == null && !state.loading) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.loading) Text("Loading the list")
        state.message?.let { Text(it) }
        if (transfer != null) {
            Text("${transfer.fileName}, ${transfer.number} of ${transfer.count}")
            LinearProgressIndicator(
                progress = { transfer.fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            val left = transfer.secondsLeft?.let { ", ${duration(it)} left" }.orEmpty()
            Text("%.0f of %.0f MB".format(transfer.done / 1e6, transfer.total / 1e6) + left)
            Text("You can close Iris or switch the screen off.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = gallery::cancelSaving, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        } else if (state.selected.isNotEmpty()) {
            SaveButtons(
                state.selectedPhotos,
                onSave = { versions ->
                    beforeSaving()
                    gallery.saveSelected(versions)
                },
            )
        }
    }
}

/** Offers only what the selection has: JPEG and RAW are versions of a photo, a video is just a video. */
@Composable
private fun SaveButtons(selection: List<CameraPhoto>, onSave: (Set<Version>) -> Unit) {
    val videos = selection.count { it.isVideo }
    val locked = selection.count { it.isVideo && it.videoUrl == null }
    val hasPhotos = videos < selection.size
    val choices = when {
        !hasPhotos -> listOf((if (videos == 1) "Save video" else "Save $videos videos") to emptySet())
        selection.any { it.rawUrl != null } -> listOf(
            "JPEG" to setOf(Version.JPEG),
            "RAW" to setOf(Version.RAW),
            "Both" to setOf(Version.JPEG, Version.RAW),
        )
        else -> listOf("Save JPEG" to setOf(Version.JPEG))
    }
    if (hasPhotos && videos > 0) Text("The selected videos are saved along with the photos.")
    if (locked > 0) Text("The camera does not offer $locked of the videos for download. Copy those from the card.")
    if (!hasPhotos && locked == videos) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { (label, versions) ->
            Button(onClick = { onSave(versions) }, modifier = Modifier.weight(1f)) { Text(label) }
        }
    }
}

@Composable
private fun SaveNewDialog(step: SaveNew, gallery: Gallery, beforeSaving: () -> Unit) {
    AlertDialog(
        onDismissRequest = gallery::closeSaveNew,
        title = {
            Text(
                when (step) {
                    is SaveNew.Ask -> if (step.firstTime) "First time with this camera" else "Nothing new"
                    is SaveNew.Looking -> "Looking through the card"
                    is SaveNew.Ready -> "${step.photos.size} new"
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (step) {
                    is SaveNew.Ask -> AskHowFarBack(step, gallery)
                    is SaveNew.Looking -> {
                        Text("${step.found} of ${step.total}")
                        LinearProgressIndicator(
                            progress = { if (step.total > 0) step.found.toFloat() / step.total else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is SaveNew.Ready -> {
                        if (step.videos > 0) Text("Including ${step.videos} videos, which can take a while.")
                        fun save(versions: Set<Version>) {
                            beforeSaving()
                            gallery.saveNew(versions)
                        }
                        if (step.stills == 0) {
                            Wide("Save") { save(emptySet()) }
                        } else {
                            val both = setOf(Version.JPEG, Version.RAW)
                            for ((label, versions) in listOf("JPEG" to setOf(Version.JPEG), "RAW" to setOf(Version.RAW), "Both" to both)) {
                                Wide("$label, about ${duration(step.seconds(versions))}") { save(versions) }
                            }
                        }
                        TextButton(onClick = gallery::markAllAsSeen, modifier = Modifier.fillMaxWidth()) {
                            Text("Skip these from now on")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = gallery::closeSaveNew) { Text("Cancel") } },
    )
}

@Composable
private fun AskHowFarBack(step: SaveNew.Ask, gallery: Gallery) {
    Text(
        if (step.firstTime) "Iris cannot tell yet which shots are new. How far back should it go? Next time it knows."
        else "You have saved everything since last time. Go further back?",
    )
    for (count in listOf(10, 50, 200).filter { it < step.total }) Wide("The last $count") { gallery.lookBack(count) }
    Wide("The whole card, ${step.total} shots") { gallery.lookBack(null) }
    if (step.firstTime) {
        TextButton(onClick = gallery::markAllAsSeen, modifier = Modifier.fillMaxWidth()) {
            Text("Nothing, start from now")
        }
    }
}

@Composable
private fun Wide(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

/**
 * Asks once whether Iris may show notifications. Saving works without them, but then you cannot
 * see how far it is with the screen off.
 */
@Composable
fun rememberNotificationPermission(): () -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

fun duration(seconds: Int) = if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"

/** For screens you look at without touching them. */
@Composable
fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}
