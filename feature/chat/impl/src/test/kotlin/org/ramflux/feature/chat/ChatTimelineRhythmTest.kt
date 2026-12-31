// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.kit.KitStatusTone

/** Timeline rhythm for system events and call records (X3), and the task card's header rules (R5). */
class ChatTimelineRhythmTest {
    private fun message(id: String, service: Boolean = false, deleted: Boolean = false) =
        Entry.Row(MessageItem(id = id, sender = "Peer", own = false, deleted = deleted, content = UiText.Data(id), service = service))

    private fun call(id: String) = Entry.Row(CallItem(id = id, sentAt = 1L))

    @Test fun eventsFormATightRunWithAirAroundIt() {
        val entries = listOf(message("m1"), message("s1", service = true), message("s2", service = true), call("c1"), message("m2"))
        val spaces = placed(entries).map { it.space }
        // m1 -> s1 enters a run, s1 -> s2 and s2 -> c1 stay inside it, c1 -> m2 leaves it.
        assertEquals(listOf(0.125f, 0.5f, 0.25f, 0.25f, 0.5f), spaces)
    }

    @Test fun messagesKeepTheirOwnSpacing() {
        val spaces = placed(listOf(message("a"), message("b"), message("c"))).map { it.space }
        assertEquals(listOf(0.125f, 0.625f, 0.625f), spaces)
        // Negative control: a deleted service row is a tombstone bubble, not a quiet event.
        assertEquals(0.625f, entrySpace(message("a"), message("d", service = true, deleted = true)))
    }

    @Test fun toolTitlesAreMonoAndStatesHaveTones() {
        assertTrue(looksLikeToolName("shell"))
        assertTrue(looksLikeToolName("web.fetch"))
        assertTrue(looksLikeToolName("fs/read_file"))
        assertFalse(looksLikeToolName("Summarise the meeting notes"))
        assertFalse(looksLikeToolName("\u6574\u7406\u4f1a\u8bae\u7eaa\u8981"))
        assertEquals(KitStatusTone.Success, taskStateTone("done"))
        assertEquals(KitStatusTone.Warning, taskStateTone("needs_me"))
        assertEquals(KitStatusTone.Danger, taskStateTone("failed"))
        assertEquals(KitStatusTone.Neutral, taskStateTone("running"))
        assertEquals(KitStatusTone.Warning, approvalStatusTone("pending"))
        assertEquals(KitStatusTone.Danger, approvalStatusTone("denied"))
    }
}
