// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import org.tossi.mcx.android.McxGroup
import org.tossi.mcx.android.McxUiState
import org.tossi.mcx.android.ServicePhase
import org.tossi.mcx.android.UserIds
import org.tossi.mcx.core.FloorState
import org.tossi.mcx.android.McxContact
import org.tossi.mcx.core.Urgency
import org.tossi.mcx.core.CallKind
import org.tossi.mcx.core.Registration
import org.tossi.mcx.core.DataMessage
import org.tossi.mcx.core.DataStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

sealed interface Screen {
    data object Loading : Screen
    data object Setup : Screen // which TossiCore MCX: the site's setup code
    data class ConfigError(val message: String) : Screen
    data object Login : Screen
    data object Home : Screen
    data object Password : Screen
    data object Messages : Screen // the conversations, and the one open (McxViewModel.messages)
    data object Video : Screen // MCVideo: the groups' video calls, and the one this phone is in
    data object PttButtons : Screen // teach this phone's PTT button, choose how it acts
}

/** The PTT button screen: the keys taught, the mode, the headset button, and whether the next key is being taught. */
data class PttButtonsUi(
    val keys: List<Pair<Int, String>> = emptyList(), // key code, its name
    val mode: org.tossi.mcx.android.PttMode = org.tossi.mcx.android.PttMode.Hold,
    val mediaButton: Boolean = true,
    val teaching: Boolean = false,
    val vendorIntents: Int = 0, // pttIntents actions in the provisioning (off when 0)
)

/** The MCVideo screen: the groups to join a video call of, or the call this phone is in. */
data class VideoUi(
    val groups: List<GroupItem> = emptyList(),
    val call: VideoCallUi? = null,
    val canJoin: Boolean = false,
    val status: String? = null,
    val counters: String? = null, // "Sent 240 frames" / "Shown 230 frames": where a black picture stops
    val canFlip: Boolean = false,  // the phone has a front and a back camera
)

data class VideoCallUi(
    val name: String,
    val label: String, // "Video call", "Video call started by ***7489"
    val transmitter: String?, // who sends video now ("You" when this phone does)
    val sending: Boolean,
    val waiting: Boolean, // asked to send, not granted yet
)

/** One conversation: a group, or a person (one-to-one messages). */
data class ThreadItem(
    val id: String, // the group's URI, or the person's
    val name: String,
    val group: Boolean,
    val last: String? = null, // the latest message, shortened
    val unread: Int = 0,
    val atMillis: Long? = null,
)

/** One message in the open conversation. */
data class MessageItem(
    val id: String,
    val outgoing: Boolean,
    val sender: String?, // a group message from someone else: who
    val text: String?,
    val fileName: String?,
    val fileSize: String?,
    val fileType: String?,
    val canDownload: Boolean,
    val time: String,
    val status: String?, // outgoing: Sending, Sent, Delivered, Read, Not sent ...
    val failed: Boolean,
)

data class MessagesUi(
    val threads: List<ThreadItem> = emptyList(),
    val open: ThreadItem? = null,
    val items: List<MessageItem> = emptyList(),
    val canSend: Boolean = false,
    val status: String? = null,
)

data class LoginUi(
    val busy: Boolean = false,
    val error: String? = null,
    val username: String = "",
    val renewal: Boolean = false, // signing in again while registered: offer "Cancel" back to the home screen
)

data class GroupItem(
    val uri: String,
    val name: String,
    val joined: Boolean,
    val canJoin: Boolean,
    val listening: Boolean = true, // affiliated: its group calls ring this phone
    val selected: Boolean = false, // the talk group: an idle PTT press talks here
)

/** A group call going on that this phone is not in (it was in another): the user may switch to it. */
data class ElsewhereUi(val groupUri: String, val text: String, val emergency: Boolean)

data class ContactItem(val uri: String, val name: String, val canCall: Boolean)

/** An emergency alert on screen: from whom (masked), in which group, since when, and whether it is still raised. */
data class AlertUi(
    val text: String,
    val active: Boolean,
    val groupUri: String = "",
    val canJoin: Boolean = false,
    val mine: Boolean = false,    // this user's own emergency: they can end it
    val from: String = "",        // who raised it (to hide it from this phone's list)
)

