package dev.daniil.iris.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses the menus that two real cameras sent. */
class CameraMenuTest {
    private fun file(name: String) = javaClass.getResource("/$name.xml")!!.readText()

    private val gx800 = CameraMenu(file("gx800-allmenu")).settings(
        file("gx800-curmenu"),
        ExposureLimits.parse("ok,2304/256,925/256,3584/256,-1536/256,0,off,32,12,on,128/1024,on"),
        FrameInfo(925, 755, 12, 2),
    )
    private val g81 = CameraMenu(file("g81-allmenu")).settings(
        file("g81-curmenu"),
        ExposureLimits.parse("ok,2304/256,32767/256,3584/256,-1536/256,0,off,0,0,off,0/0,off,off"),
        FrameInfo(null, 341, null, 2),
    )
    private fun List<Setting>.get(name: String) = single { it.name == name }

    @Test fun `GX800 in aperture mode`() {
        val aperture = gx800.get(CameraMenu.APERTURE)
        assertEquals("f/3.5", aperture.current)
        assertEquals(Choice("f/3.5", "focal", "925/256"), aperture.choices.first())
        assertEquals("f/4.0", aperture.choices[1].label)
        assertEquals("f/22", aperture.choices.last().label)
        assertTrue("the camera picks the shutter speed itself", gx800.none { it.name == CameraMenu.SHUTTER })
        assertEquals("i.ISO", gx800.get("ISO").current)
        assertEquals("Daylight", gx800.get("White balance").current)
        assertTrue(CameraMenu.canAutofocus(file("gx800-curmenu")))
    }

    @Test fun `keeps manual exposure on screen while recording`() {
        val before = listOf(Setting("Shutter", "1/50", emptyList()), Setting("ISO", "200", emptyList()))
        val now = listOf(Setting("ISO", "400", emptyList()), Setting("EV", "0", emptyList()))
        val shown = CameraMenu.keepDuringRecording(before, now)
        assertEquals(listOf("Shutter" to "1/50", "ISO" to "400", "EV" to "0"), shown.map { it.name to it.current })
    }

    @Test fun `tells Creative Video on the G81 from photo mode by its shutter range`() {
        val video = "ok,2304/256,925/256,3584/256,1195/256,0,off,32,12,on,128/1024,on,off"
        assertTrue(ExposureLimits.parse(video)!!.isForVideo)
        assertFalse(ExposureLimits.parse(video.replace("1195", "-1536"))!!.isForVideo)
        val limits = ExposureLimits.parse(video)!!
        val shutters = Exposure.shutters(limits.fastest, limits.slowest)
        assertEquals("1/25", shutters.first().label)
        assertTrue(shutters.any { it == Choice("1/50", "shtrspeed", "1451/256") })
    }

    @Test fun `Bulb in M mode is not mistaken for video`() {
        val limits = ExposureLimits.parse("ok,2304/256,925/256,3584/256,16384/256,0,off,32,12,on,128/1024,on,off")!!
        assertFalse(limits.isForVideo)
        assertEquals("60 s", Exposure.shutters(limits.fastest, limits.slowest).first().label)
    }

    @Test fun `white balance in Kelvin`() {
        val kelvin = gx800.get("Kelvin")
        assertEquals("Daylight is chosen, so no temperature is", null, kelvin.current)
        assertEquals(Choice("5600 K", "whitebalance", "color_temp", "5600"), kelvin.choices.single { it.label == "5600 K" })
        val chosen = file("gx800-curmenu").replace("""_whitebalance" enable="yes" value="daylight"""", """_whitebalance" enable="yes" value="color_temp"""")
        assertEquals("3900 K", CameraMenu(file("gx800-allmenu")).settings(chosen, null, null).get("Kelvin").current)
    }

    @Test fun `drive mode on the GX800, but not on the G81 with its own dial`() {
        val drive = gx800.get(CameraMenu.DRIVE)
        assertEquals("Single", drive.current)
        assertEquals(listOf("Single", "Burst H", "Burst M", "Burst L", "2 s timer", "10 s timer"), drive.choices.map { it.label })
        assertEquals(Choice("Burst H", "drivemode", "burst", "h"), drive.choices[1])
        assertTrue(g81.none { it.name == CameraMenu.DRIVE })
        assertFalse(CameraMenu.isBurst(file("gx800-curmenu")))
        assertTrue(CameraMenu.isBurst(file("gx800-curmenu").replace("""active="yes" value="normal"""", """active="yes" value="burst"""")))
    }

    @Test fun `summary shows why the G81 has no 4K Photo button`() {
        val line = CameraMenu.summary(file("g81-curmenu"))
        assertTrue(line, "4kphoto=no" in line && "aperture=yes" in line && "f_and_ss=no" in line)
    }

    @Test fun `G81 with a manual lens`() {
        assertTrue(g81.none { it.name == CameraMenu.APERTURE })
        assertTrue("no autofocus without electronics", g81.none { it.name == "AF area" })
        assertFalse(CameraMenu.canAutofocus(file("g81-curmenu")))
        val ev = g81.get("EV")
        assertEquals("-1/3", ev.current)
        assertEquals("-5", ev.choices.first().label)
        assertEquals("+5", ev.choices.last().label)
        val iso = g81.get("ISO").choices
        assertTrue(iso.any { it == Choice("400", "iso", "400") })
        assertTrue("125 is switched off in full ISO steps", iso.none { it.value == "125" })
        assertEquals("RAW+Fine", g81.get("Quality").current)
    }
}
