// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// SRTP for the voice and the floor control (RFC 3711), hop by hop with TossiCore MCX (internal/session/crypto.go):
// each side sends with its own master key, given in its SDP (SDES, RFC 4568), which only the TLS flow carries.

/**
 * One SDES master key and salt (suite AES_CM_128_HMAC_SHA1_80): what one a=crypto line carries. This client sends
 * with its own (in its SDP offer) and receives with the server's (in the answer).
 */
class SrtpKey(key: ByteArray, salt: ByteArray) {
    internal val key: ByteArray = key.copyOf()
    internal val salt: ByteArray = salt.copyOf()

    init {
        require(key.size == KEY_LEN && salt.size == SALT_LEN) { "an SRTP master key is 16 octets and its salt 14" }
    }

    /** The a=crypto value (after "a=crypto:"): "<tag> AES_CM_128_HMAC_SHA1_80 inline:<base64 of key || salt>". */
    fun sdes(tag: Int = 1): String = "$tag $SUITE inline:" + Base64.getEncoder().encodeToString(key + salt)

    override fun toString() = "SrtpKey(***)" // a key never reaches a log

    companion object {
        const val SUITE = "AES_CM_128_HMAC_SHA1_80"
        const val KEY_LEN = 16
        const val SALT_LEN = 14
        private val rng = SecureRandom()
        private val WS = Regex("\\s+")

        /** A fresh key and salt from the system's secure random source: a new one for every call (RFC 4568 §6.1). */
        fun random(): SrtpKey {
            val b = ByteArray(KEY_LEN + SALT_LEN)
            rng.nextBytes(b)
            return SrtpKey(b.copyOfRange(0, KEY_LEN), b.copyOfRange(KEY_LEN, b.size)).also { b.fill(0) }
        }

        /**
         * Reads an a=crypto value: its tag and key; null when it is not one this client takes: another suite, a key
         * method other than inline, an MKI, or session parameters (they only weaken it: UNENCRYPTED_SRTP ...).
         */
        fun parseSdes(value: String): Pair<Int, SrtpKey>? {
            val f = value.trim().split(WS)
            if (f.size != 3 || f[1] != SUITE || !f[2].startsWith("inline:")) return null
            val tag = f[0].toIntOrNull()?.takeIf { it in 0..999_999_999 } ?: return null
            val parts = f[2].removePrefix("inline:").split('|')
            if (parts.size > 2 || (parts.size == 2 && parts[1].contains(':'))) return null // an MKI: one key at a time here
            val raw = try {
                Base64.getDecoder().decode(parts[0])
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (raw.size != KEY_LEN + SALT_LEN) return null
            val k = SrtpKey(raw.copyOfRange(0, KEY_LEN), raw.copyOfRange(KEY_LEN, raw.size))
            raw.fill(0)
            return tag to k
        }
    }
}

/**
 * One direction of SRTP and SRTCP under one master key: AES-128 in counter mode, and an 80-bit HMAC-SHA1 tag.
 * A sending context protects what this end sends with its own key; a receiving one unprotects what the other end
 * sends with theirs, so a call has four (voice and floor control, each way). Per SSRC it keeps the highest packet
 * index (the rollover counter, RFC 3711 §3.3.1) and, receiving, a 64-packet replay window (§3.3.2). Thread-safe.
 */
class SrtpContext(master: SrtpKey) {
    private val rtpKeys = SessionKeys(master, LABEL_RTP_ENCRYPTION, LABEL_RTP_AUTH, LABEL_RTP_SALT)
    private val rtcpKeys = SessionKeys(master, LABEL_RTCP_ENCRYPTION, LABEL_RTCP_AUTH, LABEL_RTCP_SALT)
    private val rtpStreams = streams()
    private val rtcpStreams = streams()

