// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sip

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SipTest {
    private val ok = "SIP/2.0 200 OK\r\n" +
        "Via: SIP/2.0/TLS 10.0.0.2;branch=z9hG4bKabc;rport=40000;received=10.0.0.2\r\n" +
        "From: <sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org>;tag=aa\r\n" +
        "To: <sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org>;tag=bb\r\n" +
        "Call-ID: c1\r\nCSeq: 2 REGISTER\r\n" +
        "Contact: <sip:cx@10.0.0.2;transport=tls;ob>;expires=3000, <sip:other@x>;expires=10\r\n" +
        "Flow-Timer: 120\r\nl: 0\r\n\r\n"

    private val invite = "INVITE sip:cx@10.0.0.2 SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bKs1\r\n" +
        "From: <sip:mcptt@x>;tag=s\r\nTo: <sip:me@x>;tag=m\r\nCall-ID: c2\r\nCSeq: 9 BYE\r\nContent-Type: text/plain\r\n" +
        "Content-Length: 5\r\n\r\nhello"

    private fun parseAll(chunks: List<ByteArray>): List<StreamItem> {
        val p = SipStreamParser()
        return chunks.flatMap { p.feed(it) }
    }

    @Test
    fun parsesAResponse() {
        val m = (parseAll(listOf(ok.toByteArray())).single() as StreamItem.Message).message
        assertIs<SipResponse>(m)
        assertEquals(200, m.code)
        assertEquals("z9hG4bKabc", m.topBranch)
        assertEquals(2L to "REGISTER", m.cseq)
        assertEquals("120", m.header("flow-timer"))
        assertEquals(2, m.headerValues("Contact").size)
        assertEquals("3000", SipMessage.param(m.headerValues("Contact")[0], "expires"))
        assertEquals("sip:cx@10.0.0.2;transport=tls;ob", SipMessage.uri(m.headerValues("Contact")[0]))
        assertEquals("bb", SipMessage.param(m.header("To")!!, "tag"))
    }

    @Test
    fun framesSplitAndMergedReads() {
        val all = ("\r\n" + ok + invite + "\r\n").toByteArray()
        val whole = parseAll(listOf(all))
        assertEquals(4, whole.size)
        assertEquals(StreamItem.Pong, whole[0])
        assertEquals(StreamItem.Pong, whole[3])
        // every split point, and one octet at a time
        for (cut in 1 until all.size) {
            val got = parseAll(listOf(all.copyOfRange(0, cut), all.copyOfRange(cut, all.size)))
            assertEquals(4, got.size, "cut at $cut")
        }
        val bytes = parseAll(all.map { byteArrayOf(it) })
        assertEquals(4, bytes.size)
        val req = (bytes[2] as StreamItem.Message).message as SipRequest
        assertEquals("INVITE", req.method)
        assertContentEquals("hello".toByteArray(), req.body)
    }

    @Test
    fun roundTrip() {
        val m = (parseAll(listOf(invite.toByteArray())).single() as StreamItem.Message).message
        val again = (parseAll(listOf(m.encode())).single() as StreamItem.Message).message as SipRequest
        assertEquals("sip:cx@10.0.0.2", again.uri)
        assertEquals(m.headers.filter { it.name != "Content-Length" }, again.headers.filter { it.name != "Content-Length" })
        assertContentEquals(m.body, again.body)
    }

    @Test
    fun refusesWhatBreaksFraming() {
        assertFailsWith<SipParseException> { parseAll(listOf("SIP/2.0 200 OK\r\nCall-ID: x\r\n\r\n".toByteArray())) }
        assertFailsWith<SipParseException> { parseAll(listOf("SIP/2.0 200 OK\r\nContent-Length: -1\r\n\r\n".toByteArray())) }
        assertFailsWith<SipParseException> { parseAll(listOf("SIP/2.0 200 OK\r\nContent-Length: 70000\r\n\r\n".toByteArray())) }
        assertFailsWith<SipParseException> { parseAll(listOf(("SIP/2.0 200 OK\r\n" + "X: y\r\n".repeat(101) + "l: 0\r\n\r\n").toByteArray())) }
        assertFailsWith<SipParseException> { parseAll(listOf(ByteArray(70_000) { 'a'.code.toByte() })) }
        assertFailsWith<SipParseException> { parseAll(listOf("SIP/2.0 200 OK\r\nVia: a\r\n b\r\nl: 0\r\n\r\n".toByteArray())) }
    }

    private val leg = Leg(
        ownUri = "sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org", callId = "cid1", fromTag = "ft1",
        viaHost = "10.45.0.7", contact = "sip:c1@10.45.0.7;transport=tls;ob", userAgent = "TossiCore-MCX-Android/0.1",
    )
    private val token = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln"

    @Test
    fun registerBytes() {
        val r = Requests.register("sip:ims.mnc001.mcc001.3gppnetwork.org", leg, 1, "z9hG4bKb1", "11111111-2222-4333-8444-555555555555", 3600, token)
        assertEquals(
            "REGISTER sip:ims.mnc001.mcc001.3gppnetwork.org SIP/2.0\r\n" +
                "Via: SIP/2.0/TLS 10.45.0.7;branch=z9hG4bKb1;rport\r\n" +
                "Max-Forwards: 70\r\n" +
                "From: <sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org>;tag=ft1\r\n" +
                "To: <sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org>\r\n" +
                "Call-ID: cid1\r\n" +
                "CSeq: 1 REGISTER\r\n" +
                "Contact: <sip:c1@10.45.0.7;transport=tls;ob>;+sip.instance=\"<urn:uuid:11111111-2222-4333-8444-555555555555>\";reg-id=1\r\n" +
                "Expires: 3600\r\n" +
                "Supported: outbound, path\r\n" +
                "Authorization: Bearer $token\r\n" +
                "User-Agent: TossiCore-MCX-Android/0.1\r\n" +
                "Content-Length: 0\r\n\r\n",
            String(r.encode()),
        )
    }

    @Test
    fun inviteBytesMirrorTheGoClient() {
        val sdp = "v=0\r\n"
        val r = Requests.invite("sip:mcptt@ims.mnc001.mcc001.3gppnetwork.org", leg, 1, "z9hG4bKi1", token, sdp,
            "sip:fire-team@ims.mnc001.mcc001.3gppnetwork.org")
        val text = String(r.encode())
        assertTrue(text.startsWith("INVITE sip:mcptt@ims.mnc001.mcc001.3gppnetwork.org SIP/2.0\r\n"))
        assertTrue(text.contains("\r\nTo: <sip:mcptt@ims.mnc001.mcc001.3gppnetwork.org>\r\n"))
        assertTrue(text.contains("\r\nAccept-Contact: *;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mcptt\"\r\n"))
        assertTrue(text.contains("\r\nContent-Type: multipart/mixed;boundary=mcx\r\n"))
        assertTrue(text.contains("\r\nAuthorization: Bearer $token\r\n"))
        assertTrue(!text.contains("P-Asserted-Identity"), "a client never asserts its own identity")
        val body = String(r.body)
        assertEquals(
            "--mcx\r\nContent-Type: application/sdp\r\n\r\nv=0\r\n" +
                "\r\n--mcx\r\nContent-Type: application/vnd.3gpp.mcptt-info+xml\r\n\r\n" +
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
                "<mcpttinfo xmlns=\"urn:3gpp:ns:mcpttInfo:1.0\"><mcptt-Params><session-type>chat</session-type>" +
                "<mcptt-request-uri type=\"Normal\"><mcpttURI>sip:fire-team@ims.mnc001.mcc001.3gppnetwork.org</mcpttURI></mcptt-request-uri>" +
                "<mcptt-calling-user-id type=\"Normal\"><mcpttURI>sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org</mcpttURI></mcptt-calling-user-id>" +
                "</mcptt-Params></mcpttinfo>\r\n--mcx--\r\n",
            body,
        )
        assertTrue(text.endsWith("Content-Length: ${r.body.size}\r\n\r\n$body"))
        // the SDP part comes back out of the body
        assertEquals("v=0\r\n", McpttBody.sdpOf(r))
    }

    @Test
    fun headerInjectionIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            Requests.register("sip:d", leg, 1, "z9hG4bKb", "u", 60, "abc\r\nX-Evil: 1")
        }
        assertFailsWith<IllegalArgumentException> {
            Requests.register("sip:d", leg.copy(ownUri = "sip:a@b>\r\nX: y"), 1, "z9hG4bKb", "u", 60, token)
        }
    }

    @Test
    fun responseToCopiesTheTransactionHeaders() {
        val req = (parseAll(listOf(invite.toByteArray())).single() as StreamItem.Message).message as SipRequest
        val res = String(responseTo(req, 200, "OK", "zz").encode())
        assertTrue(res.startsWith("SIP/2.0 200 OK\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bKs1\r\n"))
        assertTrue(res.contains("To: <sip:me@x>;tag=m\r\n")) // its tag kept
        assertTrue(res.contains("CSeq: 9 BYE\r\n"))
    }

    @Test
    fun branchesAreRfc3261AndRandom() {
        val a = org.tossi.mcx.core.Ids.branch()
        val b = org.tossi.mcx.core.Ids.branch()
        assertTrue(a.startsWith("z9hG4bK") && a.length == 7 + 32)
        assertTrue(a != b)
    }
}
