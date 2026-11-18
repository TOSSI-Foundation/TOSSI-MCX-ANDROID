// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

// H.264 over RTP (RFC 6184, packetization mode 1): a NAL unit that fits goes whole in one packet; a larger one is
// cut into FU-A fragments; STAP-A packets (several NAL units in one) are read. The RTP timestamp is the frame's time
// at 90 kHz; the marker bit is set on the last packet of a frame (an access unit).

/** One encoded video frame (an access unit): H.264 NAL units without start codes; a keyframe carries its SPS and PPS first. */
class VideoFrame(val nals: List<ByteArray>, val timestampUs: Long, val keyframe: Boolean) {
    val size: Int get() = nals.sumOf { it.size }
}

/** The NAL unit types this code reads (H.264 table 7-1, RFC 6184 §5.2). */
object Nal {
    const val SLICE = 1
    const val IDR = 5 // a keyframe's slice
    const val SPS = 7
    const val PPS = 8
    const val STAP_A = 24
    const val FU_A = 28

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1f
}

/**
 * Packs one sender's frames into RTP packets of at most [maxPayload] octets of payload: small enough that a packet,
 * with SRTP, UDP, IP and the GTP-U tunnel, fits the radio path (the uplink lost anything near 1500 octets). One SSRC,
 * the sequence number going on from frame to frame (an SRTP index is never used twice).
 */
class H264Packetizer(val ssrc: Long, private var seq: Int, private val payloadType: Int, private val maxPayload: Int = 1100) {
    init {
        require(maxPayload in 100..1400) { "an RTP payload of 100 to 1400 octets" }
    }

    /** The RTP packets of a frame, in order; the frame's 90 kHz timestamp on each, the marker on the last. */
    fun packetize(frame: VideoFrame): List<ByteArray> {
        val ts = (frame.timestampUs * 9 / 100) and 0xffffffffL
        val out = ArrayList<ByteArray>()
        val nals = frame.nals.filter { it.isNotEmpty() }
        for ((i, nal) in nals.withIndex()) {
            val last = i == nals.size - 1
            if (nal.size <= maxPayload) {
                out += packet(nal, 0, nal.size, null, ts, last)
                continue
            }
            // FU-A: the indicator keeps F and NRI with type 28; the header carries start/end and the NAL's own type
            val indicator = (nal[0].toInt() and 0xe0) or Nal.FU_A
            val type = nal[0].toInt() and 0x1f
            var off = 1 // the NAL's own header byte is not sent: the FU header carries its type
            val chunk = maxPayload - 2
            while (off < nal.size) {
                val n = minOf(chunk, nal.size - off)
                val start = off == 1
                val end = off + n == nal.size
                val fuHeader = (if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type
                out += packet(nal, off, n, byteArrayOf(indicator.toByte(), fuHeader.toByte()), ts, last && end)
                off += n
            }
        }
        return out
    }

    private fun packet(src: ByteArray, off: Int, n: Int, prefix: ByteArray?, ts: Long, marker: Boolean): ByteArray {
        val p = prefix?.size ?: 0
        val b = ByteArray(RTP_HEADER + p + n)
        b[0] = 0x80.toByte()
        b[1] = ((if (marker) 0x80 else 0) or (payloadType and 0x7f)).toByte()
        b[2] = (seq shr 8).toByte()
        b[3] = seq.toByte()
        b[4] = (ts shr 24).toByte()
        b[5] = (ts shr 16).toByte()
        b[6] = (ts shr 8).toByte()
        b[7] = ts.toByte()
        b[8] = (ssrc shr 24).toByte()
        b[9] = (ssrc shr 16).toByte()
        b[10] = (ssrc shr 8).toByte()
        b[11] = ssrc.toByte()
        prefix?.copyInto(b, RTP_HEADER)
        System.arraycopy(src, off, b, RTP_HEADER + p, n)
        seq = (seq + 1) and 0xffff
        return b
    }
}

/**
 * Puts frames back together from RTP packets in arrival order (the network does not reorder much on one path). A
 * lost packet breaks its frame, and every frame after it until a keyframe, because they refer to the lost one: those
 * are dropped, and [push] says a keyframe is needed (the caller sends a PLI). A frame larger than [maxFrame] is dropped.
 */
class H264Depacketizer(private val maxFrame: Int = 2 shl 20) {
    class Result(val frame: VideoFrame?, val needKeyframe: Boolean)

    private var expected = -1 // the next sequence number; -1 before the first packet
    private var ts = -1L
    private var ssrc = -1L
    private val nals = ArrayList<ByteArray>()
    private var size = 0
    private var fu: java.io.ByteArrayOutputStream? = null // a FU-A NAL being put together
    private var broken = true // until a keyframe: what came before is unknown

