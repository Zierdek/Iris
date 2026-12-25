package dev.daniil.iris.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL
import java.net.URLEncoder

/** What the camera said when we asked for permission to control it. */
sealed interface Access {
    data class Granted(val cameraName: String?) : Access
    /** The camera is showing a yes/no question on its own screen. */
    data object NeedsApproval : Access
    data class Refused(val code: String) : Access
}

data class CameraStatus(
    val battery: String?,
    /** "rec" or "play". */
    val mode: String?,
    val shotsLeft: Int?,
    val recording: Boolean,
)

/** A reply that arrived fine but says no, e.g. err_busy. */
class CameraRefusedException(val code: String) : Exception("Camera replied $code")

/**
 * One function per camera command. Every command is a GET request to a single page,
 * with the details in the query string:
 *
 *   http://192.168.54.1/cam.cgi?mode=camcmd&value=capture
 */
class CamCgi(
    private val address: String,
    private val transport: HttpTransport,
    private val log: (String) -> Unit = {},
) {
    private var lastStatus: String? = null

    suspend fun requestAccess(clientId: String, deviceName: String): Access {
        val reply = send("mode" to "accctrl", "type" to "req_acc", "value" to clientId, "value2" to deviceName)
        return when {
            // e.g. ok_under_research_no_msg. Checked first, because it also starts with "ok".
            reply.result.startsWith("ok_under_research") -> Access.NeedsApproval
            reply.isOk -> Access.Granted(reply.fields.firstOrNull()?.ifBlank { null })
            reply.result == "err_already_connected" -> Access.Granted(null)
            else -> Access.Refused(reply.result)
        }
    }

    suspend fun status(): CameraStatus {
        val reply = send("mode" to "getstate")
        if (!reply.isOk) throw CameraRefusedException(reply.result)
        return CameraStatus(
            battery = reply.values["batt"]?.ifBlank { null },
            mode = reply.values["cammode"]?.ifBlank { null },
            shotsLeft = reply.values["remaincapacity"]?.toIntOrNull(),
            recording = reply.values["rec"] == "on",
        )
    }

    /**
     * Switches between "rec" and "play" and waits until the camera has really changed over.
     * The photo list only works in "play".
     */
    suspend fun switchTo(mode: String) {
        val reply = send("mode" to "camcmd", "value" to "${mode}mode")
        if (!reply.isOk) throw CameraRefusedException(reply.result)
        repeat(20) {
            if (status().mode == mode) return
            delay(250)
        }
        throw CameraRefusedException("still_not_in_$mode")
    }

    /** Changes one setting, e.g. set("iso", "400"). */
    suspend fun set(type: String, value: String, value2: String? = null) = must(
        *listOfNotNull("mode" to "setsetting", "type" to type, "value" to value, value2?.let { "value2" to it })
            .toTypedArray(),
    )

    /** Presses a button, e.g. command("capture"). */
    suspend fun command(value: String) = must("mode" to "camcmd", "value" to value)

    /**
     * Focuses on a point. [x] and [y] run from 0 to 1, starting at the top left of the picture.
     *
     * Others found that a G7 only refocuses on a remote touch while its AF area is Touch AF. So
     * unless it is [inTouchAf] already, this switches to that first. It stays that way, until you
     * choose another AF area.
     */
    suspend fun focusOn(x: Float, y: Float, inTouchAf: Boolean) {
        val ready = inTouchAf || accepts("mode" to "setsetting", "type" to "afmode", "value" to "touch_af")
        if (!inTouchAf) delay(SETTLE_MS)
        must("mode" to "camctrl", "type" to "touch", "value" to point(x, y), "value2" to "on")
        delay(SETTLE_MS)
        // Lifts the finger again. Without this some cameras refuse the next touch.
        accepts("mode" to "camctrl", "type" to "touch", "value" to point(x, y), "value2" to "off")
        // No Touch AF in this mode? Then at least focus the way half a press of the button does.
        if (!ready) command("oneshot_af")
    }

    /**
     * White balance as a colour temperature, in two steps, like on the camera itself: first choose
     * "colour temperature", then dial in the number.
     *
     * Ok only means that the camera understood the question, so this reads the setting back.
     * Returns the temperature that is really in use, or null if the camera uses something else.
     */
    suspend fun setKelvin(kelvin: Int): Int? {
        if (CameraMenu.kelvin(info("curmenu")) == null) {
            accepts("mode" to "setsetting", "type" to "whitebalance", "value" to "color_temp")
            delay(SETTLE_MS)
        }
        var inUse: Int? = null
        for (attempt in 1..3) {
            accepts("mode" to "setsetting", "type" to "whitebalance", "value" to "color_temp", "value2" to "$kelvin")
            delay(SETTLE_MS * attempt)
            inUse = CameraMenu.kelvin(info("curmenu"))
            if (inUse == kelvin) break
        }
        return inUse
    }

    private fun point(x: Float, y: Float) =
        "${(x * 1000).toInt().coerceIn(0, 1000)}/${(y * 1000).toInt().coerceIn(0, 1000)}"

    /**
     * The camera's own magnifier for manual focus. Unlike zooming in on the picture we already
     * have, this shows more detail, because the camera sends a smaller part of the sensor.
     */
    suspend fun magnify(x: Float, y: Float) {
        val point = point(x, y)
        // Without this the camera may still be showing the last photo.
        accepts("mode" to "camcmd", "value" to "autoreviewunlock")
        for (stage in listOf("start", "continue", "stop")) {
            must("mode" to "camctrl", "type" to "touch_trace", "value" to stage, "value2" to point)
        }
        must("mode" to "camctrl", "type" to "asst_disp", "value" to "full", "value2" to "mf_asst/0/0")
    }

    suspend fun stopMagnifying() =
        must("mode" to "camctrl", "type" to "asst_disp", "value" to "off", "value2" to "mf_asst/0/0")

    /** For a command that may be refused without spoiling what comes after it. */
    private suspend fun accepts(vararg params: Pair<String, String>) = send(*params).isOk

    /**
     * Sends a [GeoTrack] and has the camera write the positions into the photos on its card.
     * This changes those files. The camera has to be in playback, see [CameraFiles.writeLocations].
     */
    suspend fun writeLocations(track: ByteArray, clock: String, onProgress: (percent: Int?) -> Unit) {
        // Tells the camera what time it is on the phone, so it can line up its own clock.
        must("mode" to "notify", "type" to "clock", "value" to clock)
        must("mode" to "startsenddata", "type" to "geodata", "value" to "${track.size}", "value2" to "1")

        log("sending a track of ${track.size} bytes")
        val answer = CameraReply.parse(
            transport.alone {
                transport.post(
                    URL("http://$address/cam.cgi?mode=senddata&value2=1"),
                    mapOf("Content-Type" to GeoTrack.CONTENT_TYPE),
                    GeoTrack.form(track),
                )
            },
        )
        if (!answer.isOk) throw CameraRefusedException(answer.result)

        must("mode" to "camctrl", "type" to "add_location_data", "value" to "start")
        try {
            while (true) {
                delay(1_000)
                val reply = send("mode" to "getprogress", "type" to "add_location_data")
                if (!reply.isOk) continue
                when (reply.values["state"]) {
                    "finish" -> return
                    "error" -> throw CameraRefusedException(reply.values["err"] ?: "error")
                    else -> onProgress(reply.values["progress"]?.toIntOrNull())
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                try {
                    must("mode" to "camctrl", "type" to "add_location_data", "value" to "abort")
                } catch (e: IOException) {
                    // Gone. It finishes or stops by itself.
                } catch (e: CameraRefusedException) {
                    // It was done already.
                }
            }
            throw e
        }
    }

    suspend fun startStream(port: Int) = must("mode" to "startstream", "value" to "$port")
    suspend fun stopStream() = must("mode" to "stopstream")

    /** Longer documents, returned as they are: "allmenu", "curmenu" or "lens". */
    suspend fun info(type: String): String = raw("mode" to "getinfo", "type" to type)

    /** For the log: "ok" is enough for a plain yes, and nobody wants to scroll past a whole menu. */
    private fun shorten(raw: String): String {
        if (raw.length > 5_000) return "${raw.length} characters"
        return raw.replace(Regex("<\\?xml.*?\\?>"), "").replace(Regex("\\s+"), " ").trim()
            // These count down all the time while recording.
            .replace(Regex("<(video_remaincapacity|remaincapacity|progress_time)>.*?</\\1>"), "")
            .replace(Regex("^<camrply> ?<result>(\\w+)</result> ?</camrply>$"), "$1")
    }

    private suspend fun must(vararg params: Pair<String, String>) {
        val reply = send(*params)
        if (!reply.isOk) throw CameraRefusedException(reply.result)
    }

    private suspend fun send(vararg params: Pair<String, String>) = CameraReply.parse(raw(*params))

    private suspend fun raw(vararg params: Pair<String, String>): String {
        val query = params.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        // Pairing sends the phone's own id and name, which nobody needs to see in a log.
        val shown = if (params.first().second == "accctrl") params.take(2) else params.toList()
        val name = shown.joinToString(" ") { it.second.take(40) }
        val raw = try {
            // The camera answers err_busy when requests overlap, so callers queue here:
            // the keep-alive and a button press can never collide.
            transport.alone { transport.get(URL("http://$address/cam.cgi?$query")) }
        } catch (e: IOException) {
            log("$name FAILED: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
        val text = shorten(raw)
        // The status arrives every two seconds. Only write it out when something changed.
        if (name != "getstate" || text != lastStatus) log("$name -> ${text.take(400)}")
        if (name == "getstate") lastStatus = text
        return raw
    }

    private companion object {
        /** Time for the camera to act on a setting before the next command builds on it. */
        const val SETTLE_MS = 150L
    }
}