    /**
     * Encrypts and signs the RTP packet in pkt[0 until length], in place, its tag after it (pkt needs [RTP_OVERHEAD]
     * more octets). Returns the SRTP length; -1 when it is not RTP, or would reuse an index (one keystream twice).
     */
    @Synchronized
    fun protectRtp(pkt: ByteArray, length: Int): Int {
        val hdr = rtpHeaderLength(pkt, length)
        if (hdr < 0 || pkt.size < length + RTP_OVERHEAD) return -1
        val ssrc = be32(pkt, 8)
        val s = rtpStreams[ssrc]
        val index = if (s == null) be16(pkt, 2).toLong() else estimateIndex(s.highest, be16(pkt, 2))
        if (s != null && index <= s.highest) return -1 // a sender's index only goes up
        if (index >= MAX_RTP_INDEX) return -1 // 2^48 packets: a new key is needed (never in a call)
        rtpKeys.xor(pkt, hdr, length, ssrc, index)
        rtpKeys.sign(pkt, length, index ushr 16)
        (s ?: Stream().also { rtpStreams[ssrc] = it }).accept(index)
        return length + RTP_OVERHEAD
    }

    /**
     * Checks and decrypts the SRTP packet in pkt[0 until length], in place. Returns the RTP length; -1 when it is not
     * authentic (another key, or changed on the way), a replay, or older than the replay window.
     */
    @Synchronized
    fun unprotectRtp(pkt: ByteArray, length: Int): Int {
        val n = length - RTP_OVERHEAD
        val hdr = rtpHeaderLength(pkt, n)
        if (hdr < 0) return -1
        val ssrc = be32(pkt, 8)
        val s = rtpStreams[ssrc]
        val index = if (s == null) be16(pkt, 2).toLong() else estimateIndex(s.highest, be16(pkt, 2))
        if (s != null && !s.isNew(index)) return -1
        if (!rtpKeys.verify(pkt, n, index ushr 16)) return -1
        rtpKeys.xor(pkt, hdr, n, ssrc, index)
        // a stream is kept only once a packet of it is authentic: random SSRCs from anyone cost no memory
        (s ?: Stream().also { rtpStreams[ssrc] = it }).accept(index)
        return n
    }

    /**
     * Encrypts and signs the RTCP packet in pkt[0 until length] (a floor control message), in place: the E flag and
     * SRTCP index, then the tag, after it (pkt needs [RTCP_OVERHEAD] more octets). Returns the SRTCP length, or -1.
     */
    @Synchronized
    fun protectRtcp(pkt: ByteArray, length: Int): Int {
        if (length < 8 || (pkt[0].toInt() and 0xff) ushr 6 != 2 || pkt.size < length + RTCP_OVERHEAD) return -1
        val ssrc = be32(pkt, 4)
        val s = rtcpStreams.getOrPut(ssrc) { Stream() }
        val index = maxOf(s.highest, 0L) + 1 // the first is 1, as libsrtp and pion send it
        if (index > MAX_RTCP_INDEX) return -1
        rtcpKeys.xor(pkt, 8, length, ssrc, index) // the first 8 octets (header and SSRC) stay readable
        putBe32(pkt, length, E_FLAG or index)
        rtcpKeys.sign(pkt, length + 4, -1)
        s.accept(index)
        return length + RTCP_OVERHEAD
    }

    /** Checks and decrypts the SRTCP packet in pkt[0 until length], in place. Returns the RTCP length, or -1. */
    @Synchronized
    fun unprotectRtcp(pkt: ByteArray, length: Int): Int {
        val n = length - RTCP_OVERHEAD
        if (n < 8 || (pkt[0].toInt() and 0xff) ushr 6 != 2) return -1
        val e = be32(pkt, n)
        if (e and E_FLAG == 0L) return -1 // only encrypted SRTCP is taken
        val index = e and MAX_RTCP_INDEX
        val ssrc = be32(pkt, 4)
        val s = rtcpStreams[ssrc]
        if (s != null && !s.isNew(index)) return -1
        if (!rtcpKeys.verify(pkt, n + 4, -1)) return -1
        rtcpKeys.xor(pkt, 8, n, ssrc, index)
        (s ?: Stream().also { rtcpStreams[ssrc] = it }).accept(index)
        return n
    }

