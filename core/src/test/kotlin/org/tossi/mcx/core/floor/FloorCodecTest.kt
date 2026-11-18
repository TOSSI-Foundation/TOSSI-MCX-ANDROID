// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.floor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

fun hex(s: String): ByteArray {
    val t = s.replace(" ", "")
    return ByteArray(t.length / 2) { t.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it.toInt() and 0xff) }

class FloorCodecTest {
    // Printed on server one by the Go server's own Marshal (internal/arbiter/msg.go, copied verbatim into a throwaway
    // program outside the repo), 2026-11-11. The Kotlin codec must give and read the very same octets.
    private val vectors: List<Triple<String, FloorMessage, String>> = listOf(
        Triple("granted_octets", FloorMessage(Subtype.FloorGranted, ackRequested = true, ssrc = 0xAABBCCDD, priority = 5, duration = 30, grantedSsrc = 0x11223344),
            "91CC0006AABBCCDD4D435054000205000102001E0E06112233440000"),
        Triple("request_prio", FloorMessage(Subtype.FloorRequest, ssrc = 1, priority = 7, indicator = 0x8000 or 0x0400),
            "80CC0004000000014D435054000207000D028400"),
        Triple("granted", FloorMessage(Subtype.FloorGranted, ssrc = 2, duration = 30, priority = 7, grantedSsrc = 99, queueSize = 2),
            "81CC0007000000024D435054000207000102001E070200020E06000000630000"),
        Triple("deny_phrase", FloorMessage(Subtype.FloorDeny, ackRequested = true, ssrc = 3, rejectCause = 1, rejectPhrase = "busy"),
            "93CC0004000000034D4350540206000162757379"),
        Triple("deny_queue_full", FloorMessage(Subtype.FloorDeny, ssrc = 3, rejectCause = 7),
            "83CC0003000000034D43505402020007"),
        Triple("release_user", FloorMessage(Subtype.FloorRelease, ackRequested = true, ssrc = 4, userId = "sip:alice@mcx"),
            "94CC0006000000044D435054060D7369703A616C696365406D637800"),
        Triple("idle", FloorMessage(Subtype.FloorIdle, ssrc = 5, sequence = 65535, indicator = 0x1000),
            "85CC0004000000054D4350540802FFFF0D021000"),
        Triple("taken", FloorMessage(Subtype.FloorTaken, ssrc = 6, grantedParty = "sip:bob@mcx", permissionToRequest = true, sequence = 8, grantedSsrc = 7),
            "82CC000A000000064D435054040B7369703A626F62406D637800000005020001080200080E06000000070000"),
        Triple("taken_noperm", FloorMessage(Subtype.FloorTaken, ssrc = 6, grantedParty = "sip:bob@mcx", permissionToRequest = false),
            "82CC0007000000064D435054040B7369703A626F62406D637800000005020000"),
        Triple("revoke", FloorMessage(Subtype.FloorRevoke, ssrc = 7, rejectCause = 2),
            "86CC0003000000074D43505402020002"),
        Triple("queue_pos_request", FloorMessage(Subtype.FloorQueuePositionRequest, ssrc = 8),
            "88CC0002000000084D435054"),
        Triple("queue_pos_info", FloorMessage(Subtype.FloorQueuePositionInfo, ssrc = 9, queue = QueueInfo(2, 4), queuedUserId = "sip:c@mcx"),
            "89CC0006000000094D4350540302020409097369703A63406D637800"),
        Triple("ack_granted", FloorMessage(Subtype.FloorAck, ssrc = 10, source = 0, ackedType = Subtype.FloorGranted),
            "8ACC00040000000A4D4350540A0200000C020100"),
        Triple("ack_release_ctrl", FloorMessage(Subtype.FloorAck, ssrc = 0xFFFFFFFF, source = 2, ackedType = Subtype.FloorRelease),
            "8ACC0004FFFFFFFF4D4350540A0200020C020400"),
        Triple("request_bare", FloorMessage(Subtype.FloorRequest, ssrc = 0x01020304),
            "80CC0002010203044D435054"),
        Triple("release_bare", FloorMessage(Subtype.FloorRelease, ssrc = 0x01020304),
            "84CC0002010203044D435054"),
        Triple("taken_server", FloorMessage(Subtype.FloorTaken, ssrc = 0x5EC0FFEE,
            grantedParty = "sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org", permissionToRequest = true, sequence = 3, grantedSsrc = 0x8899AABB),
            "82CC00145EC0FFEE4D43505404357369703A30303130313031303030303734383840696D732E6D6E633030312E6D63633030312E336770706E6574776F726B2E6F72670005020001080200030E068899AABB0000"),
    )

