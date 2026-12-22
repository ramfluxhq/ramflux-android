// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsTimelineState
import org.ramflux.data.MlsTimelineWindow
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind

class MlsGroupChatMappingCardTest {
    @Test
    fun mapsBoundCardFailsClosedWhenUnboundOrBlankAndPreservesReplyFallbackAndTombstone() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val alice = MlsGroupAuthor("anchor-alice", "Alice", aiFlag = false, isMe = false)
        val validCard = MlsGroupPost(
            logSeq = 1L,
            postId = "p1",
            author = bot,
            appendedAt = nowMs,
            kind = MlsGroupPostKind.CARD,
            text = null,
            replyTo = null,
            mentions = emptyList(),
            state = MlsGroupPostState.Sent(1L),
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            surfaceRef = "ref-1",
            surfaceId = "card-1"
        )
        val replyToCard = MlsGroupPost(
            logSeq = 2L,
            postId = "p2",
            author = alice,
            appendedAt = nowMs + 1_000L,
            kind = MlsGroupPostKind.TEXT,
            text = "Acknowledged",
            replyTo = "p1",
            mentions = emptyList(),
            state = MlsGroupPostState.Sent(2L),
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null
        )
        val blankRef = validCard.copy(logSeq = 3L, postId = "p3", surfaceRef = "   ", surfaceId = "card-3")
        val nullRef = validCard.copy(logSeq = 4L, postId = "p4", surfaceRef = null, surfaceId = null)
        val unopenedRef = validCard.copy(logSeq = 5L, postId = "p5", surfaceRef = "ref-unopened", surfaceId = "card-5")
        val deletedCard = validCard.copy(
            logSeq = 6L,
            postId = "p6",
            state = MlsGroupPostState.Deleted,
            surfaceRef = null,
            surfaceId = null
        )

        val state = CardState(
            ref = "ref-1",
            lifecycle = CardLifecycle.READY,
            fallback = "QA Incident Form",
            renderAllowed = true,
            tree = null,
            resumed = true,
            hostRequest = null,
            awaitingDecision = false,
            draftConflict = false
        )
        val timeline = MlsTimelineState(
            window = MlsTimelineWindow(posts = listOf(validCard, replyToCard, blankRef, nullRef, unopenedRef, deletedCard))
        )
        val rows = MlsGroupChatMapping.rows(
            timeline = timeline,
            cardStates = mapOf("ref-1" to state)
        ).filterIsInstance<MessageItem>()

        assertEquals(6, rows.size)
        assertNotNull(rows[0].card)
        assertEquals("ref-1", rows[0].card?.ref)
        assertEquals("OpsBot", rows[0].sender)
        assertTrue(rows[0].senderAi)
        assertEquals(UiText.Untrusted("QA Incident Form", UntrustedKind.Excerpt), rows[1].replyPreview)
        assertEquals(GroupLine.Unsupported, rows[2].line)
        assertNull(rows[2].card)
        assertEquals(GroupLine.Unsupported, rows[3].line)
        assertNull(rows[3].card)
        assertEquals(GroupLine.Unsupported, rows[4].line)
        assertNull(rows[4].card)
        assertTrue(rows[5].deleted)
        assertNull(rows[5].card)
        assertNull(rows[5].line)
    }
}
