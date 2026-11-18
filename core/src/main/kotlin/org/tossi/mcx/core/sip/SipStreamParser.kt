// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sip

import org.tossi.mcx.core.Ids

/** A message the stream could not be framed or read: the flow must be closed, its framing is lost. */
class SipParseException(message: String) : Exception(message)

/** What the stream gives: a SIP message, or a keepalive pong (a CRLF between messages, RFC 5626 §3.5.1). */
sealed interface StreamItem {
    data class Message(val message: SipMessage) : StreamItem
    data object Pong : StreamItem
}

/**
 * Frames SIP messages out of a byte stream (RFC 3261 §18.3): the head ends at an empty line, Content-Length (required)
 * gives the body. Reads may split or merge messages anywhere. Limits: [maxMessage] octets per message, [maxHeaders]
 * header lines. Not thread-safe: one reader coroutine feeds it.
 */
class SipStreamParser(private val maxMessage: Int = 64 * 1024, private val maxHeaders: Int = 100) {
    private var buf = ByteArray(4096)
    private var len = 0
    private var scanFrom = 0 // where to look for the end of the head next time
    private var headEnd = -1 // the end of the current message's head (after CRLFCRLF), once found
    private var bodyLen = 0
    private var head: Pair<String, List<Header>>? = null

    /** Adds octets read from the stream and returns every item now complete. */
    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size): List<StreamItem> {
        ensure(len + length)
        System.arraycopy(data, offset, buf, len, length)
        len += length
        val out = ArrayList<StreamItem>(1)
        while (true) {
            val item = next() ?: break
            out += item
        }
        return out
    }

    private fun ensure(n: Int) {
        if (n > maxMessage * 2) throw SipParseException("more than ${maxMessage * 2} octets buffered")
        if (n > buf.size) buf = buf.copyOf(maxOf(n, buf.size * 2))
    }

    private fun next(): StreamItem? {
        if (headEnd < 0) {
            // between messages: a CRLF is a pong; a lone CR waits for its LF
            if (len >= 2 && buf[0] == CR && buf[1] == LF) {
                consume(2)
                return StreamItem.Pong
            }
            if (len == 0 || (len == 1 && buf[0] == CR)) return null
            val end = indexOfHeadEnd()
            if (end < 0) {
                if (len > maxMessage) throw SipParseException("a message head longer than $maxMessage octets")
                return null
            }
            headEnd = end
            head = parseHead(String(buf, 0, end - 4, Charsets.UTF_8))
            val cl = head!!.second.firstOrNull { SipMessage.canonical(it.name) == "content-length" }?.value?.trim()
                ?: throw SipParseException("a message without Content-Length on a stream")
            bodyLen = cl.toIntOrNull()?.takeIf { it >= 0 } ?: throw SipParseException("Content-Length ${Ids.clean(cl, 20)}")
            // compared without adding: headEnd + a Content-Length near Int.MAX_VALUE would overflow to a negative size
            if (bodyLen > maxMessage - headEnd) throw SipParseException("a message body of $bodyLen octets")
        }
        if (len < headEnd + bodyLen) return null
        val body = buf.copyOfRange(headEnd, headEnd + bodyLen)
        val (start, headers) = head!!
        val msg = build(start, headers, body)
        consume(headEnd + bodyLen)
        headEnd = -1
        head = null
        bodyLen = 0
        return StreamItem.Message(msg)
    }

    private fun indexOfHeadEnd(): Int {
        var i = maxOf(scanFrom, 0)
        while (i + 3 < len) {
            if (buf[i] == CR && buf[i + 1] == LF && buf[i + 2] == CR && buf[i + 3] == LF) return i + 4
            i++
        }
        scanFrom = maxOf(0, len - 3)
        return -1
    }

    private fun consume(n: Int) {
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
        scanFrom = 0
    }

    private fun parseHead(text: String): Pair<String, List<Header>> {
        val lines = text.split("\r\n")
        val start = lines[0]
        if (start.any { it.code < 0x20 || it.code == 0x7f }) throw SipParseException("a control character in the start line")
        if (lines.size - 1 > maxHeaders) throw SipParseException("more than $maxHeaders headers")
        val headers = ArrayList<Header>(lines.size - 1)
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            if (line[0] == ' ' || line[0] == '\t') throw SipParseException("folded header lines are not taken")
            // a bare CR or LF (or a NUL) inside a line would end the header early wherever its value is echoed back
            if (line.any { it == '\r' || it == '\n' || it == '\u0000' }) throw SipParseException("a control character in a header line")
            val colon = line.indexOf(':')
            if (colon <= 0) throw SipParseException("header line without a name")
            headers += Header(line.substring(0, colon).trim(), line.substring(colon + 1).trim())
        }
        return start to headers
    }

    private fun build(start: String, headers: List<Header>, body: ByteArray): SipMessage {
        val parts = start.split(' ', limit = 3)
        if (parts.size < 2) throw SipParseException("start line not read")
        if (parts[0] == "SIP/2.0") {
            val code = parts[1].toIntOrNull()?.takeIf { it in 100..699 }
                ?: throw SipParseException("status code not read")
            return SipResponse(code, parts.getOrElse(2) { "" }, headers, body)
        }
        if (parts.size != 3 || parts[2] != "SIP/2.0" || parts[0].any { !it.isLetter() || it.code > 127 }) {
            throw SipParseException("request line not read")
        }
        return SipRequest(parts[0], parts[1], headers, body)
    }

    private companion object {
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
    }
}
