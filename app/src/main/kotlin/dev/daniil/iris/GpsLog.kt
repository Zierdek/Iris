package dev.daniil.iris

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import dev.daniil.iris.core.GeoTrack
import dev.daniil.iris.core.TrackPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.LocalDate

data class GpsState(
    val recording: Boolean = false,
    val points: List<TrackPoint> = emptyList(),
    val problem: String? = null,
)

/**
 * Notes where you are once a minute. The cameras have no GPS of their own, so the photos get
 * their position later, by comparing times.
 *
 * It asks Android directly and not Google Play services, so it also works without Google.
 */
class GpsLog(private val context: Context, private val keepAlive: KeepAlive) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val file = File(context.filesDir, "track.csv")
    private val _state = MutableStateFlow(GpsState(points = read()))
    val state: StateFlow<GpsState> = _state.asStateFlow()

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.accuracy > 100) return // A guess from a phone mast, worse than nothing.
            val point = TrackPoint(
                location.time, location.latitude, location.longitude,
                location.altitude.takeIf { location.hasAltitude() },
            )
            // Written straight away, so a crash or an empty battery costs a minute at most.
            file.appendText("${point.timeMs},${point.latitude},${point.longitude},${point.altitude ?: ""}\n")
            _state.update { it.copy(points = it.points + point, problem = null) }
            keepAlive.update(TRACK, "${_state.value.points.size} positions")
        }

        override fun onProviderDisabled(provider: String) =
            _state.update { it.copy(problem = "Location is switched off on the phone.") }

        override fun onProviderEnabled(provider: String) = _state.update { it.copy(problem = null) }

        // Unused, but Android 10 insists that it exists.
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    @SuppressLint("MissingPermission") // GpsScreen asks for it before it calls this.
    fun start() {
        if (_state.value.recording) return
        val fused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            manager.hasProvider(LocationManager.FUSED_PROVIDER)
        val provider = if (fused) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
        try {
            manager.requestLocationUpdates(provider, 60_000L, 0f, listener, Looper.getMainLooper())
        } catch (e: SecurityException) {
            _state.update { it.copy(problem = "Iris may not use the location.") }
            return
        }
        _state.update { it.copy(recording = true, problem = null) }
        keepAlive.begin(TRACK, Work("Recording GPS track", "Waiting for a position", usesLocation = true, stop = ::stop))
    }

    fun stop() {
        manager.removeUpdates(listener)
        _state.update { it.copy(recording = false) }
        keepAlive.end(TRACK)
    }

    fun clear() {
        file.delete()
        _state.update { it.copy(points = emptyList()) }
    }

    /** Puts the track in the phone's Download folder and returns the name of the file. */
    suspend fun saveGpx(): String = withContext(Dispatchers.IO) {
        val name = "iris-${LocalDate.now()}.gpx"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Iris/")
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android refused to create $name")
        val out = context.contentResolver.openOutputStream(uri) ?: throw IOException("Cannot write $name")
        out.use { it.write(GeoTrack.gpx(_state.value.points).toByteArray()) }
        "Download/Iris/$name"
    }

    private fun read(): List<TrackPoint> = if (!file.exists()) emptyList() else file.readLines().mapNotNull { line ->
        val parts = line.split(',')
        val time = parts.getOrNull(0)?.toLongOrNull()
        val latitude = parts.getOrNull(1)?.toDoubleOrNull()
        val longitude = parts.getOrNull(2)?.toDoubleOrNull()
        if (time == null || latitude == null || longitude == null) null
        else TrackPoint(time, latitude, longitude, parts.getOrNull(3)?.toDoubleOrNull())
    }

    companion object {
        const val TRACK = "track"
    }
}
