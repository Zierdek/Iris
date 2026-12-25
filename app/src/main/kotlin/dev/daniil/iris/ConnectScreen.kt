package dev.daniil.iris

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.daniil.iris.core.CameraStatus
import dev.daniil.iris.core.SessionState

private val Good = Color(0xFF6CCB8E)
private val Waiting = Color(0xFFF2B84B)
private val Bad = Color(0xFFF07C6C)
private val Idle = Color(0xFF7C868F)

private data class Message(val color: Color, val title: String, val help: String)

/** Every state gets a title and the one thing to do next. */
private fun messageFor(link: Link, otherWifi: Boolean): Message = when (link) {
    Link.Off -> Message(
        Idle, "Not connected",
        "On the camera, open Wi-Fi Function, New Connection, Remote Shooting & View. " +
            "When it shows the name of its network, tap your camera below.",
    )
    Link.NoWifi -> Message(Waiting, "Phone is not on WiFi", "Join the network shown on the camera's screen.")
    Link.JoiningWifi -> Message(Waiting, "Joining the camera's WiFi", "Android may ask you to confirm the camera.")
    Link.CameraNotFound -> Message(
        Bad, "Could not join the camera's WiFi",
        "Is it showing the name of its network? If it shows a password too, fill that in under More ways to connect.",
    )
    Link.WifiLost -> Message(
        Bad, "The camera's WiFi is gone", "The camera switched off, went to sleep or is too far away.",
    )
    is Link.Active -> when (val session = link.session) {
        is SessionState.Searching -> if (otherWifi) {
            Message(Waiting, "This is a different WiFi", "Join the network shown on the camera's screen.")
        } else Message(
            Waiting, "Looking for the camera",
            session.problem?.let { "No answer yet: $it" } ?: "Asking the camera for access.",
        )
        SessionState.WaitingForApproval -> Message(
            Waiting, "Accept on the camera", "The camera is asking whether this phone may connect.",
        )
        is SessionState.Refused -> Message(Bad, "The camera said no", "It replied ${session.code}. Still trying.")
        is SessionState.Connected -> Message(Good, session.cameraName ?: "Connected", "Connected and staying awake.")
        is SessionState.Unstable -> Message(Waiting, "Connection is shaky", "Missed replies: ${session.missed}")
    }
}

@Composable
fun ConnectScreen(
    model: ConnectViewModel,
    onOpenPhotos: () -> Unit,
    onShoot: () -> Unit,
    onOpenGps: () -> Unit,
    onOpenNas: () -> Unit,
) {
    val context = LocalContext.current
    val state by model.ui.collectAsStateWithLifecycle()
    val upload by UploadWorker.state.collectAsStateWithLifecycle()
    val session = (state.link as? Link.Active)?.session

    Scaffold { insets ->
        Column(
            modifier = Modifier
                .padding(insets)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Iris", style = MaterialTheme.typography.headlineMedium)
            StatusCard(messageFor(state.link, state.otherWifi), (session as? SessionState.Connected)?.status)

            if (state.vpnActive && session !is SessionState.Connected) VpnCard()

            if (state.link == Link.Off || state.link == Link.CameraNotFound || state.link == Link.WifiLost) {
                WaysToConnect(model, state.cameras)
            } else {
                val gallery = state.gallery
                val shoot = state.shoot
                if (gallery != null && shoot != null) CameraActions(gallery, shoot, onOpenPhotos, onShoot)
                OutlinedButton(onClick = model::disconnect, modifier = Modifier.fillMaxWidth()) { Text("Disconnect") }
            }
            OutlinedButton(onClick = onOpenGps, modifier = Modifier.fillMaxWidth()) { Text("GPS track") }
            OutlinedButton(onClick = onOpenNas, modifier = Modifier.fillMaxWidth()) {
                Text(if (NasSettings(context).isSet) "NAS: ${uploadSummary(upload)}" else "Set up NAS upload")
            }

            if (state.log.isNotEmpty()) CameraLog(state.log)
        }
    }
}

