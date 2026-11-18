// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.mcdata

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID

// MCData (TS 24.282): the binary messages of the short data and file distribution services (§15), the <mcdatainfo>
// document and the multipart bodies they travel in. The same layouts as the server's internal/mcdata (msg.go).

class McDataException(message: String) : Exception(message)

/** The message types (TS 24.282 §15.2.2); bits 7 and 8 of the octet are protection flags, not the type. */
object MsgType {
    const val SDS_SIGNALLING = 0x01
    const val FD_SIGNALLING = 0x02
    const val DATA_PAYLOAD = 0x03
    const val SDS_NOTIFICATION = 0x05
    const val FD_NOTIFICATION = 0x06
    internal const val TYPE_BITS = 0x3f
}

/** Disposition requests (§15.2.3, §15.2.4) and notifications (§15.2.5, §15.2.6). */
object Disposition {
    const val WANT_DELIVERY = 1
    const val WANT_READ = 2
    const val WANT_DELIVERY_AND_READ = 3
    const val WANT_DOWNLOAD_COMPLETE = 1 // FD

    const val UNDELIVERED = 1
    const val DELIVERED = 2
    const val READ = 3
    const val DELIVERED_AND_READ = 4
    const val PREVENTED = 5

    const val DOWNLOAD_ACCEPTED = 1
    const val DOWNLOAD_REJECTED = 2
    const val DOWNLOAD_COMPLETED = 3
    const val DOWNLOAD_DEFERRED = 4
}

/** Payload content types (§15.2.13). */
object Content {
    const val TEXT = 1
    const val BINARY = 2
    const val HYPERLINKS = 3
    const val FILE_URL = 4
    const val LOCATION = 5
}

private const val IE_IN_REPLY_TO = 0x21
private const val IE_APP_ID = 0x22
private const val IE_SDS_DISP = 0x80
private const val IE_FD_DISP = 0x90
private const val IE_MANDATORY = 0xA0
private const val IE_PAYLOAD = 0x78
private const val IE_METADATA = 0x79
private const val IE_PROTECTED = 0x7A
private const val IE_SENDER = 0x51
private const val MAX_IDENTITY = 512
private const val HEAD = 1 + 5 + 16 + 16

/** A Conversation ID or Message ID: a UUID (RFC 9562), written as its 32 hex digits. */
data class MsgId(val hex: String) {
    init {
        require(hex.length == 32 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "a message ID is 32 hex digits" }
    }

    fun bytes(): ByteArray = ByteArray(16) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    override fun toString() = hex

    companion object {
        /** A random (version 4) UUID, from the system's secure random source. */
        fun random(): MsgId {
            val u = UUID.randomUUID()
            return MsgId("%016x%016x".format(u.mostSignificantBits, u.leastSignificantBits))
        }

        internal fun of(b: ByteArray, off: Int) = MsgId(b.copyOfRange(off, off + 16).joinToString("") { "%02x".format(it) })
    }
}

/** One Payload IE: what it holds and its octets. */
class Payload(val type: Int, val data: ByteArray) {
    val text: String? get() = if (type == Content.TEXT || type == Content.HYPERLINKS) String(data, Charsets.UTF_8) else null

    override fun equals(other: Any?) = other is Payload && other.type == type && other.data.contentEquals(data)
    override fun hashCode() = 31 * type + data.contentHashCode()
}

