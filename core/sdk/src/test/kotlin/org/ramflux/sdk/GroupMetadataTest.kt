// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.sdk
import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
class GroupMetadataTest {
    private fun reply(raw: ByteArray) = SecretReply(SecretBytes.take(raw))

    @Test fun mlsInfoRowsReadTheLogHeadRosterCountRoleAndCursor() = runBlocking {
        val raw = """{"groups":[{"group_id":"g","name":"Actual name","tier":1000,"members":3,"last_log_seq":18446744073709551615,"my_role":"admin","quota":{"post":{"limit":1}}}],"cursor":"next"}""".toByteArray()
        val page = (GroupMetadataReader.list(reply(raw)) as CoreResult.Success).value
        assertEquals(listOf(GroupDisplay("g", "Actual name", ULong.MAX_VALUE, 3, "admin")), page.rows)
        assertEquals("next", page.cursor)
        assertTrue(raw.all { it == 0.toByte() })
        val duplicate = """{"groups":[{"group_id":"g","members":1,"last_log_seq":1},{"group_id":"g","members":1,"last_log_seq":1}]}""".toByteArray()
        assertTrue(GroupMetadataReader.list(reply(duplicate)) is CoreResult.Failure)
    }

    @Test fun memberRowsCarryTheAnchorDisplayAiMarkerDevicesAndOwnRow() = runBlocking {
        val raw = """{"rows":[{"anchor":"a1","display":"Ann","display_source":"contact","role":"owner","ai_flag":false,"devices":["d1","d2"],"is_me":true},{"anchor":"a2","display":null,"display_source":null,"role":"member","ai_flag":true,"devices":[],"is_me":false}],"cursor":null}""".toByteArray()
        val page = (GroupMetadataReader.members(reply(raw)) as CoreResult.Success).value
        assertEquals(GroupMemberDisplay("a1", "Ann", "owner", false, listOf("d1", "d2"), true), page.rows[0])
        assertEquals(GroupMemberDisplay("a2", null, "member", true, emptyList(), false), page.rows[1])
        assertNull(page.cursor)
    }

    @Test fun historyReadsPostsServiceRowsAndPendingOwnPosts() = runBlocking {
        val raw = (
            """{"posts":[""" +
                """{"log_seq":4,"appended_at":5000,"kind":"text","post_id":"p1","author":{"anchor":"a2","display":"Bob","ai_flag":true,"is_me":false},"body":"hi","mentions":[],"attachments":[],"state":"visible"},""" +
                """{"log_seq":5,"appended_at":6000,"kind":"membership","changes":[{"change":"joined","anchor":"a3"}]},""" +
                """{"log_seq":null,"appended_at":null,"kind":"text","post_id":"p2","author":{"anchor":"a1","is_me":true},"body":"mine","mentions":[],"state":"pending"}""" +
                """],"floor_log_seq":1,"last_log_seq":5,"more":true}"""
            ).toByteArray()
        val page = (GroupMetadataReader.history(reply(raw)) as CoreResult.Success).value
        assertTrue(page.more)
        assertEquals(1uL, page.floor)
        val post = page.rows[0]
        assertEquals("p1", post.postId); assertEquals(4uL, post.logSeq); assertEquals(5L, post.appendedAt)
        assertEquals("hi", post.body); assertEquals("Bob", post.authorName); assertTrue(post.authorAi); assertFalse(post.own)
        assertEquals("member_added", page.rows[1].service)
        assertNull(page.rows[1].postId)
        assertNull(page.rows[2].logSeq)
        assertTrue(page.rows[2].own)
    }

    @Test fun mutationStatesAreTypedAndAnUnknownStateIsRefused() {
        val left = """{"state":"left"}""".toByteArray()
        assertFalse((GroupMetadataReader.outcome(reply(left), "g") as CoreResult.Success).value.waiting)
        val pending = """{"state":"pending","log_seq":0}""".toByteArray()
        assertTrue((GroupMetadataReader.outcome(reply(pending), "g") as CoreResult.Success).value.waiting)
        val wrong = """{"state":"accepted"}""".toByteArray()
        assertTrue(GroupMetadataReader.outcome(reply(wrong), "g") is CoreResult.Failure)
        assertTrue(wrong.all { it == 0.toByte() })
        val created = """{"group_id":"g2","invite":{"invite_id":"i","link":"opaque"}}""".toByteArray()
        assertEquals("g2", (GroupMetadataReader.created(reply(created)) as CoreResult.Success).value.group)
    }
}
