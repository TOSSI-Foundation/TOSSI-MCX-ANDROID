// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import org.tossi.mcx.core.EmergencyAlert
import org.tossi.mcx.core.CallState
import org.tossi.mcx.core.DataMessage
import org.tossi.mcx.core.VideoState
import org.tossi.mcx.core.OtherCall
import org.tossi.mcx.core.Registration

/** What the service is doing, as the UI sees it. */
enum class ServicePhase {
    Stopped,        // not running (never started, or the user went offline)
    Running,        // signed in: registering, registered or retrying
    SignInRequired, // the token expired or the server refused it: the user must sign in again
}

data class McxUiState(
    val phase: ServicePhase = ServicePhase.Stopped,
    val mcpttId: String? = null,
    val registration: Registration = Registration.Unregistered,
    val call: CallState? = null,
    val status: String? = null, // a short human line: retrying, waiting for network, an error
    val renewBy: Long? = null,  // set in the last minutes of the token: sign in again before this time (epoch ms)
    val alerts: List<EmergencyAlert> = emptyList(), // emergency alerts from group members, the latest first
    val groups: List<LiveGroup> = emptyList(),      // the server's list (GMS); empty: the provisioned groups
    val muted: Set<String> = emptySet(),            // groups switched off: not affiliated
    val messages: List<DataMessage> = emptyList(),  // MCData history (kept on the phone), the oldest first
    val video: VideoState? = null,                  // the MCVideo call, beside the voice call
    val selected: String? = null,                   // the group the PTT talks on (the radio's channel)
    val elsewhere: List<OtherCall> = emptyList(),   // group calls going on that this phone is not in
    val notice: String? = null,                     // a passing remark, shown for a few seconds
)