/** An SDS or FD SIGNALLING PAYLOAD message (§15.1.2, §15.1.3): the envelope of one message. */
data class Signalling(
    val type: Int, // MsgType.SDS_SIGNALLING or FD_SIGNALLING
    val time: Long, // seconds since 1970 UTC
    val conversation: MsgId,
    val message: MsgId,
    val inReplyTo: MsgId? = null,
    val appId: Int? = null, // set: for an application, not for the user
    val disposition: Int = 0, // what the sender wants back: 0 nothing, Disposition.WANT_...
    val mandatory: Boolean = false, // FD: download at once
    val fileUrl: String? = null, // FD
    val metadata: String? = null, // FD: RFC 5547 file-selector and friends (fileMetadata)
    val sender: String? = null,
) {
    fun encode(): ByteArray {
        val o = Out()
        o.byte(type)
        o.uint40(time)
        o.bytes(conversation.bytes())
        o.bytes(message.bytes())
        inReplyTo?.let { o.byte(IE_IN_REPLY_TO); o.bytes(it.bytes()) }
        appId?.let { o.byte(IE_APP_ID); o.byte(it) }
        if (disposition != 0) o.byte((if (type == MsgType.FD_SIGNALLING) IE_FD_DISP else IE_SDS_DISP) or (disposition and 0x0f))
        if (type == MsgType.FD_SIGNALLING) {
            if (mandatory) o.byte(IE_MANDATORY or 1)
            fileUrl?.let { o.tlve(IE_PAYLOAD, byteArrayOf(Content.FILE_URL.toByte()) + it.toByteArray(Charsets.UTF_8)) }
            metadata?.let { o.tlve(IE_METADATA, it.toByteArray(Charsets.UTF_8)) }
        }
        sender?.let { o.tlve(IE_SENDER, it.toByteArray(Charsets.UTF_8)) }
        return o.done()
    }

    companion object {
        fun parse(b: ByteArray): Signalling {
            if (b.size < HEAD) throw McDataException("signalling too short")
            val type = b[0].toInt() and MsgType.TYPE_BITS
            if (type != MsgType.SDS_SIGNALLING && type != MsgType.FD_SIGNALLING) throw McDataException("not a signalling payload")
            var m = Signalling(type, uint40(b, 1), MsgId.of(b, 6), MsgId.of(b, 22))
            walk(b, HEAD) { iei, v ->
                m = when {
                    iei == IE_IN_REPLY_TO -> m.copy(inReplyTo = MsgId.of(v, 0))
                    iei == IE_APP_ID -> m.copy(appId = v[0].toInt() and 0xff)
                    iei == IE_SDS_DISP && type == MsgType.SDS_SIGNALLING -> {
                        val d = v[0].toInt()
                        if (d !in 1..3) throw McDataException("reserved disposition request")
                        m.copy(disposition = d)
                    }
                    iei == IE_FD_DISP && type == MsgType.FD_SIGNALLING -> {
                        if (v[0].toInt() != 1) throw McDataException("reserved disposition request")
                        m.copy(disposition = 1)
                    }
                    iei == IE_MANDATORY && type == MsgType.FD_SIGNALLING -> m.copy(mandatory = v[0].toInt() == 1)
                    iei == IE_PAYLOAD && type == MsgType.FD_SIGNALLING -> {
                        if (v.isEmpty() || v[0].toInt() != Content.FILE_URL) throw McDataException("a file message without a file URL")
                        m.copy(fileUrl = String(v, 1, v.size - 1, Charsets.UTF_8))
                    }
                    iei == IE_METADATA && type == MsgType.FD_SIGNALLING -> m.copy(metadata = String(v, Charsets.UTF_8))
                    iei == IE_SENDER -> {
                        if (v.isEmpty() || v.size > MAX_IDENTITY) throw McDataException("sender identity length")
                        m.copy(sender = String(v, Charsets.UTF_8))
                    }
                    else -> m // an element this client does not read
                }
            }
            return m
        }
    }
}

/** A DATA PAYLOAD message (§15.1.4): the user's content of a short message. */
data class DataPayload(val payloads: List<Payload>) {
    init {
        require(payloads.size in 1..255) { "1 to 255 payloads" }
    }

    fun encode(): ByteArray {
        val o = Out()
        o.byte(MsgType.DATA_PAYLOAD)
        o.byte(payloads.size)
        for (p in payloads) o.tlve(IE_PAYLOAD, byteArrayOf(p.type.toByte()) + p.data)
        return o.done()
    }

    /** The first text payload, when there is one. */
    val text: String? get() = payloads.firstNotNullOfOrNull { it.text }

