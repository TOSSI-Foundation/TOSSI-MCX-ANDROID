// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tossi.mcx.core.UdpChannel
import org.tossi.mcx.core.UdpFactory
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UDP channels for RTP and floor control, each on its own ephemeral port. A channel only accepts datagrams from the
 * provisioned server host(s) and from addresses it has sent to: anything else on the port is dropped, so an off-path
 * host cannot inject floor messages or voice.
 */
class AndroidUdpFactory(private val trustedHosts: List<String>) : UdpFactory {
    override fun open(): UdpChannel = AndroidUdpChannel(DatagramSocket(), trustedHosts)
}

private class AndroidUdpChannel(private val socket: DatagramSocket, private val trustedHosts: List<String>) : UdpChannel {
    override val localPort: Int = socket.localPort

    private val addresses = ConcurrentHashMap<String, InetAddress>()
    private val allowed: MutableSet<InetAddress> = ConcurrentHashMap.newKeySet()
    private val trustedResolved = AtomicBoolean(false)
    private val warnedDrop = AtomicBoolean(false)
    private val warnedSend = AtomicBoolean(false)

    @Volatile private var closed = false

    init {
        socket.soTimeout = RECEIVE_POLL_MS // receive wakes up to notice close() and cancellation
    }

    override suspend fun send(bytes: ByteArray, length: Int, host: String, port: Int) {
        if (closed) return
        withContext(Dispatchers.IO) {
            try {
                val address = resolve(host)
                allowed.add(address)
                socket.send(DatagramPacket(bytes, 0, length, address, port))
            } catch (e: IOException) {
                // UDP is best effort: a failed send is a lost packet, not a failed call
                if (!closed && warnedSend.compareAndSet(false, true)) AppLog.failure("udp send failed", e)
            } catch (e: IllegalArgumentException) { // a destination other than the connected one
                if (!closed && warnedSend.compareAndSet(false, true)) AppLog.failure("udp send refused", e)
            }
        }
    }

    override suspend fun receive(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        resolveTrusted()
        val packet = DatagramPacket(buffer, buffer.size)
        var length = -1
        while (!closed) {
            ensureActive()
            try {
                packet.setData(buffer, 0, buffer.size)
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (!closed) AppLog.failure("udp receive ended", e)
                close()
                break
            }
            if (packet.address in allowed) {
                length = packet.length
                break
            }
            if (warnedDrop.compareAndSet(false, true)) {
                AppLog.warn("udp datagram dropped", "from an unexpected address on port $localPort")
            }
        }
        length
    }

    /** Lets the OS drop every datagram not from host:port (the server's floor or media port from the SDP answer). */
    override fun connect(host: String, port: Int) {
        if (closed) return
        try {
            val address = resolve(host)
            allowed.add(address)
            socket.connect(address, port)
        } catch (e: Exception) { // keep the address filter; a failed connect only loses the port check
            AppLog.failure("udp connect failed", e)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        socket.close()
    }

    private fun resolve(host: String): InetAddress = addresses.getOrPut(host) { InetAddress.getByName(host) }

    private fun resolveTrusted() {
        if (!trustedResolved.compareAndSet(false, true)) return
        for (h in trustedHosts) {
            try {
                allowed.add(resolve(h))
            } catch (e: IOException) {
                AppLog.failure("udp trusted host not resolved", e)
            }
        }
    }

    companion object {
        const val RECEIVE_POLL_MS = 250
    }
}
