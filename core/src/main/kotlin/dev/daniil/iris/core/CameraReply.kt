package dev.daniil.iris.core

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The camera answers in two different dialects, depending on the command:
 *
 *   ok,G80-AB12CD,remote,encrypted                       <- comma separated
 *   <camrply><result>ok</result><state>...</state>       <- XML
 *
 * Both are turned into the same shape here, so nothing else has to care.
 */
data class CameraReply(
    val result: String,
    /** Everything after the result in the comma form. */
    val fields: List<String> = emptyList(),
    /** Leaf elements of the XML form, e.g. "batt" to "3/3". */
    val values: Map<String, String> = emptyMap(),
) {
    val isOk get() = result == "ok"

    companion object {
        fun parse(raw: String): CameraReply {
            // Trim first: an XML parser rejects anything, even a blank line, before "<?xml".
            val text = raw.trim().removePrefix("\uFEFF")
            return if (text.startsWith("<")) parseXml(text) else parseCsv(text)
        }

        private fun parseCsv(text: String): CameraReply {
            val parts = text.split(',').map { it.trim() }
            return CameraReply(result = parts.first(), fields = parts.drop(1))
        }

        private fun parseXml(text: String): CameraReply {
            val root = try {
                DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(InputSource(StringReader(text))).documentElement
            } catch (e: Exception) {
                return CameraReply(result = "unreadable_reply")
            }
            val leaves = LinkedHashMap<String, String>()
            collectLeaves(root, leaves)
            return CameraReply(result = leaves["result"] ?: "no_result", values = leaves)
        }

        private fun collectLeaves(element: Element, into: MutableMap<String, String>) {
            val nodes = element.childNodes
            val children = (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
            if (children.isEmpty()) {
                into.putIfAbsent(element.tagName, element.textContent.trim())
            } else {
                children.forEach { collectLeaves(it, into) }
            }
        }
    }
}
