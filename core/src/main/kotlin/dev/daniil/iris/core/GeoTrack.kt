package dev.daniil.iris.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class TrackPoint(val timeMs: Long, val latitude: Double, val longitude: Double, val altitude: Double?)

/**
 * Where you were, and when. The camera compares the time of each photo with the track and
 * writes the matching position into the photo itself.
 *
 * The format is 8 bytes of header and then 16 bytes per point, all numbers little endian:
 *
 *   seconds since 6 January 1980 (4)   latitude x 10 million (4)   longitude x 10 million (4)
 *   altitude in metres (2)   'A' for a position or 'V' for "the track stops here" (1)   0 (1)
 *
 * 1980 because that is when GPS time starts.
 */
object GeoTrack {
    private const val GPS_EPOCH_SECONDS = 315_964_800L
    private const val UNKNOWN = Int.MAX_VALUE
    private const val BOUNDARY = "xyzxyz"
    const val CONTENT_TYPE = "multipart/form-data; boundary=$BOUNDARY"

    /** A gap longer than [maxGapMs] ends a piece of track, so photos from the gap get no position. */
    fun encode(points: List<TrackPoint>, maxGapMs: Long = 15 * 60_000): ByteArray {
        require(points.isNotEmpty()) { "The track is empty" }
        val sorted = points.sortedBy { it.timeMs }.distinctBy { it.timeMs / 1000 }
        val records = ByteArrayOutputStream()
        var count = 0
        fun record(timeMs: Long, latitude: Int, longitude: Int, altitude: Short, flag: Char) {
            val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((timeMs / 1000 - GPS_EPOCH_SECONDS).toInt())
                .putInt(latitude).putInt(longitude).putShort(altitude)
                .put(flag.code.toByte()).put(0)
            records.write(bytes.array())
            count++
        }
        sorted.forEachIndexed { i, p ->
            val altitude = (p.altitude ?: 0.0).coerceIn(-30_000.0, 30_000.0).toInt().toShort()
            record(p.timeMs, (p.latitude * 1e7).toInt(), (p.longitude * 1e7).toInt(), altitude, 'A')
            val next = sorted.getOrNull(i + 1)
            if (next == null || next.timeMs - p.timeMs > maxGapMs) {
                record(p.timeMs + 1000, UNKNOWN, UNKNOWN, Short.MAX_VALUE, 'V')
            }
        }
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(count).array()
        return header + records.toByteArray()
    }

    /** Wraps the track the way a web form wraps an uploaded file, which is what the camera expects. */
    fun form(track: ByteArray): ByteArray {
        val head = listOf(
            "--$BOUNDARY",
            "Content-Disposition: form-data; name=\"filename\"; filename=\"bindata.bin\"",
            "Content-Type: application/octet-stream",
            "Content-Transfer-Encoding: binary",
            "Content-Length: ${track.size}",
            "", "",
        ).joinToString("\r\n")
        return head.toByteArray() + track + "--$BOUNDARY--".toByteArray()
    }

    /** The phone's time as the camera wants it: UTC, then the time zone without summer time. */
    fun clock(nowMs: Long, zoneOffsetMs: Int): String {
        val utc = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(nowMs))
        val minutes = zoneOffsetMs / 60_000
        val sign = if (minutes < 0) '-' else '+'
        return utc + sign + "%02d%02d".format(Math.abs(minutes) / 60, Math.abs(minutes) % 60)
    }

    /** For programs such as darktable, which can use it for the RAW files. */
    fun gpx(points: List<TrackPoint>, maxGapMs: Long = 15 * 60_000): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Iris\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk>\n<trkseg>\n")
        var previous: TrackPoint? = null
        for (p in points.sortedBy { it.timeMs }) {
            previous?.let { if (p.timeMs - it.timeMs > maxGapMs) append("</trkseg>\n<trkseg>\n") }
            append("<trkpt lat=\"${p.latitude}\" lon=\"${p.longitude}\">")
            p.altitude?.let { append("<ele>$it</ele>") }
            append("<time>${Instant.ofEpochSecond(p.timeMs / 1000)}</time></trkpt>\n")
            previous = p
        }
        append("</trkseg>\n</trk>\n</gpx>\n")
    }
}
