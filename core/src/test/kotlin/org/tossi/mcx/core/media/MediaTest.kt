// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaTest {
    @Test
    fun muLawTableMatchesTheReferenceEncoderEverywhere() {
        for (s in Short.MIN_VALUE..Short.MAX_VALUE) {
            assertEquals(G711.encodeSlow(s.toShort()), G711.encode(s.toShort()), "sample $s")
        }
    }

    @Test
    fun muLawKnownCodes() {
        assertEquals(0xFF.toByte(), G711.encode(0)) // zero is 0xFF in mu-law
        assertEquals(0, G711.decode(0xFF.toByte()).toInt())
        assertEquals(0x80.toByte(), G711.encode(Short.MAX_VALUE)) // the loudest positive code
        assertEquals(0x00.toByte(), G711.encode(Short.MIN_VALUE))
        assertEquals(32124, G711.decode(0x80.toByte()).toInt())
        assertEquals(-32124, G711.decode(0x00.toByte()).toInt())
    }

    @Test
    fun muLawRoundTripStaysWithinItsStep() {
        for (s in -32000..32000 step 7) {
            val back = G711.decode(G711.encode(s.toShort())).toInt()
            val step = maxOf(8, abs(s) / 16) // the segment's quantisation step is at most 1/16 of the magnitude
            assertTrue(abs(back - s) <= step, "sample $s came back as $back")
        }
    }

    @Test
    fun rtpPacketizeAndParse() {
        val pk = RtpPacketizer(ssrc = 0xDEADBEEF, seq = 0xFFFF, timestamp = 0xFFFFFF60)
        val out = ByteArray(RTP_HEADER + 160)
        val payload = ByteArray(160) { it.toByte() }
        assertEquals(172, pk.packetize(payload, 160, 160, out))
        val p1 = RtpParser.parse(out, 172)!!
        assertEquals(RtpPacket(0, true, 0xFFFF, 0xFFFFFF60, 0xDEADBEEF, 12, 160), p1)
        pk.packetize(payload, 160, 160, out)
        val p2 = RtpParser.parse(out, 172)!!
        assertEquals(0, p2.seq) // wrapped
        assertEquals(0L, p2.timestamp) // wrapped: 0xFFFFFF60 + 160
        assertEquals(false, p2.marker)
        assertEquals(0x80, out[0].toInt() and 0xff)
    }

    @Test
    fun rtpParserSkipsCsrcExtensionPaddingAndRtcp() {
        val b = byteArrayOf(
            0xB1.toByte(), 0, 0, 1, 0, 0, 0, 2, 0, 0, 0, 3, // V=2 P=1 X=1 CC=1
            0, 0, 0, 9, // CSRC
            0x10, 0, 0, 1, 1, 2, 3, 4, // extension of 1 word
            7, 7, 0, 2, // 2 octets of payload + 2 of padding
        )
        val p = RtpParser.parse(b, b.size)!!
        assertEquals(24, p.payloadOffset)
        assertEquals(2, p.payloadLength)
        assertNull(RtpParser.parse(rtcpEmptyReceiverReport(1), 8)) // shorter than RTP
        assertNull(RtpParser.parse(byteArrayOf(0x80.toByte(), 201.toByte(), 0, 1, 0, 0, 0, 1, 0, 0, 0, 0), 12)) // RTCP RR
    }

    @Test
    fun jitterBufferWaits60msThenPlaysInOrder() {
        val jb = JitterBuffer()
        jb.push(10, 1, byteArrayOf(10))
        jb.push(12, 1, byteArrayOf(12)) // out of order
        jb.push(11, 1, byteArrayOf(11))
        repeat(3) { assertIs<Playout.Idle>(jb.pop()) } // 3 frames = 60 ms of delay
        for (want in 10..12) assertEquals(want.toByte(), (jb.pop() as Playout.Frame).payload[0])
        assertIs<Playout.Conceal>(jb.pop()) // 13 is missing: silence in its place
        jb.push(13, 1, byteArrayOf(13)) // too late now
        assertEquals(1L, jb.dropped)
        jb.push(14, 1, byteArrayOf(14))
        assertEquals(14.toByte(), (jb.pop() as Playout.Frame).payload[0])
    }

    @Test
    fun jitterBufferEndsABurstAndRestartsOnANewTalker() {
        val jb = JitterBuffer(idleAfter = 3)
        jb.push(1, 1, byteArrayOf(1))
        repeat(3) { jb.pop() }
        assertIs<Playout.Frame>(jb.pop())
        assertIs<Playout.Conceal>(jb.pop())
        assertIs<Playout.Conceal>(jb.pop())
        assertIs<Playout.Idle>(jb.pop()) // 3 missing in a row: the burst is over
        assertIs<Playout.Idle>(jb.pop())
        jb.push(500, 2, byteArrayOf(5)) // a new talker
        repeat(3) { assertIs<Playout.Idle>(jb.pop()) }
        assertEquals(5.toByte(), (jb.pop() as Playout.Frame).payload[0])
    }

    @Test
    fun jitterBufferWrapsSequenceNumbers() {
        val jb = JitterBuffer()
        jb.push(65535, 1, byteArrayOf(1))
        jb.push(0, 1, byteArrayOf(2))
        repeat(3) { jb.pop() }
        assertEquals(1.toByte(), (jb.pop() as Playout.Frame).payload[0])
        assertEquals(2.toByte(), (jb.pop() as Playout.Frame).payload[0])
    }
}
