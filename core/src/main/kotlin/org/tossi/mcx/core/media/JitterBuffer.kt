// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

/** What the playout gets for one 20 ms tick. */
sealed interface Playout {
    /** A frame's payload. */
    class Frame(val payload: ByteArray) : Playout

    /** A frame is missing in a burst: play silence in its place. */
    data object Conceal : Playout

    /** No burst is playing: play nothing. */
    data object Idle : Playout
}

/**
 * A fixed-delay jitter buffer: playout starts [depth] frames (60 ms) after a burst's first packet, then takes one frame
 * per tick in sequence order; a packet older than the playout point is dropped, a missing frame is concealed, and
 * [idleAfter] missing frames in a row end the burst. A new SSRC (a new talker, a new turn) starts afresh. Owned by the
 * playout coroutine alone.
 */
class JitterBuffer(private val depth: Int = 3, private val capacity: Int = 32, private val idleAfter: Int = 10) {
    private val slots = arrayOfNulls<ByteArray>(capacity)
    private val slotSeq = IntArray(capacity) { -1 }
    private var ssrc = -1L
    private var next = -1 // the sequence number to play next; -1 before the first packet
    private var prefill = 0 // ticks waited before playing; >= depth: playing
    private var running = false
    private var missing = 0

    var dropped = 0L
        private set

    /** Takes one packet's payload. Returns false when it is dropped (late, duplicate). */
    fun push(seq: Int, packetSsrc: Long, payload: ByteArray): Boolean {
        if (packetSsrc != ssrc) {
            reset()
            ssrc = packetSsrc
        }
        if (next < 0 || (!running && delta(seq, next) >= 0)) start(seq)
        val d = delta(seq, next)
        if (d < 0) {
            dropped++
            return false // late: its time has passed
        }
        if (d >= capacity) start(seq) // far ahead (a gap longer than the buffer): resynchronise
        val i = seq % capacity
        if (slotSeq[i] == seq) {
            dropped++
            return false
        }
        slots[i] = payload
        slotSeq[i] = seq
        return true
    }

    /** One playout tick (every 20 ms). */
    fun pop(): Playout {
        if (!running) return Playout.Idle
        if (prefill < depth) {
            prefill++
            return Playout.Idle
        }
        val i = next % capacity
        val out: Playout
        if (slotSeq[i] == next) {
            out = Playout.Frame(slots[i]!!)
            slots[i] = null
            slotSeq[i] = -1
            missing = 0
        } else {
            missing++
            out = if (missing >= idleAfter) {
                running = false // the burst ended; next stays, so its stragglers are still late
                Playout.Idle
            } else {
                Playout.Conceal
            }
        }
        next = (next + 1) and 0xffff
        return out
    }

    private fun start(seq: Int) {
        java.util.Arrays.fill(slots, null)
        java.util.Arrays.fill(slotSeq, -1)
        next = seq
        prefill = 0
        missing = 0
        running = true
    }

    private fun reset() {
        java.util.Arrays.fill(slots, null)
        java.util.Arrays.fill(slotSeq, -1)
        next = -1
        running = false
    }

    /** seq - ref as a signed 16-bit distance (RFC 3550 sequence numbers wrap). */
    private fun delta(seq: Int, ref: Int): Int {
        val d = (seq - ref) and 0xffff
        return if (d >= 0x8000) d - 0x10000 else d
    }
}
