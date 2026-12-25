package dev.daniil.iris.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** Raw sockets, because a proper HTTP server refuses to hang up as rudely as the camera does. */
class CameraFilesTest {
    private val photo = Random(1).nextBytes(700_000)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val requests = CopyOnWriteArrayList<String>()

    /** How many bytes each file request delivers before the camera hangs up. */
    private val cutAfter = ArrayDeque<Int>()
    private var honoursRange = true
    @Volatile private var mode = "rec"
    @Volatile private var filesGone = false

    @Before fun start() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { socket.use { try { serve(it) } catch (e: IOException) { } } }
            }
        }
    }

    @After fun stop() = server.close()

    private val now = AtomicInteger()
    private val mostAtOnce = AtomicInteger()
    private val stayedOpen = CopyOnWriteArrayList<String>()
    private val sent = CopyOnWriteArrayList<ByteArray>()
    @Volatile private var progressLeft = 2
    private val list = javaClass.getResource("/gx800-list.xml")!!.readText()

    private fun serve(socket: Socket) {
        mostAtOnce.accumulateAndGet(now.incrementAndGet(), ::maxOf)
        try { answer(socket) } finally { now.decrementAndGet() }
    }

    private fun answer(socket: Socket) {
        val reader = socket.inputStream.bufferedReader(Charsets.ISO_8859_1)
        val first = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val from = headers.firstOrNull { it.startsWith("Range", true) }?.substringAfter("bytes=")?.substringBefore('-')?.toInt()
        requests += first + (from?.let { " from $it" } ?: "")
        if (headers.none { it.equals("Connection: close", ignoreCase = true) }) stayedOpen += first
        // ISO-8859-1 turns every byte into one character, so binary data survives the reader.
        val body = headers.firstOrNull { it.startsWith("Content-Length", true) }?.let { h ->
            CharArray(h.substringAfter(':').trim().toInt()) { reader.read().toChar() }.concatToString()
        }.orEmpty()
        Thread.sleep(2)
        val out = socket.outputStream
        fun text(status: String, body: String) =
            out.write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
        when {
            "getstate" in first -> text("200 OK", "<camrply><result>ok</result><state><cammode>$mode</cammode></state></camrply>")
            "camcmd" in first -> {
                mode = first.substringAfter("value=").substringBefore("mode")
                filesGone = false
                text("200 OK", "<camrply><result>ok</result></camrply>")
            }
            "accctrl" in first -> text("200 OK", "ok,GX800-A1B2C3,remote,encrypted")
            "CDS_control" in first && total == 1234 -> text("200 OK", list)
            "CDS_control" in first -> text("200 OK", listing(body))
            "senddata&" in first && first.startsWith("POST") -> { sent += body.toByteArray(Charsets.ISO_8859_1); text("200 OK", OK) }
            "getprogress" in first -> text("200 OK", "<camrply><result>ok</result><state>${if (progressLeft-- > 0) "exec" else "finish"}</state><progress>50</progress></camrply>")
            "notify" in first || "startsenddata" in first || "add_location_data" in first -> text("200 OK", OK)
            filesGone -> text("404 Not Found", "")
            else -> {
                val start = if (honoursRange) from ?: 0 else 0
                val status = if (start > 0) "206 Partial Content" else "200 OK"
                out.write(("HTTP/1.1 $status\r\nTransfer-Encoding: chunked\r\nX-FILE_SIZE: ${photo.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray())
                val end = cutAfter.removeFirstOrNull()?.let { minOf(start + it, photo.size) } ?: photo.size
                var at = start
                while (at < end) {
                    val n = minOf(65536, end - at)
                    out.write("${Integer.toHexString(n)}\r\n".toByteArray()); out.write(photo, at, n)
                    at += n
                    if (at < end || end == photo.size) out.write("\r\n".toByteArray())
                }
                if (end == photo.size) out.write("0\r\n\r\n".toByteArray()) else filesGone = true
            }
        }
        out.flush()
    }

    private val url get() = "http://127.0.0.1:${server.localPort}/DO1.RW2"
    private fun files(): CameraFiles {
        val http = HttpTransport(1_000)
        return CameraFiles("127.0.0.1", CamCgi("127.0.0.1:${server.localPort}", http), http, retryMs = 5, settleMs = 5, listPort = server.localPort)
    }

    @Test fun `downloads a file`() = runBlocking {
        assertArrayEquals(photo, ByteArrayOutputStream().also { files().download(url, it) }.toByteArray())
    }

    @Test fun `asks for the rest when the camera hangs up early`() = runBlocking {
        cutAfter += listOf(200_000, 300_000)
        val seen = mutableListOf<Long>()
        val out = ByteArrayOutputStream()
        files().download(url, out) { done, _ -> seen += done }
        assertArrayEquals(photo, out.toByteArray())
        assertEquals("progress never goes back", seen.sorted(), seen)
        assertTrue("$requests", requests.any { "from" in it })
    }

    @Test fun `also works when the camera ignores the request to resume`() = runBlocking {
        honoursRange = false
        cutAfter += 200_000
        assertArrayEquals(photo, ByteArrayOutputStream().also { files().download(url, it) }.toByteArray())
    }

    @Test fun `never passes off a partial file as complete`() = runBlocking {
        honoursRange = false
        repeat(20) { cutAfter += 200_000 }
        try {
            ByteArrayOutputStream().also { files().download(url, it) }.toByteArray()
            fail("should have thrown")
        } catch (e: IOException) {
            assertTrue(e.message!!, "of 700000 bytes" in e.message!!)
        }
    }

    @Test fun `can be cancelled halfway`() = runBlocking {
        val job = launch { files().download(url, ByteArrayOutputStream()) { _, _ -> Thread.sleep(50) } }
        delay(120)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test fun `goes through shooting mode before the first list, but only once`() = runBlocking {
        mode = "play"
        val files = files()
        assertEquals(1234, files.page(1231, 3).total)
        files.page(1050, 3)
        val steps = requests.filter { "camcmd" in it || "CDS" in it }.map { it.substringAfter("value=").substringBefore(' ') }
        assertEquals(listOf("recmode", "playmode", "POST", "POST"), steps)
    }

    @Test fun `gives the camera its screen back`() = runBlocking {
        val files = files()
        files.page(0, 3)
        files.closePlayback()
        assertEquals("rec", mode)
    }

    @Test fun `browsing never opens two connections at once and always hangs up`() = runBlocking {
        val http = HttpTransport(1_000)
        val camera = CamCgi("127.0.0.1:${server.localPort}", http)
        val session = launch { CameraSession(camera, "id", "phone", keepAliveMs = 3).run() }
        val files = CameraFiles("127.0.0.1", camera, http, server.localPort, 5, 5)
        val work = List(6) { launch { files.page(0, 3) } } + List(12) { launch { files.small(url) } }
        work.takeLast(3).forEach { it.cancel() } // scrolled past
        work.forEach { it.join() }
        session.cancel()
        assertEquals(1, mostAtOnce.get())
        assertEquals("every request says it will hang up", emptyList<String>(), stayedOpen.toList())
    }

    @Test fun `a broken thumbnail is not asked for again`() = runBlocking {
        cutAfter += 1000
        try { files().small(url); fail("should have thrown") } catch (e: IOException) { }
        assertEquals(1, requests.count { "DO1" in it })
    }

    private var total = 1234

    /** A card with shots 1000001, 1000002 and so on. */
    private fun listing(request: String): String {
        val (start, count) = listOf("StartingIndex", "RequestedCount").map { request.substringAfter("<$it>").substringBefore('<').toInt() }
        val items = (start until minOf(start + count, total)).joinToString("") { "&lt;item id=\"${1000001 + it}\"/&gt;" }
        return "<a><Result>&lt;D&gt;$items&lt;/D&gt;</Result><TotalMatches>$total</TotalMatches></a>"
    }

    @Test fun `finds only what is new`() = runBlocking {
        total = 57
        val new = files().newest(after = "1000040", limit = null) { _, _ -> }
        assertEquals((1000057 downTo 1000041).map { "$it" }, new.map { it.id })
        assertTrue("does not read the whole card", requests.count { "CDS" in it } <= 4)
    }

    @Test fun `finds the last few, everything, or nothing`() = runBlocking {
        total = 57
        assertEquals(12, files().newest(after = null, limit = 12) { _, _ -> }.size)
        assertEquals(57, files().newest(after = null, limit = null) { _, _ -> }.size)
        assertEquals(0, files().newest(after = "1000057", limit = null) { _, _ -> }.size)
        assertEquals("the shot you stopped at may be deleted", 1, files().newest(after = "1000056", limit = null) { _, _ -> }.size)
    }

    @Test fun `sends a track and waits until the camera has written it`() = runBlocking {
        val track = GeoTrack.encode(listOf(TrackPoint(1_798_210_000_000, 50.06, 19.94, 220.0)))
        val seen = mutableListOf<Int?>()
        files().writeLocations(track, "20261225164000+0100") { seen += it }
        assertArrayEquals(GeoTrack.form(track), sent.single())
        assertEquals(listOf<Int?>(50, 50), seen)
        val steps = requests.map { it.substringAfter("mode=").substringBefore(' ') }.filter { "getstate" !in it && "getprogress" !in it }
        assertEquals(
            listOf(
                "camcmd&value=playmode", "notify&type=clock&value=20261225164000%2B0100",
                "startsenddata&type=geodata&value=${track.size}&value2=1", "senddata&value2=1",
                "camctrl&type=add_location_data&value=start",
            ),
            steps,
        )
    }

    private companion object {
        const val OK = "<camrply><result>ok</result></camrply>"
    }
}