    @Test
    fun marshalGivesTheServersOctets() {
        for ((name, m, want) in vectors) assertEquals(want, m.marshal().toHex(), name)
    }

    @Test
    fun parseReadsTheServersOctets() {
        for ((name, m, octets) in vectors) assertEquals(m, FloorCodec.parse(hex(octets)), name)
    }

    @Test
    fun parseSkipsUnknownFields() {
        val m = FloorCodec.parse(hex("80CC0005 0000002A 4D435054 0B060103 61626300 00020900"))!!
        assertEquals(Subtype.FloorRequest, m.subtype)
        assertEquals(42L, m.ssrc)
        assertEquals(9, m.priority)
    }

    @Test
    fun parseHonoursRtcpPadding() {
        val m = FloorCodec.parse(hex("A5CC0004 00000001 4D435054 08020003 00000004"))!!
        assertEquals(Subtype.FloorIdle, m.subtype)
        assertEquals(3, m.sequence)
    }

    @Test
    fun parseRefusesBrokenMessages() {
        val good = FloorMessage(Subtype.FloorRelease, userId = "sip:a@x").marshal()
        for ((name, b, want) in listOf(
            Triple("short", good.copyOf(8), "shorter than its 12-octet header"),
            Triple("version 1", byteArrayOf(0x44) + good.copyOfRange(1, good.size), "RTCP version 1"),
            Triple("length past the end", good.copyOf(20), "says 24 octets, has 20"),
            Triple("field past the end", hex("80CC0003 00000001 4D435054 06090000"), "runs past the message"),
            Triple("duration of 1 octet", hex("80CC0003 00000001 4D435054 01010000"), "want at least 2"),
            Triple("padding too long", hex("A0CC0003 00000001 4D435054 000000FF"), "padding of 255"),
        )) {
            val e = assertFailsWith<FloorParseException>(name) { FloorCodec.parse(b) }
            assertTrue(e.message!!.contains(want), "$name: ${e.message}")
        }
        assertNull(FloorCodec.parse(hex("80CC0002 00000001 4D434443")), "another APP name")
        assertNull(FloorCodec.parse(hex("87CC0002 00000001 4D435054")), "a subtype with no procedure here")
    }

    @Test
    fun parseAllSkipsOtherRtcpPackets() {
        val rr = hex("80C90001 00000009")
        val floor = FloorMessage(Subtype.FloorRequest, ssrc = 9, priority = 1).marshal()
        val got = FloorCodec.parseAll(rr + floor)
        assertEquals(1, got.size)
        assertEquals(Subtype.FloorRequest, got[0].subtype)
        assertFailsWith<FloorParseException> { FloorCodec.parseAll(rr + floor.copyOf(10)) }
    }
}

class TransmissionControlTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun theSameOctetsAsTheServer() { // internal/arbiter dialect_test.go TestTransmissionGrantedOctets
        val m = FloorMessage(Subtype.FloorGranted, ackRequested = true, ssrc = 0x11223344, duration = 30, grantedSsrc = 0xCAFEBABE, video = true)
        kotlin.test.assertEquals("90cc0005" + "11223344" + hex("MCV1".toByteArray()) + "0102001e" + "1706cafebabe0000", hex(m.marshal()))
        kotlin.test.assertEquals(m, FloorCodec.parse(m.marshal()))
    }

    @Test
    fun aParticipantsMessagesAndAcks() {
        val req = FloorMessage(Subtype.FloorRequest, ssrc = 7, priority = 5, video = true).marshal()
        kotlin.test.assertEquals("MCV0", String(req, 8, 4))
        val ack = FloorMessage(Subtype.FloorAck, ssrc = 7, source = 0, ackedType = Subtype.FloorGranted, video = true)
        kotlin.test.assertEquals("MCV2", String(ack.marshal(), 8, 4))
        kotlin.test.assertEquals(Subtype.FloorGranted, FloorCodec.parse(ack.marshal())?.ackedType)
        val idle = FloorMessage(Subtype.FloorIdle, ssrc = 1, sequence = 3, video = true).marshal()
        kotlin.test.assertEquals(15, idle[0].toInt() and 0x0f, "Transmission idle is MCV1 subtype 15")
        kotlin.test.assertEquals(Subtype.FloorIdle, FloorCodec.parse(idle)?.subtype)
        kotlin.test.assertEquals(false, FloorCodec.parse(FloorMessage(Subtype.FloorIdle, ssrc = 1).marshal())?.video)
    }
}
