package dev.daniil.iris.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection

/** The camera answered, but with an error page. [body] often says why. */
class HttpException(val code: Int, val body: String) : IOException("HTTP $code from the camera")

/**
 * All HTTP traffic to the camera goes through here.
 *
 * [open] is what keeps `core` free of Android: the app passes in an opener tied to the
 * camera's WiFi network, the tests pass in the ordinary one.
 */
class HttpTransport(
    private val timeoutMs: Int = 3_000,
    private val pauseMs: Long = 50,
    private val open: (URL) -> URLConnection = { it.openConnection() },
) {
    private val oneAtATime = Mutex()

    /**
     * Runs [request] with the camera all to itself, because the GX800's file server can only deal
     * with a single client. Then waits a moment, so the camera can finish closing the connection
     * before the next one arrives. The only traffic that does not go through here is a long
     * download, which has to run next to the status requests.
     */
    suspend fun <T> alone(request: () -> T): T = oneAtATime.withLock {
        try {
            // Network calls block their thread, so they run on a pool meant for blocking.
            withContext(Dispatchers.IO) { request() }
        } finally {
            withContext(NonCancellable) { delay(pauseMs) }
        }
    }

    fun get(url: URL): String = connect(url) { it.inputStream.reader().use { r -> r.readText() } }

    fun post(url: URL, headers: Map<String, String>, body: ByteArray): String = connect(
        url,
        prepare = {
            it.requestMethod = "POST"
            it.doOutput = true
            headers.forEach(it::setRequestProperty)
            it.outputStream.use { out -> out.write(body) }
        },
    ) { it.inputStream.reader().use { r -> r.readText() } }

    /** Opens a file, optionally from byte [from], and hands the live connection to [use]. */
    fun <T> file(url: URL, from: Long = 0, use: (HttpURLConnection) -> T): T = connect(
        url,
        prepare = { if (from > 0) it.setRequestProperty("Range", "bytes=$from-") },
        use = use,
    )

    private fun <T> connect(
        url: URL,
        prepare: (HttpURLConnection) -> Unit = {},
        use: (HttpURLConnection) -> T,
    ): T {
        val connection = open(url) as HttpURLConnection
        // Without timeouts a camera that was switched off would hang us for minutes.
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        // Java and Android normally keep a connection open in case they need it again. A server
        // that handles one client at a time would sit there waiting for us, so always hang up.
        connection.setRequestProperty("Connection", "close")
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            prepare(connection)
            val code = connection.responseCode
            if (code !in 200..299) {
                val body = connection.errorStream?.reader()?.use { it.readText() }.orEmpty()
                throw HttpException(code, body)
            }
            return use(connection)
        } finally {
            connection.disconnect()
        }
    }
}
