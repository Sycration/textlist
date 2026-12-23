package app.textlist

import org.junit.Assert.*
import org.junit.Test

class PduTest {
    private fun bytes(vararg v: Any): ByteArray = v.flatMap {
        when (it) {
            is Int -> listOf(it.toByte())
            is String -> it.toByteArray().toList() + 0
            else -> (it as ByteArray).toList()
        }
    }.toByteArray()

    @Test fun notification() {
        val m = Pdu.parse(bytes(
            0x8C, 0x82, 0x98, "T123", 0x8D, 0x90,
            0x89, 0x18, 0x80, "+15551234567/TYPE=PLMN",
            0x8A, 0x80, 0x8E, 0x02, 0x01, 0x00, 0x88, 0x05, 0x81, 0x03, 0x03, 0xF4, 0x80,
            0x83, "http://mms.example/abc",
        ))!!
        assertEquals(Pdu.NOTIFICATION_IND, m.type)
        assertEquals("T123", m.transactionId)
        assertEquals("+15551234567", m.from)
        assertEquals("http://mms.example/abc", m.location)
    }

    @Test fun sendRequestRoundTrip() {
        val image = ByteArray(40_000) { (it * 7).toByte() }
        val m = Pdu.parse(Pdu.sendRequest("T1", listOf("+15550001111", "+15550002222"), listOf(
            Pdu.Part("text/plain", "t.txt", "héllo 👋".toByteArray()),
            Pdu.Part("image/jpeg", "a b.jpg", image),
        )))!!
        assertEquals(Pdu.SEND_REQ, m.type)
        assertEquals(listOf("+15550001111", "+15550002222"), m.to)
        assertNull(m.from)
        assertEquals(listOf("application/smil", "text/plain", "image/jpeg"), m.parts.map { it.mime })
        assertEquals("héllo 👋", m.parts[1].text)
        assertEquals("a b.jpg", m.parts[2].name)
        assertArrayEquals(image, m.parts[2].data)
    }

    @Test fun retrieveConfWithCompactHeaders() {
        val body = "hi".toByteArray(Charsets.UTF_16BE)
        val m = Pdu.parse(bytes(
            0x8C, 0x84, 0x8D, 0x90, 0x85, 0x04, 1, 2, 3, 4,
            0x89, 0x0D, 0x80, "+1555000111", 0x97, "+1555000222", 0x82, "a@b.c",
            0x96, 0x04, 0xEA, "ok",
            0x84, 0xA3, // multipart.mixed, short form
            2,
            6, body.size, 0x05, 0x83, 0x81, 0x02, 0x03, 0xF7, body, // text/plain, charset utf-16
            1, 3, 0x9D, byteArrayOf(9, 8, 7), // image/gif
        ))!!
        assertEquals("+1555000111", m.from)
        assertEquals(listOf("a@b.c"), m.cc)
        assertEquals("ok", m.subject)
        assertEquals("hi", m.parts[0].text)
        assertEquals("image/gif", m.parts[1].mime)
        assertArrayEquals(byteArrayOf(9, 8, 7), m.parts[1].data)
    }

    @Test fun malformedInputIsRejected() {
        val good = Pdu.sendRequest("T1", listOf("+1555"), listOf(Pdu.Part("text/plain", "t", "x".toByteArray())))
        for (n in good.indices) Pdu.parse(good.copyOf(n)) // must not throw
        for (n in good.indices) for (v in listOf(0, 31, 127, 255)) Pdu.parse(good.clone().also { it[n] = v.toByte() })
        assertNull(Pdu.parse(ByteArray(0)))
    }
}
