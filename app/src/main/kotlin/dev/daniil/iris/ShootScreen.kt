package dev.daniil.iris

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.daniil.iris.core.CameraMenu
import dev.daniil.iris.core.Choice
import dev.daniil.iris.core.IntervalPlan
import dev.daniil.iris.core.Setting
import dev.daniil.iris.core.apertureLabel
import dev.daniil.iris.core.shutterLabel

/** Live view, upright or fullscreen. Both show the same [Shoot], so turning changes nothing. */
@Composable
fun ShootScreen(shoot: Shoot, onClose: () -> Unit) {
    val state by shoot.state.collectAsStateWithLifecycle()
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var planning by rememberSaveable { mutableStateOf(false) }
    val askToNotify = rememberNotificationPermission()

    // Start and stop follow what you can see: no picture is sent while the screen is off.
    LifecycleStartEffect(shoot) {
        shoot.start()
        onStopOrDispose { shoot.pause() }
    }
    BackHandler { if (fullscreen) fullscreen = false else onClose() }
    // During an interval series the screen may go dark, it only costs battery.
    KeepScreenOn(state.interval == null)

    if (fullscreen) {
        Fullscreen(shoot, state, onInterval = { planning = true }, onExit = { fullscreen = false })
    } else {
        Upright(
            shoot, state,
            onInterval = { planning = true },
            onFullscreen = { fullscreen = true },
            onClose = onClose,
        )
    }
    if (planning) {
        IntervalDialog(
            exposureSeconds = state.exposureSeconds,
            onStart = {
                planning = false
                askToNotify()
                shoot.startInterval(it)
            },
            onDismiss = { planning = false },
        )
    }
}

@Composable
private fun Upright(
    shoot: Shoot, state: ShootState, onInterval: () -> Unit, onFullscreen: () -> Unit, onClose: () -> Unit,
) {
    Scaffold { insets ->
        Column(
            modifier = Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(exposure(state), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onClose) { Text("Close") }
            }
            Picture(shoot, state, byHeight = false)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                MagnifyButton(shoot, state)
                IntervalButton(shoot, state, onInterval)
                TextButton(onClick = onFullscreen) { Text("Fullscreen") }
            }
            // Fixed height, so the shutter button never jumps from under your thumb.
            Text(
                state.message ?: hint(state),
                modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.settings, key = { it.name }) { setting ->
                    SettingChip(setting, open = state.open == setting.name) { shoot.openSetting(setting.name) }
                }
            }
            Box(Modifier.fillMaxWidth().height(56.dp)) { OpenSetting(shoot, state) }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                state.modes.forEach { mode ->
                    TextButton(onClick = { shoot.setMode(mode) }, enabled = !state.isWorking && !state.busy) {
                        Text(mode.label, color = highlight(mode == state.mode))
                    }
                }
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { ShutterButton(shoot, state) }
        }
    }
}

/** What the light meter would tell you: shutter speed, aperture and focal length. */
private fun exposure(state: ShootState): String {
    val info = state.info
    return listOfNotNull(info?.shutterLabel, info?.apertureLabel, info?.focalLengthMm?.let { "$it mm" })
        .joinToString("   ")
}

