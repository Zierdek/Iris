package dev.daniil.iris

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

/** What you typed on the first screen. The connection itself lives in [CameraConnection]. */
class ConnectViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("iris", Context.MODE_PRIVATE)
    private val connection = (app as IrisApp).connection
    val ui = connection.ui

    var address by mutableStateOf(prefs.getString("address", null) ?: CameraConnection.DEFAULT_ADDRESS)
    var password by mutableStateOf("")

    init {
        UploadWorker.start(app)
        viewModelScope.launch { UploadWorker.refresh(app) }
    }

    fun connectTo(camera: String) = connection.connect(Route.Known(camera, typedPassword()))
    fun findCamera() = connection.connect(Route.AnyCamera(typedPassword()))

    fun useCurrentWifi() {
        address = address.trim().ifEmpty { CameraConnection.DEFAULT_ADDRESS }
        prefs.edit().putString("address", address).apply()
        connection.connect(Route.CurrentWifi(address))
    }

    fun forgetCameras() = connection.forgetCameras()
    fun disconnect() = connection.disconnect()

    private fun typedPassword() = password.trim().ifEmpty { null }
}
