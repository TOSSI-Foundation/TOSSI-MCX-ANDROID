// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sdp

import org.tossi.mcx.core.media.SrtpKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdpTest {
    @Test
    fun offerIsWhatTheServerReads() {
        assertEquals(
            "v=0\r\no=- 42 42 IN IP4 10.45.0.7\r\ns=-\r\nc=IN IP4 10.45.0.7\r\nt=0 0\r\n" +
                "m=audio 50000 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=ptime:20\r\na=sendrecv\r\n" +
                "m=application 50010 udp MCPTT\r\na=fmtp:MCPTT mc_queueing\r\n",
            SdpOffer("10.45.0.7", 50000, 50010, 42).encode(),
        )
    }

    // what internal/session/sdp.go Answer.Marshal writes for that offer
    private val answer = "v=0\r\no=- 7 7 IN IP4 192.168.1.111\r\ns=TossiCore MCX\r\nc=IN IP4 192.168.1.111\r\nt=0 0\r\n" +
        "m=audio 40004 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendrecv\r\n" +
        "m=application 40006 udp MCPTT\r\na=fmtp:MCPTT mc_queueing\r\n"

    @Test
    fun readsTheServersAnswer() {
        assertEquals(SdpAnswer("192.168.1.111", 40004, 0, "PCMU/8000", 40006, true), Sdp.parseAnswer(answer))
    }

    @Test
    fun mediaLevelAddressWins() {
        val a = Sdp.parseAnswer(answer.replace("a=rtpmap:0 PCMU/8000\r\n", "c=IN IP4 10.1.1.1\r\na=rtpmap:0 PCMU/8000\r\n"))
        assertEquals("10.1.1.1", a.ip)
    }

    @Test
    fun refusesAnAnswerItCannotUse() {
        assertFailsWith<SdpException> { Sdp.parseAnswer(answer.replace("m=audio 40004", "m=audio 0")) }
        assertFailsWith<SdpException> { Sdp.parseAnswer(answer.replace("m=application 40006", "m=application 0")) }
        assertFailsWith<SdpException> { Sdp.parseAnswer(answer.replace("PCMU/8000", "AMR-WB/16000")) }
        assertFailsWith<SdpException> { Sdp.parseAnswer(answer.replace("c=IN IP4 192.168.1.111", "c=IN IP4 0.0.0.0")) }
        assertFailsWith<SdpException> { Sdp.parseAnswer("v=0\r\n") }
    }

    @Test
    fun anSrtpOfferHasAKeyOnEachStream() {
        val mk = SrtpKey.random()
        val fk = SrtpKey.random()
        val lines = SdpOffer("10.45.0.7", 50000, 50010, 42, mediaKey = mk, floorKey = fk).encode().split("\r\n")
        val audio = lines.indexOf("m=audio 50000 RTP/SAVP 0")
        val floor = lines.indexOf("m=application 50010 udp MCPTT")
        assertTrue(audio in 0 until floor)
        assertEquals("a=crypto:" + mk.sdes(1), lines.subList(audio, floor).single { it.startsWith("a=crypto:") })
        assertEquals("a=crypto:" + fk.sdes(1), lines.subList(floor, lines.size).single { it.startsWith("a=crypto:") })
        assertFailsWith<IllegalArgumentException>("both streams or neither") { SdpOffer("10.0.0.1", 5000, 5002, 1, mediaKey = mk) }
    }

    @Test
    fun readsTheServersKeys() {
        val mk = SrtpKey.random()
        val fk = SrtpKey.random()
        val srtp = answer.replace("RTP/AVP", "RTP/SAVP").replace("a=sendrecv\r\n", "a=sendrecv\r\na=crypto:${mk.sdes(1)}\r\n") +
            "a=crypto:${fk.sdes(1)}\r\n"
        val a = Sdp.parseAnswer(srtp)
        assertContentEquals(mk.key, a.mediaKey!!.key)
        assertContentEquals(fk.salt, a.floorKey!!.salt)
        assertNull(Sdp.parseAnswer(answer).mediaKey, "a clear answer has no keys")
        assertNull(Sdp.parseAnswer(answer + "a=crypto:${fk.sdes(2)}\r\n").floorKey, "another tag: not for this offer")
    }

    @Test
    fun offerRefusesBadInput() {
        assertFailsWith<IllegalArgumentException> { SdpOffer("10.0.0.1\r\nm=x", 5000, 5002, 1) }
        assertFailsWith<IllegalArgumentException> { SdpOffer("10.0.0.1", 0, 5002, 1) }
    }
}

class VideoSdpTest {
    @Test
    fun aVideoOfferAndItsAnswer() {
        val offer = SdpOffer("10.45.0.7", 50000, 50010, 42, video = true).encode()
        for (want in listOf("m=video 50000 RTP/AVP 96", "a=rtpmap:96 H264/90000", "packetization-mode=1", "a=rtcp-fb:96 nack pli",
            "m=application 50010 udp MCVideo", "a=fmtp:MCVideo mc_queueing")) {
            kotlin.test.assertTrue(offer.contains(want), "offer without $want:\n$offer")
        }
        val answer = "v=0\r\no=- 7 7 IN IP4 192.168.1.111\r\ns=TossiCore MCX\r\nc=IN IP4 192.168.1.111\r\nt=0 0\r\n" +
            "m=video 40004 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=rtcp-fb:96 nack pli\r\n" +
            "m=application 40006 udp MCVideo\r\na=fmtp:MCVideo mc_queueing\r\n"
        val a = Sdp.parseAnswer(answer)
        kotlin.test.assertTrue(a.video && a.payloadType == 96 && a.floorPort == 40006 && a.queueing)
        assertFailsWith<SdpException> { Sdp.parseAnswer(answer.replace("H264/90000", "VP8/90000")) }
        assertFailsWith<SdpException>("video with MCPTT floor control") { Sdp.parseAnswer(answer.replace("udp MCVideo", "udp MCPTT")) }
    }
}
