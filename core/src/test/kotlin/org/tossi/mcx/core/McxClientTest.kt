// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.tossi.mcx.core.floor.FloorCodec
import org.tossi.mcx.core.floor.FloorMessage
import org.tossi.mcx.core.floor.Subtype
import org.tossi.mcx.core.media.RtpPacketizer
import org.tossi.mcx.core.media.RtpParser
import org.tossi.mcx.core.media.RTP_HEADER
import org.tossi.mcx.core.media.SrtpContext
import org.tossi.mcx.core.sip.Header
import org.tossi.mcx.core.sip.SipMessage
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipResponse
import org.tossi.mcx.core.sip.SipStreamParser
import org.tossi.mcx.core.sip.StreamItem
import org.tossi.mcx.core.sip.responseTo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

const val ME = "sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org"
const val OTHER = "sip:001010100007489@ims.mnc001.mcc001.3gppnetwork.org"
const val GROUP = "sip:fire-team@ims.mnc001.mcc001.3gppnetwork.org"
const val PSI = "sip:mcptt@ims.mnc001.mcc001.3gppnetwork.org"
const val TOKEN = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl"

class FakeConn : StreamConnection {
    val toClient = Channel<ByteArray>(Channel.UNLIMITED)
    val fromClient = Channel<ByteArray>(Channel.UNLIMITED)
    var closed = false
    override val remoteIp = "192.168.1.111"
    override val localIp = "10.45.0.7"
    override suspend fun write(bytes: ByteArray) = fromClient.send(bytes)
    override suspend fun read(buffer: ByteArray): Int {
        val b = toClient.receiveCatching().getOrNull() ?: return -1
        b.copyInto(buffer)
        return b.size
    }
    override fun close() {
        closed = true
        toClient.close()
    }
}

/**
 * A client UDP socket whose far end is the scripted server. Once the server has seen the client's key for this port
 * (TestSrtp), it does the server's SRTP: [sent] holds what the client sent as the server reads it (decrypted), and
 * what goes into [inbound] in the clear reaches the client encrypted with the server's key, as the server sends it.
 */
class FakeUdp(override val localPort: Int) : UdpChannel {
    val sent = Channel<ByteArray>(Channel.UNLIMITED)
    val inbound = Channel<ByteArray>(Channel.UNLIMITED)
    var connectedTo: Pair<String, Int>? = null
    var closed = false
    var notDecrypted = 0 // packets from the client the server could not authenticate
    private val raw = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray, Boolean>())

    private class Peer(val client: TestSrtp.Client) {
        val rx = SrtpContext(client.key)
        val tx = SrtpContext(if (client.floor) TestSrtp.SERVER_FLOOR else TestSrtp.SERVER_MEDIA)
    }

    private var peer: Peer? = null

    private fun peer(): Peer? {
        val c = TestSrtp.client(localPort) ?: return null
        if (peer?.client !== c) peer = Peer(c)
        return peer
    }

    /** b reaches the client exactly as given: no SRTP (a forged or replayed packet). */
    fun sendRaw(b: ByteArray) {
        synchronized(raw) { raw += b }
        inbound.trySend(b)
    }

    override suspend fun send(bytes: ByteArray, length: Int, host: String, port: Int) {
        val b = bytes.copyOf(length)
        val p = peer()
        if (p == null) { // no SRTP yet
            sent.send(b)
            return
        }
        val rtcp = p.client.floor || org.tossi.mcx.core.media.isRtcp(b, length) // RTCP on an RTP port: the NAT keepalive
        val n = if (rtcp) p.rx.unprotectRtcp(b, length) else p.rx.unprotectRtp(b, length)
        if (n < 0) notDecrypted++
        sent.send(if (n < 0) b else b.copyOf(n))
    }

    override suspend fun receive(buffer: ByteArray): Int {
        val b = inbound.receiveCatching().getOrNull() ?: return -1
        val p = peer()
        if (p == null || synchronized(raw) { raw.remove(b) }) {
            b.copyInto(buffer)
            return b.size
        }
        val pkt = b.copyOf(b.size + SrtpContext.RTCP_OVERHEAD)
        val n = if (p.client.floor) p.tx.protectRtcp(pkt, b.size) else p.tx.protectRtp(pkt, b.size)
        check(n > 0) { "the test server could not protect its packet" }
        pkt.copyInto(buffer, 0, 0, n)
        return n
    }
    override fun connect(host: String, port: Int) {
        connectedTo = host to port
    }
    override fun close() {
        closed = true
        inbound.close()
    }
}

