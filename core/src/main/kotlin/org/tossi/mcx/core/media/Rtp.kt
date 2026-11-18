// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

/** PCMU at 8 kHz in 20 ms frames. */
object Pcmu {
    const val PAYLOAD_TYPE = 0
    const val SAMPLE_RATE = 8000
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = 160
}

/** The fixed RTP header (RFC 3550 §5.1). */
const val RTP_HEADER = 12

/**
 * Packs one talk burst's frames into RTP: one SSRC, sequence number and timestamp starting at random values
 * (RFC 3550 §5.1), the marker bit on the first packet of the burst (RFC 3551 §4.1). Owned by one sender.
 */
class RtpPacketizer(val ssrc: Long, private var seq: Int, private var timestamp: Long, private val payloadType: Int = Pcmu.PAYLOAD_TYPE) {
    private var first = true

    /**
     * The next packet starts a talk burst (the marker bit). The sequence number goes on from the last burst's: under
     * SRTP an index used twice would be one keystream twice, so one packetizer serves its SSRC for the whole call.
     */
    fun startBurst() {
        first = true
    }

    /** Writes the packet for payload[0 until length] into out (at least 12 + length octets); returns its length. */
    fun packetize(payload: ByteArray, length: Int, samples: Int, out: ByteArray): Int {
        out[0] = 0x80.toByte() // V=2, no padding, no extension, no CSRC
        out[1] = ((if (first) 0x80 else 0) or (payloadType and 0x7f)).toByte()
        out[2] = (seq shr 8).toByte()
        out[3] = seq.toByte()
        out[4] = (timestamp shr 24).toByte()
        out[5] = (timestamp shr 16).toByte()
        out[6] = (timestamp shr 8).toByte()
        out[7] = timestamp.toByte()
        out[8] = (ssrc shr 24).toByte()
        out[9] = (ssrc shr 16).toByte()
        out[10] = (ssrc shr 8).toByte()
        out[11] = ssrc.toByte()
        System.arraycopy(payload, 0, out, RTP_HEADER, length)
        first = false
        seq = (seq + 1) and 0xffff
        timestamp = (timestamp + samples) and 0xffffffffL
        return RTP_HEADER + length
    }
}

/** A received RTP packet's header fields and where its payload is in the datagram. */
data class RtpPacket(val payloadType: Int, val marker: Boolean, val seq: Int, val timestamp: Long, val ssrc: Long, val payloadOffset: Int, val payloadLength: Int)

object RtpParser {
    /** Reads an RTP header (CSRCs, extension and padding skipped); null when b is not an RTP version 2 packet. */
    fun parse(b: ByteArray, length: Int): RtpPacket? {
        if (length < RTP_HEADER) return null
        val b0 = b[0].toInt() and 0xff
        if (b0 shr 6 != 2) return null
        val pt = b[1].toInt() and 0x7f
        if (pt in 72..76) return null // RTCP SR/RR/SDES/BYE/APP sent to the RTP port (RFC 5761 §4)
        var off = RTP_HEADER + 4 * (b0 and 0x0f)
        if (b0 and 0x10 != 0) { // header extension: 4 octets, then its length in words
            if (off + 4 > length) return null
            off += 4 + 4 * ((b[off + 2].toInt() and 0xff) shl 8 or (b[off + 3].toInt() and 0xff))
        }
        var end = length
        if (b0 and 0x20 != 0) end -= b[length - 1].toInt() and 0xff
        if (off > end) return null
        fun u(i: Int) = b[i].toLong() and 0xff
        return RtpPacket(
            payloadType = pt,
            marker = b[1].toInt() and 0x80 != 0,
            seq = (u(2).toInt() shl 8) or u(3).toInt(),
            timestamp = (u(4) shl 24) or (u(5) shl 16) or (u(6) shl 8) or u(7),
            ssrc = (u(8) shl 24) or (u(9) shl 16) or (u(10) shl 8) or u(11),
            payloadOffset = off,
            payloadLength = end - off,
        )
    }
}

/** An empty RTCP Receiver Report (RFC 3550 §6.4.2, 8 octets): what the client sends to open its NAT bindings. */
fun rtcpEmptyReceiverReport(ssrc: Long): ByteArray = byteArrayOf(
    0x80.toByte(), 201.toByte(), 0, 1,
    (ssrc shr 24).toByte(), (ssrc shr 16).toByte(), (ssrc shr 8).toByte(), ssrc.toByte(),
)