    companion object {
        fun text(s: String) = DataPayload(listOf(Payload(Content.TEXT, s.toByteArray(Charsets.UTF_8))))

        fun parse(b: ByteArray): DataPayload {
            if (b.size < 2 || (b[0].toInt() and MsgType.TYPE_BITS) != MsgType.DATA_PAYLOAD) throw McDataException("not a data payload")
            val n = b[1].toInt() and 0xff
            if (n == 0) throw McDataException("no payloads")
            val out = ArrayList<Payload>(n)
            var protected = 0
            walk(b, 2) { iei, v ->
                when (iei) {
                    IE_PAYLOAD -> {
                        if (v.isEmpty() || v[0].toInt() == 0) throw McDataException("a payload without its type")
                        out += Payload(v[0].toInt() and 0xff, v.copyOfRange(1, v.size))
                    }
                    IE_PROTECTED -> protected++ // end-to-end protected (TS 33.180): not read by this client yet
                    else -> throw McDataException("element ${"%02x".format(iei)} in a data payload")
                }
            }
            if (out.size + protected != n) throw McDataException("$n payloads announced, ${out.size + protected} sent")
            if (out.isEmpty()) throw McDataException("only protected payloads")
            return DataPayload(out)
        }
    }
}

/** An SDS or FD NOTIFICATION message (§15.1.5, §15.1.6): delivered, read, downloaded ... */
data class Notification(
    val type: Int, // MsgType.SDS_NOTIFICATION or FD_NOTIFICATION
    val disposition: Int,
    val time: Long,
    val conversation: MsgId,
    val message: MsgId, // the message it is about
    val sender: String? = null,
) {
    fun encode(): ByteArray {
        val o = Out()
        o.byte(type)
        o.byte(disposition)
        o.uint40(time)
        o.bytes(conversation.bytes())
        o.bytes(message.bytes())
        sender?.let { o.tlve(IE_SENDER, it.toByteArray(Charsets.UTF_8)) }
        return o.done()
    }

    companion object {
        fun parse(b: ByteArray): Notification {
            if (b.size < HEAD + 1) throw McDataException("notification too short")
            val type = b[0].toInt() and MsgType.TYPE_BITS
            val d = b[1].toInt() and 0xff
            when (type) {
                MsgType.SDS_NOTIFICATION -> if (d !in 1..5) throw McDataException("reserved notification")
                MsgType.FD_NOTIFICATION -> if (d !in 1..4) throw McDataException("reserved notification")
                else -> throw McDataException("not a notification")
            }
            var n = Notification(type, d, uint40(b, 2), MsgId.of(b, 7), MsgId.of(b, 23))
            walk(b, HEAD + 1) { iei, v ->
                if (iei == IE_SENDER && v.isNotEmpty() && v.size <= MAX_IDENTITY) n = n.copy(sender = String(v, Charsets.UTF_8))
            }
            return n
        }
    }
}

/** The type of an MCData message, without its protection bits; -1 for none. */
fun peekType(b: ByteArray?): Int = if (b == null || b.isEmpty()) -1 else b[0].toInt() and MsgType.TYPE_BITS

/**
 * Reads the optional elements from b[from]: type 1 (bit 8 set: one octet, the value in its low half), the fixed TV
 * 0x21 (17 octets) and 0x22 (2), TLV-E for 0x50-0x7F (a 2-octet length). Anything else cannot be skipped safely.
 */
private fun walk(b: ByteArray, from: Int, f: (iei: Int, value: ByteArray) -> Unit) {
    var i = from
    while (i < b.size) {
        val iei = b[i].toInt() and 0xff
        when {
            iei and 0x80 != 0 -> {
                f(iei and 0xf0, byteArrayOf((iei and 0x0f).toByte()))
                i += 1
            }
            iei == IE_IN_REPLY_TO -> {
                if (i + 17 > b.size) throw McDataException("element cut short")
                f(iei, b.copyOfRange(i + 1, i + 17))
                i += 17
            }
            iei == IE_APP_ID -> {
                if (i + 2 > b.size) throw McDataException("element cut short")
                f(iei, b.copyOfRange(i + 1, i + 2))
                i += 2
            }
            iei in 0x50..0x7f -> {
                if (i + 3 > b.size) throw McDataException("element cut short")
                val n = ((b[i + 1].toInt() and 0xff) shl 8) or (b[i + 2].toInt() and 0xff)
                if (i + 3 + n > b.size) throw McDataException("element cut short")
                f(iei, b.copyOfRange(i + 3, i + 3 + n))
                i += 3 + n
            }
            else -> throw McDataException("unknown element ${"%02x".format(iei)}")
        }
    }
}

private fun uint40(b: ByteArray, i: Int): Long {
    var v = 0L
    for (k in 0 until 5) v = (v shl 8) or (b[i + k].toLong() and 0xff)
    return v
}

