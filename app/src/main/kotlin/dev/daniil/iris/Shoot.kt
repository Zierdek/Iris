package dev.daniil.iris

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.daniil.iris.core.CamCgi
import dev.daniil.iris.core.CameraFiles
import dev.daniil.iris.core.CameraMenu
import dev.daniil.iris.core.CameraRefusedException
import dev.daniil.iris.core.Choice
import dev.daniil.iris.core.ExposureLimits
import dev.daniil.iris.core.FocusBox
import dev.daniil.iris.core.FrameInfo
import dev.daniil.iris.core.IntervalPlan
import dev.daniil.iris.core.IntervalProgress
import dev.daniil.iris.core.IntervalTimer
import dev.daniil.iris.core.LiveView
import dev.daniil.iris.core.Setting
import dev.daniil.iris.core.apertureLabel
import dev.daniil.iris.core.shutterLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import kotlin.math.pow

enum class ShootMode(val label: String) {
    PHOTO("Photo"),
    VIDEO("Video"),

    /**
     * 4K Photo in its Start/Stop version. The camera thinks it is taking a very long burst of
     * photos, so it keeps your aperture, shutter speed and ISO. What it saves is an ordinary
     * 4K MP4 with sound, at 30 frames a second.
     */
    MANUAL_4K("Manual 4K"),
}

enum class Magnifier {
    OFF,
    /** The camera sends a small part of its sensor, so you really see more detail. */
    CAMERA,
    /** The phone enlarges the picture it already has. Works always, but shows no extra detail. */
    PHONE,
}

data class Interval(val plan: IntervalPlan, val progress: IntervalProgress = IntervalProgress(0, 0, 0))

data class ShootState(
    val mode: ShootMode = ShootMode.PHOTO,
    /** Not every camera or dial position offers 4K Photo. */
    val modes: List<ShootMode> = listOf(ShootMode.PHOTO, ShootMode.VIDEO),
    val info: FrameInfo? = null,
    val settings: List<Setting> = emptyList(),
    val canAutofocus: Boolean = false,
    /** Name of the setting whose choices are showing. */
    val open: String? = null,
    val recording: Boolean = false,
    /** Creative Video on the mode dial: exposure for video is yours. Stays true while recording. */
    val creativeVideo: Boolean = false,
    val manualFocus: Boolean = false,
    /** The spot you just tapped, from 0 to 1, until the camera shows its own focus box. */
    val focusingAt: Pair<Float, Float>? = null,
    val magnifier: Magnifier = Magnifier.OFF,
    /** The spot the phone enlarges, from 0 to 1. */
    val zoomX: Float = 0.5f,
    val zoomY: Float = 0.5f,
    val interval: Interval? = null,
    /** The shutter button fires for as long as you hold it. */
    val burst: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
) {
    /** Busy with something that must not be interrupted by looking at photos. */
    val isWorking get() = recording || interval != null

    /** How long the shutter is open, in seconds. */
    val exposureSeconds get() = info?.shutter?.let { 2.0.pow(-it / 256.0) }
}