data class CallUi(
    val groupName: String,
    val floor: String,
    val talker: String?,   // masked, or "You"
    val queue: String?,
    val talking: Boolean,  // this user has the floor
    val waiting: Boolean,  // requesting, queued or releasing
    val pttEnabled: Boolean,
    val kindLabel: String = "Group call", // "Group call", "Broadcast", "Private call", ...
    val emergency: Boolean = false,       // an emergency (or imminent peril) call: shown in red
    val listenOnly: Boolean = false,      // a broadcast this user receives: no PTT
    val caller: String? = null,           // who started it, when this user was invited (masked)
    val groupUri: String = "",
)

data class HomeUi(
    val identity: String = "-",
    val connection: String = "Offline",
    val registered: Boolean = false,
    val offline: Boolean = true, // the service is stopped: offer "Go online"
    val groups: List<GroupItem> = emptyList(),
    val call: CallUi? = null,
    val status: String? = null,
    val renew: String? = null, // the session ends soon: sign in again (keeps the call)
    val contacts: List<ContactItem> = emptyList(),
    val alerts: List<AlertUi> = emptyList(),
    val unread: Int = 0, // messages not opened yet
    val talkGroup: String? = null,       // the selected group's name: where an idle PTT press talks
    val talkGroupUri: String? = null,
    val idlePttEnabled: Boolean = false, // a press would start a call there (registered, microphone, a group chosen)
    val canSos: Boolean = false,         // SOS works whenever the phone is registered: in a call or not
    val elsewhere: List<ElsewhereUi> = emptyList(),
    val notice: String? = null,          // a passing remark (a floor request denied, a call that ended)
    val backgroundLimited: Boolean = false, // Android may stop calls reaching the phone with the screen off
    val fullScreenBlocked: Boolean = false, // Android 14 does not let the emergency screen take the screen yet
    val lastCrash: String? = null,           // why the app closed last time (no adb in the field): shown once
)

/** All the presentation decisions, kept out of the composables (and testable without Android). */
object HomeMapper {
    fun map(
        state: McxUiState,
        groups: List<McxGroup>,
        micGranted: Boolean,
        contacts: List<McxContact> = emptyList(),
        nowMillis: Long = System.currentTimeMillis(),
        backgroundLimited: Boolean = false,
        fullScreenBlocked: Boolean = false,
    ): HomeUi {
        val registered = state.phase == ServicePhase.Running && state.registration == Registration.Registered
        val call = state.call
        val all = state.groups.map { McxGroup(it.uri, it.name) }.ifEmpty { groups }
        fun nameOf(uri: String) = all.firstOrNull { it.uri == uri }?.name ?: uri
        val selected = state.selected?.takeIf { s -> all.any { it.uri == s } } ?: all.firstOrNull()?.uri
        return HomeUi(
            identity = UserIds.mask(state.mcpttId),
            connection = when {
                state.phase != ServicePhase.Running -> "Offline"
                state.registration == Registration.Registered -> "Registered"
                state.registration == Registration.Registering -> "Connecting..."
                else -> "Not registered"
            },
            registered = registered,
            offline = state.phase != ServicePhase.Running,
            groups = all.map { g ->
                GroupItem(g.uri, g.name, joined = call?.groupUri == g.uri, canJoin = registered,
                    listening = g.uri !in state.muted, selected = g.uri == selected)
            },
            call = call?.let { c ->
                CallUi(
                    groupName = if (c.kind == CallKind.Private) UserIds.mask(c.groupUri) else nameOf(c.groupUri),
                    groupUri = c.groupUri,
                    floor = floorLabel(c.floor, c.talker != null),
                    talker = c.talker?.let { if (UserIds.sameUser(it, state.mcpttId)) "You" else UserIds.mask(it) },
                    queue = c.queuePosition?.takeIf { c.floor == FloorState.Queued }?.let { "Queue position $it" },
                    talking = c.floor == FloorState.HasPermission,
                    waiting = c.floor == FloorState.PendingRequest || c.floor == FloorState.Queued ||
                        c.floor == FloorState.PendingRelease,
                    pttEnabled = registered && micGranted && !c.listenOnly,
                    kindLabel = kindLabel(c.kind, c.urgency),
                    emergency = c.urgency != Urgency.Normal,
                    listenOnly = c.listenOnly,
                    caller = c.caller?.takeIf { !UserIds.sameUser(it, state.mcpttId ?: "") }?.let(UserIds::mask),
                )
            },
            contacts = people(state, contacts).map { ContactItem(it.uri, it.name, canCall = registered && call == null) },
            // an ended emergency stays on screen for ENDED_SHOWN_MS (everyone sees it ended), then goes by itself
            alerts = state.alerts.filter { it.active || nowMillis - it.atMillis < ENDED_SHOWN_MS }.map { a ->
                val group = nameOf(a.groupUri)
                val mine = UserIds.sameUser(a.from, state.mcpttId ?: "")
                AlertUi(
                    when {
                        mine && a.active -> "YOUR EMERGENCY in $group since ${clock(a.atMillis)}"
                        mine -> "Your emergency in $group ended at ${clock(a.atMillis)}"
                        a.active -> "EMERGENCY: ${UserIds.mask(a.from)} in $group since ${clock(a.atMillis)}"
                        else -> "Emergency ended: ${UserIds.mask(a.from)} in $group at ${clock(a.atMillis)}"
                    },
                    a.active,
                    a.groupUri,
                    // its emergency call can be joined from here, even by a member who left the group
                    canJoin = a.active && !mine && registered && call?.groupUri != a.groupUri,
                    mine = mine,
                    from = a.from,
                )
            },
            status = state.status ?: if (!micGranted) "Allow the microphone to talk." else null,
            unread = state.messages.count { !it.outgoing && it.status == DataStatus.Received },
            renew = state.renewBy?.takeIf { state.phase == ServicePhase.Running }?.let {
                "Your session ends at ${clock(it)}. Sign in again to stay connected."
            },
            talkGroup = selected?.let(::nameOf),
            talkGroupUri = selected,
            idlePttEnabled = registered && micGranted && selected != null,
            canSos = registered,
            elsewhere = state.elsewhere
                .filter { nowMillis - it.atMillis < ELSEWHERE_SHOWN_MS && it.groupUri != call?.groupUri }
                .map { o ->
                    val what = when (o.urgency) {
                        Urgency.Emergency -> "EMERGENCY call"
                        Urgency.ImminentPeril -> "imminent peril call"
                        Urgency.Normal -> "call"
                    }
                    val by = o.caller?.takeIf { !UserIds.sameUser(it, state.mcpttId ?: "") }?.let { " by ${UserIds.mask(it)}" } ?: ""
                    ElsewhereUi(o.groupUri, "${nameOf(o.groupUri)}: $what$by", o.urgency != Urgency.Normal)
                },
            notice = state.notice,
            backgroundLimited = backgroundLimited,
            fullScreenBlocked = fullScreenBlocked,
        )
    }

