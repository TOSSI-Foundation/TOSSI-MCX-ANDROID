// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.floor

import org.tossi.mcx.core.FloorState

/** What the participant asks its owner to do. */
sealed interface FloorAction {
    data class Send(val message: FloorMessage) : FloorAction

    /** The floor is ours: send voice, with the SSRC the server gave for this turn (null: our own). */
    data class StartTalking(val ssrc: Long?) : FloorAction

    data object StopTalking : FloorAction

    /** Something the user should know (denied, revoked, no answer). Plain ASCII, no identities. */
    data class Notice(val text: String) : FloorAction
}

/**
 * The floor participant of TS 24.380 §6.2.4 for one call: its state, who talks, its place in the queue, and timers
 * T101 (Floor Request retransmission) and T100 (Floor Release retransmission). Pure: time comes in, actions go out;
 * one owner (the client's actor) calls it, so it needs no locks.
 */
class FloorParticipant(private val ownId: String, private val ssrc: Long) {
    companion object {
        const val T101_MS = 500L // Floor Request retransmission
        const val C101 = 3 // Floor Requests sent at most
        const val T100_MS = 500L // Floor Release retransmission
        const val C100 = 3 // Floor Releases sent at most
    }

    var state = FloorState.NoPermission
        private set
    var talker: String? = null
        private set
    var queuePosition: Int? = null
        private set

    private var pressed = false

    /** Whether the PTT button was last seen down (the client applies only a change of this level). */
    val isPressed: Boolean get() = pressed
    private var timerAt: Long? = null // T101 in PendingRequest, T100 in PendingRelease
    private var sent = 0 // C101 or C100

    /** When [expire] must be called next; null when no timer runs. */
    fun nextDeadline(): Long? = timerAt

    fun ptt(down: Boolean, now: Long): List<FloorAction> {
        pressed = down
        return if (down) {
            when (state) {
                FloorState.NoPermission, FloorState.PendingRelease -> request(now)
                else -> emptyList()
            }
        } else {
            when (state) {
                FloorState.HasPermission -> listOf(FloorAction.StopTalking) + release(now)
                FloorState.PendingRequest, FloorState.Queued -> release(now)
                else -> emptyList()
            }
        }
    }

    /**
     * The call began with this client's INVITE asking for the floor (an implicit floor request: a pre-arranged,
     * broadcast or private call it started). The server holds that request until someone listens, so no Floor Request
     * is sent, nor repeated: the INVITE was the request. Pressed: wait for the grant. Not pressed: nothing, and a grant
     * that comes is given back (no microphone on air the user did not ask for).
     */
    fun startedWithImplicitRequest(down: Boolean) {
        pressed = down
        if (down && state == FloorState.NoPermission) {
            state = FloorState.PendingRequest
            timerAt = null
            sent = 0
        }
    }

    fun receive(m: FloorMessage, now: Long): List<FloorAction> {
        val out = ArrayList<FloorAction>(2)
        if (m.ackRequested && m.subtype != Subtype.FloorAck) {
            out += FloorAction.Send(
                FloorMessage(Subtype.FloorAck, ssrc = ssrc, source = FloorCodec.SOURCE_PARTICIPANT, ackedType = m.subtype),
            )
        }
        when (m.subtype) {
            Subtype.FloorGranted -> out += granted(m, now)
            Subtype.FloorDeny -> if (state == FloorState.PendingRequest || state == FloorState.Queued) {
                enter(FloorState.NoPermission)
                out += FloorAction.Notice("floor denied: " + denyText(m.rejectCause))
            }
            Subtype.FloorTaken -> {
                talker = m.grantedParty.ifEmpty { talker }
                when (state) {
                    FloorState.PendingRelease -> enter(FloorState.NoPermission)
                    FloorState.HasPermission -> if (m.grantedParty.isNotEmpty() && m.grantedParty != ownId) {
                        enter(FloorState.NoPermission) // another has the floor now: ours is gone
                        out += FloorAction.StopTalking
                    }
                    else -> {}
                }
            }
            Subtype.FloorIdle -> {
                talker = null
                when (state) {
                    FloorState.PendingRelease -> enter(FloorState.NoPermission)
                    FloorState.HasPermission -> {
                        enter(FloorState.NoPermission)
                        out += FloorAction.StopTalking
                    }
                    else -> {} // a Floor Idle that crossed our Floor Request: T101 still runs
                }
            }
            Subtype.FloorRevoke -> if (state == FloorState.HasPermission) {
                out += FloorAction.StopTalking
                out += FloorAction.Notice("floor revoked: " + revokeText(m.rejectCause))
                out += release(now)
            }
            Subtype.FloorQueuePositionInfo -> {
                val pos = m.queue?.position
                when {
                    pos == null -> {}
                    pos == FloorCodec.NOT_QUEUED && state == FloorState.Queued -> enter(FloorState.NoPermission)
                    pos != FloorCodec.NOT_QUEUED && (state == FloorState.PendingRequest || state == FloorState.Queued) -> {
                        enter(FloorState.Queued)
                        queuePosition = pos
                    }
                }
            }
            else -> {} // Floor Ack, and messages only a server receives
        }
        return out
    }

