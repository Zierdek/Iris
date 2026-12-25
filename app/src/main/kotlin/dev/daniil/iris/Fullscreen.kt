package dev.daniil.iris

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.daniil.iris.core.apertureLabel
import dev.daniil.iris.core.shutterLabel

/**
 * The phone as a monitor: the picture as high as the screen, and the controls on both sides of
 * it. The camera sends 4:3 and the phone is much wider, so usually nothing covers the picture.
 */
@Composable
fun Fullscreen(shoot: Shoot, state: ShootState, onInterval: () -> Unit, onExit: () -> Unit) {
    var showSettings by rememberSaveable { mutableStateOf(true) }
    SidewaysWithoutBars()

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Picture(shoot, state, byHeight = true)

        Column(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .displayCutoutPadding()
                .padding(8.dp)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TextButton(onClick = { showSettings = !showSettings }) {
                Text(if (showSettings) "Hide" else "Settings")
            }
            if (showSettings) {
                state.settings.forEach { setting ->
                    SettingChip(setting, open = state.open == setting.name) { shoot.openSetting(setting.name) }
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.CenterEnd).displayCutoutPadding().padding(8.dp).fillMaxHeight(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TextButton(onClick = onExit) { Text("Exit") }
            MagnifyButton(shoot, state)
            ShutterButton(shoot, state)
            IntervalButton(shoot, state, onInterval)
            // One button that goes round, because there is no room for three next to each other.
            TextButton(
                onClick = { shoot.setMode(state.modes[(state.modes.indexOf(state.mode) + 1) % state.modes.size]) },
                enabled = !state.isWorking && !state.busy,
            ) { Text(state.mode.label) }
        }

        val info = state.info
        val reading = listOfNotNull(
            "REC".takeIf { state.recording }, info?.shutterLabel, info?.apertureLabel,
            state.interval?.let { series -> "${series.progress.taken}" + series.plan.count?.let { "/$it" }.orEmpty() },
        )
        if (reading.isNotEmpty()) {
            Text(
                reading.joinToString("   "),
                modifier = Modifier.align(Alignment.TopCenter).background(Shade).padding(horizontal = 10.dp, vertical = 4.dp),
                color = if (state.recording) Color(0xFFFF6B6B) else Color.White,
            )
        }

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 180.dp, vertical = 8.dp).background(Shade),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Only messages here. The longer hints are for the upright screen.
            state.message?.let {
                Text(it, modifier = Modifier.padding(8.dp), color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
            if (showSettings) OpenSetting(shoot, state)
        }
    }
}

private val Shade = Color(0x99000000)

/** Turns the screen on its side and hides Android's bars, for as long as this is shown. */
@Composable
private fun SidewaysWithoutBars() {
    val activity = LocalContext.current as Activity
    DisposableEffect(activity) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        // SENSOR: either side may be up, whichever way you hold the phone.
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