private class Out {
    private val o = ByteArrayOutputStream(64)
    fun byte(v: Int) = o.write(v and 0xff)
    fun bytes(b: ByteArray) = o.write(b)
    fun uint40(v: Long) {
        for (k in 4 downTo 0) o.write(((v ushr (8 * k)) and 0xff).toInt())
    }
    fun tlve(iei: Int, v: ByteArray) {
        require(v.size <= 0xffff) { "an element of more than 65535 octets" }
        byte(iei)
        byte(v.size ushr 8)
        byte(v.size)
        bytes(v)
    }
    fun done(): ByteArray = o.toByteArray()
}

/**
 * A file's metadata (§15.2.17): the RFC 5547 file-selector (name, type, size, hash) and when it stops being available.
 * Written and read by this client; another client's form is read as far as it matches.
 */
data class FileMeta(val name: String, val type: String?, val size: Long?, val sha256: String? = null, val availableUntil: String? = null) {
    fun encode(): String {
        val sb = StringBuilder("file-selector:name:\"").append(name.replace("\"", "'")).append('"')
        type?.let { sb.append(" type:").append(it) }
        size?.let { sb.append(" size:").append(it) }
        sha256?.let { h -> sb.append(" hash:sha-256:").append(h.chunked(2).joinToString(":") { it.uppercase() }) }
        availableUntil?.let { sb.append("\r\nfile-availability:").append(it) }
        return sb.toString()
    }

    companion object {
        private val NAME = Regex("name:\"([^\"]*)\"")
        private val TYPE = Regex("type:([\\w.+-]+/[\\w.+-]+)")
        private val SIZE = Regex("size:(\\d{1,18})")
        private val HASH = Regex("hash:sha-256:([0-9A-Fa-f:]{64,95})")

        fun parse(s: String?): FileMeta? {
            if (s == null) return null
            val name = NAME.find(s)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return null
            return FileMeta(
                name = name,
                type = TYPE.find(s)?.groupValues?.get(1),
                size = SIZE.find(s)?.groupValues?.get(1)?.toLongOrNull(),
                sha256 = HASH.find(s)?.groupValues?.get(1)?.replace(":", "")?.lowercase()?.takeIf { it.length == 64 },
            )
        }
    }
}

/** What the client reads from, and writes into, an <mcdatainfo> document (TS 24.282 Annex D). */
data class McDataInfo(
    val requestType: String?, // one-to-one-sds, group-sds, one-to-one-fd, group-fd
    val requestUri: String?, // to the server: the group; from the server: this client's own ID
    val callingUser: String? = null, // from the server: who sent it
    val callingGroup: String? = null, // from the server: the group it went to
) {
    fun encode(): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        sb.append("<mcdatainfo xmlns=\"urn:3gpp:ns:mcdataInfo:1.0\"><mcdata-Params>")
        requestType?.let { sb.append("<request-type>").append(xml(it)).append("</request-type>") }
        requestUri?.let { sb.append("<mcdata-request-uri type=\"Normal\"><mcdataURI>").append(xml(it)).append("</mcdataURI></mcdata-request-uri>") }
        sb.append("</mcdata-Params></mcdatainfo>")
        return sb.toString()
    }

    val isGroup: Boolean get() = requestType == GROUP_SDS || requestType == GROUP_FD

    companion object {
        const val ONE_TO_ONE_SDS = "one-to-one-sds"
        const val GROUP_SDS = "group-sds"
        const val ONE_TO_ONE_FD = "one-to-one-fd"
        const val GROUP_FD = "group-fd"
        private const val MAX_LEN = 16 * 1024
        private val ROOT = Regex("<(?:\\w+:)?mcdatainfo[\\s>]")

        /** Reads an <mcdatainfo> document; null when it is none. */
        fun parse(doc: String?): McDataInfo? {
            if (doc == null || doc.length > MAX_LEN || !ROOT.containsMatchIn(doc)) return null
            fun text(name: String): String? =
                Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>([^<]*)</(?:\\w+:)?$name>").find(doc)?.groupValues?.get(1)?.let(::unxml)?.trim()
            fun uri(name: String): String? =
                Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>\\s*<(?:\\w+:)?mcdataURI>([^<]*)</(?:\\w+:)?mcdataURI>").find(doc)
                    ?.groupValues?.get(1)?.let(::unxml)?.trim()
            return McDataInfo(text("request-type"), uri("mcdata-request-uri"), uri("mcdata-calling-user-id"), uri("mcdata-calling-group-id"))
        }

        /** A resource list (RFC 4826) naming one target: who a one-to-one message is for. */
        fun resourceList(target: String): String =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><resource-lists xmlns=\"urn:ietf:params:xml:ns:resource-lists\">" +
                "<list><entry uri=\"" + xml(target) + "\"/></list></resource-lists>"

        private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

        private fun unxml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&#34;", "\"").replace("&amp;", "&")
    }
}