/** Remote shooting with one connected camera. Lives in the session's [scope], like [Gallery]. */
class Shoot(
    private val scope: CoroutineScope,
    private val camera: CamCgi,
    private val files: CameraFiles,
    private val keepAlive: KeepAlive,
    private val log: (String) -> Unit,
    private val savingPhotos: () -> Boolean,
    openSocket: (port: Int) -> DatagramSocket,
) {
    private val liveView = LiveView(camera, openSocket)
    private val _state = MutableStateFlow(ShootState())
    val state: StateFlow<ShootState> = _state.asStateFlow()

    // Kept apart from the rest: this changes 29 times a second, the rest once in a while.
    private val _picture = MutableStateFlow<ImageBitmap?>(null)
    val picture: StateFlow<ImageBitmap?> = _picture.asStateFlow()

    /** Focus areas and the like, which the camera draws on its own screen but not in the picture. */
    private val _boxes = MutableStateFlow<List<FocusBox>>(emptyList())
    val boxes: StateFlow<List<FocusBox>> = _boxes.asStateFlow()

    private var streaming: Job? = null
    private var burstJob: Job? = null
    private var intervalJob: Job? = null
    private var menu: CameraMenu? = null
    private var limits: ExposureLimits? = null
    private var curMenu: String? = null

    init {
        // Recording has to survive the screen going off, however it was started.
        scope.launch {
            state.map { it.recording }.distinctUntilChanged().collect { recording ->
                if (recording) keepAlive.begin(RECORDING, Work("Recording video", stop = ::pressShutter))
                else keepAlive.end(RECORDING)
            }
        }
    }

    fun start() {
        if (streaming?.isActive == true) return
        if (savingPhotos()) {
            _state.update { it.copy(message = "Iris is still saving photos. The camera cannot shoot at the same time.") }
            return
        }
        _state.update { it.copy(message = "Starting live view") }
        val previous = streaming
        streaming = scope.launch {
            // Closed and opened quickly: let the old stream say goodbye first.
            previous?.join()
            try {
                files.closePlayback()
                if (camera.status().mode != "rec") camera.switchTo("rec")
                launch { readMenus() }
                var dial: Int? = null
                var plainFrames = 0
                liveView.run { frame ->
                    // Runs on the receiving thread, so decoding never holds up the screen.
                    BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)?.let {
                        _picture.value = it.asImageBitmap()
                    }
                    val full = frame.info ?: return@run
                    _boxes.value = full.boxes
                    // Without the boxes, because they move all the time and nothing else needs them.
                    val info = full.copy(boxes = emptyList())
                    val was = _state.value
                    // The camera's magnifier can also be closed on the camera, or by itself.
                    plainFrames = if (full.isMagnified) 0 else plainFrames + 1
                    if (was.magnifier == Magnifier.CAMERA && !was.busy && plainFrames > 15) {
                        _state.update { it.copy(magnifier = Magnifier.OFF) }
                    }
                    if (info.dial == MAGNIFYING) return@run // Not a position of the dial.
                    // Also notices when you use the red button on the camera itself.
                    if (was.mode != ShootMode.MANUAL_4K && info.isRecording != was.recording) {
                        _state.update { it.copy(recording = info.isRecording) }
                    }
                    if (info != was.info) {
                        _state.update { it.copy(info = info, settings = settings(info) ?: it.settings) }
                    }
                    // Turning the mode dial changes what you may adjust.
                    if (dial != null && dial != info.dial) launch { readMenus() }
                    dial = info.dial
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = "Live view stopped: ${explain(e)}") }
            }
        }
    }

    /** Nobody is looking, so stop the picture to save both batteries. Recording and intervals go on. */
    fun pause() {
        releaseShutter()
        streaming?.cancel()
    }

    /** Ends live view and waits until the camera has been told. */
    suspend fun stop() {
        burstJob?.cancelAndJoin()
        intervalJob?.cancelAndJoin()
        if (_state.value.mode == ShootMode.MANUAL_4K) {
            try {
                leaveManual4k()
            } catch (e: IOException) {
                // The camera is gone. It keeps the 4K Photo setting until you change it there.
            } catch (e: CameraRefusedException) {
                // Busy. Same thing.
            }
        }
        streaming?.cancelAndJoin()
        streaming = null
        _picture.value = null
        _boxes.value = emptyList()
        _state.value = ShootState()
    }

    fun close() {
        // Recording and an interval series go on without the screen. Everything else ends here.
        if (_state.value.isWorking) pause() else scope.launch { stop() }
    }

    fun openSetting(name: String) = _state.update { it.copy(open = if (it.open == name) null else name) }

    fun choose(choice: Choice) = act {
        val kelvin = choice.kelvin
        if (kelvin != null) return@act chooseKelvin(kelvin)
        camera.set(choice.type, choice.value, choice.value2)
        if (choice.type == "drivemode") drive = choice
        readMenus()
    }

    private suspend fun chooseKelvin(wanted: Int) {
        val inUse = camera.setKelvin(wanted)
        readMenus()
        if (inUse != wanted) {
            val now = if (inUse == null) "still uses a preset" else "stays at $inUse K"
            _state.update { it.copy(message = "The camera did not take $wanted K, it $now. Its answers are under Camera replies.") }
        }
    }

    /** Touching the picture focuses there. With manual focus it magnifies that spot instead. */
    fun touch(x: Float, y: Float) = act {
        val now = _state.value
        when {
            now.manualFocus && now.magnifier == Magnifier.OFF -> startMagnifier(x, y)
            now.manualFocus -> stopMagnifier()
            else -> focusOn(x, y)
        }
    }

    private suspend fun focusOn(x: Float, y: Float) {
        val inTouchAf = curMenu?.let(CameraMenu::isTouchAf) ?: false
        val spot = x to y
        _state.update { it.copy(focusingAt = spot) }
        // The camera draws its own box as soon as it reacts. Until then ours shows that the tap arrived.
        scope.launch {
            delay(1_200)
            _state.update { if (it.focusingAt === spot) it.copy(focusingAt = null) else it }
        }
        camera.focusOn(x, y, inTouchAf)
        // The AF area has changed, and so has what you see under it.
        if (!inTouchAf) readMenus()
    }

    fun toggleMagnifier() = act {
        if (_state.value.magnifier == Magnifier.OFF) startMagnifier(0.5f, 0.5f) else stopMagnifier()
    }

    private suspend fun startMagnifier(x: Float, y: Float) {
        if (_state.value.manualFocus) {
            try {
                camera.magnify(x, y)
                // Do not take its word for it: the frames tell whether it really happened.
                val worked = withTimeoutOrNull(2_000) { boxes.first { list -> list.any { it.isMagnifier } } } != null
                if (worked) {
                    _state.update { it.copy(magnifier = Magnifier.CAMERA) }
                    return
                }
                camera.stopMagnifying()
            } catch (e: CameraRefusedException) {
                log("no magnifier in the camera: ${e.code}")
            }
        }
        _state.update { it.copy(magnifier = Magnifier.PHONE, zoomX = x, zoomY = y) }
    }

    private suspend fun stopMagnifier() {
        val was = _state.value.magnifier
        _state.update { it.copy(magnifier = Magnifier.OFF) }
        if (was == Magnifier.CAMERA) camera.stopMagnifying()
    }

    fun setMode(mode: ShootMode) = act {
        val old = _state.value.mode
        if (mode == old || _state.value.recording) return@act
        if (old == ShootMode.MANUAL_4K) leaveManual4k()
        if (mode == ShootMode.MANUAL_4K) camera.set("drivemode", "4k_photo", "start_stop")
        _state.update { it.copy(mode = mode) }
        readMenus()
    }

    private suspend fun leaveManual4k() {
        if (_state.value.recording) camera.command("capture")
        camera.set("drivemode", "normal")
        _state.update { it.copy(mode = ShootMode.PHOTO, recording = false) }
    }

    /** What the big round button does depends on the mode. */
    fun pressShutter() = when (_state.value.mode) {
        // Recording in photo mode means someone pressed the red button on the camera.
        ShootMode.PHOTO -> if (_state.value.recording) toggleRecording() else takePhoto()
        ShootMode.VIDEO -> toggleRecording()
        ShootMode.MANUAL_4K -> toggleManual4k()
    }

    /** In Start/Stop mode one press starts and the next one stops, like on the camera. */
    private fun toggleManual4k() = act {
        camera.command("capture")
        _state.update { it.copy(recording = !it.recording) }
    }

    private fun takePhoto() = act { camera.command("capture") }

    /** In burst mode "capture" holds the shutter down, until "capture_cancel" lets go. */
    fun holdShutter() {
        if (burstJob?.isActive == true) return
        _state.update { it.copy(message = null) }
        burstJob = scope.launch {
            try {
                // NonCancellable: a very quick tap should still give one photo.
                withContext(NonCancellable) { camera.command("capture") }
                awaitCancellation()
            } catch (e: IOException) {
                _state.update { it.copy(message = explain(e)) }
            } catch (e: CameraRefusedException) {
                _state.update { it.copy(message = explain(e)) }
            } finally {
                // Whatever happens, let go. Otherwise the camera shoots until its card is full.
                withContext(NonCancellable) {
                    letGo()
                }
            }
        }
    }

    private suspend fun letGo() {
        try {
            camera.command("capture_cancel")
        } catch (e: IOException) {
            log("could not release the shutter: ${e.message}")
        } catch (e: CameraRefusedException) {
            // It had stopped already.
        }
    }

    fun releaseShutter() {
        burstJob?.cancel()
    }

    fun startInterval(plan: IntervalPlan) {
        if (_state.value.interval != null || _state.value.recording) return
        _state.update { it.copy(interval = Interval(plan), message = null) }
        keepAlive.begin(INTERVAL, Work("Interval timer", "Starting", stop = ::stopInterval))
        intervalJob = scope.launch {
            try {
                IntervalTimer().run(plan, ::shootForInterval) { progress ->
                    _state.update { it.copy(interval = Interval(plan, progress)) }
                    keepAlive.update(
                        INTERVAL, "${progress.taken}" + plan.count?.let { " of $it" }.orEmpty() + " photos",
                        percent = plan.count?.let { 100 * progress.taken / it },
                    )
                }
            } finally {
                keepAlive.end(INTERVAL)
                val progress = _state.value.interval?.progress
                _state.update {
                    val skipped = progress?.skipped?.takeIf { n -> n > 0 }?.let { n -> ", $n skipped" }.orEmpty()
                    it.copy(interval = null, message = "Interval timer: ${progress?.taken ?: 0} photos$skipped.")
                }
            }
        }
    }

    fun stopInterval() {
        intervalJob?.cancel()
    }

    /** One moment of the interval timer. Returns whether there is a photo. */
    private suspend fun shootForInterval(): Boolean {
        repeat(3) { attempt ->
            try {
                camera.command("capture")
                if (_state.value.burst) {
                    delay(300)
                    letGo()
                }
                return true
            } catch (e: CameraRefusedException) {
                // Usually err_busy, because it is still writing the last photo to the card.
                if (attempt < 2) delay(700)
            } catch (e: SocketTimeoutException) {
                // It got the request but is too busy exposing to answer, normal for long exposures.
                return true
            } catch (e: IOException) {
                return false
            }
        }
        return false
    }

    private fun toggleRecording() = act {
        val recording = camera.status().recording
        camera.command(if (recording) "video_recstop" else "video_recstart")
        _state.update { it.copy(recording = !recording) }
    }

    private suspend fun readMenus() {
        try {
            val all = menu ?: CameraMenu(camera.info("allmenu")).also { menu = it }
            limits = ExposureLimits.parse(camera.info("lens"))
            val now = camera.info("curmenu").also { curMenu = it }
            log("dial ${_state.value.info?.dial}, allowed: ${CameraMenu.summary(now)}")
            _state.update {
                val fresh = all.settings(now, limits, it.info)
                // Two signs of Creative Video. While recording both can change, so keep the old answer.
                val creative = if (it.recording) it.creativeVideo
                else it.info?.isCreativeVideo == true || limits?.isForVideo == true
                val manual = creative || it.mode == ShootMode.MANUAL_4K
                it.copy(
                    settings = (if (it.recording && manual) CameraMenu.keepDuringRecording(it.settings, fresh) else fresh)
                        .map(::nameBurst),
                    creativeVideo = creative,
                    canAutofocus = CameraMenu.canAutofocus(now),
                    manualFocus = CameraMenu.isManualFocus(now),
                    burst = CameraMenu.isBurst(now),
                    // While it is on, the camera lists other things as switched off, so keep it.
                    modes = if (CameraMenu.can4kPhoto(now) || it.mode == ShootMode.MANUAL_4K) ShootMode.entries
                    else listOf(ShootMode.PHOTO, ShootMode.VIDEO),
                    message = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(message = "Could not read the settings: ${explain(e)}") }
        }
    }

    /** The camera says "burst" but not which speed, so add the one that was chosen here. */
    private var drive: Choice? = null
    private fun nameBurst(setting: Setting): Setting {
        val chosen = drive ?: return setting
        val matches = setting.name == CameraMenu.DRIVE && setting.current != null &&
            chosen.label.startsWith(setting.current!!)
        return if (matches) setting.copy(current = chosen.label) else setting
    }

    /** Aperture and shutter speed come with every frame, so only their labels need refreshing. */
    private fun settings(info: FrameInfo): List<Setting>? {
        val list = _state.value.settings.ifEmpty { return null }
        return list.map {
            when (it.name) {
                CameraMenu.APERTURE -> it.copy(current = info.apertureLabel ?: it.current)
                CameraMenu.SHUTTER -> it.copy(current = info.shutterLabel ?: it.current)
                else -> it
            }
        }
    }

    /** One button press at a time. A refused one is worth a message, not a crash. */
    private fun act(what: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, message = null) }
        scope.launch {
            try {
                what()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = explain(e)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun explain(e: Exception): String = when (e) {
        is CameraRefusedException -> "The camera did not accept that (${e.code})."
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val RECORDING = "recording"
        const val INTERVAL = "interval"
        private const val MAGNIFYING = 0xFF
    }
}
