package dev.daniil.iris.core

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * One shot on the card. The camera offers several versions of it under different addresses:
 *
 *   DT1000454.JPG  thumbnail        DO1000454.JPG  original JPEG
 *   DL1000454.JPG  screen size      DO1000454.RW2  RAW
 *
 * A video has a thumbnail too, but only one version worth saving: DO1000455.MP4.
 */
data class CameraPhoto(
    val id: String,
    val thumbnailUrl: String?,
    val previewUrl: String?,
    val jpegUrl: String?,
    val rawUrl: String?,
    val videoUrl: String?,
    /** Also true for videos the camera lists but does not offer for download. */
    val isVideo: Boolean,
) {
    /** Numbers go up with every shot, also in a new folder: 1000999 is followed by 1010001. */
    fun isNewerThan(otherId: String): Boolean {
        val mine = id.toLongOrNull() ?: return true
        val other = otherId.toLongOrNull() ?: return true
        // AVCHD videos have a longer number that cannot be compared. Better one too many.
        return id.length != otherId.length || mine > other
    }

    /** The name on the card, e.g. P1000454.RW2. */
    fun fileName(url: String): String {
        val extension = url.substringAfterLast('.').uppercase()
        // AVCHD videos are numbered in two parts, so they keep the camera's own name.
        return if (extension == "MTS") url.substringAfterLast("/DO") else "P$id.$extension"
    }
}

data class PhotoPage(val photos: List<CameraPhoto>, val total: Int)

/**
 * The list comes over UPnP, the protocol TVs use to browse a media server. A request is an XML
 * envelope, and the answer is XML with a second XML document packed inside it as plain text.
 */
object PhotoList {
    const val SOAP_ACTION = "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\""

    fun request(start: Int, count: Int) =
        """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
            """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""" +
            """<u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1" """ +
            """xmlns:pana="urn:schemas-panasonic-com:pana"><ObjectID>0</ObjectID>""" +
            """<BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>""" +
            """<StartingIndex>$start</StartingIndex><RequestedCount>$count</RequestedCount>""" +
            """<SortCriteria></SortCriteria><pana:X_FromCP>LumixLink2.0</pana:X_FromCP>""" +
            """</u:Browse></s:Body></s:Envelope>"""

    fun parse(envelope: String): PhotoPage {
        val outer = xml(envelope)
        val inner = outer.text("Result").orEmpty()
        val total = outer.text("TotalMatches")?.toIntOrNull() ?: 0
        if (inner.isBlank()) return PhotoPage(emptyList(), total)
        return PhotoPage(xml(inner).elements("item").map(::photo), total)
    }

    private fun photo(item: Element): CameraPhoto {
        // Every address carries a label such as PANASONIC.COM_PN=CAM_TN that says what it is.
        val versions = item.elements("res").associate { res ->
            res.getAttribute("protocolInfo").substringAfter("PANASONIC.COM_PN=", "").substringBefore(';') to
                res.textContent.trim()
        }
        val video = versions.values.firstOrNull { it.endsWith(".MP4", ignoreCase = true) && "/DO" in it }
            ?: versions.values.firstNotNullOfOrNull(::avchd)
        val isVideo = video != null || versions.keys.any { it.startsWith("CAM_AVC") }
        return CameraPhoto(
            id = item.getAttribute("id"),
            thumbnailUrl = versions["CAM_TN"],
            previewUrl = versions["CAM_LRGTN"],
            // CAM_ORG is a JPEG shot alone, CAM_RAW_JPG is the JPEG half of a RAW+JPEG pair.
            jpegUrl = if (isVideo) null else versions["CAM_ORG"] ?: versions["CAM_RAW_JPG"],
            rawUrl = versions["CAM_RAW"],
            videoUrl = video,
            isVideo = isVideo,
        )
    }

    /**
     * The GX800 lists AVCHD videos as if they were pictures, under an address that does not work:
     * DO193986560001.JPG is really DO19398656-0001.MTS. Photos have only 7 digits.
     */
    private fun avchd(url: String): String? =
        Regex("""^(.*/DO\d{8})(\d{4})\.JPG$""", RegexOption.IGNORE_CASE).find(url)
            ?.let { "${it.groupValues[1]}-${it.groupValues[2]}.MTS" }

    private fun xml(text: String): Document =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(text.trim())))

    private fun Document.text(tag: String) = elements(tag).firstOrNull()?.textContent
    private fun Document.elements(tag: String) = documentElement.elements(tag)
    private fun Element.elements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
