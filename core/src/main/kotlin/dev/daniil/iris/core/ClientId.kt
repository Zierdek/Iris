package dev.daniil.iris.core

import kotlin.random.Random

/**
 * The camera remembers phones by an id shaped like the ones Panasonic's app sends:
 * a fixed prefix plus 12 hex digits. Make one per install and keep it, because
 * a new id looks like a new phone and has to be approved again.
 */
object ClientId {
    private const val PREFIX = "4D454930-0100-1000-8001-"

    fun create(random: Random = Random.Default): String =
        PREFIX + (1..12).joinToString("") { "0123456789ABCDEF"[random.nextInt(16)].toString() }
}
