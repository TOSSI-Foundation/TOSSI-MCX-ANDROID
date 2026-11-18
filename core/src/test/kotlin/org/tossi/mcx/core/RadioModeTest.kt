// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tossi.mcx.core.sip.MCPTT_INFO_TYPE
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone as a radio (2026-11-12): several groups listened to at once, one call at a time chosen by the scan rule,
 * the others remembered; a hang-up the server must respect; a switch that joins only a call that runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioModeTest {
    private val cfg = ClientConfig("192.168.1.111", 5071, "ims.mnc001.mcc001.3gppnetwork.org", PSI)
    private val command = "sip:command@ims.mnc001.mcc001.3gppnetwork.org"

    private class Rig(val client: McxClient, val server: ScriptedServer)

    /** The usual server; a running-only join of [nothingRunsIn] is refused 404 (no call runs there). */
    private fun TestScope.rig(nothingRunsIn: String? = null): Rig {
        val handler = { req: SipRequest ->
            if (req.method == "INVITE" && req.header("Tossi-Join") == "running" && nothingRunsIn != null &&
                String(req.body).contains(nothingRunsIn)
            ) answer(req, 404, "No group call running")
            else if (req.method == "MESSAGE") answer(req, 200, "OK") // alerts
            else mcxServer(req)
        }
        val server = ScriptedServer(backgroundScope, handler)
        var port = 53000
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

    private suspend fun Rig.serverSends(method: String, callId: String, cseq: Int, contentType: String?, body: String) {
        val b = StringBuilder()
        b.append("$method sip:c@10.0.0.9;transport=tls SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bK$callId$cseq\r\n")
        b.append("From: <$PSI>;tag=srvtag\r\nTo: <$ME>${if (method == "INVITE" || method == "MESSAGE") "" else ";tag=x"}\r\n")
        b.append("Call-ID: $callId\r\nCSeq: $cseq $method\r\nContact: <sip:mcptt@192.168.1.111:5071;transport=tls>\r\n")
        if (contentType != null) b.append("Content-Type: $contentType\r\n")
        b.append("Content-Length: ${body.toByteArray().size}\r\n\r\n$body")
        server.conn.toClient.send(b.toString().toByteArray())
    }

    private fun Rig.byes() = server.requests.filter { it.method == "BYE" }
    private fun Rig.invites() = server.requests.filter { it.method == "INVITE" }

    @Test
    fun aHangUpTellsTheServerTheUserHungUp() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.startGroupCall(GROUP)
        r.client.leaveGroup()
        runCurrent()
        assertTrue(r.byes().last().header("Reason")!!.contains("text=\"user hung up\""), "a hang-up says so")

        r.client.startGroupCall(GROUP)
        r.client.leaveGroup(byUser = false) // the app going offline: not a hang-up
        runCurrent()
        assertNull(r.byes().last().header("Reason"), "leaving for another reason does not say hung up")
        r.client.close()
    }

    @Test
    fun aSwitchJoinsOnlyTheCallThatRunsAndAsksForNoFloor() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.startGroupCall(GROUP)
        r.client.switchTo(command)
        runCurrent()
        assertNull(r.byes().last().header("Reason"), "a switch is no hang-up: the server offers that call again later")
        val inv = r.invites().last()
        assertEquals("running", inv.header("Tossi-Join"))
        assertTrue(String(inv.body).contains("<session-type>chat</session-type>"))
        val call = assertNotNull(r.client.state.value.call)
        assertEquals(command, call.groupUri)
        assertEquals(FloorState.NoPermission, call.floor, "joining a running call asks for no floor")
        r.client.close()
    }

    @Test
    fun aSwitchToACallThatEndedLeavesNoEmptyCall() = runTest {
        val r = rig(nothingRunsIn = command)
        r.client.register(TOKEN, ME)
        val e = assertFailsWith<McxException> { r.client.switchTo(command) }
        assertEquals(404, e.code)
        assertNull(r.client.state.value.call, "no call: the server started none")
        r.client.close()
    }

    @Test
    fun sosDuringACallRaisesThatCall() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.startGroupCall(GROUP)
        val invitesBefore = r.invites().size
        r.client.raiseUrgency(Urgency.Emergency)
        runCurrent()
        assertEquals(invitesBefore + 1, r.invites().size)
        val body = String(r.invites().last().body)
        assertTrue(body.contains("<session-type>prearranged</session-type>") && body.contains("<emergency-ind>true</emergency-ind>"))
        assertEquals(Urgency.Emergency, r.client.state.value.call?.urgency)
        r.client.raiseUrgency(Urgency.Emergency) // already one: nothing more
        runCurrent()
        assertEquals(invitesBefore + 1, r.invites().size)
        r.client.close()
    }

    @Test
    fun myEmergencyIsKeptAndEndingItMakesTheCallNormal() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.startGroupCall(GROUP, urgency = Urgency.Emergency)
        r.client.sendEmergencyAlert(GROUP)
        runCurrent()
        val mine = r.client.state.value.alerts.single()
        assertEquals(ME, mine.from)
        assertTrue(mine.active, "the raiser keeps their own emergency, to end it")
        assertEquals(Urgency.Emergency, r.client.state.value.call?.urgency)

        r.client.sendEmergencyAlert(GROUP, raise = false)
        runCurrent()
        assertTrue(!r.client.state.value.alerts.single().active, "ended")
        assertEquals(Urgency.Normal, r.client.state.value.call?.urgency, "the call is a normal call again")
        r.client.close()
    }

    @Test
    fun someoneElsesEmergencyEndsHereTooAndCanBeHidden() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.serverSends("MESSAGE", "al-1", 1, MCPTT_INFO_TYPE, org.tossi.mcx.core.sip.McpttBody.alert(GROUP, OTHER, raise = true))
        r.serverSends("INVITE", "inv-e", 1, MCPTT_INFO_TYPE, info("prearranged", GROUP, "<emergency-ind>true</emergency-ind>"))
        runCurrent()
        r.serverSends("ACK", "inv-e", 1, "application/sdp", SDP_ANSWER)
        runCurrent()
        assertEquals(Urgency.Emergency, r.client.state.value.call?.urgency)
        r.serverSends("MESSAGE", "al-2", 1, MCPTT_INFO_TYPE, org.tossi.mcx.core.sip.McpttBody.alert(GROUP, OTHER, raise = false))
        runCurrent()
        assertEquals(Urgency.Normal, r.client.state.value.call?.urgency, "its end reaches the call")
        r.client.dismissAlert(GROUP, OTHER)
        runCurrent()
        assertTrue(r.client.state.value.alerts.isEmpty(), "hidden from this phone")
        r.client.close()
    }

    // The two below use the scan rule (scan/ScanRule.kt better()).

    @Test
    fun anotherGroupsCallDuringOneIsBusyAndRemembered() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.setScan(GROUP, listOf(GROUP, command))
        r.client.startGroupCall(GROUP)
        r.serverSends("INVITE", "inv-c", 1, MCPTT_INFO_TYPE, info("prearranged", command))
        runCurrent()
        assertEquals(486, r.server.responses.last().code, "the selected group's call stays")
        val other = r.client.state.value.elsewhere.single()
        assertEquals(command, other.groupUri)
        assertEquals(OTHER, other.caller)
        assertEquals(GROUP, r.client.state.value.call?.groupUri)
        r.client.close()
    }

    @Test
    fun aMoreImportantCallTakesOverAndTheOtherIsRemembered() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        r.client.setScan(GROUP, listOf(GROUP, command))
        r.client.startGroupCall(GROUP)
        r.serverSends("INVITE", "inv-e", 1, MCPTT_INFO_TYPE, info("prearranged", command, "<emergency-ind>true</emergency-ind>"))
        runCurrent()
        assertEquals(200, r.server.responses.last().code, "an emergency elsewhere takes over")
        assertNull(r.byes().last().header("Reason"), "the call left is no hang-up: the server offers it again later")
        r.serverSends("ACK", "inv-e", 1, "application/sdp", SDP_ANSWER)
        runCurrent()
        assertEquals(command, r.client.state.value.call?.groupUri)
        assertEquals(GROUP, r.client.state.value.elsewhere.single().groupUri, "the call it left is remembered")
        r.client.close()
    }
}