@Composable
private fun WaysToConnect(model: ConnectViewModel, cameras: List<String>) {
    val context = LocalContext.current
    var more by rememberSaveable { mutableStateOf(false) }

    for (camera in cameras) {
        Button(onClick = { model.connectTo(camera) }, modifier = Modifier.fillMaxWidth()) {
            // The model is enough, unless you have two of the same.
            val name = camera.substringBefore('-')
            Text(if (cameras.count { it.startsWith("$name-") } > 1) camera else name)
        }
    }
    if (cameras.isEmpty()) {
        Button(onClick = model::findCamera, modifier = Modifier.fillMaxWidth()) { Text("Find my camera") }
    } else {
        OutlinedButton(onClick = model::findCamera, modifier = Modifier.fillMaxWidth()) { Text("Another camera") }
    }
    TextButton(onClick = { more = !more }) { Text(if (more) "Fewer options" else "More ways to connect") }
    if (!more) return

    Panel {
        Text("If the camera shows a password", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = model.password,
            onValueChange = { model.password = it },
            label = { Text("WiFi password") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("Fill it in, then tap your camera above. Iris remembers it.", style = MaterialTheme.typography.bodySmall)
        if (cameras.isNotEmpty()) {
            TextButton(onClick = model::forgetCameras) { Text("Forget my cameras and their passwords") }
        }
    }
    Panel {
        Text("The WiFi this phone is on", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = model.address,
            onValueChange = { model.address = it },
            label = { Text("Camera address") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = model::useCurrentWifi, modifier = Modifier.fillMaxWidth()) { Text("Connect over this WiFi") }
        OutlinedButton(
            onClick = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Choose WiFi network") }
    }
}

/** The camera does one thing at a time, so what it is doing decides which buttons work. */
@Composable
private fun CameraActions(gallery: Gallery, shoot: Shoot, onOpenPhotos: () -> Unit, onShoot: () -> Unit) {
    val photos by gallery.state.collectAsStateWithLifecycle()
    val shooting by shoot.state.collectAsStateWithLifecycle()
    val saving = photos.transfer

    if (saving != null) {
        Panel {
            Text("Saving ${saving.number} of ${saving.count}", style = MaterialTheme.typography.titleMedium)
            Text("${saving.fileName}, ${(100 * saving.fraction).toInt()}%")
            LinearProgressIndicator(progress = { saving.fraction }, modifier = Modifier.fillMaxWidth())
            Text("Shooting has to wait until this is done.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (shooting.isWorking) Panel { Text(if (shooting.recording) "Recording video" else hint(shooting)) }
    if (photos.writingLocations) Panel { Text(photos.message ?: "Writing GPS positions") }
    Button(onClick = onOpenPhotos, enabled = !shooting.isWorking && !photos.writingLocations, modifier = Modifier.fillMaxWidth()) {
        Text("Browse photos")
    }
    Button(
        onClick = onShoot,
        enabled = saving == null && !photos.writingLocations,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Shoot") }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun StatusCard(message: Message, status: CameraStatus?) = Panel {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(10.dp).background(message.color, CircleShape))
        Text(message.title, style = MaterialTheme.typography.titleLarge)
    }
    Text(message.help)
    if (status != null) {
        Fact("Battery", status.battery ?: "unknown")
        Fact("Mode", when (status.mode) { "rec" -> "Shooting"; "play" -> "Playback"; else -> status.mode ?: "unknown" })
        // The camera only reports this while it is in shooting mode.
        status.shotsLeft?.let { Fact("Shots left", it.toString()) }
    }
}

@Composable
private fun Fact(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value)
    }
}

@Composable
private fun VpnCard() = Panel {
    Text("A VPN is on", style = MaterialTheme.typography.titleMedium)
    Text(
        "It can stop Iris from reaching the camera. Switch Tailscale off while you use the camera. " +
            "Do not exclude Iris in Tailscale, because the NAS upload needs it.",
    )
}

@Composable
private fun CameraLog(lines: List<String>) = Panel {
    val clipboard = LocalClipboardManager.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Camera replies", style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = { clipboard.setText(AnnotatedString(lines.joinToString("\n"))) }) { Text("Copy") }
    }
    lines.takeLast(12).asReversed().forEach { line ->
        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}
