// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import org.tossi.mcx.core.scan.Activity
import org.tossi.mcx.core.scan.shouldSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.tossi.mcx.core.floor.FloorAction
import org.tossi.mcx.core.floor.FloorCodec
import org.tossi.mcx.core.floor.FloorMessage
import org.tossi.mcx.core.floor.FloorParticipant
import org.tossi.mcx.core.media.G711
import org.tossi.mcx.core.media.JitterBuffer
import org.tossi.mcx.core.media.Pcmu
import org.tossi.mcx.core.media.Playout
import org.tossi.mcx.core.media.RTP_HEADER
import org.tossi.mcx.core.media.RtpPacketizer
import org.tossi.mcx.core.media.RtpParser
import org.tossi.mcx.core.media.SrtpContext
import org.tossi.mcx.core.media.SrtpKey
import org.tossi.mcx.core.media.rtcpEmptyReceiverReport
import org.tossi.mcx.core.media.H264Depacketizer
import org.tossi.mcx.core.media.H264Packetizer
import org.tossi.mcx.core.media.isRtcp
import org.tossi.mcx.core.media.rtcpPli
import org.tossi.mcx.core.media.wantsKeyframe
import org.tossi.mcx.core.mcdata.DataPayload
import org.tossi.mcx.core.mcdata.Disposition
import org.tossi.mcx.core.mcdata.FileMeta
import org.tossi.mcx.core.mcdata.McDataBody
import org.tossi.mcx.core.mcdata.McDataException
import org.tossi.mcx.core.mcdata.McDataInfo
import org.tossi.mcx.core.mcdata.MsgId
import org.tossi.mcx.core.mcdata.MsgType
import org.tossi.mcx.core.mcdata.Notification
import org.tossi.mcx.core.mcdata.Signalling
import org.tossi.mcx.core.mcdata.peekType
import org.tossi.mcx.core.sdp.Sdp
import org.tossi.mcx.core.sdp.SdpAnswer
import org.tossi.mcx.core.sdp.SdpException
import org.tossi.mcx.core.sdp.SdpOffer
import org.tossi.mcx.core.sip.McpttInfo
import org.tossi.mcx.core.sip.Header
import org.tossi.mcx.core.sip.Leg
import org.tossi.mcx.core.sip.McpttBody
import org.tossi.mcx.core.sip.Requests
import org.tossi.mcx.core.sip.SipMessage
import org.tossi.mcx.core.sip.SipParseException
import org.tossi.mcx.core.sip.SipRequest
import org.tossi.mcx.core.sip.SipResponse
import org.tossi.mcx.core.sip.SipStreamParser
import org.tossi.mcx.core.sip.StreamItem
import org.tossi.mcx.core.sip.responseTo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A TossiCore MCX MCPTT client: registers over one TLS flow with an IdMS access token, joins chat group calls, and
 * runs floor control and voice for them.
 *
 * Concurrency: one actor coroutine owns every piece of registration, call and floor state; it runs the closures
 * posted to [inbox] one at a time. Each socket has one reader coroutine that posts what it reads; the SIP flow has one
 * writer coroutine fed by a bounded queue, so the actor never blocks on the network. Voice runs in two coroutines of
 * the call (capture-send, receive-playout) that own their own buffers. Every wait is bounded.
 *
 * Recovery (this class is its only owner; a host must not rebuild the client to reconnect): once [register] was
 * called, a lost flow, a missed keepalive, an unanswered or 408/480/5xx REGISTER is retried after a random 50-100 %
 * of a delay that doubles from 1 s to 30 s (reset after a flow that lived [STABLE_FLOW_MS], after [register] and
 * after [networkChanged]), with the same +sip.instance and reg-id. A call that the loss ended is rejoined once
 * registered again. Any other refusal (401, 403, other 4xx, 6xx) and the end of the token's lifetime stop the
 * retries: state Failed with retryAt null. [unregister] and [close] stop them too.
 */
