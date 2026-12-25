package dev.daniil.iris.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Commands that take more than one step, against a small camera with a real GX800 menu. */
class CamCgiTest {
    private lateinit var server: HttpServer
    private val asked = CopyOnWriteArrayList<String>()
    private val commands get() = asked.filter { "getinfo" !in it }
    private val log = CopyOnWriteArrayList<String>()

    @Volatile private var menu = javaClass.getResource("/gx800-curmenu.xml")!!.readText()
    @Volatile private var refuses = setOf<String>()
    /** How often the camera says ok to a temperature without doing anything. */
    @Volatile private var ignores = 0

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/cam.cgi") { ex ->
            val q = ex.requestURI.query
            asked += q
            val refused = refuses.any { it in q }
            if (!refused) obey(q)
            val body = when {
                "curmenu" in q -> menu
                refused -> "<camrply><result>err_param</result></camrply>"
                else -> "<camrply><result>ok</result></camrply>"
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After fun stop() = server.stop(0)

    private fun obey(q: String) {
        val chosen = Regex("(menu_item_id_whitebalance\" enable=\"yes\" value=\")[^\"]*")
        val kelvin = q.substringAfter("value=color_temp&value2=", "")
        if ("value=color_temp" in q && kelvin.isEmpty()) menu = menu.replace(chosen, "$1color_temp")
        // This camera only takes the number when a temperature is chosen already.
        if (kelvin.isNotEmpty() && chosen.find(menu)!!.value.endsWith("color_temp") && ignores-- <= 0) {
            menu = menu.replace("option2=\"3900\"", "option2=\"$kelvin\"")
        }
    }

    private val camera by lazy { CamCgi("127.0.0.1:${server.address.port}", HttpTransport(1000, 1), log::add) }

    @Test fun `chooses colour temperature first and then the number`() = runBlocking {
        assertEquals(5600, camera.setKelvin(5600))
        assertEquals(
            listOf(
                "mode=setsetting&type=whitebalance&value=color_temp",
                "mode=setsetting&type=whitebalance&value=color_temp&value2=5600",
            ),
            commands,
        )
    }

    @Test fun `skips the first step when a temperature is in use already`() = runBlocking {
        camera.setKelvin(3900)
        asked.clear()
        assertEquals(3900, camera.setKelvin(3900))
        assertEquals(1, commands.size)
    }

    @Test fun `tries again when the camera says ok and does nothing`() = runBlocking {
        ignores = 1
        assertEquals(5600, camera.setKelvin(5600))
    }

    @Test fun `tells the truth when a temperature is refused`() = runBlocking {
        refuses = setOf("value2=5600")
        assertEquals("the camera keeps its own number", 3900, camera.setKelvin(5600))
        refuses = setOf("color_temp")
        menu = javaClass.getResource("/gx800-curmenu.xml")!!.readText()
        assertEquals("the camera keeps its preset", null, camera.setKelvin(5600))
        assertTrue(log.toString(), log.any { "color_temp 5600 -> err_param" in it })
    }

    @Test fun `switches to Touch AF, touches and lets go`() = runBlocking {
        camera.focusOn(0.25f, 0.75f, inTouchAf = false)
        val touch = listOf(
            "mode=camctrl&type=touch&value=250/750&value2=on",
            "mode=camctrl&type=touch&value=250/750&value2=off",
        )
        assertEquals(listOf("mode=setsetting&type=afmode&value=touch_af") + touch, commands)
        asked.clear()
        camera.focusOn(0.25f, 0.75f, inTouchAf = true)
        assertEquals(touch, commands)
    }

    @Test fun `focuses with half a press when there is no Touch AF`() = runBlocking {
        refuses = setOf("touch_af", "value2=off")
        camera.focusOn(0.5f, 0.5f, inTouchAf = false)
        assertEquals("mode=camcmd&value=oneshot_af", commands.last())
    }

    @Test fun `keeps the phone's id and name out of the log`() = runBlocking {
        camera.requestAccess("4D454930-0100-1000-8001-0123456789AB", "My phone")
        assertFalse(log.toString(), log.any { "0123456789AB" in it || "My phone" in it })
    }

    @Test fun `knows when Touch AF is on`() {
        assertFalse(CameraMenu.isTouchAf(menu))
        val touched = menu.replace("menu_item_id_afmode\" enable=\"yes\" value=\"49area", "menu_item_id_afmode\" enable=\"yes\" value=\"touch_af")
        assertTrue(CameraMenu.isTouchAf(touched))
        val all = javaClass.getResource("/gx800-allmenu.xml")!!.readText()
        assertEquals("Touch AF", CameraMenu(all).settings(touched, null, null).single { it.name == "AF area" }.current)
    }
}
