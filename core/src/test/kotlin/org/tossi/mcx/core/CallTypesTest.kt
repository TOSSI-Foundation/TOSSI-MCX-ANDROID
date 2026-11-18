// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tossi.mcx.core.sip.MCPTT_INFO_TYPE
import org.tossi.mcx.core.sip.McpttBody
import org.tossi.mcx.core.sip.McpttInfo
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server's requests to the client and the call types this client starts (Phase B). */
@OptIn(ExperimentalCoroutinesApi::class)
class CallTypesTest {
    private val cfg = ClientConfig("192.168.1.111", 5071, "ims.mnc001.mcc001.3gppnetwork.org", PSI)

    private class Rig(val client: McxClient, val server: ScriptedServer)

    /** The usual server, which also takes MESSAGEs (alerts) with a 200. */
    private fun serverWithMessages(req: SipRequest): SipResponse? =
        if (req.method == "MESSAGE") answer(req, 200, "OK") else mcxServer(req)

    private fun TestScope.rig(): Rig {
        val server = ScriptedServer(backgroundScope, ::serverWithMessages)
        var port = 52000
        val client = McxClient(
            cfg, { _, _ -> server.conn }, { FakeUdp(port).also { port += 10 } }, ToneInput(), CountingOutput(),
            backgroundScope, clock = { testScheduler.currentTime }, io = StandardTestDispatcher(testScheduler),
        )
        return Rig(client, server)
    }

    private fun info(sessionType: String, target: String, vararg flags: String) =
        "<?xml version=\"1.0\"?><mcpttinfo xmlns=\"urn:3gpp:ns:mcpttInfo:1.0\"><mcptt-Params><session-type>$sessionType" +
            "</session-type><mcptt-request-uri type=\"Normal\"><mcpttURI>$target</mcpttURI></mcptt-request-uri>" +
            "<mcptt-calling-user-id type=\"Normal\"><mcpttURI>$OTHER</mcpttURI></mcptt-calling-user-id>" +
            flags.joinToString("") + "</mcptt-Params></mcpttinfo>"

    /** A request the server sends over the flow (as the edge writes it: From the PSI with its tag). */
    private suspend fun Rig.serverSends(method: String, callId: String, cseq: Int, contentType: String?, body: String) {
        val b = StringBuilder()
        b.append("$method sip:c@10.0.0.9;transport=tls SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bK$callId$cseq\r\n")
        b.append("From: <$PSI>;tag=srvtag\r\nTo: <$ME>${if (method == "INVITE" || method == "MESSAGE") "" else ";tag=x"}\r\n")
        b.append("Call-ID: $callId\r\nCSeq: $cseq $method\r\nContact: <sip:mcptt@192.168.1.111:5071;transport=tls>\r\n")
        if (contentType != null) b.append("Content-Type: $contentType\r\n")
        b.append("Content-Length: ${body.toByteArray().size}\r\n\r\n$body")
        server.conn.toClient.send(b.toString().toByteArray())
    }

    @Test
    fun anInvitationIsAnsweredByItselfAndTheAckStartsTheCall() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.serverSends("INVITE", "inv-1", 1, MCPTT_INFO_TYPE,
            info("prearranged", GROUP, "<emergency-ind>true</emergency-ind>"))
        runCurrent()
        val ok = r.server.responses.last()
        assertEquals(200, ok.code)
        assertTrue(ok.header("To")!!.contains("tag="), "the 200 names the client's side of the dialog")
        assertEquals("application/sdp", ok.header("Content-Type"))
        assertTrue(String(ok.body).contains("m=application "), "the 200 carries the client's offer")
        assertNull(r.client.state.value.call, "no call before the ACK")

        r.serverSends("ACK", "inv-1", 1, "application/sdp", SDP_ANSWER)
        runCurrent()
        val call = assertNotNull(r.client.state.value.call)
        assertEquals(CallKind.Prearranged, call.kind)
        assertEquals(Urgency.Emergency, call.urgency)
        assertEquals(OTHER, call.caller)
        assertEquals(GROUP, call.groupUri)

