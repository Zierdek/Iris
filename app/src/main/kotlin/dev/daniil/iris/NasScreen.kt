package dev.daniil.iris

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.daniil.iris.core.NasClient
import dev.daniil.iris.core.NasRefusedException
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
fun NasScreen(onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings = remember { NasSettings(context) }
    val scope = rememberCoroutineScope()
    val upload by UploadWorker.state.collectAsStateWithLifecycle()

    var address by remember { mutableStateOf(settings.address) }
    var token by remember { mutableStateOf(settings.token) }
    var mobile by remember { mutableStateOf(settings.useMobileData) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { UploadWorker.refresh(context) }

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
                Text("NAS upload", style = MaterialTheme.typography.headlineMedium)
                TextButton(onClick = onClose) { Text("Close") }
            }
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text("Address in Tailscale") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Token") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = !testing && address.isNotBlank() && token.isNotBlank(),
                onClick = {
                    settings.address = address
                    settings.token = token
                    testing = true
                    result = "Connecting"
                    scope.launch {
                        result = try {
                            val free = NasClient(settings.address, settings.token, timeoutMs = 6_000).check()
                            UploadWorker.start(context)
                            "Connected. ${free / 1_000_000_000} GB free. New files upload by themselves from now on."
                        } catch (e: NasRefusedException) {
                            e.message
                        } catch (e: IOException) {
                            "No connection. Is Tailscale on, and is Iris not excluded in it? (${e.message})"
                        }
                        testing = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save and test") }
            result?.let { Text(it) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Use mobile data")
                    Text(
                        "Off means uploads wait for WiFi. A RAW is about 20 MB, a minute of 4K about 750 MB.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = mobile,
                    onCheckedChange = {
                        mobile = it
                        settings.useMobileData = it
                        UploadWorker.start(context)
                    },
                )
            }

            Text(uploadSummary(upload), style = MaterialTheme.typography.titleMedium)
            if (upload.current != null) {
                LinearProgressIndicator(
                    progress = { if (upload.total > 0) upload.done.toFloat() / upload.total else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            upload.problem?.let { Text(it) }
            if (upload.current == null && upload.waiting > 0 && settings.isSet) {
                OutlinedButton(onClick = { UploadWorker.start(context) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Upload now")
                }
            }
        }
    }
}

fun uploadSummary(upload: UploadState): String = when {
    upload.current != null -> "Uploading ${upload.current}, ${upload.waiting} to go"
    upload.waiting == 1 -> "1 file waiting"
    upload.waiting > 0 -> "${upload.waiting} files waiting"
    else -> "Everything is on the NAS"
}
