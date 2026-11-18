// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class H264RtpTest {
    private fun nal(type: Int, size: Int, seed: Int = type) = ByteArray(size) { if (it == 0) (0x60 or type).toByte() else (it * 31 + seed).toByte() }
    private val sps = nal(Nal.SPS, 12)
    private val pps = nal(Nal.PPS, 4)
    private fun key(t: Long) = VideoFrame(listOf(sps, pps, nal(Nal.IDR, 5000)), t, keyframe = true)
    private fun delta(t: Long, seed: Int) = VideoFrame(listOf(nal(Nal.SLICE, 1500, seed)), t, keyframe = false)

    private fun Iterable<ByteArray>.through(d: H264Depacketizer): List<H264Depacketizer.Result> =
        map { b -> d.push(RtpParser.parse(b, b.size)!!, b) }

    @Test
    fun aKeyframeGoesInPacketsThatFitAndComesBackWhole() {
        val pk = H264Packetizer(0xCAFE, 65530, 96, maxPayload = 1100)
        val packets = pk.packetize(key(1_000_000))
        assertTrue(packets.all { it.size <= RTP_HEADER + 1100 }, "every packet fits the radio path")
        assertEquals(listOf(true), packets.map { it[1].toInt() and 0x80 != 0 }.filter { it }, "one marker")
        assertTrue(packets.last()[1].toInt() and 0x80 != 0, "on the last packet")
        val ts = RtpParser.parse(packets[0], packets[0].size)!!.timestamp
        assertEquals(90_000L, ts, "1 s at 90 kHz")
        val got = packets.through(H264Depacketizer()).last()
        val frame = assertNotNull(got.frame)
        assertTrue(frame.keyframe)
        assertEquals(3, frame.nals.size)
        frame.nals.zip(key(0).nals).forEach { (a, b) -> assertContentEquals(b, a) }
        assertEquals(1_000_000L, frame.timestampUs)
    }

    @Test
    fun aLostFragmentDropsThePicturesUntilTheNextKeyframe() {
        val pk = H264Packetizer(1, 100, 96)
        val d = H264Depacketizer()
        assertNotNull(pk.packetize(key(0)).through(d).last().frame)
        val broken = pk.packetize(delta(66_000, 1)).toMutableList()
        broken.removeAt(0) // the first fragment of the second picture lost: its end comes after a gap
        val rs = broken.through(d)
        assertTrue(rs.any { it.needKeyframe }, "the receiver asks for a keyframe")
        assertTrue(rs.all { it.frame == null })
        assertNull(pk.packetize(delta(132_000, 2)).through(d).last().frame, "it refers to the lost one")
        val again = pk.packetize(key(198_000)).through(d).last()
        assertTrue(again.frame?.keyframe == true, "a keyframe starts the picture again")
        assertNotNull(pk.packetize(delta(264_000, 3)).through(d).last().frame)
    }

    @Test
    fun aNewTransmitterStartsAtTheirKeyframe() {
        val d = H264Depacketizer()
        val pk = H264Packetizer(1, 0, 96)
        val first = pk.packetize(delta(0, 1)).through(d)
        assertTrue(first.first().needKeyframe)
        assertNull(first.last().frame, "a picture that needs an earlier one")
        assertNotNull(pk.packetize(key(66_000)).through(d).last().frame)
    }

    @Test
    fun stapAPacketsAreRead() {
        val b = ByteArray(RTP_HEADER + 1 + 2 + sps.size + 2 + pps.size)
        b[0] = 0x80.toByte(); b[1] = (0x80 or 96).toByte()
        var i = RTP_HEADER
        b[i++] = Nal.STAP_A.toByte()
        for (n in listOf(sps, pps)) {
            b[i++] = (n.size shr 8).toByte(); b[i++] = n.size.toByte()
            n.copyInto(b, i); i += n.size
        }
        val r = H264Depacketizer().push(RtpParser.parse(b, b.size)!!, b)
        assertNull(r.frame, "settings alone are no keyframe")
    }

    @Test
    fun keyframeRequests() {
        val pli = rtcpPli(0x11, 0x22)
        assertTrue(isRtcp(pli, pli.size))
        assertTrue(wantsKeyframe(pli, pli.size))
        val rr = rtcpEmptyReceiverReport(5)
        assertTrue(wantsKeyframe(rr + pli, rr.size + pli.size), "in a compound packet")
        assertTrue(!wantsKeyframe(rr, rr.size))
        val p = H264Packetizer(1, 0, 96).packetize(delta(0, 1))[0]
        assertTrue(!isRtcp(p, p.size), "H.264 on PT 96 is RTP")
    }
}