        r.serverSends("BYE", "inv-1", 2, null, "")
        runCurrent()
        assertNull(r.client.state.value.call)
        r.client.close()
    }

    @Test
    fun aNormalInvitationDuringACallIsBusyButAnEmergencyTakesOver() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.joinGroup(GROUP)
        r.serverSends("INVITE", "inv-2", 1, MCPTT_INFO_TYPE, info("prearranged", GROUP))
        runCurrent()
        assertEquals(486, r.server.responses.last().code)

        val byesBefore = r.server.requests.count { it.method == "BYE" }
        r.serverSends("INVITE", "inv-3", 1, MCPTT_INFO_TYPE,
            info("prearranged", GROUP, "<emergency-ind>true</emergency-ind>"))
        runCurrent()
        assertEquals(200, r.server.responses.last().code)
        assertEquals(byesBefore + 1, r.server.requests.count { it.method == "BYE" }, "the chat call was left")
        r.serverSends("ACK", "inv-3", 1, "application/sdp", SDP_ANSWER)
        runCurrent()
        assertEquals(Urgency.Emergency, r.client.state.value.call?.urgency)
        r.client.close()
    }

    @Test
    fun emergencyAlertsAreKeptAndCancelled() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        val alert = McpttBody.alert(GROUP, OTHER, raise = true)
        r.serverSends("MESSAGE", "al-1", 1, MCPTT_INFO_TYPE, alert)
        runCurrent()
        assertEquals(200, r.server.responses.last().code)
        val a = r.client.state.value.alerts.single()
        assertTrue(a.active)
        assertEquals(GROUP, a.groupUri)
        assertEquals(OTHER, a.from)
        r.serverSends("MESSAGE", "al-2", 1, MCPTT_INFO_TYPE, McpttBody.alert(GROUP, OTHER, raise = false))
        runCurrent()
        assertFalse(r.client.state.value.alerts.single().active, "the cancel replaces the alert")
        r.serverSends("MESSAGE", "al-3", 1, "text/plain", "hello")
        runCurrent()
        assertEquals(415, r.server.responses.last().code)
        r.client.close()
    }

    @Test
    fun startingCallsSendsTheirKindAndUrgency() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.startGroupCall(GROUP, broadcast = true, urgency = Urgency.Emergency)
        val inv = McpttInfo.parse(McpttBody.infoOf(r.server.last("INVITE")))!!
        assertEquals("prearranged", inv.sessionType)
        assertTrue(inv.broadcast && inv.emergency)
        assertEquals(GROUP, inv.requestUri)
        val call = r.client.state.value.call!!
        assertEquals(CallKind.Broadcast, call.kind)
        assertEquals(Urgency.Emergency, call.urgency)
        r.client.leaveGroup()

        r.client.startPrivateCall(OTHER)
        val priv = McpttInfo.parse(McpttBody.infoOf(r.server.last("INVITE")))!!
        assertEquals("private", priv.sessionType)
        assertEquals(OTHER, priv.requestUri)
        assertEquals(CallKind.Private, r.client.state.value.call?.kind)
        r.client.leaveGroup()
        assertFailsWith<McxException> { r.client.startPrivateCall(ME) }
        r.client.close()
    }

    @Test
    fun anAlertIsSentToTheService() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.sendEmergencyAlert(GROUP)
        val m = r.server.last("MESSAGE")
        assertEquals(PSI, m.uri)
        assertEquals("Bearer $TOKEN", m.header("Authorization"))
        val i = McpttInfo.parse(McpttBody.infoOf(m))!!
        assertEquals(true, i.alert)
        assertEquals(GROUP, i.requestUri)
        r.client.close()
    }

    @Test
    fun mcpttInfoIsReadByLocalNameAndBounded() {
        val x = "<m:mcpttinfo xmlns:m=\"urn:3gpp:ns:mcpttInfo:1.0\"><m:mcptt-Params><m:session-type>private</m:session-type>" +
            "<m:mcptt-calling-user-id type=\"Normal\"><m:mcpttURI>sip:a&amp;b@x</m:mcpttURI></m:mcptt-calling-user-id>" +
            "<m:alert-ind>false</m:alert-ind></m:mcptt-Params></m:mcpttinfo>"
        val i = McpttInfo.parse(x)!!
        assertEquals("private", i.sessionType)
        assertEquals("sip:a&b@x", i.callingUser)
        assertEquals(false, i.alert)
        assertNull(McpttInfo.parse("<html/>"))
        assertNull(McpttInfo.parse("<mcpttinfo>" + "x".repeat(20_000) + "</mcpttinfo>"))
        assertNull(McpttInfo.parse(null))
    }

    @Test
    fun theAffiliationIsPublishedAndRefreshedWithEachRegistration() = runTest {
        val r = rig()
        r.client.setAffiliation(listOf(GROUP)) // before registering: kept, sent once registered
        r.client.register(TOKEN, ME)
        runCurrent()
        val pub = r.server.requests.last { it.method == "PUBLISH" }
        assertEquals("presence", pub.header("Event"))
        assertEquals("Bearer $TOKEN", pub.header("Authorization"))
        assertTrue(String(pub.body).contains("group=\"$GROUP\""))
        val before = r.server.requests.count { it.method == "PUBLISH" }
        r.client.setAffiliation(emptyList()) // listens to nothing now
        runCurrent()
        val again = r.server.requests.filter { it.method == "PUBLISH" }
        assertEquals(before + 1, again.size)
        assertFalse(String(again.last().body).contains("group="))
        r.client.close()
    }
}
