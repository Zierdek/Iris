package dev.daniil.iris.core

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/** Something you can pick. Choosing it sends mode=setsetting&type=[type]&value=[value]&value2=[value2]. */
data class Choice(val label: String, val type: String, val value: String, val value2: String? = null) {
    /** The colour temperature this stands for. Those need more than one command, see [CamCgi.setKelvin]. */
    val kelvin: Int? get() = if (type == "whitebalance" && value == "color_temp") value2?.toIntOrNull() else null
}

data class Setting(val name: String, val current: String?, val choices: List<Choice>)

/** What the attached lens and the shutter can do, in the units of [Exposure]. */
data class ExposureLimits(val smallest: Int, val widest: Int, val fastest: Int, val slowest: Int) {
    /** An adapted manual lens has no electronics and reports 127.99 stops as its widest. */
    val lensHasAperture get() = widest < smallest

    /** Exposures of a second and longer make no sense in video, so there the G81 stops at 1/25. */
    val isForVideo get() = slowest > 0

    companion object {
        /** From getinfo&type=lens: "ok,2304/256,925/256,3584/256,-1536/256,0,off,32,12,..." */
        fun parse(reply: String): ExposureLimits? {
            val numbers = reply.trim().split(',').drop(1).take(4).mapNotNull { it.substringBefore('/').toIntOrNull() }
            if (numbers.size != 4) return null
            // In M the slowest speed can be 16384, which stands for Bulb. The longest time that
            // you can choose is still a minute.
            val slowest = if (numbers[3] > numbers[2]) -1536 else numbers[3]
            return ExposureLimits(numbers[0], numbers[1], numbers[2], slowest)
        }
    }
}

/**
 * The camera describes its own menu in two documents:
 *
 *   allmenu  everything this model has, with a label and the command for each choice. Never changes.
 *   curmenu  what is chosen now, and what is allowed in the current mode. Changes all the time.
 *
 * Putting the two together gives exactly the choices that will work, without a list of camera
 * models anywhere in this app.
 */
class CameraMenu(allMenu: String) {
    private class Entry(val id: String, val label: String, val type: String, val value: String)

    private class DriveEntry(val parent: String, val choice: Choice)

    private val entries: Map<String, List<Entry>>
    private val driveEntries: List<DriveEntry>

    init {
        val root = xml(allMenu)
        val english = root.all("language").firstOrNull { it.getAttribute("code") == "en" }
        val labels = english?.all("title")?.associate { it.getAttribute("id") to it.textContent }.orEmpty()
        entries = root.all("item").filter { it.getAttribute("id") in SHOWN }.associate { setting ->
            val choices = setting.children("group").flatMap { it.children("item") }.filter {
                // The ones with a second value get their own setting, see kelvin() and drive().
                it.getAttribute("cmd_mode") == "setsetting" && !it.hasAttribute("cmd_value2")
            }
            setting.getAttribute("id") to choices.map {
                Entry(
                    id = it.getAttribute("id"),
                    label = labels[it.getAttribute("title_id")] ?: it.getAttribute("cmd_value"),
                    type = it.getAttribute("cmd_type"),
                    value = it.getAttribute("cmd_value"),
                )
            }
        }
    }

    init {
        val items = xml(allMenu).all("item").associateBy { it.getAttribute("id") }
        val names = linkedMapOf(
            "1shoot" to "Single", "burst_sh" to "Burst SH", "burst_h" to "Burst H", "burst_m" to "Burst M",
            "burst_l" to "Burst L", "selftimer_2sec" to "2 s timer", "selftimer_10sec" to "10 s timer",
        )
        driveEntries = names.mapNotNull { (name, label) ->
            val item = items["menu_item_id_$name"] ?: return@mapNotNull null
            val choice = Choice(
                label, item.getAttribute("cmd_type"), item.getAttribute("cmd_value"),
                item.getAttribute("cmd_value2").ifEmpty { null },
            )
            DriveEntry("menu_item_id_" + name.substringBefore('_'), choice)
        }
    }

    /** Null means "leave it out": switched off in this mode, or nothing to choose from. */
    fun settings(curMenu: String, limits: ExposureLimits?, frame: FrameInfo?): List<Setting> {
        val now = xml(curMenu).all("item").associateBy { it.getAttribute("id") }
        fun allowed(vararg ids: String) = ids.any { now["menu_item_id_$it"]?.getAttribute("enable") == "yes" }

        val result = mutableListOf<Setting>()
        if (limits != null && limits.lensHasAperture && allowed("aperture", "f", "f_and_ss")) {
            result += Setting(
                APERTURE, frame?.aperture?.let(Exposure::apertureLabel),
                Exposure.apertures(limits.widest, limits.smallest),
            )
        }
        if (limits != null && allowed("shutter_speed", "ss", "f_and_ss")) {
            result += Setting(
                SHUTTER, frame?.shutter?.let(Exposure::shutterLabel),
                Exposure.shutters(limits.fastest, limits.slowest),
            )
        }
        for ((id, name) in SHOWN) {
            val item = now[id]?.takeIf { it.getAttribute("enable") == "yes" } ?: continue
            val choices = entries[id].orEmpty().filter { now[it.id]?.getAttribute("enable") == "yes" }
            if (choices.isEmpty()) continue
            val value = item.getAttribute("value")
            val label = choices.firstOrNull { it.value == value }?.label ?: EXTRA_LABELS[value] ?: value
            result += Setting(name, label, choices.map { Choice(it.label, it.type, it.value) })
            if (id == "menu_item_id_whitebalance") kelvin(now[KELVIN], chosen = value == "color_temp")?.let { result += it }
        }
        drive(now)?.let { result += it }
        return result
    }