/** The MIME bodies of an MCData MESSAGE, binary-safe (the signalling and payload are octets, not text). */
object McDataBody {
    const val INFO_TYPE = "application/vnd.3gpp.mcdata-info+xml"
    const val SIGNALLING_TYPE = "application/vnd.3gpp.mcdata-signalling"
    const val PAYLOAD_TYPE = "application/vnd.3gpp.mcdata-payload"
    const val RESOURCE_LISTS_TYPE = "application/resource-lists+xml"
    private const val MAX_PARTS = 8
    private val rng = SecureRandom()
    private val CRLF = byteArrayOf(13, 10)
    private val CRLF2 = byteArrayOf(13, 10, 13, 10)

    /** A multipart/mixed body (RFC 2046 §5.1) of the parts, and its Content-Type. No part holds the boundary. */
    fun build(parts: List<Pair<String, ByteArray>>): Pair<String, ByteArray> {
        while (true) {
            val boundary = "mcx" + ByteArray(12).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
            val delim = "--$boundary".toByteArray()
            if (parts.any { indexOf(it.second, delim, 0) >= 0 }) continue // never in practice: 96 random bits
            val o = ByteArrayOutputStream()
            for ((type, body) in parts) {
                o.write(delim)
                o.write("\r\nContent-Type: $type\r\n\r\n".toByteArray())
                o.write(body)
                o.write(CRLF)
            }
            o.write(delim)
            o.write("--\r\n".toByteArray())
            return "multipart/mixed;boundary=$boundary" to o.toByteArray()
        }
    }

    /** The parts of a body by content type: each part of a multipart/mixed one, or the one body. The first of a type wins. */
    fun parts(contentType: String?, body: ByteArray): Map<String, ByteArray> {
        val ct = contentType ?: return emptyMap()
        val type = ct.substringBefore(';').trim().lowercase()
        if (type != "multipart/mixed") return mapOf(type to body)
        val boundary = Regex("(?i)boundary=\"?([^\";]+)\"?").find(ct)?.groupValues?.get(1)?.trim() ?: return emptyMap()
        val delim = "--$boundary".toByteArray()
        val out = LinkedHashMap<String, ByteArray>()
        var pos = indexOf(body, delim, 0)
        var n = 0
        while (pos >= 0 && n < MAX_PARTS) {
            val after = pos + delim.size
            if (after + 1 < body.size && body[after] == '-'.code.toByte() && body[after + 1] == '-'.code.toByte()) break // the end
            val lineEnd = indexOf(body, CRLF, after)
            if (lineEnd < 0) break
            val start = lineEnd + 2
            val next = indexOf(body, delim, start)
            if (next < 0) break
            var end = next
            if (end - 2 >= start && body[end - 2] == 13.toByte() && body[end - 1] == 10.toByte()) end -= 2
            val h = indexOf(body, CRLF2, start)
            if (h in start until end) { // a part without headers has no type: passed over
                val headers = String(body, start, h - start, Charsets.UTF_8)
                val pt = headers.lines().firstOrNull { it.trim().lowercase().startsWith("content-type:") }
                    ?.substringAfter(':')?.substringBefore(';')?.trim()?.lowercase()
                if (pt != null && pt !in out) out[pt] = body.copyOfRange(h + 4, end)
            }
            pos = next
            n++
        }
        return out
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return from
        var i = maxOf(from, 0)
        val last = hay.size - needle.size
        outer@ while (i <= last) {
            for (k in needle.indices) if (hay[i + k] != needle[k]) { i++; continue@outer }
            return i
        }
        return -1
    }
}
