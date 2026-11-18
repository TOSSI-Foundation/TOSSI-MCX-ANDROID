// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tossi.mcx.core.mcdata.DataPayload
import org.tossi.mcx.core.mcdata.Disposition
import org.tossi.mcx.core.mcdata.McDataBody
import org.tossi.mcx.core.mcdata.McDataInfo
import org.tossi.mcx.core.mcdata.MsgId
import org.tossi.mcx.core.mcdata.MsgType
import org.tossi.mcx.core.mcdata.Notification
import org.tossi.mcx.core.mcdata.Signalling
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipResponse
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class McDataClientTest {
    private val cfg = ClientConfig("192.168.1.111", 5071, "ims.mnc001.mcc001.3gppnetwork.org", PSI)
    private val dataPsi = "sip:mcdata@ims.mnc001.mcc001.3gppnetwork.org"

    private class Rig(val client: McxClient, val server: ScriptedServer)

    private fun TestScope.rig(handler: (SipRequest) -> SipResponse? = { req ->
        if (req.method == "MESSAGE") answer(req, 200, "OK") else mcxServer(req)
    }): Rig {
        val server = ScriptedServer(backgroundScope, handler)
        var port = 53000
        val client = McxClient(
            cfg, { _, _ -> server.conn }, { FakeUdp(port).also { port += 10 } }, ToneInput(), CountingOutput(),
            backgroundScope, clock = { testScheduler.currentTime }, io = StandardTestDispatcher(testScheduler),
        )
        return Rig(client, server)
    }

    private fun SipRequest.parts() = McDataBody.parts(header("Content-Type"), body)

    /** The server sends an MCData MESSAGE over the flow, as the edge writes it. */
    private suspend fun Rig.serverSends(callId: String, info: McDataInfo, signalling: ByteArray, payload: ByteArray?) {
        val parts = mutableListOf(McDataBody.INFO_TYPE to info.encodeFromServer(), McDataBody.SIGNALLING_TYPE to signalling)
        payload?.let { parts += McDataBody.PAYLOAD_TYPE to it }
        val (ct, body) = McDataBody.build(parts)
        val head = "MESSAGE sip:c@10.0.0.9;transport=tls SIP/2.0\r\nVia: SIP/2.0/TLS 192.168.1.111:5071;branch=z9hG4bK$callId\r\n" +
            "From: <$dataPsi>;tag=srv\r\nTo: <$ME>\r\nCall-ID: $callId\r\nCSeq: 1 MESSAGE\r\nContent-Type: $ct\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        server.conn.toClient.send(head.toByteArray() + body)
    }

    // what the server puts in an <mcdatainfo> to a recipient: the sender and the group
    private fun McDataInfo.encodeFromServer(): ByteArray = ("<?xml version=\"1.0\"?><mcdatainfo xmlns=\"urn:3gpp:ns:mcdataInfo:1.0\">" +
        "<mcdata-Params><request-type>$requestType</request-type>" +
        "<mcdata-request-uri type=\"Normal\"><mcdataURI>$ME</mcdataURI></mcdata-request-uri>" +
        "<mcdata-calling-user-id type=\"Normal\"><mcdataURI>$callingUser</mcdataURI></mcdata-calling-user-id>" +
        (callingGroup?.let { "<mcdata-calling-group-id type=\"Normal\"><mcdataURI>$it</mcdataURI></mcdata-calling-group-id>" } ?: "") +
        "</mcdata-Params></mcdatainfo>").toByteArray()

    @Test
    fun aTextToOneUserIsSentAsTheServerReadsIt() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        val sent = r.client.sendText(OTHER, group = false, text = "meet at gate 3")
        assertEquals(DataStatus.Sent, sent.status)
        val req = r.server.last("MESSAGE")
        assertEquals(dataPsi, req.uri)
        assertEquals("Bearer $TOKEN", req.header("Authorization"))
        val p = req.parts()
        assertEquals(McDataInfo.ONE_TO_ONE_SDS, McDataInfo.parse(p[McDataBody.INFO_TYPE]!!.toString(Charsets.UTF_8))?.requestType)
        assertTrue(p[McDataBody.RESOURCE_LISTS_TYPE]!!.toString(Charsets.UTF_8).contains("uri=\"$OTHER\""))
        val sig = Signalling.parse(p[McDataBody.SIGNALLING_TYPE]!!)
        assertEquals(sent.id, sig.message.hex)
        assertEquals(Disposition.WANT_DELIVERY_AND_READ, sig.disposition)
        assertEquals(ME, sig.sender)
        assertEquals("meet at gate 3", DataPayload.parse(p[McDataBody.PAYLOAD_TYPE]!!).text)
        assertEquals(listOf(DataStatus.Sent), r.client.state.value.messages.map { it.status })

        // the recipient's notifications move it on, never back
        fun note(d: Int) = Notification(MsgType.SDS_NOTIFICATION, d, 1, MsgId(sent.conversation), MsgId(sent.id)).encode()
        r.serverSends("n-1", McDataInfo(McDataInfo.ONE_TO_ONE_SDS, ME, callingUser = OTHER), note(Disposition.READ), null)
        runCurrent()
        r.serverSends("n-2", McDataInfo(McDataInfo.ONE_TO_ONE_SDS, ME, callingUser = OTHER), note(Disposition.DELIVERED), null)
        runCurrent()
        assertEquals(DataStatus.Read, r.client.state.value.messages.single().status)
        assertEquals(listOf(200, 200), r.server.responses.takeLast(2).map { it.code })
        r.client.close()
    }

    @Test
    fun aGroupMessageArrivesIsDeliveredOnceAndRead() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        val id = MsgId.random()
        val sig = Signalling(MsgType.SDS_SIGNALLING, 1, id, id, disposition = Disposition.WANT_DELIVERY_AND_READ).encode()
        val info = McDataInfo(McDataInfo.GROUP_SDS, ME, callingUser = OTHER, callingGroup = GROUP)
        r.serverSends("m-1", info, sig, DataPayload.text("two casualties").encode())
        runCurrent()
        assertEquals(200, r.server.responses.last().code)
        val m = r.client.state.value.messages.single()
        assertEquals(GROUP, m.thread)
        assertEquals(OTHER, m.from)
        assertEquals("two casualties", m.text)
        assertEquals(DataStatus.Received, m.status)

        // it asked for delivery: the client said so, to the sender
        val delivered = r.server.last("MESSAGE")
        val n = Notification.parse(delivered.parts()[McDataBody.SIGNALLING_TYPE]!!)
        assertEquals(Disposition.DELIVERED, n.disposition)
        assertEquals(id, n.message)
        assertTrue(delivered.parts()[McDataBody.RESOURCE_LISTS_TYPE]!!.toString(Charsets.UTF_8).contains(OTHER))

        // the server sends it again (the 200 was lost): one message, not two
        r.serverSends("m-1b", info, sig, DataPayload.text("two casualties").encode())
        runCurrent()
        assertEquals(1, r.client.state.value.messages.size)

        r.client.markRead(m.id)
        runCurrent()
        assertEquals(DataStatus.Seen, r.client.state.value.messages.single().status)
        val read = Notification.parse(r.server.last("MESSAGE").parts()[McDataBody.SIGNALLING_TYPE]!!)
        assertEquals(Disposition.READ, read.disposition)
        r.client.close()
    }

    @Test
    fun aFileMessageCarriesItsUrlAndName() = runTest {
        val r = rig()
        r.client.register(TOKEN, ME)
        val url = "https://192.168.1.111:8443/mcdata/files/0123456789abcdef0123456789abcdef"
        r.client.sendFile(GROUP, group = true, file = DataFile(url, "map.pdf", "application/pdf", 12_345))
        val p = r.server.last("MESSAGE").parts()
        assertEquals(McDataInfo.GROUP_FD, McDataInfo.parse(p[McDataBody.INFO_TYPE]!!.toString(Charsets.UTF_8))?.requestType)
        val sig = Signalling.parse(p[McDataBody.SIGNALLING_TYPE]!!)
        assertEquals(url, sig.fileUrl)
        assertTrue(sig.metadata!!.contains("name:\"map.pdf\"") && sig.metadata!!.contains("size:12345"))
        assertEquals(null, p[McDataBody.PAYLOAD_TYPE], "a file goes by its URL")
        r.client.close()
    }

    @Test
    fun aTokenWithoutTheDataScopeAsksForASignIn() = runTest {
        val r = rig { req -> if (req.method == "MESSAGE") answer(req, 403, "Token not for MCData") else mcxServer(req) }
        r.client.register(TOKEN, ME)
        val e = assertFailsWith<McxException> { r.client.sendText(OTHER, false, "x") }
        assertEquals(403, e.code)
        assertEquals(DataStatus.Failed, r.client.state.value.messages.single().status)
        assertNotNull(r.client.state.value.lastError).let { assertTrue(it.contains("sign in again")) }
        assertFailsWith<McxException> { r.client.sendText(OTHER, false, "x".repeat(McxClient.MAX_SDS_BYTES + 1)) }
        r.client.close()
    }

    @Test
    fun aSavedHistoryComesBack() = runTest {
        val r = rig()
        val old = DataMessage(MsgId.random().hex, MsgId.random().hex, GROUP, true, ME, true, "x", null, 5, DataStatus.Sending)
        r.client.restoreMessages(listOf(old))
        runCurrent()
        assertContentEquals(listOf(DataStatus.Failed), r.client.state.value.messages.map { it.status }, "a send cut by the restart")
        r.client.close()
    }
}
