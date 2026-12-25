package dev.daniil.iris.core

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.random.Random

/** Runs the real receiver, the same script that goes on the NAS. */
class NasClientTest {
    private val token = "abcdefgh23456789"
    private val folder = Files.createTempDirectory("iris").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private lateinit var receiver: Process
    private val nas = NasClient("127.0.0.1:$port", token, 2_000)
    private val photo = Random(2).nextBytes(3_000_000)

    private fun upload(data: ByteArray = photo, name: String = "P1000001.RW2", breakAt: Int? = null) =
        Upload("GX800", name, data.size.toLong()) {
            // The first time it is read for the checksum, so only the second time may break.
            if (breakAt != null && opened++ > 0) Breaking(data, breakAt) else ByteArrayInputStream(data)
        }
    private var opened = 0

    private class Breaking(data: ByteArray, private val at: Int) : InputStream() {
        private val inner = ByteArrayInputStream(data)
        private var count = 0
        override fun read() = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (count >= at) throw IOException("signal lost")
            return inner.read(b, off, len).also { count += it }
        }
    }

    @Before fun start() {
        val script = listOf("nas/iris_receiver.py", "../nas/iris_receiver.py").map(::File).first { it.exists() }
        val command = ProcessBuilder("python3", script.path, folder.path, "--listen", "127.0.0.1", "--port", "$port")
        command.environment()["IRIS_TOKEN"] = token
        receiver = try { command.redirectErrorStream(true).start() } catch (e: IOException) {
            assumeTrue("needs python3", false); throw e
        }
        receiver.inputStream.bufferedReader().readLine() // "Iris receiver on ..."
        Thread { receiver.inputStream.readBytes() }.apply { isDaemon = true }.start()
        for (i in 1..50) try { java.net.Socket("127.0.0.1", port).close(); break } catch (e: IOException) { Thread.sleep(50) }
    }

    @After fun stop() {
        receiver.destroy()
        folder.deleteRecursively()
    }

    private fun stored(name: String) = File(folder, "GX800/$name")
    private fun leftovers() = File(folder, ".partial").list()!!.toList()

    @Test fun `sends a file`() = runBlocking {
        assertTrue(nas.check() > 0)
        val seen = mutableListOf<Long>()
        nas.upload(upload()) { seen += it }
        assertArrayEquals(photo, stored("P1000001.RW2").readBytes())
        assertEquals(photo.size.toLong(), seen.last())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `carries on where it stopped`() = runBlocking {
        try { nas.upload(upload(breakAt = 1_500_000)); fail() } catch (e: IOException) { }
        Thread.sleep(300)
        assertTrue("nothing half finished in the folder", !stored("P1000001.RW2").exists())
        var first = -1L
        nas.upload(upload()) { if (first < 0) first = it }
        assertTrue("started at $first", first > 1_000_000)
        assertArrayEquals(photo, stored("P1000001.RW2").readBytes())
    }

    @Test fun `sending twice changes nothing`() = runBlocking {
        nas.upload(upload())
        var sent = false
        nas.upload(upload()) { sent = true }
        assertTrue(!sent)
        assertEquals(listOf("P1000001.RW2"), File(folder, "GX800").list()!!.toList())
    }

    @Test fun `never overwrites a different photo with the same name`() = runBlocking {
        nas.upload(upload())
        val other = Random(3).nextBytes(photo.size)
        nas.upload(upload(other))
        assertArrayEquals(photo, stored("P1000001.RW2").readBytes())
        assertArrayEquals(other, stored("P1000001-2.RW2").readBytes())
    }

    @Test fun `refuses a wrong token`() = runBlocking {
        try { NasClient("127.0.0.1:$port", "wrong", 2_000).check(); fail() } catch (e: NasRefusedException) { assertEquals(401, e.code) }
    }

    @Test fun `refuses names that point elsewhere`() = runBlocking {
        for (name in listOf("..%2F..%2Fevil.JPG", "../evil.JPG", "x.sh", ".hidden.JPG")) {
            try { nas.upload(upload(ByteArray(10), name)); fail(name) } catch (e: NasRefusedException) { assertEquals(404, e.code) }
        }
        assertTrue(!File(folder.parentFile, "evil.JPG").exists())
    }

    @Test fun `two at once end up as one good file`() = runBlocking {
        val both = List(2) { async { try { nas.upload(Upload("GX800", "P1000001.RW2", photo.size.toLong()) { ByteArrayInputStream(photo) }) } catch (e: IOException) { } } }
        both.forEach { it.await() }
        nas.upload(upload())
        assertArrayEquals(photo, stored("P1000001.RW2").readBytes())
        assertEquals(1, File(folder, "GX800").list()!!.size)
    }
}
