package dev.daniil.iris.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Runs a session against a real HTTP server that behaves like a camera. */
class CameraSessionTest {
    private lateinit var server: HttpServer
    private val queries = CopyOnWriteArrayList<String>()
    private val inFlight = AtomicInteger()
    private val maxInFlight = AtomicInteger()

    @Volatile private var approved = true
    @Volatile private var accessError: String? = null
    @Volatile private var stateReply = STATE_OK
    @Volatile private var httpStatus = 200

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/cam.cgi") { ex ->
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            val q = ex.requestURI.rawQuery
            queries += q
            val body = when {
                "accctrl" in q && accessError != null -> "<camrply><result>$accessError</result></camrply>"
                "accctrl" in q && approved -> "ok,G80-AB12CD,remote,encrypted"
                "accctrl" in q -> "ok_under_research_no_msg,,remote,encrypted"
                else -> { Thread.sleep(20); stateReply }
            }.toByteArray()
            inFlight.decrementAndGet()
            ex.sendResponseHeaders(httpStatus, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After fun stop() = server.stop(0)

    private fun camera(address: String = "127.0.0.1:${server.address.port}") = CamCgi(address, HttpTransport(300))
    private fun session(camera: CamCgi = camera()) =
        CameraSession(camera, "4D454930-0100-1000-8001-0123456789AB", "My phone", keepAliveMs = 30, retryMs = 20)

    private fun check(session: CameraSession, block: suspend () -> Unit) = runBlocking {
        val job = launch { session.run() }
        try { withTimeout(5_000) { block() } } finally { job.cancel() }
    }

    @Test fun `connects and reads the status`() {
        val session = session()
        check(session) {
            val connected = session.state.first { it is SessionState.Connected } as SessionState.Connected
            assertEquals("G80-AB12CD", connected.cameraName)
            assertEquals(CameraStatus("3/3", "rec", 412, false), connected.status)
        }
        assertTrue("name must be escaped: ${queries[0]}", "value2=My+phone" in queries[0])
    }

    @Test fun `waits for the yes on the camera screen`() {
        approved = false
        val session = session()
        check(session) {
            session.state.first { it is SessionState.WaitingForApproval }
            approved = true
            session.state.first { it is SessionState.Connected }
        }
    }

    @Test fun `keeps sending keep-alives`() {
        val session = session()
        check(session) {
            session.state.first { it is SessionState.Connected }
            while (queries.count { "getstate" in it } < 5) kotlinx.coroutines.delay(10)
        }
        assertEquals("paired once only", 1, queries.count { "accctrl" in it })
    }

    @Test fun `a short busy spell does not cost us the connection`() {
        val session = session()
        check(session) {
            session.state.first { it is SessionState.Connected }
            stateReply = "<camrply><result>err_busy</result></camrply>"
            session.state.first { it is SessionState.Unstable }
            stateReply = STATE_OK
            session.state.first { it is SessionState.Connected }
        }
        assertEquals(1, queries.count { "accctrl" in it })
    }

    @Test fun `pairs again after the camera disappears and returns`() {
        val session = session()
        check(session) {
            session.state.first { it is SessionState.Connected }
            httpStatus = 500
            session.state.first { it is SessionState.Searching }
            httpStatus = 200
            session.state.first { it is SessionState.Connected }
        }
        assertTrue(queries.count { "accctrl" in it } >= 2)
    }

    @Test fun `shows the code when refused, and keeps trying`() {
        accessError = "err_unsuitable_app"
        val session = session()
        check(session) {
            session.state.first { it == SessionState.Refused("err_unsuitable_app") }
            accessError = null
            session.state.first { it is SessionState.Connected }
        }
    }

    @Test fun `nobody at the address`() {
        val session = session(camera("127.0.0.1:1"))
        check(session) { session.state.first { it is SessionState.Searching && it.problem != null } }
    }

    @Test fun `commands never overlap`() = runBlocking {
        val camera = camera()
        List(8) { launch { camera.status() } }.forEach { it.join() }
        assertEquals(1, maxInFlight.get())
    }

    private companion object {
        const val STATE_OK = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><camrply><result>ok</result><state>" +
            "<batt>3/3</batt><cammode>rec</cammode><remaincapacity>412</remaincapacity><rec>off</rec></state></camrply>"
    }
}