    private const val ELSEWHERE_SHOWN_MS = 90_000L
    private const val ENDED_SHOWN_MS = 120_000L

    fun video(state: McxUiState, groups: List<McxGroup>): VideoUi {
        val registered = state.phase == ServicePhase.Running && state.registration == Registration.Registered
        val all = state.groups.map { McxGroup(it.uri, it.name) }.ifEmpty { groups }
        val v = state.video
        return VideoUi(
            groups = all.map { GroupItem(it.uri, it.name, joined = v?.groupUri == it.uri, canJoin = registered && v == null) },
            call = v?.let {
                VideoCallUi(
                    name = all.firstOrNull { g -> g.uri == it.groupUri }?.name ?: it.groupUri,
                    label = it.caller?.takeIf { c -> !UserIds.sameUser(c, state.mcpttId ?: "") }
                        ?.let { c -> "Video call started by ${UserIds.mask(c)}" } ?: "Video call",
                    transmitter = it.transmitter?.let { t -> if (UserIds.sameUser(t, state.mcpttId)) "You" else UserIds.mask(t) },
                    sending = it.transmission == FloorState.HasPermission,
                    waiting = it.transmission == FloorState.PendingRequest || it.transmission == FloorState.Queued,
                )
            },
            canJoin = registered,
            status = state.status,
        )
    }

    /**
     * The conversations: every group (the server's, else the provisioned), every person, and any thread a message
     * is in; the ones with messages first, the latest on top. open: the conversation shown, null for the list.
     */
    fun messages(state: McxUiState, groups: List<McxGroup>, contacts: List<McxContact>, open: String?): MessagesUi {
        val registered = state.phase == ServicePhase.Running && state.registration == Registration.Registered
        val byThread = state.messages.groupBy { it.thread }
        val threads = LinkedHashMap<String, ThreadItem>()
        (state.groups.map { McxGroup(it.uri, it.name) }.ifEmpty { groups }).forEach { threads[it.uri] = ThreadItem(it.uri, it.name, true) }
        people(state, contacts).forEach { threads.putIfAbsent(it.uri, ThreadItem(it.uri, it.name, false)) }
        for ((t, list) in byThread) threads.putIfAbsent(t, ThreadItem(t, if (list.first().group) t else UserIds.mask(t), list.first().group))
        fun nameOf(uri: String) = if (UserIds.sameUser(uri, state.mcpttId)) "You"
            else contacts.firstOrNull { UserIds.sameUser(it.uri, uri) }?.name ?: UserIds.mask(uri)
        val items = threads.values.map { t ->
            val list = byThread[t.id].orEmpty()
            val last = list.lastOrNull()
            t.copy(
                last = last?.let { (it.text ?: "File: ${it.file?.name}").replace('\n', ' ').take(60) },
                unread = list.count { !it.outgoing && it.status == DataStatus.Received },
                atMillis = last?.atMillis,
            )
        }.sortedWith(compareByDescending<ThreadItem> { it.atMillis ?: 0L })
        val shown = open?.let { o -> items.firstOrNull { it.id == o } }
        return MessagesUi(
            threads = items,
            open = shown,
            items = shown?.let { byThread[it.id].orEmpty() }.orEmpty().map { m -> item(m, shown?.group == true, ::nameOf) },
            canSend = registered,
            status = state.status,
        )
    }

