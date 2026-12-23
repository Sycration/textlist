package app.textlist

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Base64

/** Encoding and decoding of the MMS message formats (OMA MMS encapsulation over WSP headers). */
object Pdu {
    const val SEND_REQ = 0x80
    const val SEND_CONF = 0x81
    const val NOTIFICATION_IND = 0x82
    const val NOTIFY_RESP_IND = 0x83
    const val RETRIEVE_CONF = 0x84

    const val STATUS_OK = 0x80

    private const val CC = 0x82
    private const val CONTENT_LOCATION = 0x83
    private const val CONTENT_TYPE = 0x84
    private const val DELIVERY_REPORT = 0x86
    private const val FROM = 0x89
    private const val MESSAGE_CLASS = 0x8A
    private const val MESSAGE_TYPE = 0x8C
    private const val VERSION = 0x8D
    private const val PRIORITY = 0x8F
    private const val READ_REPORT = 0x90
    private const val RESPONSE_STATUS = 0x92
    private const val STATUS = 0x95
    private const val SUBJECT = 0x96
    private const val TO = 0x97
    private const val TRANSACTION_ID = 0x98
    private const val RETRIEVE_STATUS = 0x99

    private const val STATUS_RETRIEVED = 0x81
    private const val VERSION_1_2 = 0x92

    class Part(val mime: String, val name: String?, val data: ByteArray, val charset: Charset = Charsets.UTF_8) {
        val text get() = String(data, charset)
    }

    class Message(
        val type: Int,
        val transactionId: String?,
        val location: String?,
        val from: String?,
        val to: List<String>,
        val cc: List<String>,
        val subject: String?,
        val responseStatus: Int?,
        val retrieveStatus: Int?,
        val parts: List<Part>,
    )

    /** Returns null when the bytes are not a well-formed MMS message. */
    fun parse(bytes: ByteArray): Message? = try {
        parseMessage(Reader(bytes))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun parseMessage(r: Reader): Message {
        var type = 0
        var txn: String? = null
        var location: String? = null
        var from: String? = null
        var subject: String? = null
        var response: Int? = null
        var retrieve: Int? = null
        val to = mutableListOf<String>()
        val cc = mutableListOf<String>()
        var parts = emptyList<Part>()
        while (r.remaining > 0) {
            val field = r.peek()
            if (field < 0x80) { // application-specific header: text name and text value
                r.text(); r.text()
                continue
            }
            r.byte()
            when (field) {
                MESSAGE_TYPE -> type = r.byte()
                TRANSACTION_ID -> txn = r.text()
                CONTENT_LOCATION -> location = r.text()
                FROM -> {
                    val v = r.sub(r.valueLength())
                    if (v.byte() == 0x80) from = address(v.encodedString())
                }
                TO -> to += address(r.encodedString())
                CC -> cc += address(r.encodedString())
                SUBJECT -> subject = r.encodedString()
                RESPONSE_STATUS -> response = r.byte()
                RETRIEVE_STATUS -> retrieve = r.byte()
                CONTENT_TYPE -> { // always the last header; the body follows
                    val ct = r.contentType()
                    parts = body(ct, r, 0)
                }
                else -> r.skipValue()
            }
        }
        require(type != 0)
        return Message(type, txn, location, from, to, cc, subject, response, retrieve, parts)
    }

    private fun address(s: String) = s.substringBefore("/TYPE=").trim()

    private fun isMultipart(mime: String) =
        mime.startsWith("multipart/") || mime.startsWith("application/vnd.wap.multipart")

    private fun body(ct: ContentType, r: Reader, depth: Int): List<Part> {
        if (r.remaining == 0) return emptyList()
        if (!isMultipart(ct.mime)) return listOf(Part(ct.mime, ct.name, r.take(r.remaining), charset(ct.charset)))
        require(depth < 4)
        val out = mutableListOf<Part>()
        repeat(r.uintvar()) {
            if (r.remaining == 0) return out
            val headerLength = r.uintvar()
            val dataLength = r.uintvar()
            val headers = r.sub(headerLength)
            val raw = r.take(dataLength)
            val type = headers.contentType()
            var name = type.name
            var fallbackName: String? = null
            var encoding = ""
            while (headers.remaining > 0) {
                val field = headers.peek()
                if (field < 0x80) {
                    val key = headers.text()
                    val value = headers.text()
                    if (key.equals("Content-Transfer-Encoding", true)) encoding = value.lowercase()
                    continue
                }
                headers.byte()
                when (field) {
                    0x8E -> fallbackName = headers.text() // Content-Location
                    0xAE, 0xC5 -> { // Content-Disposition
                        val d = headers.sub(headers.valueLength())
                        if (d.peek() >= 0x80) d.byte() else d.text()
                        d.params { key, value -> if (key == "filename" || key == "name") name = name ?: value.toString() }
                    }
                    else -> headers.skipValue()
                }
            }
            val data = when (encoding) {
                "base64" -> Base64.getMimeDecoder().decode(raw)
                "quoted-printable" -> quotedPrintable(raw)
                else -> raw
            }
            if (isMultipart(type.mime)) out += body(type, Reader(data), depth + 1)
            else out += Part(type.mime, name ?: fallbackName, data, charset(type.charset))
        }
        return out
    }

    private fun quotedPrintable(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.size) {
            val c = raw[i].toInt()
            if (c != '='.code) { out.write(c); i++; continue }
            val hex = if (i + 2 < raw.size) String(raw, i + 1, 2, Charsets.ISO_8859_1).toIntOrNull(16) else null
            when {
                hex != null -> { out.write(hex); i += 3 }
                i + 1 < raw.size && raw[i + 1].toInt() == '\n'.code -> i += 2
                else -> i += 3
            }
        }
        return out.toByteArray()
    }