    companion object {
        /** The octets SRTP adds to an RTP packet: the 80-bit tag. */
        const val RTP_OVERHEAD = 10

        /** The octets SRTCP adds to an RTCP packet: the E flag and 31-bit index, then the tag. */
        const val RTCP_OVERHEAD = 14
    }
}

private const val TAG_LEN = 10
private const val WINDOW = 64
private const val MAX_STREAMS = 4096 // SSRCs kept per context: a fresh one per talk burst
private const val MAX_RTP_INDEX = 1L shl 48
private const val MAX_RTCP_INDEX = 0x7fffffffL
private const val E_FLAG = 0x80000000L

// RFC 3711 §4.3.2: what each derived session key is for
private const val LABEL_RTP_ENCRYPTION = 0
private const val LABEL_RTP_AUTH = 1
private const val LABEL_RTP_SALT = 2
private const val LABEL_RTCP_ENCRYPTION = 3
private const val LABEL_RTCP_AUTH = 4
private const val LABEL_RTCP_SALT = 5

/** One SSRC's packets: the highest index taken, and which of the WINDOW indexes below it were (bit k: highest - k). */
private class Stream {
    var highest = -1L
    private var seen = 0L

    /** Not taken before, and not older than the window. */
    fun isNew(index: Long): Boolean {
        if (highest < 0 || index > highest) return true
        val d = highest - index
        return d < WINDOW && (seen ushr d.toInt()) and 1L == 0L
    }

    fun accept(index: Long) {
        if (index > highest) {
            val d = index - highest
            seen = if (highest < 0 || d >= WINDOW) 1L else (seen shl d.toInt()) or 1L
            highest = index
        } else {
            seen = seen or (1L shl (highest - index).toInt())
        }
    }
}

private fun streams(): MutableMap<Long, Stream> = object : LinkedHashMap<Long, Stream>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Stream>?) = size > MAX_STREAMS
}

/**
 * RFC 3711 §3.3.1 and Appendix A: the 48-bit index (rollover counter and sequence number) of a packet with sequence
 * number seq, from the highest index taken so far: the one of the three nearest to it.
 */
internal fun estimateIndex(highest: Long, seq: Int): Long {
    val roc = highest ushr 16
    val sl = (highest and 0xffff).toInt()
    val v = if (sl < 32768) {
        if (seq - sl > 32768 && roc > 0) roc - 1 else roc
    } else {
        if (sl - 32768 > seq) roc + 1 else roc
    }
    return (v shl 16) or seq.toLong()
}

/** One stream kind's session keys (RFC 3711 §4.3, key derivation rate 0): its cipher, its MAC and its salt. */
private class SessionKeys(master: SrtpKey, encryption: Int, auth: Int, salt: Int) {
    private val salt = deriveKey(master, salt, SrtpKey.SALT_LEN)
    private val aes: Cipher = Cipher.getInstance("AES/ECB/NoPadding")
    private val mac: Mac = Mac.getInstance("HmacSHA1")
    private val iv = ByteArray(16)
    private val roc = ByteArray(4)
    private val digest = ByteArray(20)
    private var ctr = ByteArray(1536)
    private var ks = ByteArray(1536)

    init {
        val k = deriveKey(master, encryption, 16)
        val a = deriveKey(master, auth, 20)
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"))
        mac.init(SecretKeySpec(a, "HmacSHA1"))
        k.fill(0) // SecretKeySpec keeps its own copy
        a.fill(0)
    }

    /** XORs pkt[from until to] with the AES-CM keystream of (ssrc, index) (RFC 3711 §4.1.1): encrypts or decrypts. */
    fun xor(pkt: ByteArray, from: Int, to: Int, ssrc: Long, index: Long) {
        val len = to - from
        if (len <= 0) return
        val blocks = (len + 15) / 16
        if (blocks * 16 > ctr.size) {
            ctr = ByteArray(blocks * 16)
            ks = ByteArray(blocks * 16)
        }
        // IV = (salt * 2^16) XOR (SSRC * 2^64) XOR (index * 2^16); the block counter goes in its last 16 bits
        System.arraycopy(salt, 0, iv, 0, SrtpKey.SALT_LEN)
        iv[14] = 0
        iv[15] = 0
        for (i in 0 until 4) iv[4 + i] = (iv[4 + i].toInt() xor (ssrc ushr (24 - 8 * i)).toInt()).toByte()
        for (i in 0 until 6) iv[8 + i] = (iv[8 + i].toInt() xor (index ushr (40 - 8 * i)).toInt()).toByte()
        for (j in 0 until blocks) {
            System.arraycopy(iv, 0, ctr, j * 16, 14)
            ctr[j * 16 + 14] = (j ushr 8).toByte()
            ctr[j * 16 + 15] = j.toByte()
        }
        aes.doFinal(ctr, 0, blocks * 16, ks, 0) // AES of each counter block: the keystream
        for (i in 0 until len) pkt[from + i] = (pkt[from + i].toInt() xor ks[i].toInt()).toByte()
    }

