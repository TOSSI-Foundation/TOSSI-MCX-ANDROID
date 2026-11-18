// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

// The contract between the protocol engine (this module, pure JVM) and its host (the Android app, or the JVM interop
// runner): the host gives the sockets and the audio, the engine speaks SIP, SDP, floor control and RTP over them.

/** One TLS flow to TossiCore MCX's client SIP access (RFC 5626: the only path the server sends requests over). */
interface StreamConnection {
    /** The server's IP address of this flow. */
    val remoteIp: String

    /**
     * This end's IP address, for the SDP c= line and the Via; null when the host does not know it. The server takes a
     * client's media address from its TLS flow (UE traffic may be NATed), so null only makes the offer less exact.
     */
    val localIp: String? get() = null

    suspend fun write(bytes: ByteArray)

    /** Reads into buffer; returns the octets read, or -1 when the flow is closed. */
    suspend fun read(buffer: ByteArray): Int

    fun close()
}

/** Opens a TLS flow that trusts only the TossiCore MCX CA and checks the server's IP SAN. */
fun interface StreamConnector {
    suspend fun connect(host: String, port: Int): StreamConnection
}

interface UdpChannel {
    val localPort: Int

    suspend fun send(bytes: ByteArray, length: Int, host: String, port: Int)

    /** Receives one datagram into buffer; returns its length, or -1 when the channel is closed. */
    suspend fun receive(buffer: ByteArray): Int

    /**
     * Takes datagrams only from host:port from now on (DatagramSocket.connect): a spoofed floor message or RTP packet
     * from anyone else is dropped by the OS. Optional for a host; the default takes from anyone.
     */
    fun connect(host: String, port: Int) {}

    fun close()
}

fun interface UdpFactory {
    fun open(): UdpChannel
}

/** The microphone: 8 kHz mono, 160 samples (20 ms) per read. */
interface AudioInput {
    fun start()

    /** Blocks until a frame is captured; returns the samples read (160), 0 when none, -1 when stopped for good. */
    fun read(frame: ShortArray): Int

    fun stop()
}

/**
 * The camera and its H.264 encoder (TS 26.281: Constrained Baseline): what this phone sends while it may transmit.
 * Each keyframe carries the SPS and PPS before its IDR slices, so a receiver can start from any keyframe.
 */
interface VideoSource {
    fun start()

    /** The next encoded frame, waiting up to timeoutMs; null when none came in that time. */
    fun read(timeoutMs: Long): org.tossi.mcx.core.media.VideoFrame?

    /** The next frame must be a keyframe: a receiver lost the picture, or joined mid-stream. */
    fun requestKeyframe()

    fun stop()
}

/** The H.264 decoder and the screen: what the transmitter of a video call sends. */
interface VideoSink {
    fun start()

    fun write(frame: org.tossi.mcx.core.media.VideoFrame)

    fun stop()
}

/** The speaker: 8 kHz mono. */
interface AudioOutput {
    fun start()

    fun write(frame: ShortArray, count: Int)

    fun stop()
}

data class ClientConfig(
    val sipHost: String,
    val sipPort: Int,
    val domain: String,
    /** The MCPTT PSI: the Request-URI of a group call INVITE, sip:mcptt@<domain>. */
    val mcpttPsi: String,
    val userAgent: String = "TossiCore-MCX-Android/0.1",
    /** The MCData PSI: where short messages and file messages go (TS 24.282). */
    val mcdataPsi: String = "sip:mcdata@$domain",
    /** The MCVideo PSI: the Request-URI of a video call's INVITE (TS 24.281). */
    val mcvideoPsi: String = "sip:mcvideo@$domain",
)

/**
 * What the client is doing. The client alone recovers a lost registration (RFC 5626 §4.5 flow recovery: reconnect,
 * REGISTER again, rejoin the call the loss ended), so the host only reads this:
 *  - [failureCode]: the SIP status of the last failure (408 no answer, 503 no flow, 401 token refused or expired).
 *  - [retryAt]: when the client tries again (clock millis). Failed with retryAt == null means it has given up and
 *    the host must act (a new sign-in for 401, another account for 403).
 */