    private fun charset(mib: Any?): Charset = when (mib) {
        is Int -> when (mib) {
            4 -> Charsets.ISO_8859_1
            17 -> named("Shift_JIS")
            18 -> named("EUC-JP")
            38 -> named("EUC-KR")
            113 -> named("GBK")
            1000, 1015 -> Charsets.UTF_16
            2025 -> named("GB2312")
            2026 -> named("Big5")
            2252 -> named("windows-1252")
            else -> Charsets.UTF_8
        }
        is String -> named(mib)
        else -> Charsets.UTF_8
    }

    private fun named(name: String): Charset = try { Charset.forName(name) } catch (_: Exception) { Charsets.UTF_8 }

    private class ContentType(val mime: String, val name: String?, val charset: Any?)

    private class Reader(private val b: ByteArray, private var pos: Int = 0, private val end: Int = b.size) {
        val remaining get() = end - pos

        fun peek(): Int { require(pos < end); return b[pos].toInt() and 0xFF }
        fun byte(): Int = peek().also { pos++ }

        fun take(n: Int): ByteArray {
            require(n in 0..remaining)
            return b.copyOfRange(pos, pos + n).also { pos += n }
        }

        fun sub(n: Int): Reader {
            require(n in 0..remaining)
            return Reader(b, pos, pos + n).also { pos += n }
        }

        fun uintvar(): Int {
            var v = 0L
            repeat(5) {
                val c = byte()
                v = (v shl 7) or (c and 0x7F).toLong()
                if (c < 0x80) { require(v <= Int.MAX_VALUE); return v.toInt() }
            }
            throw IllegalArgumentException()
        }

        fun valueLength(): Int {
            val c = byte()
            require(c <= 31)
            return if (c == 31) uintvar() else c
        }

        private fun rawText(): ByteArray {
            val start = pos
            while (byte() != 0) { /* advance to the terminator */ }
            return b.copyOfRange(start, pos - 1)
        }

        fun text(): String {
            val s = String(rawText(), Charsets.UTF_8)
            return if (s.startsWith("\"") || s.startsWith("\u007F")) s.drop(1).removeSuffix("\"") else s
        }

        private fun longInt(): Int = take(byte()).fold(0) { acc, x -> (acc shl 8) or (x.toInt() and 0xFF) }

        /** A short integer, a long integer, or a text string. */
        fun intOrText(): Any {
            val c = peek()
            return when {
                c >= 0x80 -> byte() and 0x7F
                c in 1..30 -> longInt()
                else -> text()
            }
        }

        fun encodedString(): String {
            if (peek() > 31) return text()
            val v = sub(valueLength())
            val cs = charset(v.intOrText())
            var data = v.take(v.remaining)
            if (cs != Charsets.UTF_16 && data.isNotEmpty() && data.last() == 0.toByte()) data = data.copyOf(data.size - 1)
            if (data.isNotEmpty() && data[0] == 0x7F.toByte()) data = data.copyOfRange(1, data.size)
            return String(data, cs).trimEnd('\u0000')
        }

        fun skipValue() {
            val c = peek()
            when {
                c <= 31 -> sub(valueLength())
                c < 0x80 -> rawText()
                else -> byte()
            }
        }

        private fun mediaType(): String =
            if (peek() >= 0x80) MEDIA_TYPES[byte() and 0x7F] ?: "application/octet-stream" else text().lowercase()

        fun contentType(): ContentType {
            if (peek() > 31) return ContentType(mediaType(), null, null)
            val v = sub(valueLength())
            val mime = v.mediaType()
            var name: String? = null
            var cs: Any? = null
            v.params { key, value ->
                when (key) {
                    "name", "filename" -> name = value.toString()
                    "charset" -> cs = value
                }
            }
            return ContentType(mime, name, cs)
        }

