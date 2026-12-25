package dev.daniil.iris.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class LiveViewTest {
    private val jpeg = byteArrayOf(-1, -40, -1, -37, 1, 2, 3, -1, -39)
    private fun packet(header: String) = header.chunked(2).map { it.toInt(16).toByte() }.toByteArray() + jpeg

    @Test fun `reads a real GX800 header`() {
        val data = packet(GX800)
        val frame = LiveFrame.parse(data, data.size)!!
        assertArrayEquals(jpeg, frame.jpeg)
        assertEquals(FrameInfo(aperture = 925, shutter = 755, focalLengthMm = 12, dial = 2), frame.info)
        assertEquals("f/3.5", Exposure.apertureLabel(925))
        assertEquals("1/8", Exposure.shutterLabel(755))
    }

    @Test fun `reads a real G81 header with two focus boxes and a manual lens`() {
        val data = packet(G81)
        val frame = LiveFrame.parse(data, data.size)!!
        assertArrayEquals(jpeg, frame.jpeg)
        val boxes = listOf(FocusBox(0.469f, 0.459f, 0.531f, 0.542f, 4, 0x3C3C3C), FocusBox(0.49f, 0.292f, 0.652f, 0.433f, 1, 0xFFFFFF))
        assertEquals(FrameInfo(aperture = null, shutter = 341, focalLengthMm = null, dial = 2, boxes = boxes), frame.info)
        assertEquals(1, frame.info!!.boxes.count { it.isFocusArea })
        assertEquals(false, frame.info!!.isMagnified)
    }

    @Test fun `skips damaged packets`() {
        assertNull(LiveFrame.parse(ByteArray(20), 20))
        assertNull(LiveFrame.parse(ByteArray(500), 500))
        assertNull(LiveFrame.parse(packet(GX800), 100))
    }

    @Test fun `receives frames, asks again after silence, and stops the stream`() = runBlocking {
        val asked = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/cam.cgi") { ex ->
            val q = ex.requestURI.query
            asked += q
            val ok = "<camrply><result>ok</result></camrply>".toByteArray()
            ex.sendResponseHeaders(200, ok.size.toLong()); ex.responseBody.use { it.write(ok) }
            if ("startstream" in q) DatagramSocket().use { out ->
                val data = packet(GX800)
                repeat(3) { out.send(DatagramPacket(data, data.size, InetAddress.getByName("127.0.0.1"), 49288)) }
            }
        }
        server.start()
        try {
            var frames = 0
            val camera = CamCgi("127.0.0.1:${server.address.port}", HttpTransport(1000, 1))
            val job = launch { LiveView(camera, { DatagramSocket(it) }, port = 49288, silenceMs = 100).run { frames++ } }
            withTimeout(5000) { while (asked.count { "startstream" in it } < 2 || frames < 6) delay(10) }
            job.cancelAndJoin()
            assertEquals("mode=stopstream", asked.last())
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        const val GX800 = "3c6401000000000000020000a1b2c30021ffffffffffffffffffffffffff0092000a000a0001feffffff01010040ba0009000100039d0100039d01000e000100fa00010002f3010000010100000101000001010000000c00ff012a4d0200000700010000001b000501000401000800000000000002000000010000010f00001d020000000000000000ff00000000000000000000000000000000000000000000000000000000000000000000010000000100"
        const val G81 = "6e4101000000000000020000d4e5f60021ffffffffffffffffffffffffff00b2000a000a0001feffffff01010000f80201d501cb0213021e3c3c3c040000000001ea0124028c01b1ffffff0100000000090001007fff01007fff01000e000100fa00010001550100000101000001010000010100ff000000ff012a4d0200000100010000002e000501000400000000000000000002000000000000050e000000000000000000000000ff00000000000000000000000000000000000000000000000000000000000000000000010000000100"
    }
}
