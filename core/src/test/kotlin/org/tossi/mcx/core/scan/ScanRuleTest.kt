// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.scan

import org.tossi.mcx.core.Urgency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScanRuleTest {
    private val fire = "sip:fire-team@x"
    private val command = "sip:command@x"
    private val medics = "sip:medics@x"
    private val scan = listOf(command, fire, medics) // the user's order: command first

    private fun normal(g: String) = Activity(g, Urgency.Normal)
    private fun peril(g: String) = Activity(g, Urgency.ImminentPeril)
    private fun emergency(g: String) = Activity(g, Urgency.Emergency)

    @Test
    fun theMoreUrgentCallWins() {
        assertTrue(better(emergency(medics), normal(fire), selected = fire, scan = scan))
        assertTrue(better(peril(medics), normal(fire), selected = fire, scan = scan))
        assertTrue(better(emergency(medics), peril(fire), selected = fire, scan = scan))
        assertFalse(better(normal(fire), emergency(medics), selected = fire, scan = scan)) // even the selected group
    }

    @Test
    fun sameUrgencyTheSelectedGroupWins() {
        assertTrue(better(normal(fire), normal(command), selected = fire, scan = scan))   // command is first in scan
        assertFalse(better(normal(command), normal(fire), selected = fire, scan = scan))
        assertTrue(better(emergency(fire), emergency(command), selected = fire, scan = scan))
    }

    @Test
    fun otherwiseTheEarlierScanGroupWins() {
        assertTrue(better(normal(command), normal(medics), selected = fire, scan = scan))
        assertFalse(better(normal(medics), normal(command), selected = fire, scan = scan))
    }

    @Test
    fun aGroupNotScannedRanksLast() {
        val other = "sip:other@x"
        assertTrue(better(normal(medics), normal(other), selected = fire, scan = scan))
        assertFalse(better(normal(other), normal(medics), selected = fire, scan = scan))
        assertTrue(better(emergency(other), normal(command), selected = fire, scan = scan)) // urgency still first
    }

    @Test
    fun aTieNeverSwitches() {
        assertFalse(better(normal(fire), normal(fire), selected = fire, scan = scan))
        assertFalse(better(emergency(medics), emergency(medics), selected = fire, scan = scan))
        val elsewhere = "sip:elsewhere@x" // two groups, neither selected nor scanned: a tie too
        assertFalse(better(normal(elsewhere), normal("sip:nowhere@x"), selected = fire, scan = scan))
        assertFalse(better(normal("sip:nowhere@x"), normal(elsewhere), selected = fire, scan = scan))
    }

    @Test
    fun theRuleIsConsistent() {
        // never both ways: whatever two calls, at most one of them wins (else the phone would flap between them)
        val all = listOf(fire, command, medics, "sip:other@x").flatMap { g -> Urgency.entries.map { Activity(g, it) } }
        for (a in all) for (b in all) {
            assertFalse(better(a, b, fire, scan) && better(b, a, fire, scan), "$a and $b both win")
        }
    }

    @Test
    fun switchingAndTheNextCall() {
        assertTrue(shouldSwitch(null, normal(medics), fire, scan))                  // in no call: take it
        assertFalse(shouldSwitch(normal(fire), normal(command), fire, scan))        // the selected group stays
        assertTrue(shouldSwitch(normal(fire), emergency(medics), fire, scan))       // an emergency comes first
        assertEquals(normal(command), nextCall(listOf(normal(medics), normal(command)), fire, scan))
        assertEquals(peril(medics), nextCall(listOf(normal(fire), peril(medics), normal(command)), fire, scan))
        assertNull(nextCall(emptyList(), fire, scan))
    }
}
