package dev.daniil.iris

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class Sure { WRITE, CLEAR }

@Composable
fun GpsScreen(gps: GpsLog, gallery: Gallery?, shoot: Shoot?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val track by gps.state.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf<Sure?>(null) }
    val askToNotify = rememberNotificationPermission()
    val askForLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { given ->
        // Android lets you give only a rough position, which is off by a kilometre or more.
        if (given[Manifest.permission.ACCESS_FINE_LOCATION] == true) gps.start()
        else message = "Iris needs the precise location for this."
    }

    fun startOrStop() {
        message = null
        when {
            track.recording -> gps.stop()
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED -> {
                askToNotify()
                gps.start()
            }
            else -> askForLocation.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }

    BackHandler(onBack = onClose)
    Scaffold { insets ->
        Column(
            modifier = Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("GPS track", style = MaterialTheme.typography.headlineMedium)
                TextButton(onClick = onClose) { Text("Close") }
            }
            Text(
                "Start this when you go out. The phone notes where it is once a minute, and you do not need to be " +
                    "connected to the camera. Afterwards the camera compares the times and puts the positions into your photos.",
            )
            val points = track.points
            if (points.isNotEmpty()) {
                Text(
                    "${points.size} positions, ${moment(points.first().timeMs)} to ${moment(points.last().timeMs)}",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            track.problem?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            Button(onClick = ::startOrStop, modifier = Modifier.fillMaxWidth()) {
                Text(if (track.recording) "Stop recording" else if (points.isEmpty()) "Start recording" else "Continue recording")
            }

            if (gallery != null && shoot != null) {
                val photos by gallery.state.collectAsStateWithLifecycle()
                val shooting by shoot.state.collectAsStateWithLifecycle()
                if (photos.writingLocations) {
                    OutlinedButton(onClick = gallery::cancelLocations, modifier = Modifier.fillMaxWidth()) { Text("Stop writing") }
                } else {
                    Button(
                        onClick = { asking = Sure.WRITE },
                        enabled = !shooting.isWorking && points.isNotEmpty() && photos.transfer == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Write to the photos on the card") }
                }
                photos.message?.let { Text(it) }
            } else {
                Text("Connect to a camera to write the positions into its photos.")
            }
            if (points.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            message = try {
                                "Saved as ${gps.saveGpx()}"
                            } catch (e: IOException) {
                                e.message
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Save as GPX for darktable or Lightroom") }
                TextButton(onClick = { asking = Sure.CLEAR }, enabled = !track.recording) { Text("Delete this track") }
            }
            message?.let { Text(it) }
        }
    }

    when (asking) {
        Sure.WRITE -> Confirm(
            title = "Write positions to the card?",
            text = "The camera changes the photos on its card that were taken during this track. That cannot be undone. " +
                "Check that the camera's clock and time zone are right. Leave the camera on until it is done.",
            action = "Write",
            onDismiss = { asking = null },
        ) { gallery?.writeLocations(points = track.points) }
        Sure.CLEAR -> Confirm(
            title = "Delete this track?",
            text = "All ${track.points.size} positions are removed from the phone. Photos that have one keep it.",
            action = "Delete",
            onDismiss = { asking = null },
        ) { gps.clear() }
        null -> Unit
    }
}

@Composable
private fun Confirm(title: String, text: String, action: String, onDismiss: () -> Unit, onYes: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = {
        TextButton(
            onClick = {
                onDismiss()
                onYes()
            },
        ) { Text(action) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

private fun moment(timeMs: Long): String =
    DateTimeFormatter.ofPattern("d MMM HH:mm").format(Instant.ofEpochMilli(timeMs).atZone(ZoneId.systemDefault()))
