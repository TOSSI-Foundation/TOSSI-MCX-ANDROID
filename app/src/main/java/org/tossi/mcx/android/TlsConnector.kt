// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tossi.mcx.core.StreamConnection
import org.tossi.mcx.core.StreamConnector
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/**
 * The client SIP flow: TLS 1.3 over TCP to TossiCore MCX, trusting only the provisioned CA (the [SSLContext] from
 * [Provisioning]) and checking that the server certificate names the host we dialled (its IP SAN for an IP).
 */
class TlsConnector(
    private val context: SSLContext,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
) : StreamConnector {

    override suspend fun connect(host: String, port: Int): StreamConnection = withContext(Dispatchers.IO) {
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
            val ssl = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            val params = ssl.sslParameters
            params.protocols = arrayOf(TLS13)
            params.endpointIdentificationAlgorithm = "HTTPS" // the trust manager checks the SAN against host
            ssl.sslParameters = params
            ssl.soTimeout = HANDSHAKE_TIMEOUT_MS
            ssl.startHandshake()
            val session = ssl.session
            if (session.protocol != TLS13) {
                throw SSLHandshakeException("TLS 1.3 required")
            }
            // belt and braces: the same check the HTTPS stack does, independent of the trust manager's support
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)) {
                throw SSLPeerUnverifiedException("server certificate does not name the provisioned host")
            }
            ssl.soTimeout = 0 // the SIP layer runs its own keepalive (CRLF ping) and closes a dead flow
            AppLog.info("sip-tls connected", "cipher=${session.cipherSuite}")
            TlsConnection(ssl, raw.inetAddress?.hostAddress ?: host, raw.localAddress?.hostAddress)
        } catch (e: Throwable) {
            closeQuietly(raw)
            throw e
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val TLS13 = "TLSv1.3"

        internal fun closeQuietly(socket: Socket) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }
}

/** One TLS flow. Writes are serialised (requests and keepalives never interleave); a read after close returns -1. */
private class TlsConnection(
    private val socket: SSLSocket,
    override val remoteIp: String,
    override val localIp: String?,
) : StreamConnection {
    private val input = socket.inputStream
    private val output = socket.outputStream
    private val writeLock = Mutex()

    @Volatile private var closed = false

    override suspend fun write(bytes: ByteArray) {
        writeLock.withLock {
            withContext(Dispatchers.IO) {
                if (closed) throw IOException("connection closed")
                try {
                    output.write(bytes)
                    output.flush()
                } catch (e: IOException) {
                    close()
                    throw e
                }
            }
        }
    }

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        if (closed) return@withContext -1
        try {
            input.read(buffer)
        } catch (e: IOException) {
            if (!closed) AppLog.failure("sip-tls read ended", e)
            close()
            -1
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // closing a TLS socket sends close_notify: never do network I/O on the main thread
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ TlsConnector.closeQuietly(socket) }, "mcx-tls-close").start()
        } else {
            TlsConnector.closeQuietly(socket)
        }
    }
}
