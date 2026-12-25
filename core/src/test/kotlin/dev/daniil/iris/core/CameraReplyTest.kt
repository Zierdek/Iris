package dev.daniil.iris.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraReplyTest {
    @Test fun `reads the comma form`() {
        val reply = CameraReply.parse("ok,G80-AB12CD,remote,encrypted\r\n")
        assertTrue(reply.isOk)
        assertEquals(listOf("G80-AB12CD", "remote", "encrypted"), reply.fields)
    }

    @Test fun `reads the XML form, even with junk before the header`() {
        val reply = CameraReply.parse(
            "\r\n<?xml version=\"1.0\" encoding=\"UTF-8\"?><camrply><result>ok</result>" +
                "<state><batt>2/3</batt><cammode>rec</cammode></state></camrply>",
        )
        assertTrue(reply.isOk)
        assertEquals("2/3", reply.values["batt"])
    }

    @Test fun `survives rubbish`() {
        assertEquals("unreadable_reply", CameraReply.parse("<camrply><result>").result)
        assertEquals("", CameraReply.parse("").result)
    }
}