class McxClient(
    private val config: ClientConfig,
    private val connector: StreamConnector,
    private val udp: UdpFactory,
    private val audioIn: AudioInput,
    private val audioOut: AudioOutput,
    scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: McxLog = McxLog.None,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val videoIn: VideoSource? = null, // the camera's encoder; null: this client sends no video
    private val videoOut: VideoSink? = null, // the decoder and screen; null: video is not shown
) {
    companion object {
        private const val INVITED_ACK_MS = 10_000L // an answered invitation's ACK comes within this
        private const val MAX_ALERTS = 20
        const val MAX_MESSAGES = 500 // MCData history kept
        const val MAX_SDS_BYTES = 8192 // the server's limit for a short message (larger goes as a file)
        private const val AFFILIATION_EXPIRES = 3600 // the server's maximum
        private const val ELSEWHERE_MS = 90_000L // a call remembered as going on elsewhere is forgotten after this
        private const val MAX_ELSEWHERE = 8
        const val USER_HUNG_UP = "user hung up" // a BYE's Reason text: the server rings this client into that call no more
        private const val IND_NORMAL = 0x8000 // TS 24.380 Floor Indicator A
        private const val IND_EMERGENCY = 0x1000 // TS 24.380 Floor Indicator D
        private const val IND_IMMINENT_PERIL = 0x0800 // E
        const val TRANSACTION_TIMEOUT_MS = 10_000L // a final answer must come within this (RFC 3261 Timer B/F, bounded)
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val REGISTER_EXPIRES = 3600 // asked for; the server grants at most the token's lifetime
        const val REREGISTER_AT = 0.8 // of the granted expiry
        const val DEFAULT_FLOW_TIMER_S = 120 // RFC 5626 §4.4.1 when the server gives no Flow-Timer
        const val PONG_TIMEOUT_MS = 10_000L // RFC 5626 §4.4.1: no pong in 10 s: the flow failed
        const val NAT_KEEPALIVE_MS = 15_000L // empty RTCP RR to keep the UDP bindings of a call open
        const val PLI_EVERY_MS = 1_000L // a receiver asks for a keyframe at most this often
        const val RECONNECT_MIN_MS = 1_000L
        const val RECONNECT_MAX_MS = 30_000L
        const val STABLE_FLOW_MS = 60_000L // the loss of a flow that lived this long starts the backoff from the minimum
        private const val INBOX = 256
        private const val READ_BUFFER = 16 * 1024
    }

    private val job = SupervisorJob(scope.coroutineContext[Job])

    // the last line of defence: an exception that escapes one of the client's coroutines is logged and ends only that
    // coroutine. Without it the platform's default handler would kill the app (Android: an uncaught exception)
    private val crashGuard = CoroutineExceptionHandler { _, e ->
        log.log(McxLog.Level.ERROR, "client task failed: " + e.javaClass.simpleName)
    }
    private val cs = CoroutineScope(scope.coroutineContext + job + crashGuard)
    private val inbox = Channel<() -> Unit>(INBOX)
    private val ops = Mutex() // one public operation at a time (register, join, leave, unregister)
    private val closed = AtomicBoolean(false)
    private val pttWanted = AtomicBoolean(false) // the PTT button's level, set from any thread, applied by the actor

    private val _state = MutableStateFlow(ClientState(Registration.Unregistered, null, null))
    val state: StateFlow<ClientState> = _state.asStateFlow()

    private val rtpSent = AtomicLong()
    private val rtpReceived = AtomicLong()
    private val srtpRejected = AtomicLong()
    private val videoSent = AtomicLong()
    private val videoShown = AtomicLong()
    private val plisSent = AtomicLong()
    private val framesPlayed = AtomicLong()
    private val framesConcealed = AtomicLong()

    fun mediaStats() = MediaStats(rtpSent.get(), rtpReceived.get(), framesPlayed.get(), framesConcealed.get(), srtpRejected.get(),
        videoSent.get(), videoShown.get(), plisSent.get())

    // ---- owned by the actor: read and written only inside closures it runs ----
    private var video: VideoCall? = null // the MCVideo call, beside the voice call
    private var videoInvited: VideoInvited? = null
    private val videoWanted = AtomicBoolean(false) // the "send video" button's level
    private val videoOps = Mutex() // video operations wait for each other, not for voice ones
    private var messages: List<DataMessage> = emptyList()
    private val conversations = HashMap<String, MsgId>() // thread -> its conversation: replies stay in it
    private var flow: Flow? = null
    private var token: String? = null
    private var ownId: String? = null
    private val instance = Ids.uuid() // RFC 5626 +sip.instance
    private val contactUser = "c" + Ids.hex(8)
    private val regCallId = Ids.callId()
    private val regTag = Ids.tag()
    private var regCseq = 0L
    private var wantRegistered = false
    private var registered = false
    private var reRegisterAt: Long? = null
    private var bindingEndsAt: Long? = null // the server ends the binding (and its calls) then: min(Expires, token exp)
    private var tokenExp: Long? = null // the token's exp, read only to schedule refreshes (the server verifies it)
    private var flowTimerS = DEFAULT_FLOW_TIMER_S
    private var pingAt: Long? = null
    private var pongBy: Long? = null
    private var reconnectAt: Long? = null // the next registration attempt while recovering (mirrored in state.retryAt)
    private var reconnectDelay = RECONNECT_MIN_MS
    private var reconnecting = false // a connect is in flight
    private var lastNetworkChange: Long? = null // networkChanged() skips the backoff only when this is long past
    private var rejoinGroup: String? = null // the group of a call the loss of the registration ended
    private val pending = HashMap<String, Pending>() // client transactions by branch
    private var call: Call? = null
    private var invited: Invited? = null // a server INVITE this client answered (200 with its offer), until the ACK
    private var alerts: List<EmergencyAlert> = emptyList()
    private var affiliation: List<String>? = null // the groups this client listens to; null: never said (all)
    private var selectedGroup: String? = null // the group the user's PTT talks on (the channel); null: not said
    private var scanList: List<String> = emptyList() // the groups listened to, the most important first
    private var elsewhere: List<OtherCall> = emptyList() // see ClientState.elsewhere
    private var burstId = 0
    private var timerJob: Job? = null
    private var armedAt: Long? = null

    private class Pending(val method: String, val deadline: Long, val done: (Result<SipResponse>) -> Unit)

    private inner class Flow(val conn: StreamConnection) {
        val upSince = now
        val out = Channel<ByteArray>(64)
        val jobs = ArrayList<Job>(2)
        val viaHost: String = conn.localIp?.let { if (it.contains(':')) "[$it]" else it } ?: (Ids.hex(6) + ".invalid")

        fun send(b: ByteArray): Boolean = out.trySend(b).isSuccess

        fun close() {
            out.close()
            jobs.forEach { it.cancel() }
            runCatching { conn.close() }
        }
    }

    private class Burst(val id: Int, val ssrc: Long)

    /** What a call this client starts or joins is: the INVITE's session type and target, and how the call behaves. */
    private class Intent(
        val sessionType: String,
        val target: String,
        val kind: CallKind,
        val urgency: Urgency,
        val runningOnly: Boolean = false, // join the group's call running now (a switch): no call starts, no floor asked
    )

    /** A server INVITE answered with this client's offer: the call starts with the ACK carrying the server's answer. */
    private class Invited(
        val callId: String,
        val leg: Leg,
        val to: String, // the server's From, with its tag: our To in requests of the dialog
        val target: String,
        val rtp: UdpChannel,
        val floorCh: UdpChannel,
        val info: McpttInfo,
        val offer: SdpOffer, // with this client's SRTP keys, for when the answer comes
        val ok: ByteArray, // the 200 OK, sent again when the INVITE is (a lost 200)
        val deadline: Long,
    )

    /**
     * A call's SRTP, hop by hop with the server: this client sends with its own keys (from its offer) and receives
     * with the server's (from the answer). Each context has one user: the talk burst, the floor sender, or a reader.
     */
    private class CallSrtp(val mediaTx: SrtpContext, val mediaRx: SrtpContext, val floorTx: SrtpContext, val floorRx: SrtpContext)

    /** The call's SRTP from both sides' keys; a call whose answer gives none is refused, never run in the clear. */
    private fun srtpOf(offer: SdpOffer, answer: SdpAnswer): CallSrtp {
        val om = offer.mediaKey
        val of = offer.floorKey
        val am = answer.mediaKey
        val af = answer.floorKey
        if (om == null || of == null || am == null || af == null) throw SdpException("the answer has no SRTP keys")
        return CallSrtp(SrtpContext(om), SrtpContext(am), SrtpContext(of), SrtpContext(af))
    }

    private class Call(
        val group: String,
        val leg: Leg,
        var cseq: Long,
        val to: String,
        val remoteTarget: String,
        val answer: SdpAnswer,
        val srtp: CallSrtp,
        val rtp: UdpChannel,
        val floorCh: UdpChannel,
        val floor: FloorParticipant,
        val ssrc: Long,
        val ack: ByteArray,
        val kind: CallKind = CallKind.Chat,
        var urgency: Urgency = Urgency.Normal,
        val caller: String? = null,
        val listenOnly: Boolean = false,
    ) {
        val floorOut = Channel<ByteArray>(32, BufferOverflow.DROP_OLDEST)
        val talk = MutableStateFlow<Burst?>(null)
        val jobs = ArrayList<Job>(4)
        var natAt = 0L

        // one RTP sender per SSRC for the whole call (its sequence numbers go on from burst to burst); used only by
        // talk(), whose bursts run one after the other
        val senders = HashMap<Long, RtpPacketizer>()
    }

    init {
        cs.launch { actor() }
    }

    private suspend fun actor() {
        try {
            for (block in inbox) {
                try {
                    block()
                } catch (e: Exception) {
                    log.log(McxLog.Level.ERROR, "client step failed: " + e.javaClass.simpleName)
                }
                try { // a throwing timer step must not end the actor: the client would freeze in its last state
                    runTimers()
                    arm()
                } catch (e: Exception) {
                    log.log(McxLog.Level.ERROR, "client timer step failed: " + e.javaClass.simpleName)
                }
            }
        } finally {
            shutdownNow()
            job.cancel()
        }
    }

    // ---------------------------------------------------------------- public API

    /**
     * Registers mcpttId (the token's mcptt_id) with accessToken and keeps it registered until [unregister] or [close]:
     * throws McxException with the first attempt's failure; a failure that may pass (see the class doc) is retried in
     * the background all the same, which [state] shows (retryAt).
     */
    suspend fun register(accessToken: String, mcpttId: String) = ops.withLock {
        checkToken(accessToken)
        checkUri(mcpttId)
        inActor {
            token = accessToken
            tokenExp = Ids.jwtExpiryMillis(accessToken)
            ownId = mcpttId
            wantRegistered = true
            reconnectDelay = RECONNECT_MIN_MS
            setRetry(null)
            _state.update { it.copy(registration = Registration.Registering, lastError = null, failureCode = null) }
        }
        try {
            connectIfNeeded()
            awaitRegister(REGISTER_EXPIRES)
        } catch (e: McxException) {
            try {
                inActor { registerFailed(e) } // a no-op when the REGISTER's own failure handling ran already
            } catch (_: McxException) {
                // closed meanwhile
            }
            throw e
        }
    }

    /** Joins the chat group call of groupUri (TS 24.379 §10.1.2). */
    suspend fun joinGroup(groupUri: String) = ops.withLock {
        checkUri(groupUri)
        inActor {
            if (!registered) throw McxException(0, "not registered")
            if (call != null) throw McxException(0, "already in a call")
            rejoinGroup = null // the user's choice replaces a pending rejoin
        }
        join(groupUri)
    }

    /**
     * Starts a pre-arranged group call of groupUri (TS 24.379 §10.1.1): the server invites the group's members, who
     * come in by themselves, and this client holds the floor first (implicit request). [broadcast]: only this client
     * talks and the call ends when it lets go. [urgency]: an emergency or imminent peril call, which takes the floor
     * from lower talkers (an emergency also raises the group's running call).
     */
    suspend fun startGroupCall(groupUri: String, broadcast: Boolean = false, urgency: Urgency = Urgency.Normal) = ops.withLock {
        checkUri(groupUri)
        inActor {
            if (!registered) throw McxException(0, "not registered")
            if (call != null) throw McxException(0, "already in a call")
            rejoinGroup = null
        }
        val kind = if (broadcast) CallKind.Broadcast else CallKind.Prearranged
        join(Intent("prearranged", groupUri, kind, urgency))
    }

    /** Calls one user (a private call, TS 24.379 §11.1): their client answers by itself; this client talks first. */
    suspend fun startPrivateCall(userUri: String, urgency: Urgency = Urgency.Normal) = ops.withLock {
        checkUri(userUri)
        inActor {
            if (!registered) throw McxException(0, "not registered")
            if (call != null) throw McxException(0, "already in a call")
            if (ownId != null && userUri.equals(ownId, ignoreCase = true)) throw McxException(488, "a call to yourself")
            rejoinGroup = null
        }
        join(Intent("private", userUri, CallKind.Private, urgency))
    }

    /**
     * The groups this client listens to (affiliation, TS 24.379 §9.2): group calls of the others do not ring it. Sent
     * now when registered, and again after every registration, so the server's copy never runs out while online.
     */
    fun setAffiliation(groups: List<String>) {
        groups.forEach(::checkUri)
        val list = groups.distinct()
        inbox.trySend {
            affiliation = list
            if (registered) publishAffiliation()
        }
    }

    /**
     * The radio's channel and scan list: [selected] is the group the user's PTT talks on, [scan] the groups listened to,
     * the most important first. When a group call comes in during another, the scan rule (scan/ScanRule.kt) decides
     * which one this client is in; the other is answered 486 Busy Here and kept in [ClientState.elsewhere].
     */
    fun setScan(selected: String?, scan: List<String>) {
        selected?.let(::checkUri)
        scan.forEach(::checkUri)
        val list = scan.distinct()
        inbox.trySend {
            selectedGroup = selected
            scanList = list
        }
    }

    /** Joins the call running now in groupUri (a switch from the one this client is in, which it leaves); 404: none. */
    suspend fun switchTo(groupUri: String) = ops.withLock {
        checkUri(groupUri)
        inActor {
            if (!registered) throw McxException(0, "not registered")
            call?.let { hangUp(it, null) } // not "hung up": the server offers that call again once this one ends
            rejoinGroup = null
        }
        try {
            join(Intent("chat", groupUri, CallKind.Prearranged, Urgency.Normal, runningOnly = true))
        } catch (e: McxException) {
            inActor { dropElsewhere(groupUri) } // it ended meanwhile
            throw if (e.code == 404) McxException(404, "that call has ended") else e
        }
    }

    /**
     * Raises the group call this client is in to [urgency] (SOS during a call): it leaves and starts the group's call
     * again with that urgency; the server raises the running call for every member (urgency only ever rises) and this
     * client asks for the floor first. Not in a group call: McxException.
     */
    suspend fun raiseUrgency(urgency: Urgency) = ops.withLock {
        // "" = nothing to do (inActor reads a null answer as a stuck actor)
        val group = inActor {
            val c = call
            when {
                c == null || c.kind == CallKind.Private -> throw McxException(0, "not in a group call")
                c.urgency >= urgency -> ""
                else -> {
                    hangUp(c, null)
                    c.group
                }
            }
        }
        if (group.isEmpty()) return@withLock
        join(Intent("prearranged", group, CallKind.Prearranged, urgency))
    }

    private fun remember(groupUri: String, urgency: Urgency, caller: String?) {
        val t = now
        elsewhere = (listOf(OtherCall(groupUri, urgency, caller, t)) +
            elsewhere.filter { it.groupUri != groupUri && t - it.atMillis < ELSEWHERE_MS }).take(MAX_ELSEWHERE)
        _state.update { it.copy(elsewhere = elsewhere) }
    }

    private fun dropElsewhere(groupUri: String) {
        if (elsewhere.none { it.groupUri == groupUri }) return
        elsewhere = elsewhere.filter { it.groupUri != groupUri }
        _state.update { it.copy(elsewhere = elsewhere) }
    }

    private fun publishAffiliation() {
        val list = affiliation ?: return
        val f = flow
        val t = token
        val own = ownId
        if (f == null || t == null || own == null) return
        val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
        val req = Requests.publish(config.mcpttPsi, leg, 1, Ids.branch(), t, McpttBody.affiliation(own, list), AFFILIATION_EXPIRES)
        sendRequest(req) { res ->
            res.onSuccess { r ->
                if (r.code in 200..299) log.log(McxLog.Level.INFO, "affiliated to ${list.size} group(s)")
                else log.log(McxLog.Level.WARN, "affiliation refused: ${r.code}")
            }
        }
    }

    /**
     * Raises (raise = true) or cancels an emergency alert to groupUri's members (TS 24.379 §12.1.1.1). The server
     * sends it on to them with this client's identity from its token. Throws McxException when the server refuses.
     */
    suspend fun sendEmergencyAlert(groupUri: String, raise: Boolean = true) = ops.withLock {
        checkUri(groupUri)
        val d = CompletableDeferred<Unit>()
        post {
            val f = flow
            val t = token
            val own = ownId
            if (f == null || t == null || own == null || !registered) {
                d.completeExceptionally(McxException(503, "not registered"))
                return@post
            }
            val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
            val req = Requests.message(config.mcpttPsi, leg, 1, Ids.branch(), t, McpttBody.alert(groupUri, own, raise))
            sendRequest(req) { res ->
                val r = res.getOrElse { e ->
                    d.completeExceptionally(e as? McxException ?: McxException(503, "MESSAGE failed"))
                    return@sendRequest
                }
                if (r.code in 200..299) {
                    ownAlert(groupUri, raise)
                    d.complete(Unit)
                } else {
                    d.completeExceptionally(statusError(r, "alert"))
                }
            }
        }
        await(d, "MESSAGE")
    }

    /**
     * The host's default network changed (Wi-Fi <-> mobile): the flow is bound to a path that is likely gone, and the
     * keepalive would need up to Flow-Timer + 10 s to notice. Drops the flow and registers over the new network at once
     * (a call this ends is rejoined). Does nothing unless the client wants to be registered. Safe from any thread.
     * A network that flaps (another change within [STABLE_FLOW_MS] of the last) gets the normal backoff instead of an
     * immediate attempt, so a flapping radio cannot drive a reconnect storm.
     */
    fun networkChanged() {
        inbox.trySend {
            if (!wantRegistered || token == null) return@trySend
            val t = now
            val flapping = lastNetworkChange?.let { t - it < STABLE_FLOW_MS } == true
            lastNetworkChange = t
            flow?.let { flowLost(it, "network changed") }
            if (flapping) {
                scheduleRetry() // a no-op when an attempt is already planned or in flight
            } else {
                reconnectDelay = RECONNECT_MIN_MS
                if (!reconnecting) setRetry(t)
            }
        }
    }

    private suspend fun join(groupUri: String) = join(Intent("chat", groupUri, CallKind.Chat, Urgency.Normal))

    private suspend fun join(intent: Intent) {
        val rtp = openUdp()
        val floorCh = try {
            openUdp()
        } catch (e: McxException) {
            rtp.close()
            throw e
        }
        val d = CompletableDeferred<Unit>()
        try {
            post { invite(intent, rtp, floorCh, d) }
            await(d, "INVITE")
        } catch (e: McxException) {
            rtp.close()
            floorCh.close()
            throw e
        }
    }

    /**
     * Presses (true) or lets go of (false) the PTT button. Level-triggered: the actor applies the button's latest
     * level, so events that cross collapse into the last one, and a release is never lost (a lost release would keep
     * the microphone on air): when the inbox is full the event waits for room instead of being dropped.
     */
    fun pushToTalk(pressed: Boolean) {
        pttWanted.set(pressed)
        if (inbox.trySend { syncPtt() }.isSuccess || closed.get()) return
        cs.launch { postFromIo { syncPtt() } }
    }

    private fun syncPtt() {
        val c = call ?: return
        val want = pttWanted.get()
        if (want != c.floor.isPressed) apply(c, c.floor.ptt(want, now))
    }

    /**
     * Leaves the current call (BYE); the voice stops at once, whatever the server answers. [byUser]: the user hung up,
     * and the server does not ring this client into that call again (false: the app goes offline, a switch).
     */
    suspend fun leaveGroup(byUser: Boolean = true) = ops.withLock {
        val d = CompletableDeferred<Unit>()
        try {
            post { bye(d, if (byUser) USER_HUNG_UP else null) }
            withTimeoutOrNull(TRANSACTION_TIMEOUT_MS + 2_000) { d.await() }
        } catch (_: McxException) {
        }
        Unit
    }

    /** Leaves any call, removes the binding (Expires: 0) and closes the flow. */
    suspend fun unregister() = ops.withLock {
        try {
            val d = CompletableDeferred<Unit>()
            post { bye(d) }
            withTimeoutOrNull(TRANSACTION_TIMEOUT_MS + 2_000) { d.await() }
            val live = inActor {
                wantRegistered = false
                rejoinGroup = null
                setRetry(null)
                registered && flow != null
            }
            if (live) {
                try {
                    awaitRegister(0)
                } catch (e: McxException) {
                    log.log(McxLog.Level.WARN, "unregister not answered: " + e.message)
                }
            }
            inActor {
                registered = false
                reRegisterAt = null
                bindingEndsAt = null
                pingAt = null
                pongBy = null
                flow?.let { closeFlow(it) }
                _state.update { ClientState(Registration.Unregistered, null, null) }
            }
        } catch (_: McxException) {
            // closed meanwhile
        }
        Unit
    }

    /** A fresh access token (after a new sign-in): used from the next request on; a live registration is refreshed now. */
    fun updateToken(accessToken: String) {
        checkToken(accessToken)
        inbox.trySend {
            token = accessToken
            tokenExp = Ids.jwtExpiryMillis(accessToken)
            if (registered && flow != null) { // same flow: the calls on it survive the refresh
                reRegisterAt = null
                sendRegister(REGISTER_EXPIRES) { e -> if (e != null) log.log(McxLog.Level.WARN, "refresh failed: " + e.message) }
            }
        }
    }

    /** Releases every socket and coroutine. The client cannot be used after. Safe from any thread, more than once. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        val ok = inbox.trySend {
            shutdownNow()
            inbox.close()
        }.isSuccess
        if (!ok) job.cancel() // the actor's finally releases everything
    }

    // ---------------------------------------------------------------- actor plumbing

    private suspend fun post(block: () -> Unit) {
        try {
            inbox.send(block)
        } catch (_: ClosedSendChannelException) {
            throw McxException(0, "client closed")
        }
    }

    private suspend fun <T> inActor(block: () -> T): T {
        val d = CompletableDeferred<T>()
        post {
            try {
                d.complete(block())
            } catch (e: Throwable) {
                d.completeExceptionally(e)
            }
        }
        return withTimeoutOrNull(TRANSACTION_TIMEOUT_MS) { d.await() } ?: throw McxException(0, "client closed or stuck")
    }

    private suspend fun await(d: CompletableDeferred<Unit>, what: String) {
        try {
            withTimeout(TRANSACTION_TIMEOUT_MS + 2_000) { d.await() }
        } catch (_: TimeoutCancellationException) {
            throw McxException(408, "$what: no answer")
        }
    }

    private suspend fun awaitRegister(expires: Int) {
        val d = CompletableDeferred<Unit>()
        post { sendRegister(expires) { e -> if (e == null) d.complete(Unit) else d.completeExceptionally(e) } }
        await(d, "REGISTER")
    }

    private fun openUdp(): UdpChannel = try {
        udp.open()
    } catch (e: Exception) {
        throw McxException(0, "no UDP socket: " + e.javaClass.simpleName)
    }

    private fun checkToken(t: String) {
        require(t.length in 16..16_384 && t.count { it == '.' } == 2 && t.all { it.isLetterOrDigit() && it.code < 128 || it in "-_." }) {
            "the access token is not a compact JWS"
        }
    }

    private fun checkUri(u: String) {
        require(u.length <= 256 && (u.startsWith("sip:") || u.startsWith("sips:")) && u.contains('@') &&
            u.none { it.code <= 0x20 || it.code >= 0x7f || it in "<>\"," }) { "not a SIP URI" }
    }

    private val now: Long get() = clock()

    // ---------------------------------------------------------------- the TLS flow

    private suspend fun connectIfNeeded() {
        if (inActor { flow != null }) return
        val conn = connect()
        try {
            inActor { attach(conn) } // false: a retry connected first; the REGISTER then goes over its flow
        } catch (e: McxException) {
            runCatching { conn.close() }
            throw e
        }
    }

    private suspend fun connect(): StreamConnection {
        val conn = try {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connector.connect(config.sipHost, config.sipPort) }
        } catch (e: Exception) {
            throw McxException(503, "no TLS connection to the server: " + e.javaClass.simpleName)
        }
        return conn ?: throw McxException(503, "no TLS connection to the server: timed out")
    }

    /** Makes conn the flow; false (and conn closed) when another path connected first. */
    private fun attach(conn: StreamConnection): Boolean {
        if (flow != null) {
            runCatching { conn.close() }
            return false
        }
        val f = Flow(conn)
        flow = f
        f.jobs += cs.launch(io) {
            try {
                for (b in f.out) conn.write(b)
            } catch (e: Exception) {
                postFromIo { flowLost(f, "write failed") }
            }
        }
        f.jobs += cs.launch(io) {
            val parser = SipStreamParser()
            val buf = ByteArray(READ_BUFFER)
            var reason = "closed by the server"
            try {
                while (isActive) {
                    val n = conn.read(buf)
                    if (n < 0) break
                    for (item in parser.feed(buf, 0, n)) inbox.send { onStreamItem(f, item) }
                }
            } catch (e: SipParseException) {
                reason = "unreadable SIP from the server"
                log.log(McxLog.Level.WARN, "flow closed: " + e.message)
            } catch (e: ClosedSendChannelException) {
                return@launch
            } catch (e: Exception) {
                reason = "read failed"
            }
            postFromIo { flowLost(f, reason) }
        }
        log.log(McxLog.Level.INFO, "TLS flow up to ${config.sipHost}:${config.sipPort}")
        return true
    }

    private fun postQuietly(block: () -> Unit) {
        inbox.trySend(block)
    }

    private fun closeFlow(f: Flow) {
        if (flow === f) flow = null
        f.close()
        val failed = pending.values.toList()
        pending.clear()
        failed.forEach { it.done(Result.failure(McxException(503, "connection lost"))) }
    }

    /** From a socket coroutine: waits for room in the inbox (a dropped "flow lost" would leave a dead flow in place). */
    private suspend fun postFromIo(block: () -> Unit) {
        try {
            inbox.send(block)
        } catch (_: ClosedSendChannelException) {
            // the client is closed
        }
    }

    private fun flowLost(f: Flow, reason: String) {
        if (flow !== f) return
        log.log(McxLog.Level.WARN, "TLS flow lost: $reason")
        if (now - f.upSince >= STABLE_FLOW_MS) reconnectDelay = RECONNECT_MIN_MS // it was healthy: not a storm
        call?.let { if (it.kind == CallKind.Chat) rejoinGroup = it.group }
        endCall("call ended: connection lost")
        endVideo("video call ended: connection lost")
        dropVideoInvited()
        val was = registered
        registered = false
        reRegisterAt = null
        bindingEndsAt = null
        pingAt = null
        pongBy = null
        closeFlow(f) // fails a pending REGISTER, whose handler then schedules the retry
        if (was || wantRegistered) {
            _state.update { it.copy(registration = Registration.Failed, lastError = "connection lost", failureCode = 503) }
        }
        if (wantRegistered && token != null) scheduleRetry()
    }

    /** True for a failure a later attempt may not see: no answer, no flow, temporarily unavailable, server error. */
    private fun transient(code: Int) = code == 408 || code == 480 || code in 500..599

    /**
     * A registration attempt failed: retried later when the failure may pass, else given up (the host must act).
     * Idempotent: register() calls it again for the failure the REGISTER's handler already took.
     */
    private fun registerFailed(e: McxException) {
        registered = false
        reRegisterAt = null
        if (!transient(e.code)) {
            wantRegistered = false
            rejoinGroup = null
            setRetry(null)
        }
        _state.update { it.copy(registration = Registration.Failed, lastError = e.message, failureCode = e.code) }
        if (wantRegistered && token != null) scheduleRetry()
    }

    /** RFC 5626 §4.5: the next attempt after a random 50-100 % of a delay that doubles up to RECONNECT_MAX_MS. */
    private fun scheduleRetry() {
        if (reconnectAt != null || reconnecting) return // one attempt at a time
        val wait = reconnectDelay / 2 + (Math.random() * (reconnectDelay / 2)).toLong()
        reconnectDelay = minOf(reconnectDelay * 2, RECONNECT_MAX_MS)
        setRetry(now + wait)
    }

    private fun setRetry(at: Long?) {
        reconnectAt = at
        _state.update { it.copy(retryAt = at) }
    }

    /** The retry is due: REGISTER again over the flow when it is up (only the REGISTER failed), else connect first. */
    private fun retryNow() {
        if (!wantRegistered || token == null || reconnecting) return
        _state.update { it.copy(registration = Registration.Registering) }
        if (flow != null) {
            sendRegister(REGISTER_EXPIRES) {}
            return
        }
        reconnecting = true
        cs.launch {
            val conn = try {
                connect()
            } catch (e: McxException) {
                postFromIo {
                    reconnecting = false
                    if (wantRegistered) registerFailed(e)
                }
                return@launch
            }
            try {
                inbox.send {
                    reconnecting = false
                    if (!wantRegistered) {
                        runCatching { conn.close() }
                    } else if (attach(conn)) {
                        sendRegister(REGISTER_EXPIRES) {} // its failure handling schedules the next attempt
                    }
                }
            } catch (_: ClosedSendChannelException) {
                runCatching { conn.close() }
            }
        }
    }

    /** Joins the call the loss of the registration ended, once registered again; one operation at a time. */
    private fun rejoinIfWanted() {
        val g = rejoinGroup ?: return
        if (call != null) {
            rejoinGroup = null
            return
        }
        cs.launch {
            ops.withLock {
                val go = try {
                    inActor { rejoinGroup == g && registered && call == null }
                } catch (_: McxException) {
                    false
                }
                if (!go) return@withLock
                try {
                    join(g) // its INVITE's 2xx clears rejoinGroup
                    log.log(McxLog.Level.INFO, "rejoined the group call")
                } catch (e: McxException) {
                    if (e.code == 503) return@withLock // the flow went down again: rejoined after the next registration
                    log.log(McxLog.Level.WARN, "rejoin refused: ${e.code}")
                    try {
                        inActor {
                            if (rejoinGroup == g) rejoinGroup = null
                            _state.update { it.copy(lastError = "could not rejoin the group call: " + e.message) }
                        }
                    } catch (_: McxException) {
                    }
                }
            }
        }
    }

    private fun onStreamItem(f: Flow, item: StreamItem) {
        if (flow !== f) return
        when (item) {
            StreamItem.Pong -> if (pongBy != null) {
                pongBy = null
                schedulePing()
            }
            is StreamItem.Message -> when (val m = item.message) {
                is SipResponse -> onResponse(m)
                is SipRequest -> onRequest(f, m)
            }
        }
    }

    private fun schedulePing() {
        if (!registered) return
        val s = flowTimerS * 1000L
        pingAt = now + (s * 0.8).toLong() + (Math.random() * s * 0.2).toLong() // RFC 5626 §4.4.1: 80-100%
    }

    // ---------------------------------------------------------------- client transactions

    private fun sendRequest(req: SipRequest, done: (Result<SipResponse>) -> Unit) {
        val f = flow
        if (f == null) {
            done(Result.failure(McxException(503, "not connected")))
            return
        }
        val branch = req.topBranch!!
        pending[branch] = Pending(req.method, now + TRANSACTION_TIMEOUT_MS, done)
        if (!f.send(req.encode())) flowLost(f, "send queue full")
    }

    private fun onResponse(r: SipResponse) {
        val branch = r.topBranch
        val p = branch?.let { pending[it] }
        if (p == null || r.cseq?.second != p.method) {
            strayResponse(r)
            return
        }
        if (!r.isFinal) return // 100 Trying, 180: the final answer is what counts
        pending.remove(branch)
        p.done(Result.success(r))
    }

    /** A response no transaction waits for: a retransmitted 2xx to our INVITE is ACKed again; a late one is ended. */
    private fun strayResponse(r: SipResponse) {
        if (r.code !in 200..299 || r.cseq?.second != "INVITE") return
        val c = call
        if (c != null && c.leg.callId == r.callId) {
            flow?.send(c.ack)
            return
        }
        // a 2xx that came after we gave up on the INVITE: ACK it and end that dialog at once
        val own = ownId ?: return
        val from = r.header("From") ?: return
        val to = r.header("To") ?: return
        val leg = Leg(own, r.callId ?: return, SipMessage.param(from, "tag") ?: return, flow?.viaHost ?: return,
            contact(), config.userAgent)
        val target = r.header("Contact")?.let(SipMessage::uri) ?: config.mcpttPsi
        val cseq = r.cseq!!.first
        flow?.send(Requests.ack(target, leg, to, cseq, Ids.branch()).encode())
        sendRequest(Requests.bye(target, leg, to, cseq + 1, Ids.branch())) {}
        log.log(McxLog.Level.INFO, "late call answer ended")
    }

    // ---------------------------------------------------------------- server requests (RFC 5626: only over our flow)

    private fun onRequest(f: Flow, req: SipRequest) {
        val allow = Header("Allow", "INVITE, ACK, BYE, OPTIONS, MESSAGE")
        val res = when (req.method) {
            "ACK" -> {
                onAck(req)
                return
            }
            "OPTIONS" -> responseTo(req, 200, "OK", Ids.tag(), listOf(allow))
            "BYE" -> {
                val c = call
                val inv = invited
                when {
                    c != null && req.callId == c.leg.callId -> {
                        endCall("the server ended the call")
                        responseTo(req, 200, "OK", c.leg.fromTag)
                    }
                    inv != null && req.callId == inv.callId -> { // ended before the ACK came
                        dropInvited()
                        responseTo(req, 200, "OK", inv.leg.fromTag)
                    }
                    video?.leg?.callId == req.callId -> {
                        val tag = video!!.leg.fromTag
                        endVideo("the server ended the video call")
                        responseTo(req, 200, "OK", tag)
                    }
                    videoInvited?.callId == req.callId -> {
                        val tag = videoInvited!!.leg.fromTag
                        dropVideoInvited()
                        responseTo(req, 200, "OK", tag)
                    }
                    else -> responseTo(req, 481, "Call/Transaction Does Not Exist", Ids.tag())
                }
            }
            "INVITE" -> {
                onInvite(f, req)
                return
            }
            "MESSAGE" -> onMessage(req)
            else -> responseTo(req, 501, "Not Implemented", Ids.tag(), listOf(allow))
        }
        f.send(res.encode())
    }

    /**
     * The server invites this client into a call (pre-arranged, broadcast, emergency, private): the INVITE carries the
     * call's <mcpttinfo> and no SDP (a delayed offer). The client answers by itself (automatic commencement) with its
     * offer in the 200 OK; the call starts with the ACK, which carries the server's answer. One call at a time: a
     * more urgent invitation (an emergency) replaces the current call, any other gets 486 Busy Here.
     */
    private fun onInvite(f: Flow, req: SipRequest) {
        val vinfo = McpttInfo.parse(McpttBody.infoOf(req))
        if (vinfo?.video == true && McpttBody.sdpOf(req) == null) {
            onVideoInvite(f, req, vinfo)
            return
        }
        invited?.let {
            if (it.callId == req.callId) { // the INVITE again: our 200 OK was lost
                f.send(it.ok)
                return
            }
        }
        val info = McpttInfo.parse(McpttBody.infoOf(req))
        val own = ownId
        fun reject(code: Int, reason: String) {
            f.send(responseTo(req, code, reason, Ids.tag()).encode())
        }
        if (info == null || info.sessionType == null) return reject(400, "No MCPTT info")
        if (!registered || own == null) return reject(480, "Temporarily Unavailable")
        val urgency = when {
            info.emergency -> Urgency.Emergency
            info.imminentPeril -> Urgency.ImminentPeril
            else -> Urgency.Normal
        }
        val current = call
        val group = info.sessionType != "private"
        val joining = pending.values.any { it.method == "INVITE" } // this client's own INVITE is out: one call at a time
        val take = when {
            invited != null || joining -> false
            current == null -> true
            // a private call is left only for a more urgent call, and a group call only for a more urgent private one
            !group || current.kind == CallKind.Private -> urgency > current.urgency
            else -> shouldSwitch(Activity(current.group, current.urgency), Activity(info.requestUri ?: "", urgency),
                selectedGroup ?: current.group, scanList)
        }
        if (!take) {
            if (group && info.requestUri != null && info.requestUri != current?.group) remember(info.requestUri, urgency, info.callingUser)
            return reject(486, "Busy Here")
        }
        val rtp = try {
            openUdp()
        } catch (e: McxException) {
            return reject(503, "No media ports")
        }
        val floorCh = try {
            openUdp()
        } catch (e: McxException) {
            rtp.close()
            return reject(503, "No media ports")
        }
        if (current != null) { // a more important call takes over: leave the current one first (offered again later)
            log.log(McxLog.Level.WARN, "a more important call replaces the current call")
            hangUp(current, if (urgency > current.urgency) "an emergency call took over" else "another group's call took over")
            if (group) remember(current.group, current.urgency, current.caller)
        }
        val tag = Ids.tag()
        val leg = Leg(own, req.callId ?: Ids.callId(), tag, f.viaHost, contact(), config.userAgent)
        val ip = f.conn.localIp?.takeIf { it.isNotEmpty() && it != "0.0.0.0" } ?: "192.0.2.1"
        val offer = SdpOffer(ip, rtp.localPort, floorCh.localPort, Ids.int32().toLong() and 0x7fffffff,
            mediaKey = SrtpKey.random(), floorKey = SrtpKey.random())
        val base = responseTo(req, 200, "OK", tag, listOf(Header("Contact", "<${contact()}>"), Header("Content-Type", "application/sdp")))
        val ok = SipResponse(200, "OK", base.headers, offer.encode().toByteArray(Charsets.UTF_8)).encode()
        invited = Invited(
            callId = leg.callId,
            leg = leg,
            to = req.header("From") ?: "<${config.mcpttPsi}>",
            target = req.header("Contact")?.let(SipMessage::uri) ?: config.mcpttPsi,
            rtp = rtp, floorCh = floorCh, info = info, offer = offer, ok = ok,
            deadline = now + INVITED_ACK_MS,
        )
        f.send(ok)
        log.log(McxLog.Level.INFO, "invited to a ${info.sessionType} call by ${Ids.mask(info.callingUser)}, answering")
    }

    /** The ACK of the invitation this client answered: it carries the server's SDP answer, and the call begins. */
    private fun onAck(req: SipRequest) {
        if (videoInvited?.callId == req.callId) {
            onVideoAck(req)
            return
        }
        val inv = invited ?: return
        if (req.callId != inv.callId) return
        invited = null
        val own = ownId ?: return
        val answer: SdpAnswer
        val srtp: CallSrtp
        try {
            answer = Sdp.parseAnswer(McpttBody.sdpOf(req) ?: throw SdpException("no SDP in the ACK"))
            srtp = srtpOf(inv.offer, answer)
        } catch (e: SdpException) {
            log.log(McxLog.Level.WARN, "invitation answer not usable: " + e.message)
            runCatching { inv.rtp.close() }
            runCatching { inv.floorCh.close() }
            sendRequest(Requests.bye(inv.target, inv.leg, inv.to, 1, Ids.branch())) {}
            return
        }
        val info = inv.info
        val kind = when {
            info.sessionType == "private" -> CallKind.Private
            info.broadcast -> CallKind.Broadcast
            info.sessionType == "prearranged" -> CallKind.Prearranged
            else -> CallKind.Chat
        }
        val urgency = when {
            info.emergency -> Urgency.Emergency
            info.imminentPeril -> Urgency.ImminentPeril
            else -> Urgency.Normal
        }
        // the call's name: the group; for a private call, the other party
        val group = if (kind == CallKind.Private) info.callingUser ?: "private" else info.requestUri ?: "group"
        val ssrc = Ids.int32().toLong() and 0xffffffffL
        val c = Call(group, inv.leg, 0, inv.to, inv.target, answer, srtp, inv.rtp, inv.floorCh, FloorParticipant(own, ssrc), ssrc,
            ByteArray(0), kind, urgency, info.callingUser, listenOnly = kind == CallKind.Broadcast)
        call = c
        rejoinGroup = null
        startMedia(c)
        updateCall(c)
        log.log(McxLog.Level.INFO, "in the ${kind.name.lowercase()} call (${urgency.name.lowercase()})")
    }

    private fun dropInvited() {
        val inv = invited ?: return
        invited = null
        runCatching { inv.rtp.close() }
        runCatching { inv.floorCh.close() }
    }

    /**
     * This user's own emergency, raised or ended (the server took it): kept with the others, so the screen can offer
     * to end it. Ended: the call in that group is a normal call again, unless someone else's emergency is in force.
     */
    private fun ownAlert(groupUri: String, raise: Boolean) {
        val own = ownId ?: return
        val a = EmergencyAlert(groupUri, own, now, raise)
        alerts = (listOf(a) + alerts.filterNot { it.groupUri == groupUri && it.from == own }).take(MAX_ALERTS)
        _state.update { it.copy(alerts = alerts) }
        if (!raise) calmIfOver(groupUri)
    }

    /** No emergency in force in groupUri any more: the call this client is in there is a normal call again. */
    private fun calmIfOver(groupUri: String) {
        val c = call ?: return
        if (c.group != groupUri || c.urgency == Urgency.Normal) return
        if (alerts.any { it.groupUri == groupUri && it.active }) return
        c.urgency = Urgency.Normal
        updateCall(c)
        log.log(McxLog.Level.INFO, "the emergency ended: the call is a normal call again")
    }

    /** Takes an alert off this phone's list (the user has seen it). The server's copy is not touched. */
    fun dismissAlert(groupUri: String, from: String) {
        inbox.trySend {
            alerts = alerts.filterNot { it.groupUri == groupUri && it.from == from }
            _state.update { it.copy(alerts = alerts) }
        }
    }

    /** An emergency alert (or its cancel) from a group member: kept in the state, answered 200. */
    private fun onMessage(req: SipRequest): SipResponse {
        val parts = McDataBody.parts(req.header("Content-Type"), req.body)
        if (McDataBody.INFO_TYPE in parts) {
            val code = onData(parts)
            val reason = when (code) {
                200 -> "OK"
                415 -> "Unsupported Media Type"
                else -> "Bad Request"
            }
            return responseTo(req, code, reason, Ids.tag())
        }
        val info = McpttInfo.parse(McpttBody.infoOf(req))
        val raised = info?.alert
        if (info == null || raised == null || info.requestUri == null || info.callingUser == null) {
            return responseTo(req, 415, "Unsupported Media Type", Ids.tag())
        }
        val alert = EmergencyAlert(info.requestUri, info.callingUser, now, raised)
        alerts = (listOf(alert) + alerts.filterNot { it.groupUri == alert.groupUri && it.from == alert.from })
            .take(MAX_ALERTS)
        _state.update { it.copy(alerts = alerts) }
        if (!raised) calmIfOver(alert.groupUri)
        log.log(McxLog.Level.WARN, "emergency alert ${if (raised) "raised" else "cancelled"} by ${Ids.mask(info.callingUser)}")
        return responseTo(req, 200, "OK", Ids.tag())
    }

    // ---------------------------------------------------------------- MCVideo (TS 24.281, 24.581)

    /** A video call: its dialog, the server's answer, SRTP, its two sockets (video + its RTCP, transmission control). */
    private class VideoCall(
        val group: String,
        val leg: Leg,
        var cseq: Long,
        val to: String,
        val remoteTarget: String,
        val answer: SdpAnswer,
        val srtp: CallSrtp,
        val rtp: UdpChannel,
        val ctl: UdpChannel,
        val floor: FloorParticipant,
        val ssrc: Long,
        val kind: CallKind,
        val caller: String?,
    ) {
        val floorOut = Channel<ByteArray>(32, BufferOverflow.DROP_OLDEST)
        val sending = MutableStateFlow<Burst?>(null)
        val jobs = ArrayList<Job>(4)
        var natAt = 0L
        val senders = HashMap<Long, H264Packetizer>() // per SSRC, for the whole call: used only by transmit()
    }

    private class VideoInvited(
        val callId: String, val leg: Leg, val to: String, val target: String, val rtp: UdpChannel, val ctl: UdpChannel,
        val info: McpttInfo, val offer: SdpOffer, val ok: ByteArray, val deadline: Long,
    )

    /** Joins the MCVideo call of groupUri (a chat video call): what its transmitter sends is shown. */
    suspend fun joinVideo(groupUri: String) = videoOps.withLock {
        checkUri(groupUri)
        joinVideoCall(groupUri, "chat")
    }

    /** Starts a pre-arranged MCVideo call of groupUri: the server invites the members; this client transmits first. */
    suspend fun startVideoCall(groupUri: String) = videoOps.withLock {
        checkUri(groupUri)
        joinVideoCall(groupUri, "prearranged")
    }

    /**
     * Asks for (true) or gives back (false) the right to transmit video (TS 24.581 transmission control): the video
     * PTT. Level-triggered like [pushToTalk].
     */
    fun transmitVideo(on: Boolean) {
        videoWanted.set(on)
        if (inbox.trySend { syncVideo() }.isSuccess || closed.get()) return
        cs.launch { postFromIo { syncVideo() } }
    }

    /** Leaves the video call (a BYE). */
    suspend fun leaveVideo() = videoOps.withLock {
        val d = CompletableDeferred<Unit>()
        try {
            post {
                val v = video
                if (v == null) {
                    d.complete(Unit)
                    return@post
                }
                endVideo(null)
                v.cseq++
                sendRequest(Requests.bye(v.remoteTarget, v.leg, v.to, v.cseq, Ids.branch())) { d.complete(Unit) }
            }
            withTimeoutOrNull(TRANSACTION_TIMEOUT_MS + 2_000) { d.await() }
        } catch (_: McxException) {
        }
        Unit
    }

    private suspend fun joinVideoCall(groupUri: String, sessionType: String) {
        if (videoOut == null && videoIn == null) throw McxException(0, "this client has no video")
        val rtp = openUdp()
        val ctl = try {
            openUdp()
        } catch (e: McxException) {
            rtp.close()
            throw e
        }
        val d = CompletableDeferred<Unit>()
        try {
            post { inviteVideo(groupUri, sessionType, rtp, ctl, d) }
            await(d, "INVITE")
        } catch (e: McxException) {
            rtp.close()
            ctl.close()
            throw e
        }
    }

    private fun inviteVideo(groupUri: String, sessionType: String, rtp: UdpChannel, ctl: UdpChannel, d: CompletableDeferred<Unit>) {
        val f = flow
        val t = token
        val own = ownId
        if (f == null || t == null || own == null || !registered) {
            d.completeExceptionally(McxException(503, "not registered"))
            return
        }
        if (video != null) {
            d.completeExceptionally(McxException(0, "already in a video call"))
            return
        }
        val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
        val ip = f.conn.localIp?.takeIf { it.isNotEmpty() && it != "0.0.0.0" } ?: "192.0.2.1"
        val offer = SdpOffer(ip, rtp.localPort, ctl.localPort, Ids.int32().toLong() and 0x7fffffff,
            mediaKey = SrtpKey.random(), floorKey = SrtpKey.random(), video = true)
        val branch = Ids.branch()
        val info = McpttBody.info(sessionType, groupUri, own, video = true)
        sendRequest(Requests.inviteWith(config.mcvideoPsi, leg, 1, branch, t, offer.encode(), info)) { res ->
            val r = res.getOrElse { e ->
                d.completeExceptionally(e as? McxException ?: McxException(503, "INVITE failed"))
                return@sendRequest
            }
            val to = r.header("To") ?: "<${config.mcvideoPsi}>"
            if (r.code !in 200..299) {
                flow?.send(Requests.ack(config.mcvideoPsi, leg, to, 1, branch).encode())
                d.completeExceptionally(statusError(r, "INVITE"))
                return@sendRequest
            }
            val target = r.header("Contact")?.let(SipMessage::uri) ?: config.mcvideoPsi
            flow?.send(Requests.ack(target, leg, to, 1, Ids.branch()).encode())
            val answer: SdpAnswer
            val srtp: CallSrtp
            try {
                answer = Sdp.parseAnswer(McpttBody.sdpOf(r) ?: throw SdpException("no SDP in the answer"))
                if (!answer.video) throw SdpException("the answer has no video")
                srtp = srtpOf(offer, answer)
            } catch (e: SdpException) {
                sendRequest(Requests.bye(target, leg, to, 2, Ids.branch())) {}
                d.completeExceptionally(McxException(488, "INVITE: answer not usable: " + e.message))
                return@sendRequest
            }
            val ssrc = Ids.int32().toLong() and 0xffffffffL
            val kind = if (sessionType == "prearranged") CallKind.Prearranged else CallKind.Chat
            val v = VideoCall(groupUri, leg, 1, to, target, answer, srtp, rtp, ctl, FloorParticipant(own, ssrc), ssrc, kind, null)
            if (kind != CallKind.Chat) v.floor.startedWithImplicitRequest(videoWanted.get())
            beginVideo(v)
            d.complete(Unit)
        }
    }

    /** The server invites this client into a video call (delayed offer): answered by itself; one video call at a time. */
    private fun onVideoInvite(f: Flow, req: SipRequest, info: McpttInfo) {
        val own = ownId
        fun reject(code: Int, reason: String) {
            f.send(responseTo(req, code, reason, Ids.tag()).encode())
        }
        if (own == null || !registered) return reject(480, "Not registered")
        if (videoOut == null && videoIn == null) return reject(488, "No video on this client")
        if (video != null || videoInvited != null) return reject(486, "Busy Here")
        val rtp = try { openUdp() } catch (e: McxException) { return reject(503, "No media ports") }
        val ctl = try { openUdp() } catch (e: McxException) { rtp.close(); return reject(503, "No media ports") }
        val tag = Ids.tag()
        val leg = Leg(own, req.callId ?: Ids.callId(), tag, f.viaHost, contact(), config.userAgent)
        val ip = f.conn.localIp?.takeIf { it.isNotEmpty() && it != "0.0.0.0" } ?: "192.0.2.1"
        val offer = SdpOffer(ip, rtp.localPort, ctl.localPort, Ids.int32().toLong() and 0x7fffffff,
            mediaKey = SrtpKey.random(), floorKey = SrtpKey.random(), video = true)
        val base = responseTo(req, 200, "OK", tag, listOf(Header("Contact", "<${contact()}>"), Header("Content-Type", "application/sdp")))
        val ok = SipResponse(200, "OK", base.headers, offer.encode().toByteArray(Charsets.UTF_8)).encode()
        videoInvited = VideoInvited(leg.callId, leg, req.header("From") ?: "<${config.mcvideoPsi}>",
            req.header("Contact")?.let(SipMessage::uri) ?: config.mcvideoPsi, rtp, ctl, info, offer, ok, now + INVITED_ACK_MS)
        f.send(ok)
        log.log(McxLog.Level.INFO, "invited to a video call by ${Ids.mask(info.callingUser)}, answering")
    }

    private fun onVideoAck(req: SipRequest) {
        val inv = videoInvited ?: return
        videoInvited = null
        val own = ownId ?: return
        val answer: SdpAnswer
        val srtp: CallSrtp
        try {
            answer = Sdp.parseAnswer(McpttBody.sdpOf(req) ?: throw SdpException("no SDP in the ACK"))
            if (!answer.video) throw SdpException("the answer has no video")
            srtp = srtpOf(inv.offer, answer)
        } catch (e: SdpException) {
            log.log(McxLog.Level.WARN, "video invitation answer not usable: " + e.message)
            runCatching { inv.rtp.close() }
            runCatching { inv.ctl.close() }
            sendRequest(Requests.bye(inv.target, inv.leg, inv.to, 1, Ids.branch())) {}
            return
        }
        val ssrc = Ids.int32().toLong() and 0xffffffffL
        val kind = if (inv.info.sessionType == "prearranged") CallKind.Prearranged else CallKind.Chat
        val group = inv.info.requestUri ?: "group"
        beginVideo(VideoCall(group, inv.leg, 0, inv.to, inv.target, answer, srtp, inv.rtp, inv.ctl,
            FloorParticipant(own, ssrc), ssrc, kind, inv.info.callingUser))
    }

    private fun dropVideoInvited() {
        val inv = videoInvited ?: return
        videoInvited = null
        runCatching { inv.rtp.close() }
        runCatching { inv.ctl.close() }
    }

    private fun beginVideo(v: VideoCall) {
        video = v
        startVideoMedia(v)
        updateVideo(v)
        log.log(McxLog.Level.INFO, "video call up (video ${v.answer.ip}:${v.answer.rtpPort}, control ${v.answer.floorPort})")
    }

    private fun syncVideo() {
        val v = video ?: return
        applyVideo(v, v.floor.ptt(videoWanted.get(), now))
    }

    private fun applyVideo(v: VideoCall, actions: List<FloorAction>) {
        for (a in actions) {
            when (a) {
                is FloorAction.Send -> v.floorOut.trySend(a.message.copy(video = true).marshal())
                is FloorAction.StartTalking -> v.sending.value = Burst(++burstId, a.ssrc ?: v.ssrc)
                FloorAction.StopTalking -> v.sending.value = null
                is FloorAction.Notice -> _state.update { it.copy(notice = a.text, noticeAt = now) }
            }
        }
        updateVideo(v)
    }

    private fun updateVideo(v: VideoCall) {
        if (video !== v) return
        _state.update { it.copy(video = VideoState(v.group, v.floor.state, v.floor.talker, v.kind, v.caller)) }
    }

    private fun endVideo(reason: String?) {
        val v = video ?: return
        video = null
        v.floor.reset()
        v.sending.value = null
        v.floorOut.close()
        v.jobs.forEach { it.cancel() }
        runCatching { v.rtp.close() }
        runCatching { v.ctl.close() }
        _state.update { it.copy(video = null, lastError = reason ?: it.lastError) }
        log.log(McxLog.Level.INFO, "left the video call" + (reason?.let { " ($it)" } ?: ""))
    }

    /**
     * The video call's coroutines: transmission control out and in (SRTCP), video in (SRTP to the decoder; RTCP on the
     * same socket: the server's keyframe requests, RFC 5761), and the transmitter loop while this client may send.
     */
    private fun startVideoMedia(v: VideoCall) {
        val a = v.answer
        val rtcpPort = a.rtpPort + 1 // the server's RTCP port of the video: keyframe requests both ways
        runCatching { v.ctl.connect(a.ip, a.floorPort) }
        // the video socket is not connected: the server's RTCP comes from its port + 1
        v.jobs += cs.launch(io) {
            try {
                for (b in v.floorOut) {
                    val pkt = b.copyOf(b.size + SrtpContext.RTCP_OVERHEAD)
                    val n = v.srtp.floorTx.protectRtcp(pkt, b.size)
                    if (n > 0) v.ctl.send(pkt, n, a.ip, a.floorPort)
                }
            } catch (_: Exception) {
            }
        }
        v.jobs += cs.launch(io) {
            val buf = ByteArray(1500)
            try {
                while (isActive) {
                    val got = v.ctl.receive(buf)
                    if (got < 0) break
                    val n = v.srtp.floorRx.unprotectRtcp(buf, got)
                    if (n < 0) {
                        srtpRejected.incrementAndGet()
                        continue
                    }
                    val msgs = try {
                        FloorCodec.parseAll(buf, n).filter { it.video }
                    } catch (e: Exception) {
                        continue
                    }
                    if (msgs.isNotEmpty()) inbox.send { if (video === v) applyVideo(v, msgs.flatMap { m -> v.floor.receive(m, now) }) }
                }
            } catch (_: Exception) {
            }
        }
        v.jobs += cs.launch(io) {
            val depack = H264Depacketizer()
            val buf = ByteArray(1600)
            var lastPli = 0L
            var shown = false
            try {
                while (isActive) {
                    val got = v.rtp.receive(buf)
                    if (got < 0) break
                    if (isRtcp(buf, got)) { // the server asks this transmitter for a keyframe
                        val n = v.srtp.mediaRx.unprotectRtcp(buf, got)
                        if (n > 0 && wantsKeyframe(buf, n) && v.sending.value != null) videoIn?.requestKeyframe()
                        continue
                    }
                    val n = v.srtp.mediaRx.unprotectRtp(buf, got)
                    if (n < 0) {
                        srtpRejected.incrementAndGet()
                        continue
                    }
                    val p = RtpParser.parse(buf, n) ?: continue
                    if (p.payloadType != a.payloadType) continue
                    val r = depack.push(p, buf)
                    if (r.needKeyframe && clock() - lastPli >= PLI_EVERY_MS) {
                        lastPli = clock()
                        val pli = rtcpPli(v.ssrc, p.ssrc)
                        val out = pli.copyOf(pli.size + SrtpContext.RTCP_OVERHEAD)
                        val k = v.srtp.mediaTx.protectRtcp(out, pli.size)
                        if (k > 0) {
                            v.rtp.send(out, k, a.ip, rtcpPort)
                            plisSent.incrementAndGet()
                        }
                    }
                    val frame = r.frame ?: continue
                    if (!shown) {
                        shown = true
                        runCatching { videoOut?.start() }
                    }
                    try {
                        videoOut?.write(frame)
                        videoShown.incrementAndGet()
                    } catch (e: Exception) {
                        log.log(McxLog.Level.WARN, "video frame not shown: " + e.javaClass.simpleName)
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (shown) runCatching { videoOut?.stop() }
            }
        }
        v.jobs += cs.launch(io) { v.sending.collectLatest { b -> if (b != null) transmit(v, b) } }
        videoKeepalive(v)
    }

    /** One transmission: the camera's frames, packed and encrypted, until the right to send is gone. */
    private suspend fun transmit(v: VideoCall, b: Burst) {
        val src = videoIn ?: return
        val a = v.answer
        val pk = v.senders.getOrPut(b.ssrc) { H264Packetizer(b.ssrc, Ids.uint16(), a.payloadType) }
        try {
            src.start()
            src.requestKeyframe() // the receivers start from it
        } catch (e: Exception) {
            log.log(McxLog.Level.WARN, "camera unavailable: " + e.javaClass.simpleName)
            postFromIo { if (video === v) { videoWanted.set(false); syncVideo(); _state.update { it.copy(lastError = "camera unavailable") } } }
            return
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (v.sending.value !== b) break
                val frame = src.read(200) ?: continue
                if (v.sending.value !== b) break
                for (pkt in pk.packetize(frame)) {
                    val out = pkt.copyOf(pkt.size + SrtpContext.RTP_OVERHEAD)
                    val n = v.srtp.mediaTx.protectRtp(out, pkt.size)
                    if (n > 0) v.rtp.send(out, n, a.ip, a.rtpPort)
                }
                videoSent.incrementAndGet()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            runCatching { src.stop() }
        }
    }

    /**
     * An empty RTCP RR from the video socket to the server's RTCP port (it latches there: its keyframe requests then
     * reach this socket) and one through transmission control: NAT bindings kept open, both SRTCP.
     */
    private fun videoKeepalive(v: VideoCall) {
        val rr = rtcpEmptyReceiverReport(v.ssrc)
        v.floorOut.trySend(rr)
        val a = v.answer
        cs.launch(io) {
            try {
                val out = rr.copyOf(rr.size + SrtpContext.RTCP_OVERHEAD)
                val n = v.srtp.mediaTx.protectRtcp(out, rr.size)
                if (n > 0) v.rtp.send(out, n, a.ip, a.rtpPort + 1)
            } catch (_: Exception) {
            }
        }
        v.natAt = now + NAT_KEEPALIVE_MS
    }

    // ---------------------------------------------------------------- MCData (TS 24.282)

    /** Sends a short text to a group (its other members) or one user; returns it as the server took it (Sent). */
    suspend fun sendText(to: String, group: Boolean, text: String): DataMessage {
        checkUri(to)
        val data = text.toByteArray(Charsets.UTF_8)
        if (data.isEmpty() || data.size > MAX_SDS_BYTES) throw McxException(413, "a short message holds 1 to $MAX_SDS_BYTES octets")
        val want = if (group) Disposition.WANT_DELIVERY else Disposition.WANT_DELIVERY_AND_READ // a group: no read flood
        return sendData(to, group, text, null, DataPayload.text(text).encode()) { conv, id, at ->
            Signalling(MsgType.SDS_SIGNALLING, at / 1000, conv, id, disposition = want, sender = ownId)
        }
    }

    /** Sends a file already uploaded to the content server (its URL) to a group or one user. */
    suspend fun sendFile(to: String, group: Boolean, file: DataFile, sha256: String? = null): DataMessage {
        checkUri(to)
        require(file.url.startsWith("https://") && file.url.length <= 512) { "a file URL of the content server" }
        val meta = FileMeta(file.name, file.type, file.size, sha256).encode()
        return sendData(to, group, null, file, null) { conv, id, at ->
            Signalling(MsgType.FD_SIGNALLING, at / 1000, conv, id, disposition = Disposition.WANT_DOWNLOAD_COMPLETE,
                fileUrl = file.url, metadata = meta, sender = ownId)
        }
    }

    /** The user opened message id: it is Seen, and its sender hears it was read when they asked to. */
    fun markRead(id: String) {
        inbox.trySend {
            val m = messages.firstOrNull { it.id == id && !it.outgoing && it.status == DataStatus.Received } ?: return@trySend
            setStatus(id, DataStatus.Seen, force = true)
            if (m.file == null && m.disposition and Disposition.WANT_READ != 0) {
                sendNotice(m.from, MsgId(m.conversation), MsgId(m.id), MsgType.SDS_NOTIFICATION, Disposition.READ)
            }
        }
    }

    /** The file of message id is downloaded: its sender hears so when they asked to. */
    fun fileDownloaded(id: String) {
        inbox.trySend {
            val m = messages.firstOrNull { it.id == id && !it.outgoing && it.file != null } ?: return@trySend
            if (m.status == DataStatus.Downloaded) return@trySend
            setStatus(id, DataStatus.Downloaded, force = true)
            if (m.disposition == Disposition.WANT_DOWNLOAD_COMPLETE) {
                sendNotice(m.from, MsgId(m.conversation), MsgId(m.id), MsgType.FD_NOTIFICATION, Disposition.DOWNLOAD_COMPLETED)
            }
        }
    }

    /** Puts back a saved history (the app keeps it across restarts); a send cut by the restart counts as Failed. */
    fun restoreMessages(list: List<DataMessage>) {
        inbox.trySend {
            messages = list.takeLast(MAX_MESSAGES).map { if (it.status == DataStatus.Sending) it.copy(status = DataStatus.Failed) else it }
            for (m in messages) conversations[m.thread] = MsgId(m.conversation)
            _state.update { it.copy(messages = messages) }
        }
    }

    private suspend fun sendData(
        to: String, group: Boolean, text: String?, file: DataFile?, payload: ByteArray?,
        signalling: (conv: MsgId, id: MsgId, atMillis: Long) -> Signalling,
    ): DataMessage {
        val id = MsgId.random()
        val d = CompletableDeferred<DataMessage>()
        post {
            val f = flow
            val t = token
            val own = ownId
            if (f == null || t == null || own == null || !registered) {
                d.completeExceptionally(McxException(503, "not registered"))
                return@post
            }
            val conv = conversations.getOrPut(to) { MsgId.random() }
            val at = now
            val m = DataMessage(id.hex, conv.hex, to, group, own, true, text, file, at, DataStatus.Sending)
            addMessage(m)
            val type = when {
                file != null && group -> McDataInfo.GROUP_FD
                file != null -> McDataInfo.ONE_TO_ONE_FD
                group -> McDataInfo.GROUP_SDS
                else -> McDataInfo.ONE_TO_ONE_SDS
            }
            val parts = ArrayList<Pair<String, ByteArray>>(4)
            parts += McDataBody.INFO_TYPE to McDataInfo(type, if (group) to else null).encode().toByteArray(Charsets.UTF_8)
            if (!group) parts += McDataBody.RESOURCE_LISTS_TYPE to McDataInfo.resourceList(to).toByteArray(Charsets.UTF_8)
            parts += McDataBody.SIGNALLING_TYPE to signalling(conv, id, at).encode()
            payload?.let { parts += McDataBody.PAYLOAD_TYPE to it }
            val (ct, body) = McDataBody.build(parts)
            val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
            sendRequest(Requests.dataMessage(config.mcdataPsi, leg, 1, Ids.branch(), t, ct, body)) { res ->
                val r = res.getOrElse { e ->
                    setStatus(id.hex, DataStatus.Failed, force = true)
                    d.completeExceptionally(e as? McxException ?: McxException(503, "MESSAGE failed"))
                    return@sendRequest
                }
                if (r.code in 200..299) {
                    setStatus(id.hex, DataStatus.Sent)
                    d.complete(m.copy(status = DataStatus.Sent))
                } else {
                    setStatus(id.hex, DataStatus.Failed, force = true)
                    if (r.code == 403 && r.reason.contains("MCData")) {
                        _state.update { it.copy(lastError = "this sign-in is not for messages: sign in again") }
                    }
                    d.completeExceptionally(statusError(r, "message"))
                }
            }
            log.log(McxLog.Level.INFO, "${if (file != null) "file" else "short"} message to ${if (group) "the group" else Ids.mask(to)}")
        }
        return try {
            withTimeout(TRANSACTION_TIMEOUT_MS + 2_000) { d.await() }
        } catch (_: TimeoutCancellationException) {
            postQuietly { setStatus(id.hex, DataStatus.Failed, force = true) }
            throw McxException(408, "message: no answer")
        }
    }

    /** An MCData MESSAGE from the server: a message for this user, or a notification about one of theirs. */
    private fun onData(parts: Map<String, ByteArray>): Int {
        val info = McDataInfo.parse(parts[McDataBody.INFO_TYPE]?.toString(Charsets.UTF_8)) ?: return 400
        val from = info.callingUser ?: return 400
        val sig = parts[McDataBody.SIGNALLING_TYPE] ?: return 400
        return try {
            when (peekType(sig)) {
                MsgType.SDS_SIGNALLING, MsgType.FD_SIGNALLING -> received(info, from, Signalling.parse(sig), parts[McDataBody.PAYLOAD_TYPE])
                MsgType.SDS_NOTIFICATION, MsgType.FD_NOTIFICATION -> notified(Notification.parse(sig))
                else -> 415
            }
        } catch (e: McDataException) {
            log.log(McxLog.Level.WARN, "MCData message not read: " + e.message)
            400
        }
    }

    private fun received(info: McDataInfo, from: String, sig: Signalling, payload: ByteArray?): Int {
        if (sig.appId != null) return 200 // for an application on the phone, not for the user: none here
        val thread = if (info.isGroup) info.callingGroup ?: return 400 else from
        if (messages.any { it.id == sig.message.hex && it.from == from }) return 200 // sent again: our 200 was lost
        var text: String? = null
        var file: DataFile? = null
        if (sig.type == MsgType.SDS_SIGNALLING) {
            val p = DataPayload.parse(payload ?: return 400)
            text = p.text ?: "[${p.payloads.size} data item(s)]"
        } else {
            val url = sig.fileUrl ?: return 400
            if (!url.startsWith("https://")) return 400
            val meta = FileMeta.parse(sig.metadata)
            file = DataFile(url, meta?.name ?: "file", meta?.type, meta?.size)
        }
        conversations[thread] = sig.conversation
        addMessage(DataMessage(sig.message.hex, sig.conversation.hex, thread, info.isGroup, from, false, text, file, now,
            DataStatus.Received, sig.disposition))
        log.log(McxLog.Level.INFO, "${if (file != null) "file" else "short"} message from ${Ids.mask(from)}")
        if (sig.type == MsgType.SDS_SIGNALLING && sig.disposition and Disposition.WANT_DELIVERY != 0) {
            sendNotice(from, sig.conversation, sig.message, MsgType.SDS_NOTIFICATION, Disposition.DELIVERED)
        }
        return 200
    }

    /** A recipient's notification about a message of this user's: its status moves on (never back). */
    private fun notified(n: Notification): Int {
        val m = messages.firstOrNull { it.id == n.message.hex && it.outgoing } ?: return 200
        val next = when (n.type) {
            MsgType.SDS_NOTIFICATION -> when (n.disposition) {
                Disposition.DELIVERED -> DataStatus.Delivered
                Disposition.READ, Disposition.DELIVERED_AND_READ -> DataStatus.Read
                else -> DataStatus.Undelivered
            }
            else -> when (n.disposition) {
                Disposition.DOWNLOAD_COMPLETED -> DataStatus.Downloaded
                Disposition.DOWNLOAD_REJECTED -> DataStatus.Undelivered
                else -> return 200
            }
        }
        setStatus(m.id, next)
        return 200
    }

    /** Sends a notification about message id to its sender (one-to-one); not waited for. */
    private fun sendNotice(to: String, conv: MsgId, id: MsgId, type: Int, disposition: Int) {
        val f = flow ?: return
        val t = token ?: return
        val own = ownId ?: return
        val n = Notification(type, disposition, now / 1000, conv, id, sender = own)
        val rt = if (type == MsgType.FD_NOTIFICATION) McDataInfo.ONE_TO_ONE_FD else McDataInfo.ONE_TO_ONE_SDS
        val (ct, body) = McDataBody.build(listOf(
            McDataBody.INFO_TYPE to McDataInfo(rt, null).encode().toByteArray(Charsets.UTF_8),
            McDataBody.RESOURCE_LISTS_TYPE to McDataInfo.resourceList(to).toByteArray(Charsets.UTF_8),
            McDataBody.SIGNALLING_TYPE to n.encode(),
        ))
        val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
        sendRequest(Requests.dataMessage(config.mcdataPsi, leg, 1, Ids.branch(), t, ct, body)) {}
    }

    private fun addMessage(m: DataMessage) {
        messages = (messages + m).takeLast(MAX_MESSAGES)
        _state.update { it.copy(messages = messages) }
    }

    /** Moves message id to status s: forward only for an outgoing one, unless force (a failure, the user's own act). */
    private fun setStatus(id: String, s: DataStatus, force: Boolean = false) {
        var changed = false
        messages = messages.map { m ->
            if (m.id != id || m.status == s) return@map m
            if (!force && m.outgoing && rank(s) <= rank(m.status)) return@map m
            changed = true
            m.copy(status = s)
        }
        if (changed) _state.update { it.copy(messages = messages) }
    }

    private fun rank(s: DataStatus) = when (s) {
        DataStatus.Sending -> 0
        DataStatus.Failed -> 1
        DataStatus.Sent -> 2
        DataStatus.Undelivered -> 3
        DataStatus.Delivered -> 4
        DataStatus.Downloaded -> 5
        DataStatus.Read -> 6
        DataStatus.Received, DataStatus.Seen -> 0
    }

    /** Leaves call c at once (a BYE, not waited for). */
    private fun hangUp(c: Call, reason: String?) {
        endCall(reason)
        c.cseq++
        sendRequest(Requests.bye(c.remoteTarget, c.leg, c.to, c.cseq, Ids.branch())) {}
    }

    // ---------------------------------------------------------------- registration

    private fun contact(): String = "sip:$contactUser@${flow?.viaHost ?: "unknown.invalid"};transport=tls;ob"

    private fun regLeg(): Leg = Leg(ownId!!, regCallId, regTag, flow!!.viaHost, contact(), config.userAgent)

    private fun sendRegister(expires: Int, done: (McxException?) -> Unit) {
        val t = token
        if (flow == null || t == null || ownId == null) {
            done(McxException(503, "not connected"))
            return
        }
        val req = Requests.register("sip:${config.domain}", regLeg(), ++regCseq, Ids.branch(), instance, expires, t)
        sendRequest(req) { res ->
            val r = res.getOrElse { e ->
                val ex = e as? McxException ?: McxException(503, "REGISTER failed")
                if (expires != 0) registerFailed(ex) else {
                    registered = false
                    reRegisterAt = null
                }
                done(ex)
                return@sendRequest
            }
            if (r.code in 200..299) {
                if (expires == 0) {
                    registered = false
                    reRegisterAt = null
                    bindingEndsAt = null
                    log.log(McxLog.Level.INFO, "unregistered " + Ids.mask(ownId))
                } else {
                    val granted = grantedExpires(r, expires)
                    flowTimerS = r.header("Flow-Timer")?.trim()?.toIntOrNull()?.takeIf { it in 10..3600 } ?: DEFAULT_FLOW_TIMER_S
                    val was = registered
                    registered = true
                    // the backoff is not reset here: a server that accepts and then drops the flow at once would
                    // otherwise be hit every second; flowLost resets it after a flow that lived STABLE_FLOW_MS
                    bindingEndsAt = now + granted * 1000L
                    // a binding cut short by the token's exp gains nothing from a refresh with the same token: the
                    // host signs in again and calls updateToken (which refreshes at once); else refresh at 80%
                    val tokenLeftS = tokenExp?.let { (it - now) / 1000 }
                    reRegisterAt = if (tokenLeftS != null && granted >= tokenLeftS - 5) null
                    else now + maxOf(5_000L, (granted * 1000L * REREGISTER_AT).toLong())
                    if (pongBy == null) schedulePing()
                    _state.update {
                        it.copy(registration = Registration.Registered, lastError = null, failureCode = null, retryAt = null)
                    }
                    log.log(McxLog.Level.INFO, "registered ${Ids.mask(ownId)} for $granted s, flow timer $flowTimerS s")
                    publishAffiliation() // every registration refreshes it: the server's copy never lapses while online
                    if (!was) rejoinIfWanted()
                }
                done(null)
            } else {
                val ex = statusError(r, "REGISTER")
                log.log(McxLog.Level.WARN, "REGISTER refused: ${r.code}")
                if (expires != 0) registerFailed(ex) else { // 401/403 and the like stop the retries there
                    registered = false
                    reRegisterAt = null
                }
                done(ex)
            }
        }
    }

    /** The expiry the registrar granted: our Contact's expires parameter, else the Expires header (RFC 3261 §10.2.4). */
    private fun grantedExpires(r: SipResponse, asked: Int): Int {
        for (c in r.headerValues("Contact")) {
            val ours = c.contains(contactUser) || c.contains(instance)
            if (ours) SipMessage.param(c, "expires")?.toIntOrNull()?.let { return it }
        }
        return r.header("Expires")?.trim()?.toIntOrNull() ?: asked
    }

    private fun statusError(r: SipResponse, what: String): McxException {
        val text = when (r.code) {
            401 -> "access token rejected, sign in again"
            403 -> "not allowed"
            404 -> "not found"
            408 -> "no answer"
            480 -> "temporarily unavailable"
            486 -> "busy"
            488 -> "media not acceptable"
            503 -> "service unavailable"
            else -> Ids.clean(r.reason, 60)
        }
        return McxException(r.code, "$what: $text")
    }

    // ---------------------------------------------------------------- the group call

    private fun invite(intent: Intent, rtp: UdpChannel, floorCh: UdpChannel, d: CompletableDeferred<Unit>) {
        val groupUri = intent.target
        val f = flow
        val t = token
        val own = ownId
        if (f == null || t == null || own == null || !registered) {
            d.completeExceptionally(McxException(503, "not registered"))
            return
        }
        if (call != null) {
            d.completeExceptionally(McxException(0, "already in a call"))
            return
        }
        val leg = Leg(own, Ids.callId(), Ids.tag(), f.viaHost, contact(), config.userAgent)
        val ip = f.conn.localIp?.takeIf { it.isNotEmpty() && it != "0.0.0.0" } ?: "192.0.2.1" // RFC 5737: the server uses the flow's address
        val offer = SdpOffer(ip, rtp.localPort, floorCh.localPort, Ids.int32().toLong() and 0x7fffffff,
            mediaKey = SrtpKey.random(), floorKey = SrtpKey.random())
        val cseq = 1L
        val branch = Ids.branch()
        val info = McpttBody.info(intent.sessionType, groupUri, own, emergency = intent.urgency == Urgency.Emergency,
            imminentPeril = intent.urgency == Urgency.ImminentPeril, broadcast = intent.kind == CallKind.Broadcast)
        val req = Requests.inviteWith(config.mcpttPsi, leg, cseq, branch, t, offer.encode(), info, intent.runningOnly)
        sendRequest(req) { res ->
            val r = res.getOrElse { e ->
                d.completeExceptionally(e as? McxException ?: McxException(503, "INVITE failed"))
                return@sendRequest
            }
            val to = r.header("To") ?: "<${config.mcpttPsi}>"
            if (r.code !in 200..299) {
                flow?.send(Requests.ack(config.mcpttPsi, leg, to, cseq, branch).encode()) // ACK of a non-2xx (§17.1.1.3)
                if (r.code == 401) _state.update { it.copy(lastError = "access token rejected, sign in again") }
                log.log(McxLog.Level.INFO, "group call refused: ${r.code}")
                d.completeExceptionally(statusError(r, "INVITE"))
                return@sendRequest
            }
            val target = r.header("Contact")?.let(SipMessage::uri) ?: config.mcpttPsi
            val ack = Requests.ack(target, leg, to, cseq, Ids.branch()).encode()
            flow?.send(ack)
            val answer: SdpAnswer
            val srtp: CallSrtp
            try {
                answer = Sdp.parseAnswer(McpttBody.sdpOf(r) ?: throw SdpException("no SDP in the answer"))
                srtp = srtpOf(offer, answer)
            } catch (e: SdpException) {
                sendRequest(Requests.bye(target, leg, to, cseq + 1, Ids.branch())) {}
                d.completeExceptionally(McxException(488, "INVITE: answer not usable: " + e.message))
                return@sendRequest
            }
            val ssrc = Ids.int32().toLong() and 0xffffffffL
            val c = Call(groupUri, leg, cseq, to, target, answer, srtp, rtp, floorCh, FloorParticipant(own, ssrc), ssrc, ack,
                intent.kind, intent.urgency)
            call = c
            rejoinGroup = null // in the call again (a rejoin) or in the one the user chose
            dropElsewhere(groupUri)
            // the INVITE asked for the floor (a call this client starts); a join of a running call asks for nothing
            if (intent.kind != CallKind.Chat && !intent.runningOnly) c.floor.startedWithImplicitRequest(pttWanted.get())
            startMedia(c)
            updateCall(c)
            log.log(McxLog.Level.INFO, "${intent.kind.name.lowercase()} call up (media ${answer.ip}:${answer.rtpPort}, floor ${answer.floorPort})")
            d.complete(Unit)
        }
    }

    private fun bye(d: CompletableDeferred<Unit>, reason: String? = null) {
        rejoinGroup = null // the user left: no rejoin after a reconnect
        val c = call
        if (c == null) {
            d.complete(Unit)
            return
        }
        endCall(null)
        c.cseq++
        sendRequest(Requests.bye(c.remoteTarget, c.leg, c.to, c.cseq, Ids.branch(), reason)) { res ->
            res.onSuccess { r -> if (r.code !in 200..299) log.log(McxLog.Level.INFO, "BYE answered ${r.code}") }
            d.complete(Unit)
        }
    }

    private fun endCall(reason: String?) {
        val c = call ?: return
        call = null
        c.floor.reset()
        c.talk.value = null
        c.floorOut.close()
        c.jobs.forEach { it.cancel() }
        runCatching { c.rtp.close() }
        runCatching { c.floorCh.close() }
        _state.update { if (reason != null) it.copy(call = null, notice = reason, noticeAt = now) else it.copy(call = null) }
        log.log(McxLog.Level.INFO, "left group call" + (reason?.let { " ($it)" } ?: ""))
    }

    private fun updateCall(c: Call) {
        if (call !== c) return
        _state.update {
            it.copy(call = CallState(c.group, c.floor.state, c.floor.talker, c.floor.queuePosition, c.kind, c.urgency,
                c.caller, c.listenOnly))
        }
    }

    private fun apply(c: Call, actions: List<FloorAction>) {
        for (a in actions) {
            when (a) {
                is FloorAction.Send -> c.floorOut.trySend(a.message.marshal())
                is FloorAction.StartTalking -> c.talk.value = Burst(++burstId, a.ssrc ?: c.ssrc)
                FloorAction.StopTalking -> c.talk.value = null
                is FloorAction.Notice -> _state.update { it.copy(notice = a.text, noticeAt = now) }
            }
        }
        updateCall(c)
    }

    private fun onFloor(c: Call, msgs: List<FloorMessage>) {
        if (call !== c) return
        for (m in msgs) {
            m.indicator?.let { ind -> // TS 24.380 Floor Indicator: the server says the call became urgent
                val u = when {
                    ind and IND_EMERGENCY != 0 -> Urgency.Emergency
                    ind and IND_IMMINENT_PERIL != 0 -> Urgency.ImminentPeril
                    ind and IND_NORMAL != 0 -> Urgency.Normal // the emergency was ended on the server
                    else -> null
                }
                if (u != null) c.urgency = u
            }
            apply(c, c.floor.receive(m, now))
        }
    }

    private fun startMedia(c: Call) {
        val a = c.answer
        runCatching { c.floorCh.connect(a.ip, a.floorPort) }
        runCatching { c.rtp.connect(a.ip, a.rtpPort) }
        c.jobs += cs.launch(io) { // floor messages out
            try {
                for (b in c.floorOut) {
                    val pkt = b.copyOf(b.size + SrtpContext.RTCP_OVERHEAD)
                    val n = c.srtp.floorTx.protectRtcp(pkt, b.size)
                    if (n > 0) c.floorCh.send(pkt, n, a.ip, a.floorPort)
                }
            } catch (_: Exception) {
            }
        }
        c.jobs += cs.launch(io) { // floor messages in
            val buf = ByteArray(1500)
            try {
                while (isActive) {
                    val got = c.floorCh.receive(buf)
                    if (got < 0) break
                    val n = c.srtp.floorRx.unprotectRtcp(buf, got)
                    if (n < 0) { // not from the server (another key, changed on the way, a replay): dropped
                        srtpRejected.incrementAndGet()
                        continue
                    }
                    val msgs = try {
                        FloorCodec.parseAll(buf, n)
                    } catch (e: Exception) {
                        continue // not a floor message we can read: dropped, as the server does
                    }
                    if (msgs.isNotEmpty()) inbox.send { onFloor(c, msgs) }
                }
            } catch (_: Exception) {
            }
        }
        val incoming = Channel<Pair<org.tossi.mcx.core.media.RtpPacket, ByteArray>>(64, BufferOverflow.DROP_OLDEST)
        c.jobs += cs.launch(io) { // voice in
            val buf = ByteArray(1500)
            try {
                while (isActive) {
                    val got = c.rtp.receive(buf)
                    if (got < 0) break
                    val n = c.srtp.mediaRx.unprotectRtp(buf, got)
                    if (n < 0) {
                        srtpRejected.incrementAndGet()
                        continue
                    }
                    val p = RtpParser.parse(buf, n) ?: continue
                    if (p.payloadType != a.payloadType || p.payloadLength <= 0 || p.payloadLength > 2 * Pcmu.FRAME_SAMPLES) continue
                    rtpReceived.incrementAndGet()
                    incoming.trySend(p to buf.copyOfRange(p.payloadOffset, p.payloadOffset + p.payloadLength))
                }
            } catch (_: Exception) {
            } finally {
                incoming.close()
            }
        }
        c.jobs += cs.launch(io) { playout(incoming) }
        c.jobs += cs.launch(io) {
            c.talk.collectLatest { b -> if (b != null) talk(c, b) }
        }
        natKeepalive(c)
    }

    /** One 20 ms tick at a time: the jitter buffer's frame, silence for a lost one, nothing between bursts. */
    private suspend fun playout(incoming: Channel<Pair<org.tossi.mcx.core.media.RtpPacket, ByteArray>>) {
        val jb = JitterBuffer()
        val pcm = ShortArray(Pcmu.FRAME_SAMPLES)
        val silence = ShortArray(Pcmu.FRAME_SAMPLES)
        try {
            audioOut.start()
        } catch (e: Exception) { // no speaker (taken, or the device refused the track): the call goes on without sound
            log.log(McxLog.Level.WARN, "speaker unavailable: " + e.javaClass.simpleName)
            postFromIo { _state.update { it.copy(lastError = "speaker unavailable") } }
            return // incoming drops its oldest packets: the receiver never blocks on a playout that is not there
        }
        try {
            var next = clock()
            while (true) {
                while (true) {
                    val r = incoming.tryReceive()
                    if (r.isClosed) return
                    val (p, payload) = r.getOrNull() ?: break
                    if (state.value.call?.floor != FloorState.HasPermission) jb.push(p.seq, p.ssrc, payload)
                }
                when (val o = jb.pop()) {
                    is Playout.Frame -> {
                        val n = minOf(o.payload.size, pcm.size)
                        G711.decode(o.payload, 0, n, pcm)
                        audioOut.write(pcm, n)
                        framesPlayed.incrementAndGet()
                    }
                    Playout.Conceal -> {
                        audioOut.write(silence, silence.size)
                        framesConcealed.incrementAndGet()
                    }
                    Playout.Idle -> {}
                }
                next += Pcmu.FRAME_MS
                val wait = next - clock()
                if (wait > 0) delay(wait) else if (wait < -200) next = clock() // fell behind: start the clock again
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log(McxLog.Level.WARN, "playout stopped: " + e.javaClass.simpleName)
        } finally {
            audioOut.stop()
        }
    }

    /** A talk burst: capture, encode, send, every 20 ms, until the floor is gone (the flow's value changes). */
    private suspend fun talk(c: Call, b: Burst) {
        val a = c.answer
        val pk = c.senders.getOrPut(b.ssrc) { RtpPacketizer(b.ssrc, Ids.uint16(), Ids.int32().toLong() and 0xffffffffL) }
        pk.startBurst()
        val frame = ShortArray(Pcmu.FRAME_SAMPLES)
        val payload = ByteArray(Pcmu.FRAME_SAMPLES)
        val pkt = ByteArray(RTP_HEADER + Pcmu.FRAME_SAMPLES + SrtpContext.RTP_OVERHEAD)
        try {
            audioIn.start()
        } catch (e: Exception) { // permission revoked, or the microphone is held by another app
            log.log(McxLog.Level.WARN, "microphone unavailable: " + e.javaClass.simpleName)
            postFromIo { micFailed(c, b) }
            return
        }
        try {
            var next = clock()
            while (true) {
                val n = audioIn.read(frame)
                if (n < 0) break
                // the floor may have gone while this frame was captured (up to 20 ms): voice only with the floor
                currentCoroutineContext().ensureActive()
                if (c.talk.value !== b) break
                if (n > 0) {
                    val k = minOf(n, Pcmu.FRAME_SAMPLES)
                    G711.encode(frame, k, payload, 0)
                    val len = c.srtp.mediaTx.protectRtp(pkt, pk.packetize(payload, k, k, pkt))
                    if (len > 0) {
                        c.rtp.send(pkt, len, a.ip, a.rtpPort)
                        rtpSent.incrementAndGet()
                    }
                }
                next += Pcmu.FRAME_MS
                val wait = next - clock()
                if (wait > 0) delay(wait) else if (wait < -200) next = clock()
                currentCoroutineContext().ensureActive() // a blocking read paces the loop: check for the end of the burst
            }
        } catch (e: CancellationException) {
            throw e // the floor is gone: the burst ends
        } catch (_: Exception) {
            // the socket closed under us: the call is ending
        } finally {
            audioIn.stop()
        }
    }

    /** The microphone did not start for burst b: give the floor back at once rather than hold it in silence. */
    private fun micFailed(c: Call, b: Burst) {
        if (call !== c || c.talk.value !== b) return
        apply(c, c.floor.ptt(false, now)) // StopTalking + Floor Release; the user presses again to retry
        _state.update { it.copy(lastError = "microphone unavailable") }
    }

    /**
     * Empty RTCP RRs from the RTP and floor ports: they open (and keep open) the NAT bindings the server latches to.
     * The floor port's goes through floorOut, so it is SRTCP like every floor packet; the RTP port's is SRTCP under
     * the voice key: the server moves a member's media only to where an authentic packet came from (a forged one from
     * behind the same NAT cannot take the voice away), so a listener behind NAT needs an authentic keepalive.
     */
    private fun natKeepalive(c: Call) {
        val rr = rtcpEmptyReceiverReport(c.ssrc)
        c.floorOut.trySend(rr)
        val a = c.answer
        cs.launch(io) { // short-lived: not kept in c.jobs, so a long call does not pile them up
            try {
                val out = rr.copyOf(rr.size + SrtpContext.RTCP_OVERHEAD)
                val n = c.srtp.mediaTx.protectRtcp(out, rr.size)
                if (n > 0) c.rtp.send(out, n, a.ip, a.rtpPort)
            } catch (_: Exception) {
            }
        }
        c.natAt = now + NAT_KEEPALIVE_MS
    }

    // ---------------------------------------------------------------- timers

    private fun runTimers() {
        val t = now
        if (pending.isNotEmpty()) {
            val due = pending.filterValues { it.deadline <= t }
            for ((k, p) in due) {
                pending.remove(k)
                p.done(Result.failure(McxException(408, "${p.method}: no answer")))
            }
        }
        reRegisterAt?.let {
            if (it <= t) {
                reRegisterAt = null
                if (registered) sendRegister(REGISTER_EXPIRES) { e -> if (e != null) log.log(McxLog.Level.WARN, "re-register failed: " + e.message) }
            }
        }
        pingAt?.let {
            if (it <= t) {
                pingAt = null
                val f = flow
                if (f != null && registered) {
                    f.send(byteArrayOf(13, 10, 13, 10)) // RFC 5626 §4.4.1 ping: CRLF CRLF
                    pongBy = t + PONG_TIMEOUT_MS
                }
            }
        }
        pongBy?.let { by -> if (by <= t) flow?.let { flowLost(it, "no keepalive answer") } ?: run { pongBy = null } }
        reconnectAt?.let {
            if (it <= t) {
                setRetry(null)
                retryNow()
            }
        }
        bindingEndsAt?.let {
            if (it <= t) bindingLapsed()
        }
        call?.let { c ->
            c.floor.nextDeadline()?.let { if (it <= t) apply(c, c.floor.expire(t)) }
            if (c.natAt <= t) natKeepalive(c)
        }
        invited?.let { if (it.deadline <= t) { log.log(McxLog.Level.WARN, "invitation: no ACK"); dropInvited() } }
        video?.let { v ->
            v.floor.nextDeadline()?.let { if (it <= t) applyVideo(v, v.floor.expire(t)) }
            if (v.natAt <= t) videoKeepalive(v)
        }
        videoInvited?.let { if (it.deadline <= t) dropVideoInvited() }
    }

    private fun nextDeadline(): Long? {
        var at: Long? = null
        fun take(x: Long?) {
            if (x != null && (at == null || x < at!!)) at = x
        }
        pending.values.forEach { take(it.deadline) }
        take(reRegisterAt)
        take(pingAt)
        take(pongBy)
        take(reconnectAt)
        take(bindingEndsAt)
        call?.let {
            take(it.floor.nextDeadline())
            take(it.natAt)
        }
        video?.let {
            take(it.floor.nextDeadline())
            take(it.natAt)
        }
        videoInvited?.let { take(it.deadline) }
        take(invited?.deadline)
        return at
    }

    private fun arm() {
        val at = nextDeadline() ?: run {
            timerJob?.cancel()
            armedAt = null
            return
        }
        if (at == armedAt) return
        timerJob?.cancel()
        armedAt = at
        timerJob = cs.launch {
            delay(maxOf(0, at - clock()))
            postQuietly { armedAt = null }
        }
    }

    /** The binding ran out (no new token in time): the server has ended it and its calls; so do we. */
    private fun bindingLapsed() {
        bindingEndsAt = null
        if (!registered) return
        log.log(McxLog.Level.INFO, "registration of ${Ids.mask(ownId)} expired")
        registered = false
        wantRegistered = false // the token is spent: only a new sign-in (register with a new token) helps
        reRegisterAt = null
        setRetry(null)
        call?.let { if (it.kind == CallKind.Chat) rejoinGroup = it.group } // a register() with a new token rejoins it
        endCall("call ended: sign-in expired")
        flow?.let { closeFlow(it) }
        pingAt = null
        pongBy = null
        _state.update {
            it.copy(registration = Registration.Failed, lastError = "sign-in expired, sign in again", failureCode = 401)
        }
    }

    private fun shutdownNow() {
        wantRegistered = false
        rejoinGroup = null
        reconnectAt = null
        endCall(null)
        flow?.let { closeFlow(it) }
        registered = false
        timerJob?.cancel()
        _state.update { it.copy(registration = Registration.Unregistered, call = null, retryAt = null) }
    }
}
