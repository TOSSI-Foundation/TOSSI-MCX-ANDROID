// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import org.tossi.mcx.core.media.SrtpKey
import java.util.concurrent.ConcurrentHashMap

/**
 * The server's side of SRTP for the fake sockets: the server's keys (fixed, in [SDP_ANSWER]) and the client's, which
 * the scripted server learns from the client's SDP (its INVITE offer, or its 200 OK to an invitation), by port.
 */
object TestSrtp {
    val SERVER_MEDIA = SrtpKey(ByteArray(16) { (0x30 + it).toByte() }, ByteArray(14) { (0x60 + it).toByte() })
    val SERVER_FLOOR = SrtpKey(ByteArray(16) { (0x40 + it).toByte() }, ByteArray(14) { (0x70 + it).toByte() })

    /** A client socket's stream: floor control or voice, and the key the client sends it with. */
    class Client(val floor: Boolean, val key: SrtpKey)

    private val byPort = ConcurrentHashMap<Int, Client>()

    fun client(port: Int): Client? = byPort[port]

    /** Takes the client's ports and keys from an SDP (or a multipart body holding one). */
    fun learn(body: String) {
        var port = -1
        var floor = false
        for (raw in body.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("m=")) {
                val f = line.substring(2).split(' ')
                port = f.getOrNull(1)?.toIntOrNull() ?: -1
                floor = f.getOrNull(0) == "application"
            } else if (line.startsWith("a=crypto:") && port > 0) {
                SrtpKey.parseSdes(line.removePrefix("a=crypto:"))?.let { (_, k) -> byPort[port] = Client(floor, k) }
            }
        }
    }
}