    /** Takes one RTP packet (header parsed as p, octets in b); returns a frame when this packet ends one. */
    fun push(p: RtpPacket, b: ByteArray): Result {
        var need = false
        if (p.ssrc != ssrc) { // a new transmitter: start from their next keyframe
            ssrc = p.ssrc
            reset()
            broken = true
            need = true
        } else if (expected >= 0 && p.seq != expected) {
            if (((p.seq - expected) and 0xffff) > 0x8000) return Result(null, false) // late or a duplicate: dropped
            reset() // a gap: this frame and its followers cannot be decoded
            if (!broken) need = true
            broken = true
        }
        expected = (p.seq + 1) and 0xffff
        if (ts >= 0 && p.timestamp != ts) reset() // a new frame began without the last one's marker
        ts = p.timestamp
        if (!take(b, p.payloadOffset, p.payloadLength)) {
            reset()
            if (!broken) need = true
            broken = true
        }
        if (!p.marker) return Result(null, need)
        val frame = done()
        if (frame == null) return Result(null, need)
        if (broken && !frame.keyframe) return Result(null, need) // still waiting for a keyframe
        broken = false
        return Result(frame, need)
    }

    private fun take(b: ByteArray, off: Int, n: Int): Boolean {
        if (n < 1) return false
        when (val type = b[off].toInt() and 0x1f) {
            in 1..23 -> add(b.copyOfRange(off, off + n))
            Nal.STAP_A -> {
                var i = off + 1
                val end = off + n
                while (i + 2 <= end) {
                    val len = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
                    i += 2
                    if (len == 0 || i + len > end) return false
                    add(b.copyOfRange(i, i + len))
                    i += len
                }
            }
            Nal.FU_A -> {
                if (n < 2) return false
                val h = b[off + 1].toInt() and 0xff
                val start = h and 0x80 != 0
                val end = h and 0x40 != 0
                if (start) {
                    fu = java.io.ByteArrayOutputStream().also {
                        it.write((b[off].toInt() and 0xe0) or (h and 0x1f)) // the NAL's header, put back
                    }
                }
                val f = fu ?: return false // a middle without its start: lost
                f.write(b, off + 2, n - 2)
                if (f.size() > maxFrame) return false
                if (end) {
                    fu = null
                    add(f.toByteArray())
                }
            }
            else -> return type != 0 // STAP-B, MTAP, FU-B: not in mode 1; dropped
        }
        return size <= maxFrame
    }

    private fun add(nal: ByteArray) {
        nals += nal
        size += nal.size
    }

    private fun done(): VideoFrame? {
        if (nals.isEmpty() || fu != null) {
            reset()
            return null
        }
        val frame = VideoFrame(ArrayList(nals), ts * 100 / 9, nals.any { Nal.type(it) == Nal.IDR })
        reset()
        return frame
    }

    private fun reset() {
        nals.clear()
        size = 0
        fu = null
    }
}

/** A Picture Loss Indication (RFC 4585 §6.3.1) from sender for the stream media: asks its sender for a keyframe. */
fun rtcpPli(sender: Long, media: Long): ByteArray = byteArrayOf(
    0x81.toByte(), 206.toByte(), 0, 2,
    (sender shr 24).toByte(), (sender shr 16).toByte(), (sender shr 8).toByte(), sender.toByte(),
    (media shr 24).toByte(), (media shr 16).toByte(), (media shr 8).toByte(), media.toByte(),
)

/** Whether an RTCP compound packet asks for a keyframe: a PLI or a FIR (RFC 4585 §6.3.1, RFC 5104 §4.3.1). */
fun wantsKeyframe(b: ByteArray, n: Int): Boolean {
    var i = 0
    while (i + 4 <= n) {
        if ((b[i].toInt() and 0xff) ushr 6 != 2) return false
        val size = ((((b[i + 2].toInt() and 0xff) shl 8) or (b[i + 3].toInt() and 0xff)) + 1) * 4
        if (i + size > n) return false
        val fmt = b[i].toInt() and 0x1f
        if ((b[i + 1].toInt() and 0xff) == 206 && (fmt == 1 || fmt == 4)) return true
        i += size
    }
    return false
}

/** Whether a packet on an RTP port is RTCP (RFC 5761 §4: the second octet 192..223). */
fun isRtcp(b: ByteArray, n: Int): Boolean = n >= 2 && (b[1].toInt() and 0xff) in 192..223