    /** Fires T101 or T100 when due. */
    fun expire(now: Long): List<FloorAction> {
        val at = timerAt ?: return emptyList()
        if (now < at) return emptyList()
        return when (state) {
            FloorState.PendingRequest -> if (sent < C101) {
                sent++
                timerAt = now + T101_MS
                listOf(FloorAction.Send(FloorMessage(Subtype.FloorRequest, ssrc = ssrc)))
            } else {
                enter(FloorState.NoPermission)
                listOf(FloorAction.Notice("no answer to the floor request"))
            }
            FloorState.PendingRelease -> if (sent < C100) {
                sent++
                timerAt = now + T100_MS
                listOf(FloorAction.Send(FloorMessage(Subtype.FloorRelease, ssrc = ssrc)))
            } else {
                enter(FloorState.NoPermission) // the server ends a silent turn on its own (end of media)
                emptyList()
            }
            else -> {
                timerAt = null
                emptyList()
            }
        }
    }

    /** The call ended: back to the start, voice stopped. */
    fun reset(): List<FloorAction> {
        val talking = state == FloorState.HasPermission
        enter(FloorState.NoPermission)
        talker = null
        pressed = false
        return if (talking) listOf(FloorAction.StopTalking) else emptyList()
    }

    private fun granted(m: FloorMessage, now: Long): List<FloorAction> = when (state) {
        FloorState.PendingRequest, FloorState.Queued, FloorState.NoPermission -> if (pressed) {
            enter(FloorState.HasPermission)
            talker = ownId
            listOf(FloorAction.StartTalking(m.grantedSsrc))
        } else {
            release(now) // granted after the user let go: give it back
        }
        FloorState.PendingRelease -> release(now) // our release crossed the grant: say it again
        FloorState.HasPermission -> emptyList() // the grant repeated (T132 at the server)
    }

    private fun request(now: Long): List<FloorAction> {
        enter(FloorState.PendingRequest)
        sent = 1
        timerAt = now + T101_MS
        return listOf(FloorAction.Send(FloorMessage(Subtype.FloorRequest, ssrc = ssrc)))
    }

    private fun release(now: Long): List<FloorAction> {
        enter(FloorState.PendingRelease)
        sent = 1
        timerAt = now + T100_MS
        return listOf(FloorAction.Send(FloorMessage(Subtype.FloorRelease, ssrc = ssrc)))
    }

    private fun enter(s: FloorState) {
        state = s
        timerAt = null
        if (s != FloorState.Queued) queuePosition = null
        if (s == FloorState.NoPermission && talker == ownId) talker = null
    }

    private fun denyText(cause: Int?) = when (cause) {
        1 -> "another member is talking"
        2 -> "server error"
        3 -> "you are the only member in the call"
        5 -> "you may only listen"
        6 -> "no resources"
        7 -> "the queue is full"
        null -> "no reason given"
        else -> "cause $cause"
    }

    private fun revokeText(cause: Int?) = when (cause) {
        1 -> "you are the only member in the call"
        2 -> "talked too long"
        4 -> "a higher priority member took the floor"
        null -> "no reason given"
        else -> "cause $cause"
    }
}
