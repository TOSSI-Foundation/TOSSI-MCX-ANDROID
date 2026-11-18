// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import java.security.SecureRandom

/** Random identifiers and log masking. */
internal object Ids {
    private val random = SecureRandom()

    fun hex(octets: Int): String {
        val b = ByteArray(octets).also(random::nextBytes)
        return buildString(octets * 2) { for (x in b) append("%02x".format(x.toInt() and 0xff)) }
    }

    /** An RFC 3261 branch: the magic cookie and 128 random bits. */
    fun branch(): String = "z9hG4bK" + hex(16)

    fun tag(): String = hex(12)

    fun callId(): String = hex(16)

    fun int32(): Int = random.nextInt()

    fun uint16(): Int = random.nextInt(0x10000)

    /** A version 4 UUID, for the +sip.instance of RFC 5626. */
    fun uuid(): String = java.util.UUID.randomUUID().toString()

    /**
     * The exp claim of a compact JWS, in ms, or null. Read without checking the signature: only to schedule refreshes;
     * the server is the one that verifies the token.
     */
    fun jwtExpiryMillis(token: String): Long? = try {
        val payload = String(java.util.Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8)
        Regex("\"exp\"\\s*:\\s*(\\d{1,12})").find(payload)?.groupValues?.get(1)?.toLong()?.times(1000)
    } catch (_: Exception) {
        null
    }

    /** An identity as the logs show it: ***<last 4 of the user part>. */
    fun mask(id: String?): String {
        if (id.isNullOrEmpty()) return "***"
        val user = id.substringAfter(':').substringBefore('@')
        return if (user.length > 4) "***" + user.takeLast(4) else "***"
    }

    /** Text from the network made safe for a log line or the UI: printable ASCII, at most max characters. */
    fun clean(s: String, max: Int = 80): String =
        s.take(max).map { if (it.code in 0x20..0x7e) it else '?' }.joinToString("")
}
