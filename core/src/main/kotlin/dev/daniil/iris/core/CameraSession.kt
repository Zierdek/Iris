package dev.daniil.iris.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

sealed interface SessionState {
    /** Nobody is answering at the address yet. */
    data class Searching(val problem: String? = null) : SessionState
    data object WaitingForApproval : SessionState
    data class Refused(val code: String) : SessionState
    data class Connected(val cameraName: String?, val status: CameraStatus) : SessionState
    /** We were connected and the last [missed] keep-alives failed. */
    data class Unstable(val cameraName: String?, val missed: Int) : SessionState
}

/**
 * Keeps one camera connected for as long as [run] is running.
 *
 *      Searching -> WaitingForApproval -> Connected <-> Unstable
 *          ^                                               |
 *          +------------- too many missed replies ---------+
 *
 * There is no stop() function. [run] never returns by itself, and cancelling the coroutine
 * that called it ends the session.
 */
class CameraSession(
    private val camera: CamCgi,
    private val clientId: String,
    private val deviceName: String,
    private val keepAliveMs: Long = 2_000,
    private val retryMs: Long = 1_000,
    private val allowedMisses: Int = 3,
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Searching())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    suspend fun run(): Nothing {
        while (true) {
            val name = pair()
            keepAlive(name)
        }
    }

    /** Asks for access again and again until the camera says yes. */
    private suspend fun pair(): String? {
        while (true) {
            try {
                when (val access = camera.requestAccess(clientId, deviceName)) {
                    is Access.Granted -> return access.cameraName
                    Access.NeedsApproval -> _state.value = SessionState.WaitingForApproval
                    is Access.Refused -> _state.value = SessionState.Refused(access.code)
                }
            } catch (e: IOException) {
                _state.value = SessionState.Searching(e.message ?: e.javaClass.simpleName)
            }
            delay(retryMs)
        }
    }

    /**
     * The camera drops clients that go quiet for several seconds, so we ask for its status
     * every two. That one request does two jobs: it keeps us connected and refreshes the
     * battery and card numbers. Returns when the connection is really gone.
     */
    private suspend fun keepAlive(name: String?) {
        var missed = 0
        while (true) {
            try {
                _state.value = SessionState.Connected(name, camera.status())
                missed = 0
            } catch (e: IOException) {
                missed++ // WiFi hiccup or camera off. One miss is normal, several are not.
            } catch (e: CameraRefusedException) {
                missed++ // err_busy, for example while it writes a burst to the card.
            }
            if (missed > 0) _state.value = SessionState.Unstable(name, missed)
            if (missed >= allowedMisses) {
                _state.value = SessionState.Searching()
                return
            }
            delay(keepAliveMs)
        }
    }
}
