// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import org.tossi.mcx.android.LiveGroup
import org.tossi.mcx.android.McxUiState
import org.tossi.mcx.android.ServicePhase
import org.tossi.mcx.core.CallKind
import org.tossi.mcx.core.CallState
import org.tossi.mcx.core.FloorState
import org.tossi.mcx.core.OtherCall
import org.tossi.mcx.core.Registration
import org.tossi.mcx.core.Urgency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The home screen as a radio: the talk group, SOS always, the calls going on elsewhere (2026-11-12). */
class HomeMapperTest {
    private val fire = "sip:fire-team@x"
    private val command = "sip:command@x"
    private val me = "sip:001010100007488@x"
    private val other = "sip:001010100007489@x"
    private val groups = listOf(LiveGroup(fire, "Fire team", listOf(me, other)), LiveGroup(command, "Command", listOf(me, other)))
    private val online = McxUiState(phase = ServicePhase.Running, mcpttId = me, registration = Registration.Registered, groups = groups)

    @Test
    fun theTalkGroupIsTheOneChosenElseTheFirst() {
        val first = HomeMapper.map(online, emptyList(), micGranted = true)
        assertEquals("Fire team", first.talkGroup)
        assertTrue(first.groups.first { it.uri == fire }.selected)
        assertTrue(first.idlePttEnabled, "registered, microphone, a group: an idle press starts a call")
        val chosen = HomeMapper.map(online.copy(selected = command), emptyList(), micGranted = true)
        assertEquals(command, chosen.talkGroupUri)
        assertEquals(listOf(false, true), chosen.groups.map { it.selected })
        assertFalse(HomeMapper.map(online, emptyList(), micGranted = false).idlePttEnabled, "no microphone, no PTT")
    }

    @Test
    fun sosWorksInACallAndOutOfOne() {
        val call = CallState(fire, FloorState.NoPermission, other, null, CallKind.Prearranged)
        assertTrue(HomeMapper.map(online, emptyList(), true).canSos)
        assertTrue(HomeMapper.map(online.copy(call = call), emptyList(), true).canSos, "SOS is never greyed out in a call")
        assertFalse(HomeMapper.map(online.copy(registration = Registration.Registering), emptyList(), true).canSos)
    }

    @Test
    fun callsGoingOnElsewhereAreShownForAWhile() {
        val now = 1_000_000L
        val call = CallState(fire, FloorState.NoPermission, null, null, CallKind.Prearranged)
        val s = online.copy(
            call = call,
            elsewhere = listOf(
                OtherCall(command, Urgency.Emergency, other, now - 5_000),
                OtherCall(fire, Urgency.Normal, other, now - 1_000),   // the call this phone is in: not "elsewhere"
                OtherCall("sip:old@x", Urgency.Normal, other, now - 120_000), // long ago: gone
            ),
        )
        val h = HomeMapper.map(s, emptyList(), true, nowMillis = now)
        val e = h.elsewhere.single()
        assertEquals(command, e.groupUri)
        assertTrue(e.emergency)
        assertEquals("Command: EMERGENCY call by ***7489", e.text)
    }

    @Test
    fun myEmergencyCanBeEndedAndAnEndedOneGoesAfterTwoMinutes() {
        val now = 10_000_000L
        val alerts = listOf(
            org.tossi.mcx.core.EmergencyAlert(fire, me, now - 60_000, true),
            org.tossi.mcx.core.EmergencyAlert(command, other, now - 60_000, false),  // ended a minute ago: shown
            org.tossi.mcx.core.EmergencyAlert(fire, other, now - 180_000, false),   // ended 3 minutes ago: gone
        )
        val h = HomeMapper.map(online.copy(alerts = alerts), emptyList(), true, nowMillis = now)
        assertEquals(2, h.alerts.size)
        val mine = h.alerts[0]
        assertTrue(mine.mine && mine.active && mine.text.startsWith("YOUR EMERGENCY in Fire team"))
        assertFalse(mine.canJoin, "the raiser ends it, not joins it")
        val ended = h.alerts[1]
        assertTrue(!ended.mine && !ended.active && ended.text.startsWith("Emergency ended: ***7489 in Command"))
        assertEquals(other, ended.from)
    }

    @Test
    fun aNoticePassesThroughAndNoCallMeansTheTalkGroupPanel() {
        val h = HomeMapper.map(online.copy(notice = "Floor denied: you are the only member in the call."), emptyList(), true)
        assertEquals("Floor denied: you are the only member in the call.", h.notice)
        assertNull(h.call)
        assertNull(h.status, "a notice is not an error")
    }
}
