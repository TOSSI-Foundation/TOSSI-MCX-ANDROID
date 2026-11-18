// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.scan

import org.tossi.mcx.core.Urgency

/** A group call this phone could be in: its group (the group's URI) and how urgent the call is. */
data class Activity(val group: String, val urgency: Urgency)

/**
 * Whether call [a] should win over call [b] on this phone, which can play one group call at a time (a radio that
 * scans several channels). [selected] is the group the user's PTT talks on (the channel knob); [scan] the groups the
 * user listens to, the most important first.
 *
 * The rule, in order:
 *  1. the more urgent call wins (Emergency over ImminentPeril over Normal);
 *  2. same urgency: the selected group wins;
 *  3. else the group earlier in [scan] wins; a group not in [scan] ranks after every group in it;
 *  4. a tie (the same group, the same urgency) is false: the call the phone is in stays, so it never flaps.
 */
fun better(a: Activity, b: Activity, selected: String, scan: List<String>): Boolean {
    if (a.urgency != b.urgency) return a.urgency > b.urgency
    val aSelected = a.group == selected
    val bSelected = b.group == selected
    if (aSelected != bSelected) return aSelected
    val pa = scan.indexOf(a.group).let { if (it < 0) Int.MAX_VALUE else it }
    val pb = scan.indexOf(b.group).let { if (it < 0) Int.MAX_VALUE else it }
    return pa < pb
}

/** Whether this phone, in [current] (null: in no call), should leave it for [incoming]. */
fun shouldSwitch(current: Activity?, incoming: Activity, selected: String, scan: List<String>): Boolean =
    current == null || better(incoming, current, selected, scan)

/** The call to go to when the current one ended: the best of [running] (calls of other groups still on), or null. */
fun nextCall(running: List<Activity>, selected: String, scan: List<String>): Activity? =
    running.fold(null as Activity?) { best, x -> if (best == null || better(x, best, selected, scan)) x else best }