data class ClientState(
    val registration: Registration,
    val call: CallState?,
    val lastError: String?,
    val failureCode: Int? = null,
    val retryAt: Long? = null,
    val alerts: List<EmergencyAlert> = emptyList(), // the latest first; at most MAX_ALERTS
    val messages: List<DataMessage> = emptyList(), // MCData history, the oldest first; at most MAX_MESSAGES
    val video: VideoState? = null, // the MCVideo call this client is in (beside a voice call or not)
    // group calls going on that this client is not in (it was in a more important one): the newest first. The server
    // rings it into them again once it is free; the user may switch to one (switchTo)
    val elsewhere: List<OtherCall> = emptyList(),
    val notice: String? = null, // a passing remark (a floor request denied, a call ended by the server): not an error
    val noticeAt: Long = 0, // when [notice] was said: the same remark twice is two notices
)

/** A group call this client was invited to while it was in a more important one; it may still be going on. */
data class OtherCall(val groupUri: String, val urgency: Urgency, val caller: String?, val atMillis: Long)

/**
 * An MCVideo call (TS 24.281): its group, this client's transmission state (the floor states: HasPermission =
 * sending video), who transmits, the call's kind, who started it when this client was invited.
 */
data class VideoState(
    val groupUri: String,
    val transmission: FloorState,
    val transmitter: String?,
    val kind: CallKind,
    val caller: String? = null,
)

/**
 * One MCData message in this client's history (TS 24.282): a short text, or a file sent by its URL. thread is where it
 * shows: the group it went to, or for a one-to-one message the other user.
 */
data class DataMessage(
    val id: String, // its Message ID (32 hex digits)
    val conversation: String,
    val thread: String,
    val group: Boolean,
    val from: String, // who sent it: this client's own ID when outgoing
    val outgoing: Boolean,
    val text: String? = null,
    val file: DataFile? = null,
    val atMillis: Long,
    val status: DataStatus,
    val disposition: Int = 0, // incoming: what its sender asked to hear back (Disposition.WANT_...)
)

/** A file a message points at: where to download it (the content server) and what it is. */
data class DataFile(val url: String, val name: String, val type: String?, val size: Long?)

/**
 * Where a message is. Outgoing: Sending, Sent (the server took it), then Delivered / Downloaded / Read as its recipients
 * say so (never back), or Failed (the server refused it) / Undelivered (it expired unread). Incoming: Received, then
 * Seen (the user opened it) or Downloaded (its file).
 */
enum class DataStatus { Sending, Sent, Failed, Undelivered, Delivered, Downloaded, Read, Received, Seen }

/** A call's kind (TS 24.379): who is in it and how it ends. */
enum class CallKind { Chat, Prearranged, Broadcast, Private }

/** A call's urgency: emergency and imminent peril calls take the floor from anyone of a lower urgency. */
enum class Urgency { Normal, ImminentPeril, Emergency }

/** An emergency alert from a member of a group (TS 24.379 §12), or its cancel (active false). */
data class EmergencyAlert(val groupUri: String, val from: String, val atMillis: Long, val active: Boolean)

enum class Registration { Unregistered, Registering, Registered, Failed }

/**
 * The call: its group (for a private call, the other party), who talks (an MCPTT ID, null when the floor is idle),
 * this client's place in the floor queue, the call's kind and urgency, who started it when this client was invited,
 * and whether this client only listens (a broadcast it receives).
 */
data class CallState(
    val groupUri: String,
    val floor: FloorState,
    val talker: String?,
    val queuePosition: Int?,
    val kind: CallKind = CallKind.Chat,
    val urgency: Urgency = Urgency.Normal,
    val caller: String? = null,
    val listenOnly: Boolean = false,
)

/** The floor participant's states (TS 24.380 §6.2.4): U: has no permission, U: pending Request, and so on. */
enum class FloorState { NoPermission, PendingRequest, HasPermission, PendingRelease, Queued }

/** A SIP failure: code is the SIP status (408 when no answer came, 503 when the flow is down). */
class McxException(val code: Int, message: String) : Exception(message)

/** Voice counters of the current call, for tests and the UI. */
data class MediaStats(
    val rtpSent: Long,
    val rtpReceived: Long,
    val framesPlayed: Long,
    val framesConcealed: Long,
    val srtpRejected: Long = 0, // voice and floor packets dropped: not authentic, or replays
    val videoFramesSent: Long = 0,
    val videoFramesShown: Long = 0,
    val keyframesAsked: Long = 0, // PLIs this client sent (a lost picture, or joining mid-stream)
)

/** Where the engine logs to. Lines are plain ASCII; identities are masked, tokens and voice are never logged. */
fun interface McxLog {
    fun log(level: Level, message: String)

    enum class Level { DEBUG, INFO, WARN, ERROR }

    companion object {
        val None = McxLog { _, _ -> }
    }
}
