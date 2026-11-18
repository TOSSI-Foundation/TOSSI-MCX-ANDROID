// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.floor

// TS 24.380 floor control messages: RTCP APP packets (RFC 3550 §6.7) named "MCPT". The octets are the same as the
// TossiCore MCX server's internal/arbiter/msg.go (Marshal / Parse / ParseAll), field for field and in the same order:
//
//   |V=2|P| Subtype |   PT=APP=204  |            length             |
//   |                             SSRC                              |
//   |                           name=MCPT                           |
//   |                 fields: ID (8) | length (8) | value | padding |

/** The message type (TS 24.380 table 8.2.2.1-1), without the acknowledgement bit. */
enum class Subtype(val code: Int) {
    FloorRequest(0), FloorGranted(1), FloorTaken(2), FloorDeny(3), FloorRelease(4), FloorIdle(5), FloorRevoke(6),
    FloorQueuePositionRequest(8), FloorQueuePositionInfo(9), FloorAck(10);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): Subtype? = byCode[code]
    }
}

/** Queue Info: 1 is next; [NOT_QUEUED] when not in the queue. */
data class QueueInfo(val position: Int, val priority: Int)

/** One floor message. A field is sent when set: non-null, or a non-empty string. 8/16/32-bit values are kept unsigned in Int/Long. */
data class FloorMessage(
    val subtype: Subtype,
    val ackRequested: Boolean = false,
    val ssrc: Long = 0, // 32 bits
    val priority: Int? = null, // Floor Priority, 8 bits
    val duration: Int? = null, // seconds, 16 bits
    val rejectCause: Int? = null, // 16 bits
    val rejectPhrase: String = "",
    val queue: QueueInfo? = null,
    val grantedParty: String = "",
    val permissionToRequest: Boolean? = null,
    val userId: String = "",
    val queueSize: Int? = null,
    val sequence: Int? = null,
    val queuedUserId: String = "",
    val source: Int? = null,
    val ackedType: Subtype? = null,
    val indicator: Int? = null,
    val grantedSsrc: Long? = null,
    /**
     * Written as MCVideo transmission control (TS 24.581 §9: APP names MCV0/MCV1/MCV2, the subtypes numbered per name,
     * the granted SSRC in the Video SSRC field 23) instead of MCPTT floor control: the same messages, as the server's
     * arbiter.DialectMCVideo.
     */
    val video: Boolean = false,
) {
    fun marshal(): ByteArray = FloorCodec.marshal(this)
}

class FloorParseException(message: String) : Exception(message)

object FloorCodec {
    const val NOT_QUEUED = 254
    const val SOURCE_PARTICIPANT = 0
    const val SOURCE_CONTROLLING = 2

    private const val ACK_BIT = 0x10
    private const val PAD_BIT = 0x20
    private const val PT_APP = 204
    private const val HEADER = 12
    private const val NAME = "MCPT"
    private const val F_MESSAGE_NAME = 16 // MCVideo
    private const val F_VIDEO_SSRC = 23 // MCVideo: Video SSRC of the Transmitting User

    // each floor message's place in TS 24.581 tables 9.2.2.1-1 to -3: its APP name and its subtype there
    private val TO_VIDEO = mapOf(
        Subtype.FloorRequest to ("MCV0" to 0), Subtype.FloorRelease to ("MCV0" to 2),
        Subtype.FloorQueuePositionRequest to ("MCV0" to 3),
        Subtype.FloorGranted to ("MCV1" to 0), Subtype.FloorDeny to ("MCV1" to 1), Subtype.FloorTaken to ("MCV1" to 2),
        Subtype.FloorRevoke to ("MCV1" to 4), Subtype.FloorQueuePositionInfo to ("MCV1" to 5), Subtype.FloorIdle to ("MCV1" to 15),
        Subtype.FloorAck to ("MCV2" to 4),
    )
    private val FROM_VIDEO = TO_VIDEO.entries.associate { (k, v) -> v to k }

    // field IDs (TS 24.380 table 8.2.3.1-2)
    private const val F_PRIORITY = 0
    private const val F_DURATION = 1
    private const val F_REJECT = 2
    private const val F_QUEUE_INFO = 3
    private const val F_GRANTED_PARTY = 4
    private const val F_PERMISSION = 5
    private const val F_USER_ID = 6
    private const val F_QUEUE_SIZE = 7
    private const val F_SEQUENCE = 8
    private const val F_QUEUED_USER = 9
    private const val F_SOURCE = 10
    private const val F_MESSAGE_TYPE = 12
    private const val F_INDICATOR = 13
    private const val F_GRANTED_SSRC = 14

