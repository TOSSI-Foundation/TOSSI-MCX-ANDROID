// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

class SrtpTest {
    // the same key and vectors as the server's internal/session/srtp_vectors_test.go (made with pion/srtp)
    private val key = SrtpKey(ByteArray(16) { it.toByte() }, ByteArray(14) { (0xa0 + it).toByte() })
    private val rtp = listOf(
        "8080fffe000003e8cafebabe000102030405060708090a0b0c0d0e0f10111213" to "8080fffe000003e8cafebabea7d9a0b04907be3ad0816eca4d9de5d58b4d6426705abd3c9b28e90ac8c0",
        "8000ffff00000488cafebabe101112131415161718191a1b1c1d1e1f20212223" to "8000ffff00000488cafebabe11ab3140117cb928caa08249a2ba00ef61ec95373d17d6d97550e47d217a",
        "8000000000000528cafebabe202122232425262728292a2b2c2d2e2f30313233" to "8000000000000528cafebabee823efac3c078c2364ffe79bf4710b6d48c9f85443a724fb08888cca31b5",
        "80000001000005c8cafebabe303132333435363738393a3b3c3d3e3f40414243" to "80000001000005c8cafebabe8c230332d72c8caf51dc0ecc797a3c1005a9898f7eb67f923f5570248bc3",
    )
    private val rtcp = listOf(
        "81cc0004112233444d4350540102030000000000" to "81cc0004112233443aa754656afaf8fe83417614800000018786f299ead888d3a044",
        "81cc0004112233444d4350540102030100000000" to "81cc000411223344c51e13676a42ef40319f796580000002b7aa19cb5485775e032b",
    )

    private fun SrtpContext.protect(plain: ByteArray, rtcp: Boolean = false): ByteArray {
        val b = plain.copyOf(plain.size + SrtpContext.RTCP_OVERHEAD)
        val n = if (rtcp) protectRtcp(b, plain.size) else protectRtp(b, plain.size)
        assert(n > 0) { "not protected" }
        return b.copyOf(n)
    }

    private fun SrtpContext.unprotect(wire: ByteArray, rtcp: Boolean = false): ByteArray? {
        val b = wire.copyOf()
        val n = if (rtcp) unprotectRtcp(b, b.size) else unprotectRtp(b, b.size)
        return if (n < 0) null else b.copyOf(n)
    }

