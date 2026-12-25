package dev.daniil.iris.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** The NAS answered and said no. Trying the same thing again will not help. */
class NasRefusedException(val code: Int, message: String) : Exception(message)

/** A file on the phone. [open] is called again for every attempt. */
class Upload(val camera: String, val name: String, val size: Long, val open: () -> InputStream)

/**
 * Talks to nas/iris_receiver.py. Plain http is fine here, because the connection runs inside
 * Tailscale, which encrypts everything.
 *
 * Unlike the camera, the NAS is reached over the phone's normal route. That is the one that
 * goes through the VPN.
 */
class NasClient(address: String, private val token: String, private val timeoutMs: Int = 15_000) {
    private val base = "http://" + if (":" in address) address else "$address:$DEFAULT_PORT"

    /** Returns the free space in bytes. */
    suspend fun check(): Long {
        val reply = request("$base/status")
        return reply.removePrefix("iris ").toLongOrNull() ?: throw IOException("Something else is answering there")
    }

    /**
     * Sends one file. If the connection breaks this throws, and calling it again carries on
     * where the NAS stopped receiving, even hours later.
     */
    suspend fun upload(file: Upload, onProgress: (done: Long) -> Unit = {}) {
        val sha = withContext(Dispatchers.IO) { file.open().use { checksum(it) } }
        val address = "$base/files/${file.camera}/${file.name}?size=${file.size}&sha256=$sha"
        val answer = request(address)
        if (answer == "done") return // it is there already
        val start = answer.removePrefix("have ").toLongOrNull() ?: throw IOException("Strange answer: $answer")

        val result = request("$address&from=$start") { connection ->
            connection.requestMethod = "PUT"
            connection.doOutput = true
            // Without this, Java would first collect the whole file in memory.
            connection.setFixedLengthStreamingMode(file.size - start)
            file.open().use { input ->
                skipFully(input, start)
                connection.outputStream.use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var done = start
                    while (true) {
                        ensureActive()
                        val length = input.read(buffer)
                        if (length < 0) break
                        out.write(buffer, 0, length)
                        done += length
                        onProgress(done)
                    }
                }
            }
        }
        if (result != "done") throw IOException("Strange answer: $result")
    }

    private suspend fun request(
        url: String,
        send: kotlinx.coroutines.CoroutineScope.(HttpURLConnection) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            // Generous, because the NAS checks the whole file before it answers.
            connection.readTimeout = timeoutMs * 8
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Connection", "close")
            send(connection)
            val code = connection.responseCode
            if (code == 200) return@withContext connection.inputStream.reader().use { it.readText() }.trim()
            val reason = connection.errorStream?.reader()?.use { it.readText() }.orEmpty().trim()
            when (code) {
                401 -> throw NasRefusedException(code, "The NAS does not accept this token")
                // These sort themselves out on the next attempt.
                400, 409, 422, 500 -> throw IOException("NAS: $reason")
                else -> throw NasRefusedException(code, "NAS: ${reason.ifEmpty { "error $code" }}")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun checksum(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val length = input.read(buffer)
            if (length < 0) break
            digest.update(buffer, 0, length)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** InputStream.skip may skip less than you ask for, so keep asking. */
    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) left -= skipped
            else if (input.read() >= 0) left--
            else throw IOException("The file became shorter")
        }
    }

    companion object {
        const val DEFAULT_PORT = 8437
    }
}
