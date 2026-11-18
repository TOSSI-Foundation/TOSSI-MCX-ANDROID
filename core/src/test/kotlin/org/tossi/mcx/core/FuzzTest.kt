// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import org.tossi.mcx.core.floor.FloorCodec
import org.tossi.mcx.core.floor.FloorMessage
import org.tossi.mcx.core.floor.FloorParseException
import org.tossi.mcx.core.floor.FloorParticipant
import org.tossi.mcx.core.floor.Subtype
import org.tossi.mcx.core.media.RtpParser
import org.tossi.mcx.core.sdp.Sdp
import org.tossi.mcx.core.sdp.SdpException
import org.tossi.mcx.core.sip.McpttBody
import org.tossi.mcx.core.sip.SipMessage
import org.tossi.mcx.core.sip.SipParseException
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipStreamParser
import org.tossi.mcx.core.sip.StreamItem
import org.tossi.mcx.core.sip.responseTo
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Malformed input from the network: every parser may refuse it only with its own exception (which closes the flow or
 * drops the datagram), never crash with another one, and never buffer without bound. Seeded, so a failure repeats.
 */
class FuzzTest {
    private val response = "SIP/2.0 200 OK\r\n" +
        "Via: SIP/2.0/TLS 10.45.0.7;branch=z9hG4bKabc;rport=40000;received=10.45.0.7\r\n" +
        "From: <$ME>;tag=aa\r\nTo: <$ME>;tag=bb\r\nCall-ID: c1\r\nCSeq: 2 REGISTER\r\n" +
        "Contact: <sip:cx@10.45.0.7;transport=tls;ob>;expires=3000\r\nFlow-Timer: 120\r\nContent-Length: 0\r\n\r\n"
    private val invite200 = "SIP/2.0 200 OK\r\nVia: SIP/2.0/TLS 10.45.0.7;branch=z9hG4bKi\r\nFrom: <$ME>;tag=a\r\n" +
        "To: <$PSI>;tag=s\r\nCall-ID: c2\r\nCSeq: 1 INVITE\r\nContact: <sip:mcptt@192.168.1.111:5071;transport=tls>\r\n" +
        "Content-Type: multipart/mixed;boundary=mcx\r\nContent-Length: ${multipart().length}\r\n\r\n" + multipart()
    private val bye = "BYE sip:cx@10.45.0.7 SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bKb\r\n" +
        "From: <$PSI>;tag=s\r\nTo: <$ME>;tag=a\r\nCall-ID: c2\r\nCSeq: 7 BYE\r\nContent-Length: 0\r\n\r\n"

    private fun multipart() = McpttBody.multipart(SDP_ANSWER, McpttBody.info(GROUP, ME))

    // ---- SIP over the TLS stream

    @Test
    fun aContentLengthNearIntMaxIsRefusedNotOverflowed() {
        for (cl in listOf("2147483647", "2147483600", "2147418112", "65536", "99999999999", "+70000", "1e9", " 0x10")) {
            assertFailsWith<SipParseException>("Content-Length $cl") {
                SipStreamParser().feed("SIP/2.0 200 OK\r\nCall-ID: x\r\nContent-Length: $cl\r\n\r\n".toByteArray())
            }
        }
    }