    /** White balance as a colour temperature, from candle light (2500) to deep shade (10000). */
    private fun kelvin(now: Element?, chosen: Boolean): Setting? {
        if (now?.getAttribute("enable") != "yes") return null
        val current = now.getAttribute("option2").toIntOrNull()?.takeIf { chosen }?.let { "$it K" }
        return Setting("Kelvin", current, (2500..10000 step 100).map { Choice("$it K", "whitebalance", "color_temp", "$it") })
    }

    /** Single shot, burst or self-timer. Cameras with a dial for this, like the G81, do not allow it. */
    private fun drive(now: Map<String, Element>): Setting? {
        val choices = driveEntries.filter { now[it.parent]?.getAttribute("enable") == "yes" }.map { it.choice }
        if (choices.size < 2) return null
        val value = now["menu_item_id_drivemode"]?.getAttribute("value")
        val current = when (value) {
            "burst" -> "Burst"
            "selftimer" -> "Self-timer"
            else -> choices.firstOrNull { it.value == value }?.label
        }
        return Setting(DRIVE, current, choices)
    }

    companion object {
        /**
         * While recording, the camera may list settings as switched off although it still accepts
         * them. So with manual exposure keep what was there, and let the camera say no if it must.
         */
        fun keepDuringRecording(before: List<Setting>, now: List<Setting>): List<Setting> {
            val current = now.associateBy { it.name }
            val known = before.map { it.name }.toSet()
            return before.map { current[it.name] ?: it } + now.filter { it.name !in known }
        }

        /** One line for the log with what the camera allows, to help when a control is missing. */
        fun summary(curMenu: String): String = xml(curMenu).all("item")
            .filter { it.getAttribute("id").removePrefix("menu_item_id_") in LOGGED }
            .joinToString(" ") {
                it.getAttribute("id").removePrefix("menu_item_id_") + "=" + it.getAttribute("enable")
            }

        private val LOGGED = setOf(
            "aperture", "shutter_speed", "f", "ss", "f_and_ss", "f_and_ss_angle", "ss_angle", "f_and_ss_sync",
            "ss_sync", "program_shift", "exposure3", "sensitivity", "whitebalance", "4kphoto",
        )

        const val APERTURE = "Aperture"
        const val DRIVE = "Drive"
        private const val KELVIN = "menu_item_id_whitebalance_color_temp"
        const val SHUTTER = "Shutter"

        /** The settings worth having under your thumb, in this order. */
        private val SHOWN = linkedMapOf(
            "menu_item_id_exposure3" to "EV",
            "menu_item_id_sensitivity" to "ISO",
            "menu_item_id_whitebalance" to "White balance",
            "menu_item_id_afmode" to "AF area",
            "menu_item_id_lightmet" to "Metering",
            "menu_item_id_peaking" to "Peaking",
            "menu_item_id_quality" to "Quality",
        )

        /** These exist in curmenu only, so allmenu has no names for them. */
        private val EXTRA_LABELS = mapOf("touch_af" to "Touch AF", "touch_shut" to "Touch shutter")

        /** The colour temperature in use, or null when the white balance is something else. */
        fun kelvin(curMenu: String): Int? {
            val items = xml(curMenu).all("item").associateBy { it.getAttribute("id") }
            if (items["menu_item_id_whitebalance"]?.getAttribute("value") != "color_temp") return null
            return items[KELVIN]?.getAttribute("option2")?.toIntOrNull()
        }

        /** The AF area that a remote touch needs, see [CamCgi.focusOn]. */
        fun isTouchAf(curMenu: String) = xml(curMenu).all("item").any {
            it.getAttribute("id") == "menu_item_id_afmode" && it.getAttribute("value") == "touch_af"
        }

        /** Burst keeps firing until it is told to stop, so the shutter button needs to know. */
        fun isBurst(curMenu: String) = xml(curMenu).all("item").any {
            it.getAttribute("id") == "menu_item_id_drivemode" && it.getAttribute("value") == "burst"
        }

        /** Whether 4K Photo is allowed right now. See ShootMode.MANUAL_4K in the app. */
        fun can4kPhoto(curMenu: String) = xml(curMenu).all("item").any {
            it.getAttribute("id") == "menu_item_id_4kphoto" && it.getAttribute("enable") == "yes"
        }

        fun isManualFocus(curMenu: String) = xml(curMenu).all("item").any {
            it.getAttribute("id") == "menu_item_id_focusmode" && it.getAttribute("value") == "mf"
        }

        fun canAutofocus(curMenu: String) = xml(curMenu).all("item").any {
            it.getAttribute("id") == "menu_item_id_afmode" && it.getAttribute("enable") == "yes"
        }

        private fun xml(text: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(text.trim()))).documentElement

        private fun Element.all(tag: String): List<Element> {
            val nodes = getElementsByTagName(tag)
            return (0 until nodes.length).map { nodes.item(it) as Element }
        }

        private fun Element.children(tag: String): List<Element> {
            val nodes = childNodes
            return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { it.tagName == tag }
        }
    }
}