class ToneInput : AudioInput {
    var started = 0
    var stopped = 0
    override fun start() { started++ }
    override fun read(frame: ShortArray): Int {
        for (i in frame.indices) frame[i] = (if (i % 20 < 10) 4000 else -4000).toShort()
        return frame.size
    }
    override fun stop() { stopped++ }
}

class CountingOutput : AudioOutput {
    var frames = 0
    var loud = 0
    override fun start() {}
    override fun write(frame: ShortArray, count: Int) {
        frames++
        if (frame.take(count).any { it.toInt() != 0 }) loud++
    }
    override fun stop() {}
}

/** A TossiCore MCX stand-in on the far end of a FakeConn: answers with handler, CRLF to every CRLFCRLF ping. */
class ScriptedServer(scope: CoroutineScope, val handler: (SipRequest) -> SipResponse?) {
    val conn = FakeConn()
    val requests = mutableListOf<SipRequest>()
    val responses = mutableListOf<SipResponse>()
    var pings = 0
    var answerPings = true
    private var crlfs = 0

    init {
        scope.launch {
            val p = SipStreamParser()
            for (b in conn.fromClient) {
                for (item in p.feed(b)) {
                    when (item) {
                        StreamItem.Pong -> if (++crlfs % 2 == 0) {
                            pings++
                            if (answerPings) conn.toClient.trySend("\r\n".toByteArray())
                        }
                        is StreamItem.Message -> when (val m = item.message) {
                            is SipResponse -> {
                                TestSrtp.learn(String(m.body)) // a 200 to an invitation holds the client's offer
                                responses += m
                            }
                            is SipRequest -> {
                                TestSrtp.learn(String(m.body))
                                requests += m
                                handler(m)?.let { conn.toClient.trySend(it.encode()) } // the flow may be closed already
                            }
                        }
                    }
                }
            }
        }
    }

    fun last(method: String) = requests.last { it.method == method }
}

fun answer(req: SipRequest, code: Int, reason: String, extra: List<Header> = emptyList(), body: String = ""): SipResponse {
    val r = responseTo(req, code, reason, "srvtag", extra)
    return SipResponse(code, reason, r.headers, body.toByteArray())
}

/** What the server answers (internal/session/sdp.go): its addresses, and its SRTP keys for both streams. */
val SDP_ANSWER = "v=0\r\no=- 7 7 IN IP4 192.168.1.111\r\ns=TossiCore MCX\r\nc=IN IP4 192.168.1.111\r\nt=0 0\r\n" +
    "m=audio 40004 RTP/SAVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendrecv\r\na=crypto:${TestSrtp.SERVER_MEDIA.sdes(1)}\r\n" +
    "m=application 40006 udp MCPTT\r\na=fmtp:MCPTT mc_queueing\r\na=crypto:${TestSrtp.SERVER_FLOOR.sdes(1)}\r\n"

/** The same answer without keys: a server (or a path) that would run the call in the clear. */
val SDP_ANSWER_CLEAR = SDP_ANSWER.replace("RTP/SAVP", "RTP/AVP").lines().filterNot { it.startsWith("a=crypto:") }.joinToString("\n")