    @Test
    fun controlCharactersInsideALineAreRefused() {
        for (bad in listOf("Via: a\nX-Injected: 1", "Via: a\rb", "Via: a\u0000b")) {
            assertFailsWith<SipParseException>(bad) {
                SipStreamParser().feed("SIP/2.0 200 OK\r\n$bad\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
        }
        assertFailsWith<SipParseException> { SipStreamParser().feed("\nSIP/2.0 200 OK\r\nl: 0\r\n\r\n".toByteArray()) }
        assertFailsWith<SipParseException> { SipStreamParser().feed("SIP/2.0 200\tOK\r\nl: 0\r\n\r\n".toByteArray()) }
    }

    @Test
    fun mutatedSipNeverCrashesTheParser() {
        val rnd = Random(1111)
        val seeds = listOf(response, invite200, bye).map { it.toByteArray() }
        var parsed = 0
        repeat(4_000) { round ->
            val msg = mutate(rnd, seeds[round % seeds.size])
            val stream = if (rnd.nextBoolean()) msg + seeds[rnd.nextInt(seeds.size)] else msg
            val p = SipStreamParser()
            try {
                for (chunk in chunks(rnd, stream)) {
                    for (item in p.feed(chunk)) {
                        if (item is StreamItem.Message) {
                            parsed++
                            touch(item.message)
                        }
                    }
                }
            } catch (_: SipParseException) {
                // refused: the client closes the flow and reconnects
            } catch (e: Exception) {
                fail("round $round: ${e.javaClass.simpleName} on ${Ids.clean(String(stream, Charsets.ISO_8859_1), 200)}")
            }
        }
        assertTrue(parsed > 500, "the mutations still leave many readable messages ($parsed)")
    }

    @Test
    fun binaryJunkIsRefusedWithinTheBufferLimit() {
        val rnd = Random(7)
        repeat(200) { round ->
            val p = SipStreamParser(maxMessage = 4096)
            var fed = 0
            try {
                while (fed < 64 * 1024) {
                    val junk = rnd.nextBytes(1 + rnd.nextInt(3000))
                    p.feed(junk)
                    fed += junk.size
                }
                fail("round $round: $fed octets of junk were buffered without a refusal")
            } catch (_: SipParseException) {
                assertTrue(fed <= 2 * 4096 + 3000, "refused after $fed octets")
            } catch (e: Exception) {
                fail("round $round: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Everything the client reads from a message must hold up too. */
    private fun touch(m: SipMessage) {
        m.callId
        m.cseq
        m.topBranch
        m.headerValues("Via")
        for (c in m.headerValues("Contact")) {
            SipMessage.uri(c)
            SipMessage.param(c, "expires")
        }
        m.header("To")?.let { SipMessage.param(it, "tag") }
        McpttBody.sdpOf(m)?.let {
            try {
                Sdp.parseAnswer(it)
            } catch (_: SdpException) {
            }
        }
        if (m is SipRequest) responseTo(m, 200, "OK", "t").encode()
        m.encode()
    }

    // ---- SDP answer

    @Test
    fun mutatedSdpIsRefusedOnlyWithSdpException() {
        val rnd = Random(24380)
        val seed = SDP_ANSWER.toByteArray()
        repeat(4_000) { round ->
            val text = String(mutate(rnd, seed), Charsets.UTF_8)
            try {
                val a = Sdp.parseAnswer(text)
                assertTrue(a.rtpPort in 1..65535 && a.floorPort in 1..65535, "ports of $a")
                assertTrue(a.ip.all { it.isLetterOrDigit() || it == '.' || it == ':' }, "address of $a")
            } catch (_: SdpException) {
            } catch (e: Exception) {
                fail("round $round: ${e.javaClass.simpleName} on ${Ids.clean(text, 200)}")
            }
        }
    }

    @Test
    fun anAnswerMustGiveAnIpAddress() {
        for (host in listOf("evil.example.org", "localhost", "1.2.3", "256.1.1.1", "a:b:g::1")) {
            assertFailsWith<SdpException>(host) { Sdp.parseAnswer(SDP_ANSWER.replace("c=IN IP4 192.168.1.111", "c=IN IP4 $host")) }
        }
        Sdp.parseAnswer(SDP_ANSWER.replace("c=IN IP4 192.168.1.111", "c=IN IP6 fd00::1"))
    }

    // ---- floor control (UDP) and RTP

    @Test
    fun mutatedFloorMessagesNeverCrashTheCodecOrTheParticipant() {
        val rnd = Random(380)
        val seeds = listOf(
            FloorMessage(Subtype.FloorGranted, ackRequested = true, ssrc = 1, duration = 30, grantedSsrc = 0xABC, priority = 3),
            FloorMessage(Subtype.FloorTaken, ssrc = 1, grantedParty = OTHER, permissionToRequest = true, sequence = 5),
            FloorMessage(Subtype.FloorDeny, ssrc = 1, rejectCause = 1, rejectPhrase = "busy"),
            FloorMessage(Subtype.FloorQueuePositionInfo, ssrc = 1, queue = org.tossi.mcx.core.floor.QueueInfo(2, 1)),
            FloorMessage(Subtype.FloorRevoke, ssrc = 1, rejectCause = 2),
        ).map { it.marshal() }
        val fp = FloorParticipant(ME, 42)
        var now = 0L
        repeat(6_000) { round ->
            val b = if (round % 10 == 0) rnd.nextBytes(rnd.nextInt(80)) else mutate(rnd, seeds[round % seeds.size])
            try {
                for (m in FloorCodec.parseAll(b, b.size)) {
                    now += 20
                    fp.receive(m, now)
                    if (round % 3 == 0) fp.ptt(rnd.nextBoolean(), now)
                    fp.expire(now + 600)
                }
            } catch (_: FloorParseException) {
            } catch (e: Exception) {
                fail("round $round: ${e.javaClass.simpleName} on ${b.joinToString("") { "%02x".format(it) }}")
            }
        }
    }

    @Test
    fun junkOnTheRtpPortNeverCrashesTheParser() {
        val rnd = Random(3550)
        repeat(20_000) { round ->
            val b = rnd.nextBytes(rnd.nextInt(200))
            if (b.isNotEmpty() && rnd.nextBoolean()) b[0] = (0x80 or (b[0].toInt() and 0x3f)).toByte() // mostly version 2
            try {
                val p = RtpParser.parse(b, b.size) ?: return@repeat
                assertTrue(p.payloadOffset >= 12 && p.payloadLength >= 0 && p.payloadOffset + p.payloadLength <= b.size, "bounds of $p")
            } catch (e: Exception) {
                fail("round $round: ${e.javaClass.simpleName}")
            }
        }
    }

    // ---- mutation helpers

    private fun mutate(rnd: Random, seed: ByteArray): ByteArray {
        var b = seed.copyOf()
        repeat(1 + rnd.nextInt(4)) {
            if (b.isEmpty()) return b
            b = when (rnd.nextInt(8)) {
                0 -> b.also { it[rnd.nextInt(it.size)] = rnd.nextInt(256).toByte() } // one octet
                1 -> b.copyOf(rnd.nextInt(b.size)) // cut short
                2 -> { // junk inserted
                    val at = rnd.nextInt(b.size)
                    b.copyOfRange(0, at) + rnd.nextBytes(1 + rnd.nextInt(16)) + b.copyOfRange(at, b.size)
                }
                3 -> { // a run removed
                    val at = rnd.nextInt(b.size)
                    b.copyOfRange(0, at) + b.copyOfRange(minOf(b.size, at + 1 + rnd.nextInt(24)), b.size)
                }
                4 -> { // an interesting token where a digit was
                    val digits = b.indices.filter { b[it] in '0'.code.toByte()..'9'.code.toByte() }
                    if (digits.isEmpty()) b else {
                        val at = digits[rnd.nextInt(digits.size)]
                        val token = listOf("2147483647", "-1", "99999999999", "0", "65535", "", "4294967296").random(rnd)
                        b.copyOfRange(0, at) + token.toByteArray() + b.copyOfRange(at + 1, b.size)
                    }
                }
                5 -> b.also { it[rnd.nextInt(it.size)] = listOf('\r', '\n', ':', ';', '<', '>', '"', ' ', '\u0000').random(rnd).code.toByte() }
                6 -> b + b.copyOfRange(0, rnd.nextInt(b.size)) // a repeated prefix
                else -> b.also { // a bit flip in the binary header area
                    val i = rnd.nextInt(minOf(it.size, 16))
                    it[i] = (it[i].toInt() xor (1 shl rnd.nextInt(8))).toByte()
                }
            }
        }
        return b
    }

    private fun chunks(rnd: Random, b: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i < b.size) {
            val n = minOf(b.size - i, 1 + rnd.nextInt(if (rnd.nextInt(4) == 0) 3 else 700))
            out += b.copyOfRange(i, i + n)
            i += n
        }
        return out
    }
}