    private class Out {
        var b = ByteArray(64)
        var n = 0
        fun put(x: Int) {
            if (n == b.size) b = b.copyOf(b.size * 2)
            b[n++] = x.toByte()
        }
        fun put(xs: ByteArray) = xs.forEach { put(it.toInt()) }
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    private fun Out.field(id: Int, value: ByteArray) {
        val v = if (value.size > 255) value.copyOf(255) else value // a field's length is one octet
        put(id)
        put(v.size)
        put(v)
        while (n % 4 != 0) put(0)
    }

    fun marshal(m: FloorMessage): ByteArray {
        val (name, sub) = if (m.video) TO_VIDEO.getValue(m.subtype) else NAME to m.subtype.code
        val o = Out()
        o.put(2 shl 6 or (sub and 0x0f) or (if (m.ackRequested) ACK_BIT else 0))
        o.put(PT_APP)
        o.put(0); o.put(0) // length, set below
        o.put(u32(m.ssrc))
        o.put(name.toByteArray(Charsets.US_ASCII))
        m.priority?.let { o.field(F_PRIORITY, byteArrayOf(it.toByte(), 0)) }
        m.duration?.let { o.field(F_DURATION, u16(it)) }
        m.rejectCause?.let { o.field(F_REJECT, u16(it) + m.rejectPhrase.toByteArray(Charsets.UTF_8)) }
        m.queue?.let { o.field(F_QUEUE_INFO, byteArrayOf(it.position.toByte(), it.priority.toByte())) }
        if (m.grantedParty.isNotEmpty()) o.field(F_GRANTED_PARTY, m.grantedParty.toByteArray(Charsets.UTF_8))
        m.permissionToRequest?.let { o.field(F_PERMISSION, u16(if (it) 1 else 0)) }
        if (m.userId.isNotEmpty()) o.field(F_USER_ID, m.userId.toByteArray(Charsets.UTF_8))
        m.queueSize?.let { o.field(F_QUEUE_SIZE, u16(it)) }
        m.sequence?.let { o.field(F_SEQUENCE, u16(it)) }
        if (m.queuedUserId.isNotEmpty()) o.field(F_QUEUED_USER, m.queuedUserId.toByteArray(Charsets.UTF_8))
        m.source?.let { o.field(F_SOURCE, u16(it)) }
        m.ackedType?.let {
            if (m.video) {
                val (an, asub) = TO_VIDEO.getValue(it)
                o.field(F_MESSAGE_TYPE, byteArrayOf((asub and 0x0f).toByte(), 0))
                o.field(F_MESSAGE_NAME, an.toByteArray(Charsets.US_ASCII))
            } else {
                o.field(F_MESSAGE_TYPE, byteArrayOf((it.code and 0x0f).toByte(), 0))
            }
        }
        m.indicator?.let { o.field(F_INDICATOR, u16(it)) }
        m.grantedSsrc?.let { o.field(if (m.video) F_VIDEO_SSRC else F_GRANTED_SSRC, u32(it) + byteArrayOf(0, 0)) } // SSRC, 2 spare
        val words = o.n / 4 - 1
        o.b[2] = (words shr 8).toByte()
        o.b[3] = words.toByte()
        return o.b.copyOf(o.n)
    }

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xff
    private fun ByteArray.u16(i: Int) = u8(i) shl 8 or u8(i + 1)
    private fun ByteArray.u32(i: Int) = (u16(i).toLong() shl 16) or u16(i + 2).toLong()

    /** The APP name of an RTCP APP packet when it is floor or transmission control; null for another RTCP packet. */
    private fun floorName(b: ByteArray, off: Int, len: Int): String? {
        if (len < HEADER || b.u8(off + 1) != PT_APP) return null
        val name = String(b, off + 8, 4, Charsets.US_ASCII)
        return name.takeIf { it == NAME || it == "MCV0" || it == "MCV1" || it == "MCV2" }
    }

