// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import org.tossi.mcx.android.LiveGroup
import org.tossi.mcx.android.McxContact
import org.tossi.mcx.android.McxGroup
import org.tossi.mcx.android.McxUiState
import org.tossi.mcx.android.ServicePhase
import org.tossi.mcx.core.DataFile
import org.tossi.mcx.core.DataMessage
import org.tossi.mcx.core.DataStatus
import org.tossi.mcx.core.Registration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessagesMapperTest {
    private val me = "sip:001010100007488@ims.example"
    private val bob = "sip:001010100007489@ims.example"
    private val team = "sip:fire-team@ims.example"

    private fun msg(id: String, thread: String, group: Boolean, from: String, at: Long, status: DataStatus, text: String? = "hi",
                    file: DataFile? = null) =
        DataMessage(id.padEnd(32, '0'), "c".repeat(32), thread, group, from, from == me, text, file, at, status)

    private val state = McxUiState(
        phase = ServicePhase.Running, registration = Registration.Registered, mcpttId = me,
        groups = listOf(LiveGroup(team, "Fire team", listOf(me, bob))),
        messages = listOf(
            msg("1", team, true, bob, 1_000, DataStatus.Received, "two casualties"),
            msg("2", team, true, me, 2_000, DataStatus.Delivered, "copy"),
            msg("3", bob, false, bob, 3_000, DataStatus.Received, null, DataFile("https://x/mcdata/files/a", "map.pdf", "application/pdf", 2_500_000)),
        ),
    )

    @Test
    fun theConversationsWithTheLatestFirstAndTheirUnreadCounts() {
        val ui = HomeMapper.messages(state, listOf(McxGroup(team, "Fire team")), listOf(McxContact(bob, "Bob")), open = null)
        assertEquals(listOf(bob, team), ui.threads.map { it.id }, "the latest message first")
        assertEquals("Bob", ui.threads[0].name)
        assertEquals(1, ui.threads[0].unread)
        assertEquals("File: map.pdf", ui.threads[0].last)
        assertEquals(1, ui.threads[1].unread)
        assertNull(ui.open)
        assertTrue(ui.canSend)
        assertEquals(2, HomeMapper.map(state, emptyList(), true).unread)
    }

    @Test
    fun anOpenGroupShowsWhoSaidWhatAndTheStatus() {
        val ui = HomeMapper.messages(state, emptyList(), listOf(McxContact(bob, "Bob")), open = team)
        assertEquals("Fire team", ui.open?.name)
        val (theirs, mine) = ui.items
        assertEquals("Bob", theirs.sender)
        assertNull(theirs.status)
        assertNull(mine.sender, "not for my own")
        assertEquals("Delivered", mine.status)
        val file = HomeMapper.messages(state, emptyList(), emptyList(), open = bob).items.single()
        assertEquals("2.4 MB", file.fileSize)
        assertTrue(file.canDownload)
    }
}

class VideoMapperTest {
    private val me = "sip:001010100007488@ims.example"
    private val bob = "sip:001010100007489@ims.example"
    private val team = "sip:fire-team@ims.example"

    @Test
    fun theVideoCallSaysWhoSends() {
        val base = McxUiState(phase = ServicePhase.Running, registration = Registration.Registered, mcpttId = me,
            groups = listOf(LiveGroup(team, "Fire team", listOf(me, bob))))
        val idle = HomeMapper.video(base, emptyList())
        assertNull(idle.call)
        assertTrue(idle.groups.single().canJoin)
        val watching = HomeMapper.video(base.copy(video = org.tossi.mcx.core.VideoState(team,
            org.tossi.mcx.core.FloorState.NoPermission, bob, org.tossi.mcx.core.CallKind.Prearranged, caller = bob)), emptyList())
        assertEquals("***7489", watching.call?.transmitter)
        assertEquals("Video call started by ***7489", watching.call?.label)
        kotlin.test.assertFalse(watching.groups.single().canJoin, "one video call at a time")
        val sending = HomeMapper.video(base.copy(video = org.tossi.mcx.core.VideoState(team,
            org.tossi.mcx.core.FloorState.HasPermission, me, org.tossi.mcx.core.CallKind.Chat)), emptyList())
        assertEquals("You", sending.call?.transmitter)
        assertTrue(sending.call?.sending == true)
    }
}
