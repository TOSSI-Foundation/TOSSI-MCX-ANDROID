// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.mcdata

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

class McDataTest {
    private val conv = MsgId("11111111111141119111111111111111")
    private val msg = MsgId("2222222222224222a222222222222222")

    @Test
    fun theSameOctetsAsTheServer() { // internal/mcdata msg_test.go TestSDSSignallingOctets
        val sender = "sip:alice@mcx.example"
        val s = Signalling(MsgType.SDS_SIGNALLING, 0x0102030405L, conv, msg, inReplyTo = conv,
            disposition = Disposition.WANT_DELIVERY_AND_READ, sender = sender)
        val want = "01" + "0102030405" + conv.hex + msg.hex + "21" + conv.hex + "83" + "51" + "0015" +
            sender.toByteArray().hex()
        assertEquals(want, s.encode().hex())
        assertEquals(s, Signalling.parse(s.encode()))
    }

    @Test
    fun fileMessagesAndNotificationsRoundTrip() {
        val meta = FileMeta("scene photo.jpg", "image/jpeg", 20_000, "ab".repeat(32)).encode()
        val fd = Signalling(MsgType.FD_SIGNALLING, 7, conv, msg, appId = null, disposition = Disposition.WANT_DOWNLOAD_COMPLETE,
            mandatory = true, fileUrl = "https://192.168.1.111:8443/mcdata/files/0123456789abcdef0123456789abcdef", metadata = meta)
        assertEquals(fd, Signalling.parse(fd.encode()))
        val m = assertNotNull(FileMeta.parse(meta))
        assertEquals(FileMeta("scene photo.jpg", "image/jpeg", 20_000, "ab".repeat(32)), m)
        for (n in listOf(
            Notification(MsgType.SDS_NOTIFICATION, Disposition.READ, 5, conv, msg, "sip:bob@x"),
            Notification(MsgType.FD_NOTIFICATION, Disposition.DOWNLOAD_COMPLETED, 6, conv, msg),
        )) assertEquals(n, Notification.parse(n.encode()))
        val dp = DataPayload.text("on scene, two casualties")
        assertEquals("on scene, two casualties", DataPayload.parse(dp.encode()).text)
        assertEquals(MsgType.DATA_PAYLOAD, peekType(dp.encode()))
    }

    @Test
    fun badMessagesAreRefused() {
        val base = Signalling(MsgType.SDS_SIGNALLING, 1, conv, msg).encode()
        for ((name, b) in listOf(
            "reserved disposition" to base + byteArrayOf(0x84.toByte()),
            "unknown element" to base + byteArrayOf(0x33, 1),
            "cut element" to base + byteArrayOf(0x51, 0, 9, 1),
            "too short" to base.copyOf(20),
            "not signalling" to byteArrayOf(3) + base.copyOfRange(1, base.size),
        )) assertFailsWith<McDataException>(name) { Signalling.parse(b) }
        val dp = DataPayload.text("x").encode()
        dp[1] = 2 // two announced, one sent
        assertFailsWith<McDataException> { DataPayload.parse(dp) }
    }

    @Test
    fun infoAndTargets() {
        val i = McDataInfo(McDataInfo.GROUP_SDS, "sip:fire-team@x")
        assertEquals(McDataInfo(McDataInfo.GROUP_SDS, "sip:fire-team@x"), McDataInfo.parse(i.encode()))
        // as the server writes it (encoding/xml): the sender and the group it went to
        val server = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<mcdatainfo xmlns=\"urn:3gpp:ns:mcdataInfo:1.0\"><mcdata-Params>" +
            "<request-type>group-sds</request-type><mcdata-request-uri type=\"Normal\"><mcdataURI>sip:me@x</mcdataURI></mcdata-request-uri>" +
            "<mcdata-calling-user-id type=\"Normal\"><mcdataURI>sip:alice@x</mcdataURI></mcdata-calling-user-id>" +
            "<mcdata-calling-group-id type=\"Normal\"><mcdataURI>sip:fire-team@x</mcdataURI></mcdata-calling-group-id></mcdata-Params></mcdatainfo>"
        val p = assertNotNull(McDataInfo.parse(server))
        assertEquals("sip:alice@x", p.callingUser)
        assertEquals("sip:fire-team@x", p.callingGroup)
        assertTrue(p.isGroup)
        assertNull(McDataInfo.parse("<mcpttinfo/>"))
        assertTrue(McDataInfo.resourceList("sip:bob@x").contains("<entry uri=\"sip:bob@x\"/>"))
    }

    @Test
    fun multipartIsBinarySafe() {
        val binary = ByteArray(300) { (it * 7).toByte() } + "\r\n--not-the-boundary\r\n\r\n".toByteArray()
        val (ct, body) = McDataBody.build(listOf(McDataBody.INFO_TYPE to "<x/>".toByteArray(), McDataBody.SIGNALLING_TYPE to binary))
        val parts = McDataBody.parts(ct, body)
        assertContentEquals(binary, parts[McDataBody.SIGNALLING_TYPE])
        assertEquals("<x/>", parts[McDataBody.INFO_TYPE]?.toString(Charsets.UTF_8))
        // Go's mime/multipart shape (the server's): "--b\r\n" first, "\r\n--b\r\n" between, "\r\n--b--\r\n" at the end
        val go = "--abc\r\nContent-Type: application/vnd.3gpp.mcdata-signalling\r\n\r\n".toByteArray() + binary +
            "\r\n--abc\r\nContent-Type: application/vnd.3gpp.mcdata-payload\r\n\r\nPAY\r\n--abc--\r\n".toByteArray()
        val g = McDataBody.parts("multipart/mixed; boundary=abc", go)
        assertContentEquals(binary, g[McDataBody.SIGNALLING_TYPE])
        assertEquals("PAY", g[McDataBody.PAYLOAD_TYPE]?.toString(Charsets.UTF_8))
    }

    @Test
    fun junkNeverThrowsAnythingElse() {
        val rnd = Random(3)
        repeat(3_000) {
            val b = ByteArray(rnd.nextInt(120)).also(rnd::nextBytes)
            if (b.isNotEmpty()) b[0] = (rnd.nextInt(7)).toByte()
            for (f in listOf<(ByteArray) -> Any>({ Signalling.parse(it) }, { DataPayload.parse(it) }, { Notification.parse(it) })) {
                try {
                    f(b)
                } catch (_: McDataException) {
                } catch (_: IllegalArgumentException) {
                }
            }
            McDataBody.parts("multipart/mixed;boundary=x", b)
        }
    }

    @Test
    fun idsAreRandomUuids() {
        val a = MsgId.random()
        val b = MsgId.random()
        assertTrue(a != b && a.hex[12] == '4')
        assertEquals(a, MsgId(a.hex))
        assertContentEquals(a.bytes(), MsgId(a.bytes().hex()).bytes())
    }
}