fun hint(state: ShootState): String {
    val interval = state.interval
    return when {
        interval != null -> {
            val of = interval.plan.count?.let { " of $it" }.orEmpty()
            val skipped = interval.progress.skipped.let { if (it > 0) ", $it skipped" else "" }
            "${interval.progress.taken}$of photos$skipped, one every ${interval.plan.everySeconds} s. " +
                "You can switch the screen off."
        }
        state.settings.isEmpty() -> ""
        state.magnifier == Magnifier.PHONE && state.manualFocus ->
            "Enlarged by the phone, because the camera's own magnifier did not answer. It adds no detail."
        state.magnifier == Magnifier.PHONE ->
            "Enlarged by the phone. With manual focus the camera can magnify itself, which is sharper."
        state.magnifier == Magnifier.CAMERA -> "Magnified by the camera. Turn the focus ring, tap to go back."
        state.mode == ShootMode.VIDEO && state.creativeVideo -> when {
            state.settings.none { it.name == CameraMenu.SHUTTER } ->
                "Shutter speed is automatic. For full control, set Exposure Mode to M in the camera's menu."
            state.recording -> "Recording with your settings."
            else -> "Creative Video: the exposure is yours."
        }
        state.mode == ShootMode.VIDEO && state.recording -> "Recording. The camera controls the exposure."
        state.mode == ShootMode.VIDEO && ShootMode.MANUAL_4K in state.modes ->
            "The camera sets the exposure here. For your own aperture and shutter speed, use Manual 4K."
        state.mode == ShootMode.VIDEO ->
            "The camera sets the exposure here. If its mode dial has a film camera with an M, turn it there."
        state.mode == ShootMode.MANUAL_4K ->
            if (state.recording) "Recording 4K with your settings."
            else "4K at 30 fps with your own exposure. Set the camera to M to control everything."
        state.burst -> "Burst: hold the shutter button."
        state.manualFocus -> "Focus on the lens. Tap the picture to magnify that spot."
        state.canAutofocus -> "Tap the picture to focus there."
        else -> ""
    }
}

/** Fills the space it gets: the full width when upright, the full height when [byHeight]. */
@Composable
fun Picture(shoot: Shoot, state: ShootState, byHeight: Boolean) {
    // Collected here and not in ShootScreen, so 29 frames a second redraw only the picture.
    val picture by shoot.picture.collectAsStateWithLifecycle()
    val boxes by shoot.boxes.collectAsStateWithLifecycle()
    val image = picture
    val ratio = if (image == null) 4f / 3f else image.width.toFloat() / image.height
    val frame = if (byHeight) Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = true)
    else Modifier.fillMaxWidth().aspectRatio(ratio)
    if (image == null) {
        Box(frame.background(MaterialTheme.colorScheme.surfaceVariant))
        return
    }
    Image(
        image,
        contentDescription = "Live view",
        modifier = frame
            .clipToBounds()
            .graphicsLayer {
                if (state.magnifier == Magnifier.PHONE) {
                    scaleX = PHONE_ZOOM
                    scaleY = PHONE_ZOOM
                    // The touched spot stays where it is and everything else moves away from it.
                    transformOrigin = TransformOrigin(state.zoomX, state.zoomY)
                }
            }
            .drawWithContent {
                drawContent()
                if (state.magnifier != Magnifier.CAMERA) {
                    state.focusingAt?.let { (x, y) ->
                        val side = size.width * 0.12f
                        drawRect(
                            Color(0xFFF2B84B),
                            topLeft = Offset(x * size.width - side / 2, y * size.height - side / 2),
                            size = Size(side, side),
                            style = Stroke(1.dp.toPx()),
                        )
                    }
                    for (box in boxes.filter { it.isFocusArea }) {
                        drawRect(
                            Color(0xFF000000 or box.color.toLong()),
                            topLeft = Offset(box.left * size.width, box.top * size.height),
                            size = Size((box.right - box.left) * size.width, (box.bottom - box.top) * size.height),
                            style = Stroke(2.dp.toPx()),
                        )
                    }
                }
            }
            // After graphicsLayer, so a touch on the enlarged picture still means the right spot.
            .pointerInput(shoot) {
                detectTapGestures(onTap = { tap -> shoot.touch(tap.x / size.width, tap.y / size.height) })
            },
    )
}

private const val PHONE_ZOOM = 3f

@Composable
fun MagnifyButton(shoot: Shoot, state: ShootState) {
    val on = state.magnifier != Magnifier.OFF
    TextButton(onClick = shoot::toggleMagnifier, enabled = !state.busy) { Text("Magnify", color = highlight(on)) }
}

@Composable
fun IntervalButton(shoot: Shoot, state: ShootState, onPlan: () -> Unit) {
    if (state.interval != null) {
        TextButton(onClick = shoot::stopInterval) { Text("Stop series", color = highlight(true)) }
    } else {
        TextButton(onClick = onPlan, enabled = state.mode == ShootMode.PHOTO && !state.recording) { Text("Interval") }
    }
}