        fun params(each: (String, Any) -> Unit) {
            while (remaining > 0) {
                val key = if (peek() >= 0x80) when (byte() and 0x7F) {
                    0x01 -> "charset"
                    0x05, 0x17 -> "name"
                    0x06, 0x18 -> "filename"
                    else -> ""
                } else text().lowercase()
                if (remaining == 0) return
                each(key, intOrText())
            }
        }
    }

    private val MEDIA_TYPES = mapOf(
        0x02 to "text/html", 0x03 to "text/plain", 0x06 to "text/x-vcalendar", 0x07 to "text/x-vcard",
        0x0B to "multipart/*", 0x0C to "multipart/mixed", 0x0D to "multipart/form-data",
        0x0E to "multipart/byteranges", 0x0F to "multipart/alternative",
        0x1C to "image/*", 0x1D to "image/gif", 0x1E to "image/jpeg", 0x1F to "image/tiff",
        0x20 to "image/png", 0x21 to "image/vnd.wap.wbmp",
        0x22 to "application/vnd.wap.multipart.*", 0x23 to "application/vnd.wap.multipart.mixed",
        0x24 to "application/vnd.wap.multipart.form-data", 0x25 to "application/vnd.wap.multipart.byteranges",
        0x26 to "application/vnd.wap.multipart.alternative", 0x27 to "application/xml", 0x28 to "text/xml",
        0x33 to "application/vnd.wap.multipart.related",
    )

    // ---- encoding ----

    private class Writer : ByteArrayOutputStream() {
        fun bytes(vararg v: Int) = v.forEach { write(it) }
        fun text(s: String) { write(s.toByteArray(Charsets.UTF_8)); write(0) }

        fun uintvar(n: Int) {
            var shift = 28
            while (shift > 0 && n ushr shift == 0) shift -= 7
            while (shift > 0) { write(((n ushr shift) and 0x7F) or 0x80); shift -= 7 }
            write(n and 0x7F)
        }

        fun valueLength(n: Int) { if (n < 31) write(n) else { write(31); uintvar(n) } }
        fun block(build: Writer.() -> Unit) {
            val w = Writer().apply(build)
            valueLength(w.size())
            w.writeTo(this)
        }

        fun encodedString(s: String) = block { write(0xEA); text(s) }
    }

    private fun header(type: Int, txn: String) = Writer().apply {
        bytes(MESSAGE_TYPE, type, TRANSACTION_ID)
        text(txn)
        bytes(VERSION, VERSION_1_2)
    }

    fun notifyResponse(txn: String): ByteArray =
        header(NOTIFY_RESP_IND, txn).apply { bytes(STATUS, STATUS_RETRIEVED) }.toByteArray()

    fun sendRequest(txn: String, to: List<String>, parts: List<Part>): ByteArray = header(SEND_REQ, txn).apply {
        bytes(FROM, 0x01, 0x81) // the sender address is inserted by the carrier
        to.forEach {
            write(TO)
            encodedString(if ('@' in it) it else "$it/TYPE=PLMN")
        }
        bytes(MESSAGE_CLASS, 0x80, PRIORITY, 0x81, DELIVERY_REPORT, 0x81, READ_REPORT, 0x81, CONTENT_TYPE)
        block {
            write(0xB3) // application/vnd.wap.multipart.related
            write(0x89); text("application/smil")
            write(0x8A); text("<smil>")
        }
        val named = parts.mapIndexed { i, p -> Part(p.mime, p.name ?: "part$i", p.data) }
        uintvar(named.size + 1)
        part("smil", Part("application/smil", "smil.xml", smil(named).toByteArray()))
        named.forEachIndexed { i, p -> part("part$i", p) }
    }.toByteArray()

    private fun Writer.part(id: String, p: Part) {
        val headers = Writer().apply {
            block {
                text(p.mime)
                if (p.mime.startsWith("text/")) bytes(0x81, 0xEA)
                write(0x85); text(p.name!!)
            }
            write(0xC0); text("\"<$id>")
            write(0x8E); text(p.name!!)
        }
        uintvar(headers.size())
        uintvar(p.data.size)
        headers.writeTo(this)
        write(p.data)
    }

    private fun smil(parts: List<Part>) = buildString {
        append("<smil><head><layout><root-layout/><region id=\"Image\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\" fit=\"meet\"/>")
        append("<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\" fit=\"scroll\"/></layout></head><body><par dur=\"5000ms\">")
        parts.forEach {
            val src = it.name!!.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
            when (it.mime.substringBefore('/')) {
                "text" -> append("<text src=\"$src\" region=\"Text\"/>")
                "image" -> append("<img src=\"$src\" region=\"Image\"/>")
                "video" -> append("<video src=\"$src\" region=\"Image\"/>")
                "audio" -> append("<audio src=\"$src\"/>")
                else -> append("<ref src=\"$src\"/>")
            }
        }
        append("</par></body></smil>")
    }
}