    /** Writes the tag of pkt[0 until n] (and the rollover counter, for SRTP; rocOrNone < 0 for SRTCP) at pkt[n]. */
    fun sign(pkt: ByteArray, n: Int, rocOrNone: Long) {
        hmac(pkt, n, rocOrNone)
        System.arraycopy(digest, 0, pkt, n, TAG_LEN)
    }

    /** Whether the tag at pkt[n] is the one of pkt[0 until n]: compared in constant time. */
    fun verify(pkt: ByteArray, n: Int, rocOrNone: Long): Boolean {
        hmac(pkt, n, rocOrNone)
        var d = 0
        for (i in 0 until TAG_LEN) d = d or (digest[i].toInt() xor pkt[n + i].toInt())
        return d == 0
    }

    private fun hmac(pkt: ByteArray, n: Int, rocOrNone: Long) {
        mac.update(pkt, 0, n)
        if (rocOrNone >= 0) {
            putBe32(roc, 0, rocOrNone)
            mac.update(roc)
        }
        mac.doFinal(digest, 0)
    }
}

/**
 * RFC 3711 §4.3.1: the n-octet session key with label: the AES-CM keystream of the master key, at the master salt
 * with the label in it (key_id = label || r, r = 0 at key derivation rate 0, against the salt's last 7 octets).
 */
internal fun deriveKey(master: SrtpKey, label: Int, n: Int): ByteArray {
    val iv = ByteArray(16)
    System.arraycopy(master.salt, 0, iv, 0, SrtpKey.SALT_LEN)
    iv[7] = (iv[7].toInt() xor label).toByte()
    val aes = Cipher.getInstance("AES/ECB/NoPadding")
    aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(master.key, "AES"))
    return aesCounterKeystream(aes, iv, n)
}

/** n octets of AES counter-mode keystream from the 16-octet iv, the counter in its last 16 bits (RFC 3711 §4.1.1). */
internal fun aesCounterKeystream(aes: Cipher, iv: ByteArray, n: Int): ByteArray {
    val blocks = (n + 15) / 16
    val ctr = ByteArray(blocks * 16)
    val base = be16(iv, 14)
    for (j in 0 until blocks) {
        System.arraycopy(iv, 0, ctr, j * 16, 14)
        val c = (base + j) and 0xffff
        ctr[j * 16 + 14] = (c ushr 8).toByte()
        ctr[j * 16 + 15] = c.toByte()
    }
    return aes.doFinal(ctr).copyOf(n)
}

/** The RTP header's length (fixed part, CSRCs, extension) in b[0 until n]; -1 when b is not an RTP version 2 packet. */
private fun rtpHeaderLength(b: ByteArray, n: Int): Int {
    if (n < RTP_HEADER) return -1
    val b0 = b[0].toInt() and 0xff
    if (b0 ushr 6 != 2) return -1
    var off = RTP_HEADER + 4 * (b0 and 0x0f)
    if (b0 and 0x10 != 0) {
        if (off + 4 > n) return -1
        off += 4 + 4 * be16(b, off + 2)
    }
    return if (off <= n) off else -1
}

private fun be16(b: ByteArray, i: Int): Int = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)

private fun be32(b: ByteArray, i: Int): Long =
    ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or
        ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)

private fun putBe32(b: ByteArray, i: Int, v: Long) {
    b[i] = (v ushr 24).toByte()
    b[i + 1] = (v ushr 16).toByte()
    b[i + 2] = (v ushr 8).toByte()
    b[i + 3] = v.toByte()
}