    @Test
    fun rfc3711AesCounterKeystream() { // RFC 3711 Appendix B.2
        val aes = Cipher.getInstance("AES/ECB/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hex("2B7E151628AED2A6ABF7158809CF4F3C"), "AES"))
        val ks = aesCounterKeystream(aes, hex("F0F1F2F3F4F5F6F7F8F9FAFBFCFD0000"), 0xFF02 * 16)
        fun block(j: Int) = ks.copyOfRange(j * 16, j * 16 + 16).hex()
        assertEquals("e03ead0935c95e80e166b16dd92b4eb4", block(0))
        assertEquals("d23513162b02d0f72a43a2fe4a5f97ab", block(1))
        assertEquals("41e95b3bb0a2e8dd477901e4fca894c0", block(2))
        assertEquals("ec8cdf7398607cb0f2d21675ea9ea1e4", block(0xFEFF))
        assertEquals("362b7c3c6773516318a077d7fc5073ae", block(0xFF00))
        assertEquals("6a2cc3787889374fbeb4c81b17ba6c44", block(0xFF01))
    }

    @Test
    fun rfc3711KeyDerivation() { // RFC 3711 Appendix B.3
        val master = SrtpKey(hex("E1F97A0D3E018BE0D64FA32C06DE4139"), hex("0EC675AD498AFEEBB6960B3AABE6"))
        assertEquals("c61e7a93744f39ee10734afe3ff7a087", deriveKey(master, 0, 16).hex())
        assertEquals("30cbbc08863d8c85d49db34a9ae1", deriveKey(master, 2, 14).hex())
        assertEquals("cebe321f6ff7716b6fd4ab49af256a156d38baa4", deriveKey(master, 1, 20).hex())
    }

    @Test
    fun theSameOctetsAsTheServersSrtp() {
        val tx = SrtpContext(key)
        val rx = SrtpContext(key)
        for ((plain, wire) in rtp) { // through the rollover: 65534, 65535, 0, 1
            assertEquals(wire, tx.protect(hex(plain)).hex())
            assertEquals(plain, assertNotNull(rx.unprotect(hex(wire))).hex())
        }
        for ((plain, wire) in rtcp) { // SRTCP index 1, then 2
            assertEquals(wire, tx.protect(hex(plain), rtcp = true).hex())
            assertEquals(plain, assertNotNull(rx.unprotect(hex(wire), rtcp = true)).hex())
        }
    }

    @Test
    fun aChangedPacketIsRefused() {
        val wire = hex(rtp[0].second)
        for (i in listOf(1, 3, 9, 12, 20, wire.size - 1)) { // header, SSRC, payload, tag
            val b = wire.copyOf()
            b[i] = (b[i].toInt() xor 0x01).toByte()
            assertNull(SrtpContext(key).unprotect(b), "octet $i changed")
        }
        val c = hex(rtcp[0].second)
        for (i in listOf(1, 5, 10, c.size - 14, c.size - 1)) { // header, SSRC, body, index, tag
            val b = c.copyOf()
            b[i] = (b[i].toInt() xor 0x01).toByte()
            assertNull(SrtpContext(key).unprotect(b, rtcp = true), "SRTCP octet $i changed")
        }
        val other = SrtpContext(SrtpKey.random())
        assertNull(other.unprotect(wire), "another key")
        assertNull(other.unprotect(c, rtcp = true), "another key")
    }

    @Test
    fun aReplayIsRefused() {
        val rx = SrtpContext(key)
        val wire = hex(rtp[0].second)
        assertNotNull(rx.unprotect(wire))
        assertNull(rx.unprotect(wire), "the same packet again")
        val c = hex(rtcp[0].second)
        assertNotNull(rx.unprotect(c, rtcp = true))
        assertNull(rx.unprotect(c, rtcp = true), "the same SRTCP packet again")
    }

    private fun rtpPacket(seq: Int, ssrc: Long = 0x1234): ByteArray {
        val pk = RtpPacketizer(ssrc, seq, 0)
        val out = ByteArray(RTP_HEADER + 20)
        val n = pk.packetize(ByteArray(20) { it.toByte() }, 20, 20, out)
        return out.copyOf(n)
    }

    @Test
    fun theReplayWindowIs64Packets() {
        val tx = SrtpContext(key)
        val rx = SrtpContext(key)
        val sent = (100..164).associateWith { tx.protect(rtpPacket(it)) }
        assertNotNull(rx.unprotect(sent.getValue(100)))
        assertNotNull(rx.unprotect(sent.getValue(164)))
        assertNull(rx.unprotect(sent.getValue(100)), "64 behind: too old (and seen)")
        assertNotNull(rx.unprotect(sent.getValue(101)), "63 behind and not seen: late, taken")
        assertNull(rx.unprotect(sent.getValue(101)), "then a replay")
    }

    @Test
    fun aSenderNeverUsesAnIndexTwice() {
        val tx = SrtpContext(key)
        assertNotNull(tx.protect(rtpPacket(5)))
        val again = rtpPacket(5)
        val b = again.copyOf(again.size + SrtpContext.RTP_OVERHEAD)
        assertEquals(-1, tx.protectRtp(b, again.size), "the same index: the same keystream twice")
        assertEquals(-1, tx.protectRtp(rtpPacket(4).copyOf(again.size + 10), again.size), "an older index")
        assertNotNull(tx.protect(rtpPacket(5, ssrc = 0x9999)), "another SSRC is another stream")
    }

    @Test
    fun aLongStreamThroughTheRolloverWithLossAndReordering() {
        val tx = SrtpContext(key)
        val rx = SrtpContext(key)
        val rnd = Random(7)
        var held: ByteArray? = null
        var taken = 0
        var seq = 60_000
        repeat(20_000) { // 60000 .. 65535, 0 .. 14463: one rollover
            val wire = tx.protect(rtpPacket(seq))
            seq = (seq + 1) and 0xffff
            when (rnd.nextInt(20)) {
                0 -> {} // lost
                1 -> held = wire // late: comes after the next one
                else -> {
                    if (rx.unprotect(wire) != null) taken++
                    held?.let { if (rx.unprotect(it) != null) taken++ }
                    held = null
                }
            }
        }
        assertEquals(true, taken > 18_000, "taken $taken")
        val plain = assertNotNull(rx.unprotect(tx.protect(rtpPacket(seq))))
        assertEquals(seq, RtpParser.parse(plain, plain.size)!!.seq)
    }

    @Test
    fun junkNeverThrows() {
        val rx = SrtpContext(key)
        val rnd = Random(11)
        repeat(5_000) {
            val b = ByteArray(rnd.nextInt(80)).also(rnd::nextBytes)
            if (b.isNotEmpty() && rnd.nextBoolean()) b[0] = 0x80.toByte()
            assertEquals(-1, rx.unprotectRtp(b.copyOf(), b.size))
            assertEquals(-1, rx.unprotectRtcp(b.copyOf(), b.size))
        }
    }

    @Test
    fun indexEstimation() { // RFC 3711 Appendix A
        assertEquals(10L, estimateIndex(5, 10))
        assertEquals(65536L, estimateIndex(65535, 0), "the rollover")
        assertEquals(65535L, estimateIndex(65536, 65535), "a late packet from before it")
        assertEquals(40_000L, estimateIndex(5, 40_000), "no rollover counter below 0")
    }

    @Test
    fun sdesKeys() {
        val (tag, k) = assertNotNull(SrtpKey.parseSdes(key.sdes(1)))
        assertEquals(1, tag)
        assertContentEquals(key.key, k.key)
        assertContentEquals(key.salt, k.salt)
        val inline = key.sdes(1).substringAfter("inline:")
        assertNotNull(SrtpKey.parseSdes("2 AES_CM_128_HMAC_SHA1_80 inline:$inline|2^31"), "a lifetime is fine")
        assertNull(SrtpKey.parseSdes("1 AES_CM_128_HMAC_SHA1_32 inline:$inline"), "another suite")
        assertNull(SrtpKey.parseSdes("1 AES_CM_128_HMAC_SHA1_80 inline:$inline|1:4"), "an MKI")
        assertNull(SrtpKey.parseSdes("1 AES_CM_128_HMAC_SHA1_80 inline:$inline UNENCRYPTED_SRTP"), "a session parameter")
        assertNull(SrtpKey.parseSdes("1 AES_CM_128_HMAC_SHA1_80 inline:AAECAwQFBgcICQoLDA0ODw=="), "16 octets, not 30")
        assertNull(SrtpKey.parseSdes("1 AES_CM_128_HMAC_SHA1_80 inline:%%%"), "not base64")
        assertNull(SrtpKey.parseSdes("x AES_CM_128_HMAC_SHA1_80 inline:$inline"), "no tag")
        assertFalse(key.toString().contains(inline.take(8)), "no key in toString")
        assertFalse(SrtpKey.random().key.contentEquals(SrtpKey.random().key))
    }
}
