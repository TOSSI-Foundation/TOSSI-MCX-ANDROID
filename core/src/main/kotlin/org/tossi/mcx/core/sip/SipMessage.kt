// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sip

/** One SIP header field as received or to be sent; names keep their case, lookups ignore it. */
data class Header(val name: String, val value: String)

/** A SIP request or response (RFC 3261 §7). Headers keep their order; the body is raw octets. */
sealed class SipMessage(val headers: List<Header>, val body: ByteArray) {
    /** The first value of a header, by its full or compact name, without case. */
    fun header(name: String): String? {
        val n = canonical(name)
        return headers.firstOrNull { canonical(it.name) == n }?.value
    }

    /** Every value of a header, comma-separated values split (Via, Contact, Supported...). */
    fun headerValues(name: String): List<String> {
        val n = canonical(name)
        return headers.filter { canonical(it.name) == n }.flatMap { splitCommas(it.value) }
    }

    val callId: String? get() = header("Call-ID")

    /** CSeq as (number, method). */
    val cseq: Pair<Long, String>?
        get() {
            val v = header("CSeq") ?: return null
            val parts = v.trim().split(Regex("\\s+"))
            if (parts.size != 2) return null
            val n = parts[0].toLongOrNull() ?: return null
            return n to parts[1].uppercase()
        }

    /** The branch of the top Via. */
    val topBranch: String? get() = headerValues("Via").firstOrNull()?.let { param(it, "branch") }

    abstract fun startLine(): String

    /** The message on the wire: start line, headers, Content-Length (always, as RFC 3261 §18.3 wants on a stream), body. */
    fun encode(): ByteArray {
        val sb = StringBuilder(256 + headers.size * 48)
        sb.append(startLine()).append("\r\n")
        for (h in headers) {
            if (canonical(h.name) == "content-length") continue
            sb.append(h.name).append(": ").append(h.value).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\n\r\n")
        val head = sb.toString().toByteArray(Charsets.UTF_8)
        return if (body.isEmpty()) head else head + body
    }

    companion object {
        private val compact = mapOf(
            "i" to "call-id", "m" to "contact", "e" to "content-encoding", "l" to "content-length",
            "c" to "content-type", "f" to "from", "s" to "subject", "k" to "supported", "t" to "to", "v" to "via",
        )

        fun canonical(name: String): String = name.trim().lowercase().let { compact[it] ?: it }

        /** Splits a header value at the commas that are not inside quotes or angle brackets. */
        fun splitCommas(v: String): List<String> {
            val out = ArrayList<String>(1)
            var quoted = false
            var angle = 0
            var start = 0
            for (i in v.indices) {
                when (v[i]) {
                    '"' -> quoted = !quoted
                    '<' -> if (!quoted) angle++
                    '>' -> if (!quoted && angle > 0) angle--
                    ',' -> if (!quoted && angle == 0) {
                        out += v.substring(start, i).trim()
                        start = i + 1
                    }
                }
            }
            v.substring(start).trim().takeIf { it.isNotEmpty() }?.let { out += it }
            return out
        }

        /** A ;name=value parameter of a header value (outside its <URI>), or "" when present without a value. */
        fun param(v: String, name: String): String? {
            // the parameters follow the <URI>; without one, they follow the first ';'
            val params = if (v.contains('>')) v.substringAfterLast('>') else v.substringAfter(';', "")
            for (p in params.split(';')) {
                val (k, value) = p.trim().let { it.substringBefore('=') to it.substringAfter('=', "") }
                if (k.equals(name, ignoreCase = true)) return value.trim().trim('"')
            }
            return null
        }

        /** The URI inside <...>, or the value up to its parameters. */
        fun uri(v: String): String {
            val i = v.indexOf('<')
            val j = v.indexOf('>', i + 1)
            if (i >= 0 && j > i) return v.substring(i + 1, j)
            return v.substringBefore(';').trim()
        }
    }
}

class SipRequest(val method: String, val uri: String, headers: List<Header>, body: ByteArray = ByteArray(0)) :
    SipMessage(headers, body) {
    override fun startLine() = "$method $uri SIP/2.0"
}

class SipResponse(val code: Int, val reason: String, headers: List<Header>, body: ByteArray = ByteArray(0)) :
    SipMessage(headers, body) {
    override fun startLine() = "SIP/2.0 $code $reason"

    val isFinal: Boolean get() = code >= 200
}

/** Header values that go on the wire must not end the header early: no CR, LF or NUL from any input. */
internal fun safeHeaderValue(v: String): String {
    require(v.none { it == '\r' || it == '\n' || it == '\u0000' }) { "a header value may not hold CR, LF or NUL" }
    return v
}

/** A response to req (RFC 3261 §8.2.6): its Via, From, Call-ID and CSeq, its To with our tag. */
fun responseTo(req: SipRequest, code: Int, reason: String, toTag: String, extra: List<Header> = emptyList()): SipResponse {
    val h = ArrayList<Header>()
    for (x in req.headers) {
        when (SipMessage.canonical(x.name)) {
            "via" -> h += Header("Via", x.value)
        }
    }
    req.header("From")?.let { h += Header("From", it) }
    req.header("To")?.let { h += Header("To", if (SipMessage.param(it, "tag") == null) "$it;tag=$toTag" else it) }
    req.callId?.let { h += Header("Call-ID", it) }
    req.header("CSeq")?.let { h += Header("CSeq", it) }
    h += extra
    return SipResponse(code, reason, h)
}