    /**
     * Decodes one RTCP packet as a floor message; null when it is another RTCP packet or a message type this client
     * does not know. Unknown fields are skipped.
     */
    fun parse(b: ByteArray, off: Int = 0, len: Int = b.size - off): FloorMessage? {
        if (len < 4) throw FloorParseException("RTCP packet of $len octets")
        if (b.u8(off) shr 6 != 2) throw FloorParseException("RTCP version ${b.u8(off) shr 6}, want 2")
        if (b.u8(off + 1) != PT_APP) return null
        if (len < HEADER) throw FloorParseException("floor message of $len octets: shorter than its 12-octet header")
        val name = floorName(b, off, len) ?: return null
        val video = name != NAME
        val size = (b.u16(off + 2) + 1) * 4
        if (size > len || size < HEADER) throw FloorParseException("floor message says $size octets, has $len")
        var end = size
        if (b.u8(off) and PAD_BIT != 0) {
            end -= b.u8(off + size - 1)
            if (end < HEADER) throw FloorParseException("floor message padding of ${b.u8(off + size - 1)} octets is longer than the message")
        }
        val code = b.u8(off) and 0x0f
        val subtype = (if (video) FROM_VIDEO[name to code] else Subtype.of(code)) ?: return null // no procedure for it
        var m = FloorMessage(subtype = subtype, ackRequested = b.u8(off) and ACK_BIT != 0, ssrc = b.u32(off + 4), video = video)
        var ackedCode: Int? = null
        var ackedName = "MCV0" // what the server acknowledges: a message of this client's
        var p = HEADER
        while (p + 2 <= end) {
            val id = b.u8(off + p)
            val n = b.u8(off + p + 1)
            if (p + 2 + n > end) throw FloorParseException("field $id of $n octets runs past the message")
            val v = b.copyOfRange(off + p + 2, off + p + 2 + n)
            when {
                video && id == F_GRANTED_SSRC -> {} // the Audio SSRC of the Transmitting User: video only here
                video && id == F_VIDEO_SSRC -> if (n >= 4) m = m.copy(grantedSsrc = v.u32(0))
                video && id == F_MESSAGE_NAME -> ackedName = String(v, Charsets.US_ASCII)
                video && id == F_MESSAGE_TYPE -> if (n >= 1) ackedCode = v.u8(0) and 0x0f
                else -> m = field(m, id, v)
            }
            p += (2 + n + 3) / 4 * 4
        }
        if (video && ackedCode != null) m = m.copy(ackedType = FROM_VIDEO[ackedName to ackedCode])
        return m
    }

    /** Decodes every floor message of a compound RTCP packet (RFC 3550 §6.1), skipping the other RTCP packets. */
    fun parseAll(b: ByteArray, len: Int = b.size): List<FloorMessage> {
        val out = ArrayList<FloorMessage>(1)
        var off = 0
        while (len - off >= 4) {
            val size = (b.u16(off + 2) + 1) * 4
            if (size > len - off) throw FloorParseException("RTCP packet says $size octets, ${len - off} left")
            parse(b, off, size)?.let { out += it }
            off += size
        }
        return out
    }

    private fun field(m: FloorMessage, id: Int, v: ByteArray): FloorMessage {
        fun need(n: Int) {
            if (v.size < n) throw FloorParseException("field $id of ${v.size} octets, want at least $n")
        }
        fun text() = String(v, Charsets.UTF_8)
        return when (id) {
            F_PRIORITY -> { need(1); m.copy(priority = v.u8(0)) }
            F_DURATION -> { need(2); m.copy(duration = v.u16(0)) }
            F_REJECT -> { need(2); m.copy(rejectCause = v.u16(0), rejectPhrase = String(v, 2, v.size - 2, Charsets.UTF_8)) }
            F_QUEUE_INFO -> { need(2); m.copy(queue = QueueInfo(v.u8(0), v.u8(1))) }
            F_GRANTED_PARTY -> m.copy(grantedParty = text())
            F_PERMISSION -> { need(2); m.copy(permissionToRequest = v.u16(0) != 0) }
            F_USER_ID -> m.copy(userId = text())
            F_QUEUE_SIZE -> { need(2); m.copy(queueSize = v.u16(0)) }
            F_SEQUENCE -> { need(2); m.copy(sequence = v.u16(0)) }
            F_QUEUED_USER -> m.copy(queuedUserId = text())
            F_SOURCE -> { need(2); m.copy(source = v.u16(0)) }
            F_MESSAGE_TYPE -> {
                need(1)
                Subtype.of(v.u8(0) and 0x0f)?.let { m.copy(ackedType = it) } ?: m
            }
            F_INDICATOR -> { need(2); m.copy(indicator = v.u16(0)) }
            F_GRANTED_SSRC -> { need(4); m.copy(grantedSsrc = v.u32(0)) }
            else -> m // a field this client does not know
        }
    }
}
