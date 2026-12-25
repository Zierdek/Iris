package dev.daniil.iris.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GeoTrackTest {
    private val noon = 1_798_200_000_000 // 25 December 2026, 12:00 UTC
    private fun at(minutes: Int, latitude: Double = 50.0647) = TrackPoint(noon + minutes * 60_000L, latitude, 19.945, 219.7)

    @Test fun `one point and an end marker`() {
        val data = ByteBuffer.wrap(GeoTrack.encode(listOf(at(0)))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8 + 2 * 16, data.capacity())
        assertEquals(1, data.getInt(0))
        assertEquals(2, data.getInt(4))
        assertEquals(noon / 1000 - 315_964_800, data.getInt(8).toLong())
        assertEquals(500_647_000, data.getInt(12))
        assertEquals(199_450_000, data.getInt(16))
        assertEquals(219, data.getShort(20).toInt())
        assertEquals('A'.code, data.get(22).toInt())
        assertEquals('V'.code, data.get(38).toInt())
        assertEquals(Int.MAX_VALUE, data.getInt(28))
    }

    @Test fun `a long break splits the track`() {
        val data = ByteBuffer.wrap(GeoTrack.encode(listOf(at(0), at(5), at(60)))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("three points and two end markers", 5, data.getInt(4))
        assertEquals(1, Regex("</trkseg>\\s*<trkseg>").findAll(GeoTrack.gpx(listOf(at(0), at(5), at(60)))).count())
    }

    @Test fun `south and west are negative`() {
        val data = ByteBuffer.wrap(GeoTrack.encode(listOf(at(0, latitude = -33.5)))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-335_000_000, data.getInt(12))
    }

    @Test fun `clock is UTC with the zone behind it`() {
        assertEquals("20261225120000+0100", GeoTrack.clock(noon, 3_600_000))
        assertEquals("20261225120000-0330", GeoTrack.clock(noon, -12_600_000))
    }

    @Test fun `gpx has times and heights`() {
        val gpx = GeoTrack.gpx(listOf(at(0)))
        assertTrue(gpx, "<trkpt lat=\"50.0647\" lon=\"19.945\"><ele>219.7</ele><time>2026-12-25T12:00:00Z</time>" in gpx)
    }
}
