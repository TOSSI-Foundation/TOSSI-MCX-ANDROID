// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.jvm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tossi.mcx.core.AudioInput
import org.tossi.mcx.core.AudioOutput
import org.tossi.mcx.core.StreamConnection
import org.tossi.mcx.core.StreamConnector
import org.tossi.mcx.core.UdpChannel
import org.tossi.mcx.core.UdpFactory
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.math.PI
import kotlin.math.sin

// JVM stand-ins for what the Android app gives the engine: used by the interop runner against a live server.

/** An SSLContext that trusts only the CA in caPem: no system trust store, TLS 1.3 only. */
fun pinnedTlsContext(caPem: String): SSLContext {
    val cf = CertificateFactory.getInstance("X.509")
    val cas = cf.generateCertificates(caPem.byteInputStream()).map { it as X509Certificate }
    require(cas.isNotEmpty()) { "no certificate in the CA PEM" }
    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    cas.forEachIndexed { i, c -> ks.setCertificateEntry("tossi-mcx-ca-$i", c) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
    return SSLContext.getInstance("TLSv1.3").apply { init(null, tmf.trustManagers, SecureRandom()) }
}

/** TLS 1.3 to host:port, the chain checked against the pinned CA only, the server's IP SAN checked against host. */
class JvmTlsConnector(caPem: String, private val timeoutMs: Int = 10_000) : StreamConnector {
    private val ctx = pinnedTlsContext(caPem)

    override suspend fun connect(host: String, port: Int): StreamConnection = withContext(Dispatchers.IO) {
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), timeoutMs)
            plain.tcpNoDelay = true
            val s = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            s.enabledProtocols = arrayOf("TLSv1.3")
            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" } // RFC 2818/6125: IP SAN
            s.soTimeout = timeoutMs
            s.startHandshake()
            s.soTimeout = 0 // after the handshake reads wait for the server; the engine's keepalive finds a dead flow
            JvmTlsConnection(s)
        } catch (e: Exception) {
            runCatching { plain.close() }
            throw e
        }
    }
}

class JvmTlsConnection(private val s: SSLSocket) : StreamConnection {
    override val remoteIp: String = s.inetAddress.hostAddress
    override val localIp: String? = s.localAddress?.hostAddress
    private val input = s.inputStream
    private val output = s.outputStream

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        output.write(bytes)
        output.flush()
    }

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        try {
            input.read(buffer)
        } catch (e: IOException) {
            -1
        }
    }

    override fun close() {
        runCatching { s.close() }
    }
}

class JvmUdpFactory : UdpFactory {
    override fun open(): UdpChannel = JvmUdpChannel()
}

class JvmUdpChannel : UdpChannel {
    private val sock = DatagramSocket(InetSocketAddress(0))
    override val localPort: Int = sock.localPort

    override suspend fun send(bytes: ByteArray, length: Int, host: String, port: Int) = withContext(Dispatchers.IO) {
        sock.send(DatagramPacket(bytes, length, InetAddress.getByName(host), port))
    }

    override suspend fun receive(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        val p = DatagramPacket(buffer, buffer.size)
        try {
            sock.receive(p)
            p.length
        } catch (e: IOException) {
            -1
        }
    }

    override fun connect(host: String, port: Int) = sock.connect(InetSocketAddress(host, port))

    override fun close() = sock.close()
}

/** 20 ms of silence per read, paced like a microphone. */
class SilenceInput : AudioInput {
    override fun start() {}
    override fun read(frame: ShortArray): Int {
        Thread.sleep(20)
        frame.fill(0)
        return frame.size
    }
    override fun stop() {}
}

/** A 440 Hz tone, paced like a microphone; counts the frames it gave. */
class ToneInput : AudioInput {
    val frames = AtomicLong()
    private var n = 0L
    override fun start() {}
    override fun read(frame: ShortArray): Int {
        Thread.sleep(20)
        for (i in frame.indices) frame[i] = (8000 * sin(2 * PI * 440 * (n * frame.size + i) / 8000.0)).toInt().toShort()
        n++
        frames.incrementAndGet()
        return frame.size
    }
    override fun stop() {}
}

/** Plays nothing; counts the frames and the ones that were not silence. */
class NullOutput : AudioOutput {
    val frames = AtomicLong()
    val loud = AtomicLong()
    override fun start() {}
    override fun write(frame: ShortArray, count: Int) {
        frames.incrementAndGet()
        for (i in 0 until count) if (frame[i].toInt() != 0) {
            loud.incrementAndGet()
            return
        }
    }
    override fun stop() {}
}