fun mcxServer(req: SipRequest): SipResponse? = when (req.method) {
    "REGISTER" -> if (req.header("Authorization") != "Bearer $TOKEN") {
        answer(req, 401, "Unauthorized", listOf(Header("WWW-Authenticate", "Bearer realm=\"tossi-mcx\", error=\"invalid_token\"")))
    } else {
        val exp = req.header("Expires")!!
        answer(req, 200, "OK", listOf(Header("Contact", req.header("Contact")!! + ";expires=$exp"), Header("Expires", exp),
            Header("Flow-Timer", "120"), Header("Require", "outbound")))
    }
    "INVITE" -> answer(req, 200, "OK", listOf(Header("Contact", "<sip:mcptt@192.168.1.111:5071;transport=tls>"),
        Header("Content-Type", "application/sdp")), SDP_ANSWER)
    "BYE" -> answer(req, 200, "OK")
    else -> null
}

@OptIn(ExperimentalCoroutinesApi::class)
class McxClientTest {
    private val cfg = ClientConfig("192.168.1.111", 5071, "ims.mnc001.mcc001.3gppnetwork.org", PSI)

    private class Rig(val client: McxClient, val server: ScriptedServer, val udps: List<FakeUdp>, val input: ToneInput, val output: CountingOutput)

    private fun TestScope.rig(handler: (SipRequest) -> SipResponse? = ::mcxServer): Rig {
        val server = ScriptedServer(backgroundScope, handler)
        val udps = ArrayList<FakeUdp>()
        val input = ToneInput()
        val output = CountingOutput()
        val client = McxClient(
            cfg, { _, _ -> server.conn }, { FakeUdp(50000 + 10 * udps.size).also { udps += it } }, input, output,
            backgroundScope, clock = { testScheduler.currentTime }, io = StandardTestDispatcher(testScheduler),
        )
        return Rig(client, server, udps, input, output)
    }

    private suspend fun FakeUdp.floorSent(): List<FloorMessage> {
        val out = ArrayList<FloorMessage>()
        while (true) {
            val b = sent.tryReceive().getOrNull() ?: break
            out += FloorCodec.parseAll(b)
        }
        return out
    }