    private fun item(m: DataMessage, inGroup: Boolean, nameOf: (String) -> String) = MessageItem(
        id = m.id,
        outgoing = m.outgoing,
        sender = if (inGroup && !m.outgoing) nameOf(m.from) else null,
        text = m.text,
        fileName = m.file?.name,
        fileSize = m.file?.size?.let(::size),
        fileType = m.file?.type,
        canDownload = m.file != null && !m.outgoing,
        time = clock(m.atMillis),
        status = if (!m.outgoing) (if (m.file != null && m.status == DataStatus.Downloaded) "Saved" else null) else when (m.status) {
            DataStatus.Sending -> "Sending"
            DataStatus.Sent -> "Sent"
            DataStatus.Delivered -> "Delivered"
            DataStatus.Downloaded -> "Downloaded"
            DataStatus.Read -> "Read"
            DataStatus.Failed -> "Not sent"
            DataStatus.Undelivered -> "Not delivered"
            else -> null
        },
        failed = m.status == DataStatus.Failed || m.status == DataStatus.Undelivered,
    )

    private fun size(n: Long): String = when {
        n >= 1 shl 20 -> "%.1f MB".format(n / 1048576.0)
        n >= 1 shl 10 -> "%d KB".format(n shr 10)
        else -> "$n B"
    }

    private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    private fun clock(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(HHMM)

    /**
     * Who a private call can go to: the provisioned contacts, and the members of the server's groups (named as a
     * contact when they are one, else by their masked number), never the user themselves.
     */
    fun people(state: McxUiState, contacts: List<McxContact>): List<McxContact> {
        val me = state.mcpttId ?: ""
        val byUri = LinkedHashMap<String, McxContact>()
        contacts.forEach { byUri.putIfAbsent(it.uri, it) }
        state.groups.flatMap { it.members }.forEach { m -> byUri.putIfAbsent(m, McxContact(m, UserIds.mask(m))) }
        return byUri.values.filter { !UserIds.sameUser(it.uri, me) }
    }

    /** The video call's counters in a line: the sender's frames sent, or the receiver's frames shown. */
    fun videoCounters(sending: Boolean, s: org.tossi.mcx.core.MediaStats): String =
        if (sending) "Sent ${s.videoFramesSent} frames"
        else "Shown ${s.videoFramesShown} frames, keyframes asked ${s.keyframesAsked}"

    fun kindLabel(kind: CallKind, urgency: Urgency): String {
        val k = when (kind) {
            CallKind.Chat -> "Group call"
            CallKind.Prearranged -> "Group call"
            CallKind.Broadcast -> "Broadcast"
            CallKind.Private -> "Private call"
        }
        return when (urgency) {
            Urgency.Emergency -> "EMERGENCY $k"
            Urgency.ImminentPeril -> "IMMINENT PERIL $k"
            Urgency.Normal -> k
        }
    }

    fun floorLabel(floor: FloorState, someoneTalks: Boolean): String = when (floor) {
        FloorState.NoPermission -> if (someoneTalks) "Listening" else "Floor idle: press to talk"
        FloorState.PendingRequest -> "Requesting the floor..."
        FloorState.HasPermission -> "Talk now"
        FloorState.PendingRelease -> "Releasing the floor..."
        FloorState.Queued -> "Queued for the floor"
    }
}

/** The setup screen: the code given, the server it names (to confirm), the server in use now (Change server). */
data class SetupUi(
    val code: String = "",
    val confirmServer: String? = null,
    val domain: String? = null,
    val current: String? = null,
    val error: String? = null,
    val busy: Boolean = false,
)
