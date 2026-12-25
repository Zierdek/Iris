package dev.daniil.iris.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException

/**
 * Receives the live picture.
 *
 * It comes over UDP: the camera throws packets at us and does not care whether they arrive.
 * For live video that is what you want. A lost frame is simply skipped, where TCP would stop
 * everything to send the old one again.
 */
class LiveView(
    private val camera: CamCgi,
    private val openSocket: (port: Int) -> DatagramSocket,
    private val port: Int = 49199,
    private val silenceMs: Long = 3_000,
) {
    /** Hands every picture to [onFrame] until the calling coroutine is cancelled. */
    suspend fun run(onFrame: (LiveFrame) -> Unit) {
        val socket = withContext(Dispatchers.IO) { openSocket(port) }
        try {
            // A short timeout, because a thread waiting for a packet cannot be cancelled.
            socket.soTimeout = 250
            val packet = DatagramPacket(ByteArray(65_535), 65_535)
            camera.startStream(port)
            var lastFrame = System.nanoTime()
            while (true) {
                val quiet = withContext(Dispatchers.IO) {
                    while (true) {
                        ensureActive()
                        try {
                            packet.length = packet.data.size // receive() shrinks it to the last packet
                            socket.receive(packet)
                            LiveFrame.parse(packet.data, packet.length)?.let {
                                lastFrame = System.nanoTime()
                                onFrame(it)
                            }
                        } catch (e: SocketTimeoutException) {
                            // Nothing for a moment, normal while it takes a photo.
                        }
                        if (System.nanoTime() - lastFrame > silenceMs * 1_000_000) break
                    }
                    true
                }
                if (quiet) {
                    try {
                        camera.startStream(port)
                    } catch (e: IOException) {
                        // The session next to us deals with lost connections.
                    } catch (e: CameraRefusedException) {
                        // Busy, for example with a long exposure.
                    }
                    lastFrame = System.nanoTime()
                }
            }
        } finally {
            socket.close()
            withContext(NonCancellable) {
                try {
                    camera.stopStream()
                } catch (e: IOException) {
                    // Gone already.
                } catch (e: CameraRefusedException) {
                    // It will stop by itself when we disconnect.
                }
            }
        }
    }
}