@Composable
fun highlight(on: Boolean): Color =
    if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

@Composable
fun SettingChip(setting: Setting, open: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f))
            .border(1.dp, if (open) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(setting.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(setting.current ?: "–", style = MaterialTheme.typography.titleMedium)
    }
}

/** The choices of the setting you opened. */
@Composable
fun OpenSetting(shoot: Shoot, state: ShootState) {
    val setting = state.settings.firstOrNull { it.name == state.open } ?: return
    val selected = setting.choices.indexOfFirst { it.label == setting.current }
    val list = rememberLazyListState()
    // Bring the current value into view, with a few neighbours to its left.
    LaunchedEffect(setting.name) { if (selected > 0) list.scrollToItem(maxOf(selected - 2, 0)) }
    LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items(setting.choices, key = ::keyOf) { choice ->
            TextButton(onClick = { shoot.choose(choice) }) {
                Text(choice.label, color = highlight(choice.label == setting.current))
            }
        }
    }
}

private fun keyOf(choice: Choice) = "${choice.type}/${choice.value}/${choice.value2}"

@Composable
fun ShutterButton(shoot: Shoot, state: ShootState) {
    val recording = state.recording
    val photo = state.mode == ShootMode.PHOTO && !recording
    val hold = photo && state.burst
    // Not in the middle of a series, the camera has enough to do.
    val enabled = state.interval == null && (hold || !state.busy)
    val color = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        photo -> Color.White
        else -> Color(0xFFE5484D)
    }
    val label = if (photo) "Take a photo" else if (recording) "Stop recording" else "Record"
    val press = if (hold && enabled) {
        Modifier.pointerInput(shoot) {
            detectTapGestures(
                onPress = {
                    shoot.holdShutter()
                    try {
                        awaitRelease()
                    } finally {
                        shoot.releaseShutter()
                    }
                },
            )
        }
    } else {
        Modifier.clickable(enabled = enabled, onClickLabel = label, onClick = shoot::pressShutter)
    }
    // Round means start, a smaller square means stop, as on every video camera.
    val shape = if (recording) RectangleShape else CircleShape
    Box(
        modifier = Modifier
            .size(76.dp)
            .border(4.dp, color, CircleShape)
            .then(press)
            .padding(if (recording) 24.dp else 9.dp)
            .background(color, shape),
    )
}

@Composable
private fun IntervalDialog(exposureSeconds: Double?, onStart: (IntervalPlan) -> Unit, onDismiss: () -> Unit) {
    var every by rememberSaveable { mutableStateOf("10") }
    var count by rememberSaveable { mutableStateOf("") }
    val seconds = every.toIntOrNull()?.takeIf { it in 1..3600 }
    val photos = count.toIntOrNull()?.takeIf { it > 0 }
    val valid = seconds != null && (count.isBlank() || photos != null)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Interval timer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = every,
                    onValueChange = { every = it.filter(Char::isDigit) },
                    label = { Text("Seconds from one photo to the next") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = count,
                    onValueChange = { count = it.filter(Char::isDigit) },
                    label = { Text("How many (empty: until you stop)") },
                    singleLine = true,
                )
                if (seconds != null && photos != null) {
                    val film = "%.1f".format(photos / 25.0)
                    Text("Takes ${duration(seconds * (photos - 1))} and gives $film s of film at 25 fps.")
                }
                // The camera needs about a second to store a photo.
                if (seconds != null && exposureSeconds != null && seconds < exposureSeconds + 1) {
                    Text(
                        "Your shutter is open for about ${"%.0f".format(exposureSeconds)} s, so photos will be skipped. " +
                            "Take at least ${kotlin.math.ceil(exposureSeconds + 1).toInt()} s.",
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    "Focus first and then switch to manual focus. Otherwise the camera focuses again for every photo.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onStart(IntervalPlan(seconds!!, photos)) }, enabled = valid) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
