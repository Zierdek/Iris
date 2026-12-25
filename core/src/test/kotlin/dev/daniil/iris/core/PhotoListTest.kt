package dev.daniil.iris.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoListTest {
    @Test fun `reads the list a real GX800 sent`() {
        val page = PhotoList.parse(javaClass.getResource("/gx800-list.xml")!!.readText())
        assertEquals(1234, page.total)
        assertEquals(listOf("1000452", "1000453", "1000454"), page.photos.map { it.id })
        val last = page.photos.last()
        assertEquals("http://192.168.54.1:50001/DT1000454.JPG", last.thumbnailUrl)
        assertEquals("http://192.168.54.1:50001/DL1000454.JPG", last.previewUrl)
        assertEquals("http://192.168.54.1:50001/DO1000454.JPG", last.jpegUrl)
        assertEquals("http://192.168.54.1:50001/DO1000454.RW2", last.rawUrl)
        assertEquals(null, last.videoUrl)
        assertEquals("P1000454.RW2", last.fileName(last.rawUrl!!))
        assertEquals(false, last.isVideo)
    }

    /** Built from published notes, not copied from a camera. */
    private fun one(vararg versions: Pair<String, String>): CameraPhoto {
        val res = versions.joinToString("") { (label, name) ->
            "&lt;res protocolInfo=\"http-get:*:x/y;PANASONIC.COM_PN=$label\"&gt;http://192.168.54.1:50001/$name&lt;/res&gt;"
        }
        return PhotoList.parse("<a><Result>&lt;D&gt;&lt;item id=\"1000455\"&gt;$res&lt;/item&gt;&lt;/D&gt;</Result></a>").photos.single()
    }

    @Test fun `a video is not a photo`() {
        val video = one("CAM_TN" to "DT1000455.JPG", "CAM_AVC_MP4_HP_1080_25P_AAC" to "DO1000455.MP4")
        assertEquals(true, video.isVideo)
        assertEquals("P1000455.MP4", video.fileName(video.videoUrl!!))
        assertEquals(null, video.jpegUrl)
        assertEquals(null, video.rawUrl)
    }

    @Test fun `finds the real address of an AVCHD video`() {
        val video = one("CAM_ORG" to "DO193986560001.JPG")
        assertEquals("http://192.168.54.1:50001/DO19398656-0001.MTS", video.videoUrl)
        assertEquals("19398656-0001.MTS", video.fileName(video.videoUrl!!))
        assertEquals(null, video.jpegUrl)
    }

    @Test fun `knows a video that the camera will not hand over`() {
        val video = one("CAM_TN" to "DT1000455.JPG", "CAM_AVC_MP4_HP_2160_25P_AAC" to "DT1000455.JPG")
        assertEquals(true, video.isVideo)
        assertEquals(null, video.videoUrl)
    }
}