    private fun FakeUdp.drain(): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        while (true) out += sent.tryReceive().getOrNull() ?: break
        return out
    }

    @Test
    fun registerJoinTalkListenLeave() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        assertEquals(Registration.Registered, r.client.state.value.registration)
        val reg = r.server.last("REGISTER")
        assertEquals("Bearer $TOKEN", reg.header("Authorization"))
        assertTrue(reg.header("Contact")!!.contains("reg-id=1") && reg.header("Contact")!!.contains("+sip.instance"))
        assertEquals("sip:ims.mnc001.mcc001.3gppnetwork.org", reg.uri)

        r.client.joinGroup(GROUP)
        runCurrent()
        val inv = r.server.last("INVITE")
        assertEquals(PSI, inv.uri)
        assertTrue(String(inv.body).contains("<mcpttURI>$GROUP</mcpttURI>"))
        val offer = String(inv.body)
        assertTrue(offer.contains("m=audio 50000 RTP/SAVP 0"), "the voice is offered with SRTP")
        assertTrue(offer.contains("m=application 50010 udp MCPTT"))
        assertEquals(2, offer.lines().count { it.startsWith("a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:") }, "a key for each stream")
        val ack = r.server.last("ACK")
        assertEquals("sip:mcptt@192.168.1.111:5071;transport=tls", ack.uri) // the remote target
        assertEquals("srvtag", SipMessage.param(ack.header("To")!!, "tag"))
        assertEquals(inv.callId, ack.callId)
        assertEquals(1L to "ACK", ack.cseq)
        val call = r.client.state.value.call!!
        assertEquals(FloorState.NoPermission, call.floor)
        val (rtp, floor) = r.udps
        assertEquals("192.168.1.111" to 40006, floor.connectedTo)
        assertEquals("192.168.1.111" to 40004, rtp.connectedTo)
        assertTrue(rtp.drain().any { it.size == 8 && (it[1].toInt() and 0xff) == 201 }, "NAT latch RR on the RTP port")
        assertTrue(floor.drain().any { it.size == 8 && (it[1].toInt() and 0xff) == 201 }, "NAT latch RR on the floor port")

        // talk
        r.client.pushToTalk(true)
        runCurrent()
        assertEquals(listOf(Subtype.FloorRequest), floor.floorSent().map { it.subtype })
        assertEquals(FloorState.PendingRequest, r.client.state.value.call!!.floor)
        floor.inbound.send(FloorMessage(Subtype.FloorGranted, ackRequested = true, ssrc = 1, duration = 30, grantedSsrc = 0xABC).marshal())
        runCurrent()
        assertEquals(FloorState.HasPermission, r.client.state.value.call!!.floor)
        assertEquals(ME, r.client.state.value.call!!.talker)
        val acks = floor.floorSent()
        assertEquals(Subtype.FloorAck, acks.single().subtype)
        assertEquals(Subtype.FloorGranted, acks.single().ackedType)
        advanceTimeBy(1_000)
        val voice = rtp.drain().mapNotNull { RtpParser.parse(it, it.size)?.let { p -> p to it.size } }
        assertTrue(voice.size in 45..55, "about 50 packets in 1 s, got ${voice.size}")
        assertTrue(voice.all { (p, n) -> p.ssrc == 0xABCL && p.payloadType == 0 && n == 172 })
        assertTrue(voice.first().first.marker)
        assertTrue(voice.zipWithNext().all { (a, b) -> b.first.seq == (a.first.seq + 1) and 0xffff && b.first.timestamp - a.first.timestamp == 160L })

        r.client.pushToTalk(false)
        runCurrent()
        assertEquals(listOf(Subtype.FloorRelease), floor.floorSent().map { it.subtype })
        assertEquals(FloorState.PendingRelease, r.client.state.value.call!!.floor)
        advanceTimeBy(100)
        rtp.drain()
        advanceTimeBy(200)
        assertTrue(rtp.drain().isEmpty(), "no voice without the floor")
        assertEquals(r.input.started, r.input.stopped)
        floor.inbound.send(FloorMessage(Subtype.FloorIdle, ssrc = 1, sequence = 4).marshal())
        runCurrent()
        assertEquals(FloorState.NoPermission, r.client.state.value.call!!.floor)

        // listen
        floor.inbound.send(FloorMessage(Subtype.FloorTaken, ssrc = 1, grantedParty = OTHER, permissionToRequest = true, sequence = 5, grantedSsrc = 0x77).marshal())
        runCurrent()
        assertEquals(OTHER, r.client.state.value.call!!.talker)
        val pk = RtpPacketizer(0x77, 100, 1000)
        val buf = ByteArray(172)
        repeat(20) {
            val n = pk.packetize(ByteArray(160) { 0x10 }, 160, 160, buf)
            rtp.inbound.send(buf.copyOf(n))
            advanceTimeBy(20)
        }
        advanceTimeBy(200)
        assertEquals(20L, r.client.mediaStats().rtpReceived)
        assertTrue(r.output.loud >= 18, "played ${r.output.loud} loud frames")
        assertEquals(0, rtp.notDecrypted + floor.notDecrypted, "every packet of the client is SRTP with its offered key")
        assertEquals(0L, r.client.mediaStats().srtpRejected)

        // leave, unregister
        r.client.leaveGroup()
        assertNull(r.client.state.value.call)
        val bye = r.server.last("BYE")
        assertEquals(inv.callId, bye.callId)
        assertEquals(2L to "BYE", bye.cseq)
        assertTrue(rtp.closed && floor.closed)
        r.client.unregister()
        assertEquals("0", r.server.last("REGISTER").header("Expires"))
        assertEquals(Registration.Unregistered, r.client.state.value.registration)
        assertTrue(r.server.conn.closed)
        r.client.close()
    }

    @Test
    fun rejectedTokenIs401AndFailed() = runTest {
        val r = rig()
        val e = assertFailsWith<McxException> { r.client.register("eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ5In0.YmFk", ME) }
        assertEquals(401, e.code)
        assertEquals(Registration.Failed, r.client.state.value.registration)
        assertTrue(r.client.state.value.lastError!!.contains("sign in again"))
        assertTrue(!e.message!!.contains("eyJ"), "no token in errors")
        r.client.close()
    }

    @Test
    fun refusedInviteIsAckedAndThrown() = runTest {
        val r = rig { req -> if (req.method == "INVITE") answer(req, 403, "Forbidden") else mcxServer(req) }
        r.client.register(TOKEN, ME)
        val e = assertFailsWith<McxException> { r.client.joinGroup(GROUP) }
        assertEquals(403, e.code)
        runCurrent()
        val inv = r.server.last("INVITE")
        val ack = r.server.last("ACK")
        assertEquals(inv.topBranch, ack.topBranch) // the ACK of a non-2xx is part of the INVITE transaction
        assertNull(r.client.state.value.call)
        assertTrue(r.udps.all { it.closed })
        r.client.close()
    }

    @Test
    fun anAnswerWithoutSrtpKeysIsRefused() = runTest {
        val r = rig { req ->
            if (req.method == "INVITE") answer(req, 200, "OK", listOf(Header("Contact", "<sip:mcptt@192.168.1.111:5071;transport=tls>"),
                Header("Content-Type", "application/sdp")), SDP_ANSWER_CLEAR) else mcxServer(req)
        }
        r.client.register(TOKEN, ME)
        val e = assertFailsWith<McxException> { r.client.joinGroup(GROUP) }
        assertEquals(488, e.code)
        assertTrue(e.message!!.contains("no SRTP keys"))
        runCurrent()
        assertEquals(1, r.server.requests.count { it.method == "BYE" }, "the call the server set up is ended")
        assertNull(r.client.state.value.call, "never a call in the clear")
        assertTrue(r.udps.all { it.closed })
        r.client.close()
    }

    @Test
    fun aForgedOrReplayedPacketIsDropped() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.joinGroup(GROUP)
        val (rtp, floor) = r.udps
        val taken = FloorMessage(Subtype.FloorTaken, ssrc = 1, grantedParty = OTHER, permissionToRequest = true, sequence = 5, grantedSsrc = 0x77).marshal()

        floor.sendRaw(taken) // in the clear: anyone could have sent it
        runCurrent()
        assertNull(r.client.state.value.call!!.talker, "a floor message without SRTP is not taken")
        assertEquals(1L, r.client.mediaStats().srtpRejected)

        val wire = taken.copyOf(taken.size + SrtpContext.RTCP_OVERHEAD) // as the server sends it
        val n = SrtpContext(TestSrtp.SERVER_FLOOR).protectRtcp(wire, taken.size)
        floor.sendRaw(wire.copyOf(n))
        runCurrent()
        assertEquals(OTHER, r.client.state.value.call!!.talker)
        floor.sendRaw(wire.copyOf(n)) // the same packet again
        runCurrent()
        assertEquals(2L, r.client.mediaStats().srtpRejected, "a replay is dropped")

        val voice = ByteArray(RTP_HEADER + 160)
        RtpPacketizer(0x77, 1, 0).packetize(ByteArray(160), 160, 160, voice)
        rtp.sendRaw(voice) // clear RTP
        advanceTimeBy(100)
        assertEquals(0L, r.client.mediaStats().rtpReceived)
        assertEquals(3L, r.client.mediaStats().srtpRejected)
        r.client.close()
    }

    @Test
    fun keepalivePingsAndALostFlowFails() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        advanceTimeBy(121_000)
        assertEquals(1, r.server.pings)
        assertEquals(Registration.Registered, r.client.state.value.registration)
        r.server.answerPings = false
        advanceTimeBy(121_000 + MCX_PONG)
        withTimeout(1_000) { r.client.state.first { it.registration == Registration.Failed } }
        assertEquals("connection lost", r.client.state.value.lastError)
        r.client.close()
    }

    @Test
    fun serverByeEndsTheCallAndOptionsIsAnswered() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.joinGroup(GROUP)
        val inv = r.server.last("INVITE")
        val options = "OPTIONS sip:x SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bKo1\r\nFrom: <$PSI>;tag=s\r\n" +
            "To: <$ME>\r\nCall-ID: o1\r\nCSeq: 1 OPTIONS\r\nContent-Length: 0\r\n\r\n"
        val bye = "BYE sip:x SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bKb9\r\nFrom: <$PSI>;tag=srvtag\r\n" +
            "To: <$ME>;tag=x\r\nCall-ID: ${inv.callId}\r\nCSeq: 7 BYE\r\nContent-Length: 0\r\n\r\n"
        r.server.conn.toClient.send((options + bye).toByteArray())
        runCurrent()
        val answers = r.server.responses
        assertEquals(listOf(200 to "OPTIONS", 200 to "BYE"), answers.map { it.code to it.cseq!!.second })
        assertNull(r.client.state.value.call)
        assertEquals("the server ended the call", r.client.state.value.notice) // a passing remark, not an error (radio mode 2026-11-12)
        r.client.close()
    }

    @Test
    fun floorRequestGivesUpAfterC101() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.joinGroup(GROUP)
        val floor = r.udps[1]
        floor.drain()
        r.client.pushToTalk(true)
        advanceTimeBy(2_000)
        assertEquals(3, floor.floorSent().count { it.subtype == Subtype.FloorRequest })
        assertEquals(FloorState.NoPermission, r.client.state.value.call!!.floor)
        assertEquals("no answer to the floor request", r.client.state.value.notice) // a passing remark, not an error (radio mode 2026-11-12)
        r.client.close()
    }

    @Test
    fun noAnswerIsBounded() = runTest {
        val r = rig { null }
        val e = assertFailsWith<McxException> { r.client.register(TOKEN, ME) }
        assertEquals(408, e.code)
        r.client.close()
    }

    @Test
    fun closeReleasesEverything() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.joinGroup(GROUP)
        r.client.close()
        runCurrent()
        assertTrue(r.server.conn.closed)
        assertTrue(r.udps.all { it.closed })
        assertNotNull(r.client.state.value)
    }

    // ---- recovery: the client is the only owner of reconnect (the host never rebuilds it to reconnect)

    /** A server that takes many connections: each connect is a new flow; refuse makes the connect fail. */
    private class Servers(val scope: CoroutineScope, val now: () -> Long, val handler: (SipRequest) -> SipResponse?) {
        val all = ArrayList<ScriptedServer>()
        val attempts = ArrayList<Long>()
        var refuse = false
        val current get() = all.last()
        val connector = StreamConnector { _, _ ->
            attempts += now()
            if (refuse) throw java.io.IOException("connection refused")
            ScriptedServer(scope, handler).also { all += it }.conn
        }
    }

    private fun TestScope.servers(handler: (SipRequest) -> SipResponse? = ::mcxServer) =
        Servers(backgroundScope, { testScheduler.currentTime }, handler)

    private fun TestScope.client(servers: Servers, udps: MutableList<FakeUdp> = ArrayList()) = McxClient(
        cfg, servers.connector, { FakeUdp(50000 + 10 * udps.size).also { udps += it } }, ToneInput(), CountingOutput(),
        backgroundScope, clock = { testScheduler.currentTime }, io = StandardTestDispatcher(testScheduler),
    )

    @Test
    fun lostFlowIsRecoveredAndTheCallRejoined() = runTest {
        val servers = servers()
        val udps = ArrayList<FakeUdp>()
        val client = client(servers, udps)
        client.register(TOKEN, ME)
        client.joinGroup(GROUP)
        val contact = servers.current.last("REGISTER").header("Contact")
        servers.current.conn.toClient.close() // the server, or the path, drops the flow
        runCurrent()
        val lost = client.state.value
        assertEquals(Registration.Failed, lost.registration)
        assertEquals(503, lost.failureCode)
        assertNull(lost.call)
        assertTrue(udps.all { it.closed }, "the ended call's sockets are released")
        val wait = assertNotNull(lost.retryAt, "a lost flow is retried") - testScheduler.currentTime
        assertTrue(wait in 500..1_000, "first retry after 50-100 % of 1 s, got $wait")

        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, servers.all.size, "one reconnect")
        assertEquals(contact, servers.current.last("REGISTER").header("Contact"), "same +sip.instance and reg-id")
        val back = client.state.value
        assertEquals(Registration.Registered, back.registration)
        assertNull(back.retryAt)
        assertNull(back.failureCode)
        assertEquals(GROUP, back.call?.groupUri, "the call the loss ended is rejoined")
        assertTrue(String(servers.current.last("INVITE").body).contains("<mcpttURI>$GROUP</mcpttURI>"))
        advanceTimeBy(300_000)
        assertEquals(2, servers.attempts.size, "a healthy flow is not reconnected")
        client.close()
    }

    @Test
    fun aCallTheUserLeftIsNotRejoined() = runTest {
        val servers = servers()
        val client = client(servers)
        client.register(TOKEN, ME)
        client.joinGroup(GROUP)
        client.leaveGroup()
        servers.current.conn.toClient.close()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(Registration.Registered, client.state.value.registration)
        assertNull(client.state.value.call)
        assertTrue(servers.current.requests.none { it.method == "INVITE" })
        client.close()
    }

    @Test
    fun anUnreachableServerIsRetriedWithACappedBackoff() = runTest {
        val servers = servers()
        val client = client(servers)
        client.register(TOKEN, ME)
        servers.refuse = true
        servers.current.conn.toClient.close()
        advanceTimeBy(10 * 60_000L)
        val st = client.state.value
        assertEquals(Registration.Failed, st.registration)
        assertEquals(503, st.failureCode)
        assertNotNull(st.retryAt, "still retrying")
        // waits of 50-100 % of 1, 2, 4, 8, 16, then 30 s: never more often, never longer
        val gaps = servers.attempts.zipWithNext { a, b -> b - a }
        assertTrue(gaps.all { it in 500..McxClient.RECONNECT_MAX_MS }, "gaps $gaps")
        assertTrue(gaps.drop(5).all { it >= McxClient.RECONNECT_MAX_MS / 2 }, "capped backoff, gaps $gaps")
        assertTrue(servers.attempts.size in 20..45, "${servers.attempts.size} attempts in 10 min")
        client.close()
    }

    @Test
    fun aRefusalStopsTheRetries() = runTest {
        var refuse = false
        val servers = servers { req -> if (refuse && req.method == "REGISTER") answer(req, 403, "Forbidden") else mcxServer(req) }
        val client = client(servers)
        client.register(TOKEN, ME)
        refuse = true
        servers.current.conn.toClient.close()
        advanceTimeBy(1_001)
        runCurrent()
        val st = client.state.value
        assertEquals(Registration.Failed, st.registration)
        assertEquals(403, st.failureCode)
        assertNull(st.retryAt, "given up: the host must act")
        advanceTimeBy(600_000)
        assertEquals(2, servers.attempts.size, "no retries after a refusal")
        client.close()
    }

    @Test
    fun aNetworkChangeReconnectsAtOnce() = runTest {
        val servers = servers()
        val client = client(servers)
        client.register(TOKEN, ME)
        client.joinGroup(GROUP)
        advanceTimeBy(5_000)
        client.networkChanged()
        runCurrent()
        assertTrue(servers.all[0].conn.closed, "the flow of the old network is dropped")
        assertEquals(2, servers.all.size, "reconnected without a backoff wait")
        assertEquals(Registration.Registered, client.state.value.registration)
        assertEquals(GROUP, client.state.value.call?.groupUri)
        client.close()
    }

    @Test
    fun unregisterStopsTheRetries() = runTest {
        val servers = servers()
        val client = client(servers)
        client.register(TOKEN, ME)
        servers.refuse = true
        servers.current.conn.toClient.close()
        runCurrent()
        client.unregister()
        client.networkChanged() // does nothing once unregistered
        advanceTimeBy(600_000)
        assertEquals(1, servers.attempts.size)
        assertEquals(Registration.Unregistered, client.state.value.registration)
        assertNull(client.state.value.retryAt)
        client.close()
    }

    private companion object {
        const val MCX_PONG = McxClient.PONG_TIMEOUT_MS
    }
}
