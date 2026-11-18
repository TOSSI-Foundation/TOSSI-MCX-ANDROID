// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.floor

import org.tossi.mcx.core.FloorState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FloorParticipantTest {
    private val me = "sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org"
    private val other = "sip:001010100007489@ims.mnc001.mcc001.3gppnetwork.org"
    private val p = FloorParticipant(me, ssrc = 0x1234)

    private fun sent(actions: List<FloorAction>) = actions.filterIsInstance<FloorAction.Send>().map { it.message.subtype }

    @Test
    fun pressGrantTalkRelease() {
        assertEquals(listOf(Subtype.FloorRequest), sent(p.ptt(true, 0)))
        assertEquals(FloorState.PendingRequest, p.state)
        assertEquals(FloorParticipant.T101_MS, p.nextDeadline())

        val a = p.receive(FloorMessage(Subtype.FloorGranted, ssrc = 1, duration = 30, grantedSsrc = 0xABCD), 100)
        assertEquals(listOf<FloorAction>(FloorAction.StartTalking(0xABCD)), a)
        assertEquals(FloorState.HasPermission, p.state)
        assertEquals(me, p.talker)
        assertNull(p.nextDeadline())

        val r = p.ptt(false, 5_000)
        assertEquals(FloorAction.StopTalking, r[0])
        assertEquals(listOf(Subtype.FloorRelease), sent(r))
        assertEquals(FloorState.PendingRelease, p.state)
        assertEquals(5_000 + FloorParticipant.T100_MS, p.nextDeadline())

        assertTrue(p.receive(FloorMessage(Subtype.FloorIdle, ssrc = 1, sequence = 2), 5_050).isEmpty())
        assertEquals(FloorState.NoPermission, p.state)
        assertNull(p.talker)
        assertNull(p.nextDeadline())
    }

    @Test
    fun floorRequestIsSentC101TimesThenGivenUp() {
        p.ptt(true, 0)
        var sends = 1
        var now = 0L
        repeat(FloorParticipant.C101 + 2) {
            now += FloorParticipant.T101_MS
            sends += sent(p.expire(now)).size
        }
        assertEquals(FloorParticipant.C101, sends)
        assertEquals(FloorState.NoPermission, p.state)
        assertNull(p.nextDeadline())
    }

    @Test
    fun t101DoesNotFireEarly() {
        p.ptt(true, 0)
        assertTrue(p.expire(FloorParticipant.T101_MS - 1).isEmpty())
        assertEquals(listOf(Subtype.FloorRequest), sent(p.expire(FloorParticipant.T101_MS)))
    }

    @Test
    fun floorReleaseIsSentC100TimesThenNoPermission() {
        p.ptt(true, 0)
        p.receive(FloorMessage(Subtype.FloorGranted, grantedSsrc = 1), 10)
        p.ptt(false, 1_000)
        var sends = 1
        var now = 1_000L
        repeat(FloorParticipant.C100 + 2) {
            now += FloorParticipant.T100_MS
            sends += sent(p.expire(now)).size
        }
        assertEquals(FloorParticipant.C100, sends)
        assertEquals(FloorState.NoPermission, p.state)
    }

    @Test
    fun floorAckWhenAsked() {
        p.ptt(true, 0)
        val a = p.receive(FloorMessage(Subtype.FloorGranted, ackRequested = true, ssrc = 77, grantedSsrc = 5), 10)
        val ack = (a[0] as FloorAction.Send).message
        assertEquals(Subtype.FloorAck, ack.subtype)
        assertEquals(Subtype.FloorGranted, ack.ackedType)
        assertEquals(FloorCodec.SOURCE_PARTICIPANT, ack.source)
        assertEquals(0x1234L, ack.ssrc)
        assertEquals(FloorState.HasPermission, p.state)
    }

    @Test
    fun takenByAnotherNamesTheTalker() {
        p.receive(FloorMessage(Subtype.FloorTaken, grantedParty = other, permissionToRequest = true, sequence = 1), 0)
        assertEquals(other, p.talker)
        assertEquals(FloorState.NoPermission, p.state)
        p.receive(FloorMessage(Subtype.FloorIdle, sequence = 2), 10)
        assertNull(p.talker)
    }

    @Test
    fun queuedThenGranted() {
        p.receive(FloorMessage(Subtype.FloorTaken, grantedParty = other), 0)
        p.ptt(true, 10)
        p.receive(FloorMessage(Subtype.FloorQueuePositionInfo, queue = QueueInfo(1, 1)), 20)
        assertEquals(FloorState.Queued, p.state)
        assertEquals(1, p.queuePosition)
        assertNull(p.nextDeadline()) // T101 stops once queued
        val a = p.receive(FloorMessage(Subtype.FloorGranted, grantedSsrc = 9), 3_000)
        assertEquals(FloorAction.StartTalking(9), a.single())
        assertNull(p.queuePosition)
    }

    @Test
    fun deniedGoesBackWithANotice() {
        p.ptt(true, 0)
        val a = p.receive(FloorMessage(Subtype.FloorDeny, rejectCause = 1), 10)
        assertEquals(FloorState.NoPermission, p.state)
        assertTrue((a.single() as FloorAction.Notice).text.contains("another member"))
    }

    @Test
    fun revokedStopsAndReleases() {
        p.ptt(true, 0)
        p.receive(FloorMessage(Subtype.FloorGranted), 10)
        val a = p.receive(FloorMessage(Subtype.FloorRevoke, rejectCause = 2), 30_000)
        assertTrue(a.contains(FloorAction.StopTalking))
        assertEquals(listOf(Subtype.FloorRelease), sent(a))
        assertEquals(FloorState.PendingRelease, p.state)
    }

    @Test
    fun grantAfterLettingGoIsGivenBack() {
        p.ptt(true, 0)
        p.ptt(false, 50) // let go before the grant
        assertEquals(FloorState.PendingRelease, p.state)
        val a = p.receive(FloorMessage(Subtype.FloorGranted), 60)
        assertEquals(listOf(Subtype.FloorRelease), sent(a))
        assertTrue(a.none { it is FloorAction.StartTalking })
    }

    @Test
    fun takenByAnotherWhileTalkingStopsVoice() {
        p.ptt(true, 0)
        p.receive(FloorMessage(Subtype.FloorGranted), 10)
        val a = p.receive(FloorMessage(Subtype.FloorTaken, grantedParty = other), 20)
        assertEquals(FloorAction.StopTalking, a.single())
        assertEquals(FloorState.NoPermission, p.state)
        assertEquals(other, p.talker)
    }

    @Test
    fun resetStopsVoice() {
        p.ptt(true, 0)
        p.receive(FloorMessage(Subtype.FloorGranted), 10)
        assertEquals(listOf<FloorAction>(FloorAction.StopTalking), p.reset())
        assertEquals(FloorState.NoPermission, p.state)
    }

    @Test
    fun aCallStartedWithAnImplicitRequestTalksOnlyWhenPressed() {
        val held = FloorParticipant(me, ssrc = 0x1234)
        held.startedWithImplicitRequest(true)
        assertEquals(FloorState.PendingRequest, held.state)
        assertNull(held.nextDeadline(), "no Floor Request repeated: the INVITE was the request")
        val out = held.receive(FloorMessage(Subtype.FloorGranted, ssrc = 1, grantedSsrc = 0x1234), 10)
        assertEquals(FloorState.HasPermission, held.state)
        assertTrue(out.any { it is FloorAction.StartTalking })

        val notHeld = FloorParticipant(me, ssrc = 0x1234)
        notHeld.startedWithImplicitRequest(false)
        assertEquals(FloorState.NoPermission, notHeld.state)
        val back = notHeld.receive(FloorMessage(Subtype.FloorGranted, ssrc = 1), 10)
        assertTrue(back.any { it is FloorAction.Send && it.message.subtype == Subtype.FloorRelease }, "the unasked grant is given back")
        assertTrue(back.none { it is FloorAction.StartTalking })
    }
}
