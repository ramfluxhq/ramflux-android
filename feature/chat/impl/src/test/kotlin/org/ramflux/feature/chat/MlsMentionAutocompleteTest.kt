// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.MlsGroupAttachment
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsTimelineState
import org.ramflux.data.MlsTimelineWindow

class MlsMentionAutocompleteTest {
    @Test
    fun detectsActiveMentionAtStartAfterWhitespaceAndMidStringCursor() {
        assertEquals(ActiveMentionQuery(0, 1, ""), MlsMentionAutocomplete.activeQuery("@"))
        assertEquals(ActiveMentionQuery(0, 3, "al"), MlsMentionAutocomplete.activeQuery("@al"))
        assertEquals(ActiveMentionQuery(6, 7, ""), MlsMentionAutocomplete.activeQuery("hello @"))
        assertEquals(ActiveMentionQuery(6, 10, "bot"), MlsMentionAutocomplete.activeQuery("hello\n@bot"))
        assertEquals(ActiveMentionQuery(6, 9, "al"), MlsMentionAutocomplete.activeQuery("hello @al world", cursor = 9))
        assertEquals(ActiveMentionQuery(13, 16, "bo"), MlsMentionAutocomplete.activeQuery("hello @Alice @bo"))
    }

    @Test
    fun rejectsEmailAddressesWhitespaceAndOutOfTokenCursorsAsNegativeControls() {
        assertNull(MlsMentionAutocomplete.activeQuery(""))
        assertNull(MlsMentionAutocomplete.activeQuery("user@example.com"))
        assertNull(MlsMentionAutocomplete.activeQuery("user@example.com", cursor = 5))
        assertNull(MlsMentionAutocomplete.activeQuery("foo@"))
        assertNull(MlsMentionAutocomplete.activeQuery("@@al"))
        assertNull(MlsMentionAutocomplete.activeQuery("@a@b"))
        assertNull(MlsMentionAutocomplete.activeQuery("@al "))
        assertNull(MlsMentionAutocomplete.activeQuery("@al\n"))
        assertNull(MlsMentionAutocomplete.activeQuery("hello @al world", cursor = 2))
        assertNull(MlsMentionAutocomplete.activeQuery("hello @al world", cursor = 15))
        assertNull(MlsMentionAutocomplete.activeQuery("@al", cursor = -1))
    }

    @Test
    fun filtersCaseInsensitivelyByDisplayHandleAndAnchorAndReturnsEmptyWhenUnmatched() {
        val candidates = listOf(
            MentionRow("anchor-alice-1", "Alice Chen", ai = false, handle = "achen"),
            MentionRow("anchor-prx-2", "PRX Assistant", ai = true, handle = "prx_bot"),
            MentionRow("anchor-unnamed-3", null, ai = false)
        )
        assertEquals(candidates, MlsMentionAutocomplete.filterCandidates(candidates, ""))
        assertEquals(listOf(candidates[0]), MlsMentionAutocomplete.filterCandidates(candidates, "ALICE"))
        assertEquals(listOf(candidates[0]), MlsMentionAutocomplete.filterCandidates(candidates, "ache"))
        assertEquals(listOf(candidates[1]), MlsMentionAutocomplete.filterCandidates(candidates, "prx"))
        assertEquals(listOf(candidates[2]), MlsMentionAutocomplete.filterCandidates(candidates, "anchor-unnamed"))
        assertTrue(MlsMentionAutocomplete.filterCandidates(candidates, "no-such-member").isEmpty())
    }

    @Test
    fun replacesOnlyActiveTokenPreservesSurroundingTextAndExtractsUniqueMentions() {
        val active = MlsMentionAutocomplete.activeQuery("hello @al world", cursor = 9)!!
        val (replaced, nextCursor) = MlsMentionAutocomplete.replace("hello @al world", active, "Alice")
        assertEquals("hello @Alice  world", replaced)
        assertEquals(13, nextCursor)

        val startActive = MlsMentionAutocomplete.activeQuery("@pr")!!
        val (startReplaced, startCursor) = MlsMentionAutocomplete.replace("@pr", startActive, "PRX Bot")
        assertEquals("@PRX Bot ", startReplaced)
        assertEquals(9, startCursor)

        val picked = mapOf("a-alice" to "Alice", "a-prx" to "PRX Bot")
        assertEquals(listOf("a-alice"), MlsMentionAutocomplete.extractMentionedAnchors("hi @Alice check this", picked))
        assertEquals(listOf("a-alice", "a-prx"), MlsMentionAutocomplete.extractMentionedAnchors("@Alice and @PRX Bot", picked))
        assertTrue(MlsMentionAutocomplete.extractMentionedAnchors("removed mention text", picked).isEmpty())
    }

    @Test
    fun mlsMappingClassifiesGenericOctetStreamVideoExtensionsAsVideoAndNonVideoAsFile() {
        val post = MlsGroupPost(
            logSeq = 1L,
            postId = "p-vid",
            author = MlsGroupAuthor("a-peer", "Peer", aiFlag = false, isMe = false),
            appendedAt = 10_000L,
            kind = MlsGroupPostKind.ATTACHMENT,
            text = null,
            replyTo = null,
            mentions = emptyList(),
            state = MlsGroupPostState.Sent(1L),
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            attachments = listOf(
                MlsGroupAttachment("att-1", "clip.mp4", "application/octet-stream", 1024L, expired = false),
                MlsGroupAttachment("att-2", "notes.pdf", "application/octet-stream", 512L, expired = false),
                MlsGroupAttachment("att-3", "movie.mov", "video/quicktime", 2048L, expired = false)
            )
        )
        val row = MlsGroupChatMapping.rows(MlsTimelineState(window = MlsTimelineWindow(posts = listOf(post))))
            .filterIsInstance<MessageItem>()
            .single()
        assertEquals(AttachmentKind.VIDEO, row.attachments[0].kind)
        assertEquals(AttachmentKind.FILE, row.attachments[1].kind)
        assertEquals(AttachmentKind.VIDEO, row.attachments[2].kind)
    }
}
