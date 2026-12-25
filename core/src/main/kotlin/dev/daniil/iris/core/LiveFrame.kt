package dev.daniil.iris.core

/** A box the camera draws on its own screen, such as the focus area. Positions run from 0 to 1. */
data class FocusBox(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val kind: Int,
    /** 0xRRGGBB, as the camera itself draws it, usually white, green when sharp and red when it failed. */
    val color: Int = 0xFFFFFF,
) {
    /** The camera is showing its focus magnifier. */
    val isMagnifier get() = kind in 5..7
    val isFocusArea get() = kind in 1..3
}

/** What the camera writes in front of every live view picture. */
data class FrameInfo(
    /** In 1/256 of a stop, see [Exposure]. Null for lenses without electronics. */
    val aperture: Int?,
    val shutter: Int?,
    val focalLengthMm: Int?,
    /** The mode dial as a number: 1 is P, 2 is A, 3 is S, 4 is M. It becomes 5 while recording video. */
    val dial: Int,
    val boxes: List<FocusBox> = emptyList(),
) {
    val isMagnified get() = dial == 0xFF || boxes.any { it.isMagnifier }

    /** Creative Video, the mode in which bigger models let you set exposure for video by hand. */
    val isCreativeVideo get() = dial in 0x3c..0x3f
    val isRecording get() = dial == 5
}

/**
 * One UDP packet is one picture: a header, then an ordinary JPEG.
 *
 *   byte 30-31  how long the rest of the header is, counted from byte 32
 *   byte 46     tells how big one focus box entry is
 *   byte 47     how many focus boxes follow, starting at byte 48. One box is four coordinates
 *               of two bytes, a colour of three bytes, and one byte for the kind of box
 *   then        aperture, shutter speed, focal length and so on
 *
 * The number of focus boxes changes all the time, so everything after them moves around.
 */
class LiveFrame private constructor(val jpeg: ByteArray, val info: FrameInfo?) {
    companion object {
        fun parse(packet: ByteArray, length: Int): LiveFrame? {
            fun byte(i: Int) = packet[i].toInt() and 0xFF
            fun short(i: Int) = ((byte(i) shl 8) or byte(i + 1)).toShort().toInt()

            if (length < 48) return null
            val start = 32 + ((byte(30) shl 8) or byte(31))
            // Every JPEG starts with FF D8. If it is not where the header says, skip the frame.
            if (start + 2 > length || byte(start) != 0xFF || byte(start + 1) != 0xD8) return null

            val boxSize = if (byte(46) == 0xFF) 12 else 16
            val boxes = byte(47) * boxSize
            val info = if (boxes + 93 < start) {
                FrameInfo(
                    aperture = short(boxes + 56).takeIf { it in -512..4096 },
                    shutter = short(boxes + 68).takeIf { it in -4096..8192 },
                    focalLengthMm = short(boxes + 85).takeIf { it > 0 },
                    dial = byte(boxes + 92),
                    boxes = List(byte(47)) { i ->
                        val at = 48 + i * boxSize
                        FocusBox(
                            short(at) / 1000f, short(at + 2) / 1000f, short(at + 4) / 1000f, short(at + 6) / 1000f,
                            kind = byte(at + 11),
                            color = (byte(at + 8) shl 16) or (byte(at + 9) shl 8) or byte(at + 10),
                        )
                    },
                )
            } else {
                null
            }
            return LiveFrame(packet.copyOfRange(start, length), info)
        }
    }
}

val FrameInfo.apertureLabel: String? get() = aperture?.let(Exposure::apertureLabel)
val FrameInfo.shutterLabel: String? get() = shutter?.let(Exposure::shutterLabel)
