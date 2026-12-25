package dev.daniil.iris.core

import kotlin.math.abs

/**
 * The camera counts aperture and shutter speed in stops, in steps of 1/256. One stop is always
 * twice or half the light, so counting stops makes the arithmetic plain adding and subtracting:
 *
 *   aperture  f/1 = 0,  f/1.4 = 256,  f/2 = 512,  f/2.8 = 768 ...
 *   shutter   1 s = 0,  1/2 = 256,  1/4 = 512 ... and 2 s = -256
 */
object Exposure {
    private val APERTURES = linkedMapOf(
        0 to "1.0", 86 to "1.1", 171 to "1.2", 256 to "1.4", 342 to "1.6", 392 to "1.7", 427 to "1.8", 512 to "2.0",
        598 to "2.2", 683 to "2.5", 768 to "2.8", 854 to "3.2", 938 to "3.5", 1024 to "4.0", 1110 to "4.5",
        1195 to "5.0", 1280 to "5.6", 1366 to "6.3", 1451 to "7.1", 1536 to "8", 1622 to "9", 1707 to "10",
        1792 to "11", 1878 to "13", 1963 to "14", 2048 to "16", 2134 to "18", 2219 to "20", 2304 to "22",
    )
    private val SHUTTERS = linkedMapOf(
        -1536 to "60 s", -1450 to "50 s", -1365 to "40 s", -1280 to "30 s", -1194 to "25 s", -1109 to "20 s",
        -1024 to "15 s", -938 to "13 s", -853 to "10 s", -768 to "8 s", -682 to "6 s", -600 to "5 s", -512 to "4 s",
        -426 to "3.2 s", -341 to "2.5 s", -256 to "2 s", -170 to "1.6 s", -85 to "1.3 s", 0 to "1 s",
        86 to "1/1.3", 171 to "1/1.6", 256 to "1/2", 342 to "1/2.5", 427 to "1/3.2", 512 to "1/4", 598 to "1/5",
        683 to "1/6", 768 to "1/8", 854 to "1/10", 939 to "1/13", 1024 to "1/15", 1110 to "1/20", 1195 to "1/25",
        1280 to "1/30", 1366 to "1/40", 1451 to "1/50", 1536 to "1/60", 1622 to "1/80", 1707 to "1/100",
        1792 to "1/125", 1878 to "1/160", 1963 to "1/200", 2048 to "1/250", 2134 to "1/320", 2219 to "1/400",
        2304 to "1/500", 2390 to "1/640", 2475 to "1/800", 2560 to "1/1000", 2646 to "1/1300", 2731 to "1/1600",
        2816 to "1/2000", 2902 to "1/2500", 2987 to "1/3200", 3072 to "1/4000", 3158 to "1/5000", 3243 to "1/6400",
        3328 to "1/8000", 3414 to "1/10000", 3499 to "1/13000", 3584 to "1/16000",
    )

    fun apertureLabel(value: Int) = "f/" + APERTURES.nearest(value)
    fun shutterLabel(value: Int) = SHUTTERS.nearest(value)

    fun apertures(widest: Int, smallest: Int): List<Choice> {
        val steps = APERTURES.keys.filter { it > widest + 20 && it <= smallest }
        // The widest setting of a lens is often between two steps, so it gets its own entry.
        return (listOf(widest) + steps).map { Choice(apertureLabel(it), "focal", "$it/256") }
    }

    fun shutters(fastest: Int, slowest: Int): List<Choice> =
        SHUTTERS.keys.filter { it in slowest..fastest }.map { Choice(shutterLabel(it), "shtrspeed", "$it/256") }

    private fun Map<Int, String>.nearest(value: Int) = getValue(keys.minBy { abs(it - value) })
}
