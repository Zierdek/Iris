package dev.daniil.iris.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lists and downloads what is on the card.
 *
 * Be gentle here. The GX800's file server handles one client at a time, and asking it for too
 * much at once froze a real camera until its battery came out. So: small pages, one request at
 * a time, and no hanging up in the middle of a thumbnail.
 *
 * Run a [CameraSession] next to it. The camera seems to close the file server when it has not
 * heard a status request for a while, and RAW files take long enough for that to matter.
 */
class CameraFiles(
    private val host: String,
    private val camera: CamCgi,
    private val http: HttpTransport,
    private val listPort: Int = 60606,
    private val retryMs: Long = 1_000,
    private val settleMs: Long = 1_500,
    private val log: (String) -> Unit = {},
) {
    /** One list, thumbnail or download at a time. Status requests are not held up by this. */
    private val oneAtATime = Mutex()
    private var playing = false

    /** Shots [start] until [start] + [count], oldest first, which is the camera's own order. */
    suspend fun page(start: Int, count: Int): PhotoPage {
        require(count <= MAX_PAGE) { "Ask for at most $MAX_PAGE shots at a time" }
        return oneAtATime.withLock {
            openPlayback()
            val url = URL("http://$host:$listPort/Server0/CDS_control")
            val headers = mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPACTION" to PhotoList.SOAP_ACTION)
            val reply = briefly("list $start+$count") { http.post(url, headers, PhotoList.request(start, count).toByteArray()) }
            PhotoList.parse(reply)
        }
    }

    /** Thumbnails and previews. One attempt: a missing thumbnail is not worth pestering the camera for. */
    suspend fun small(url: String): ByteArray = oneAtATime.withLock {
        briefly("file ${url.substringAfterLast('/')}") {
            http.file(URL(url)) { connection ->
                val bytes = connection.inputStream.use { it.readBytes() }
                val promised = connection.promisedSize()
                if (promised >= 0 && bytes.size.toLong() != promised) {
                    throw IOException("Got ${bytes.size} of $promised bytes")
                }
                bytes
            }
        }
    }

    /**
     * Copies the file at [url] into [out]. Returns only when every byte the camera promised has
     * arrived, otherwise it throws. If the camera hangs up early, it asks for the rest.
     */
    suspend fun download(url: String, out: OutputStream, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }) =
        oneAtATime.withLock {
            openPlayback()
            val name = url.substringAfterLast('/')
            var done = 0L
            var total = -1L
            var triesWithoutProgress = 0

            while (total < 0 || done < total) {
                val before = done
                var problem: IOException? = null
                log("download $name from byte $done")
                try {
                    withContext(Dispatchers.IO) {
                        http.file(URL(url), from = done) { connection ->
                            if (total < 0) total = connection.promisedSize()
                            // 206 means "here is the rest". A plain 200 means the camera ignored
                            // the request to resume and starts over, so skip what we have.
                            val resumed = connection.responseCode == HttpURLConnection.HTTP_PARTIAL
                            copy(connection, skip = if (resumed) 0 else done) { buffer, length ->
                                out.write(buffer, 0, length)
                                done += length
                                onProgress(done, total)
                            }
                        }
                    }
                    // No size to compare with, so a clean ending is the best proof there is.
                    if (total < 0) break
                } catch (e: IOException) {
                    problem = e
                }
                log("download $name has $done of $total bytes" + problem?.let { ", then: ${it.message}" }.orEmpty())
                if (total in 0..done) break

                triesWithoutProgress = if (done > before) 0 else triesWithoutProgress + 1
                // Patient, because nobody may be watching: this rides out about half a minute without WiFi.
                if (triesWithoutProgress >= 5) {
                    throw IOException("Got $done of $total bytes" + problem?.let { ", then: ${it.message}" }.orEmpty())
                }
                delay(retryMs * (triesWithoutProgress + 1))
                playing = false
                try {
                    openPlayback()
                } catch (e: IOException) {
                    // Still unreachable. The next attempt will notice.
                } catch (e: CameraRefusedException) {
                    // Busy. Same thing.
                }
            }
            if (total >= 0 && done != total) throw IOException("Got $done bytes but the camera promised $total")
        }

    /**
     * Walks back from the newest shot, newest first, until the shot numbered [after] or until it
     * has [limit] shots. The camera's list has no dates, so the numbers are all there is to go by.
     */
    suspend fun newest(after: String?, limit: Int?, onLooked: (found: Int, total: Int) -> Unit): List<CameraPhoto> {
        val total = page(0, 1).total
        val found = mutableListOf<CameraPhoto>()
        var end = total
        while (end > 0) {
            val start = maxOf(end - MAX_PAGE, 0)
            for (photo in page(start, end - start).photos.reversed()) {
                if (after != null && !photo.isNewerThan(after)) return found
                found += photo
                if (limit != null && found.size >= limit) return found
            }
            end = start
            onLooked(found.size, total)
        }
        return found
    }

    /** Has the camera write positions into the photos on its card, see [GeoTrack]. */
    suspend fun writeLocations(track: ByteArray, clock: String, onProgress: (percent: Int?) -> Unit) =
        oneAtATime.withLock {
            openPlayback()
            camera.writeLocations(track, clock, onProgress)
        }

    /** Back to shooting mode. While an app browses photos, the camera keeps its own screen black. */
    suspend fun closePlayback() = oneAtATime.withLock {
        if (playing) {
            playing = false
            camera.switchTo("rec")
        }
    }

    /**
     * Always goes through shooting mode first, even if the camera is already showing photos.
     * That is the order that worked in the probe. The freeze happened when we skipped it.
     */
    private suspend fun openPlayback() {
        if (playing) return
        if (camera.status().mode == "play") {
            camera.switchTo("rec")
            delay(settleMs)
        }
        camera.switchTo("play")
        delay(settleMs)
        playing = true
    }

    /**
     * A short request with the camera all to itself: not even a status request runs next to it.
     * NonCancellable, because scrolling past a thumbnail would otherwise hang up on the camera
     * in the middle of its answer.
     */
    private suspend fun <T> briefly(name: String, request: () -> T): T = withContext(NonCancellable) {
        try {
            http.alone {
                log(name)
                request()
            }
        } catch (e: IOException) {
            log("$name FAILED: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
    }

    private fun CoroutineScope.copy(connection: HttpURLConnection, skip: Long, write: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var toSkip = skip
        connection.inputStream.use { input ->
            while (true) {
                ensureActive() // makes Cancel work in the middle of a file
                val limit = if (toSkip > 0) minOf(toSkip, buffer.size.toLong()).toInt() else buffer.size
                val length = input.read(buffer, 0, limit)
                if (length < 0) return
                if (toSkip > 0) toSkip -= length else write(buffer, length)
            }
        }
    }

    /** The camera sends no Content-Length, but its own X-FILE_SIZE header tells the full size. */
    private fun HttpURLConnection.promisedSize(): Long =
        getHeaderField("X-FILE_SIZE")?.trim()?.toLongOrNull() ?: contentLengthLong

    companion object {
        /** Another tool that works with the GX800 asks for 10 at a time. */
        const val MAX_PAGE = 10
    }
}
