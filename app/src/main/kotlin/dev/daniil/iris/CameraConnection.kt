package dev.daniil.iris

import android.app.Application
import android.content.Context
import android.net.Network
import android.os.Build
import dev.daniil.iris.core.CamCgi
import dev.daniil.iris.core.CameraFiles
import dev.daniil.iris.core.CameraSession
import dev.daniil.iris.core.ClientId
import dev.daniil.iris.core.HttpTransport
import dev.daniil.iris.core.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** The ways to get to a camera. */
sealed interface Route {
    /** Join the WiFi of a camera we have met before. Its WiFi has the same name as the camera. */
    data class Known(val camera: String, val password: String?) : Route
    /** Let Android show every WiFi with a name like a Lumix. */
    data class AnyCamera(val password: String?) : Route
    /** Use the WiFi the phone is on, for example when the camera has joined your home network. */
    data class CurrentWifi(val address: String) : Route
}

sealed interface Link {
    data object Off : Link
    data object NoWifi : Link
    data object JoiningWifi : Link
    data object CameraNotFound : Link
    data object WifiLost : Link
    data class Active(val session: SessionState) : Link
}

data class UiState(
    val link: Link = Link.Off,
    /** Cameras we have been connected to, e.g. "GX800-A1B2C3". */
    val cameras: List<String> = emptyList(),
    val vpnActive: Boolean = false,
    /** On WiFi, but not on the network the camera makes. */
    val otherWifi: Boolean = false,
    val log: List<String> = emptyList(),
    /** The photos of the connected camera, or null while there is none. */
    val gallery: Gallery? = null,
    val shoot: Shoot? = null,
)

/** The connection to one camera, from joining its WiFi to saying goodbye. */
class CameraConnection(private val app: Application, private val keepAlive: KeepAlive) {
    // Supervisor: when one thing in here fails, the rest goes on.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = app.getSharedPreferences("iris", Context.MODE_PRIVATE)
    private val wifi = WifiLink(app)
    private var connection: Job? = null

    private val _ui = MutableStateFlow(UiState(cameras = knownCameras()))
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        scope.launch { wifi.vpnActive.collect { active -> _ui.update { it.copy(vpnActive = active) } } }
    }

    fun connect(route: Route) {
        _ui.update { it.copy(log = emptyList(), otherWifi = false) }
        val previous = connection
        connection = scope.launch {
            // A request that is already on the wire can take up to 3 s to give up.
            previous?.cancelAndJoin()
            when (route) {
                is Route.Known -> {
                    val password = route.password ?: prefs.getString("password:${route.camera}", null)
                    join(route.camera, password.orEmpty())
                }
                is Route.AnyCamera -> join(null, route.password.orEmpty())
                is Route.CurrentWifi -> useCurrentWifi(route.address)
            }
        }
    }

    fun disconnect() {
        connection?.cancel()
        _ui.update { it.copy(link = Link.Off) }
    }

    private suspend fun join(camera: String?, password: String) {
        wifi.join(camera, password).collectLatest { state ->
            when (state) {
                WifiState.Looking -> _ui.update { it.copy(link = Link.JoiningWifi) }
                WifiState.NotFound -> _ui.update { it.copy(link = Link.CameraNotFound) }
                WifiState.Lost -> _ui.update { it.copy(link = Link.WifiLost) }
                is WifiState.Ready -> runSession(state.network, DEFAULT_ADDRESS, password)
            }
        }
    }

    private suspend fun useCurrentWifi(address: String) {
        // collectLatest: when the network changes, the block for the old one is cancelled.
        // That is all the code it takes to end a session when WiFi drops.
        wifi.network.collectLatest { network ->
            if (network == null) {
                _ui.update { it.copy(link = Link.NoWifi) }
            } else {
                // Devices on one WiFi share the first three numbers of their address.
                val phone = wifi.addressOn(network)
                val camerasOwnWifi = phone == null || phone.startsWith("192.168.54.")
                _ui.update { it.copy(otherWifi = address == DEFAULT_ADDRESS && !camerasOwnWifi) }
                runSession(network, address, password = null)
            }
        }
    }

    private suspend fun runSession(network: Network, address: String, password: String?): Nothing = coroutineScope {
        val http = HttpTransport { url -> network.openConnection(url) }
        val camera = CamCgi(address, http, ::log)
        val session = CameraSession(camera, clientId(), Build.MODEL)
        launch {
            session.state.collect { state ->
                _ui.update { it.copy(link = Link.Active(state)) }
                if (state is SessionState.Connected && _ui.value.gallery == null) {
                    val name = state.cameraName ?: "Lumix"
                    if (address == DEFAULT_ADDRESS && state.cameraName != null) remember(name, password)
                    open(this@coroutineScope, name, network, address.substringBefore(':'), camera, http)
                }
            }
        }
        try {
            // Runs next to every download, which is exactly what keeps the camera's file server open.
            session.run()
        } finally {
            _ui.update { it.copy(gallery = null, shoot = null) }
            listOf(Gallery.SAVING, Gallery.LOCATIONS, Shoot.RECORDING, Shoot.INTERVAL).forEach(keepAlive::end)
        }
    }

    private fun open(
        session: CoroutineScope, name: String, network: Network, host: String, camera: CamCgi, http: HttpTransport,
    ) {
        // "GX800-A1B2C3" becomes "GX800"
        val model = name.substringBefore('-')
        val files = CameraFiles(host, camera, http, log = ::log)
        lateinit var gallery: Gallery
        val shoot = Shoot(
            session, camera, files, keepAlive, ::log,
            savingPhotos = { gallery.isBusy },
            openSocket = { port -> network.openSocket(port) },
        )
        gallery = Gallery(
            session, files, PhotoStore(app, model), SeenShots(app, name), keepAlive,
            stopShooting = shoot::stop,
            onSaved = { UploadWorker.start(app) },
        )
        _ui.update { it.copy(gallery = gallery, shoot = shoot) }
    }

    /** A UDP socket for live view, tied to the camera's WiFi like everything else. */
    private fun Network.openSocket(port: Int) = DatagramSocket(null).also { socket ->
        try {
            bindSocket(socket)
            // Room for about ten frames. More would only add delay when the phone is slow.
            socket.receiveBufferSize = 256 * 1024
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    private fun knownCameras() = prefs.getStringSet("cameras", null).orEmpty().sorted()

    private fun remember(camera: String, password: String?) {
        val edit = prefs.edit().putStringSet("cameras", knownCameras().toSet() + camera)
        if (password != null) edit.putString("password:$camera", password)
        edit.apply()
        _ui.update { it.copy(cameras = (it.cameras + camera).distinct().sorted()) }
    }

    /** Also the way out when a camera no longer has the password Iris remembers. */
    fun forgetCameras() {
        val edit = prefs.edit().remove("cameras")
        knownCameras().forEach { edit.remove("password:$it") }
        edit.apply()
        _ui.update { it.copy(cameras = emptyList()) }
    }

    private fun clientId(): String =
        prefs.getString("client_id", null)
            ?: ClientId.create().also { prefs.edit().putString("client_id", it).apply() }

    private fun log(line: String) {
        val time = LocalTime.now().truncatedTo(ChronoUnit.SECONDS)
        _ui.update { it.copy(log = (it.log + "$time  $line").takeLast(200)) }
    }

    companion object {
        /** The camera's own address on the WiFi network it creates. */
        const val DEFAULT_ADDRESS = "192.168.54.1"
    }
}
