// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MlsGroupMetadataTest {
    private fun reply(json: String) = SecretReply(SecretBytes.take(json.toByteArray()))
    private fun <T> ok(result: CoreResult<T>): T = (result as CoreResult.Success).value

    private val author = """{"anchor":"a1","display":"Ana","ai_flag":false,"is_me":false}"""

    @Test fun listReadsRowsCursorAndUnreadState() {
        val page = ok(
            MlsGroupMetadataReader.list(
                reply(
                    """{"groups":[{"group_id":"g1","name":"Design","tier":1000,"members":12,"leaves":12,"agents":1,"approval":true,
                    "my_role":"owner","host_node":"node.example","push":"mentions_replies","catch_up":{"state":"running","done":40,"total":120},
                    "privacy_delay":{"send_after":null},"quota":{"post":{"limit":20,"remaining":3,"first_day":true,"resets_at":99},
                    "commit":{"limit":5,"remaining":5,"first_day":false}},"last_log_seq":9,"last_activity_at":1700,"unread":2,"unread_mentions":1,
                    "read_log_seq":7,"last_post":{"log_seq":9,"kind":"text","author":$author,"snippet":"hi","appended_at":1700},
                    "warnings":[{"code":"host_ip_visible","params":{"host_node":"node.example"}}]}],"cursor":"l2"}"""
                )
            )
        )
        val row = page.groups.single()
        assertEquals("l2", page.cursor)
        assertEquals(MlsRole.OWNER, row.myRole)
        assertEquals(MlsCatchUpState.RUNNING, row.catchUp)
        assertEquals(MlsPrivacyDelay.Armed, row.privacyDelay)
        assertEquals(3L, row.quotaPost?.remaining)
        assertEquals(2L, row.unread)
        assertEquals("hi", row.lastPost?.snippet)
        assertEquals(MlsWarningCode.HostIpVisible("node.example"), row.warnings.single().code)
        assertFalse(row.toString().contains("Design"))
    }

    @Test fun listWithoutCursorIsTheLastPage() {
        assertNull(ok(MlsGroupMetadataReader.list(reply("""{"groups":[]}"""))).cursor)
    }

    @Test fun createAndInviteRowsKeepTheLinkOutOfToString() {
        val created = ok(
            MlsGroupMetadataReader.created(
                reply("""{"group_id":"g","invite":{"invite_id":"i","link":"rfinv-secret-0001","max_uses":100,"uses_left":100,"expires_at":5}}""")
            )
        )
        assertEquals("g", created.groupId)
        assertEquals(100L, created.invite.usesLeft)
        assertFalse(created.invite.toString().contains("rfinv"))
        val list = ok(
            MlsGroupMetadataReader.invites(
                reply("""{"invites":[{"invite_id":"i","link":"rfinv-a","max_uses":10,"uses_left":null,"expires_at":5,"revoked":true}]}""")
            )
        )
        assertTrue(list.single().revoked)
        assertNull(list.single().usesLeft)
    }

    @Test fun joinResultsAndEveryRefusalReasonMap() {
        assertEquals(MlsJoinMetadata.Joined("g"), ok(MlsGroupMetadataReader.join(reply("""{"state":"joined","group_id":"g"}"""))))
        val pending = ok(MlsGroupMetadataReader.join(reply("""{"state":"pending","request_id":"r","reason":"awaiting_member_online","expires_at":9}"""))) as MlsJoinMetadata.Pending
        assertEquals(MlsPendingReason.AWAITING_MEMBER_ONLINE, pending.reason)
        assertEquals(9L, pending.expiresAt)
        val expected = mapOf(
            "link_invalid" to MlsJoinRefusal.LINK_INVALID,
            "invite_expired" to MlsJoinRefusal.INVITE_EXPIRED,
            "invite_invalid" to MlsJoinRefusal.INVITE_INVALID,
            "group_full" to MlsJoinRefusal.GROUP_FULL,
            "queue_full" to MlsJoinRefusal.QUEUE_FULL,
            "request_expired" to MlsJoinRefusal.REQUEST_EXPIRED,
            "already_member" to MlsJoinRefusal.ALREADY_MEMBER,
            "rate_limited" to MlsJoinRefusal.RATE_LIMITED,
            "banana" to MlsJoinRefusal.UNKNOWN,
            // Removed by r4: they are unknown reasons now and show the generic text.
            "invite_unknown" to MlsJoinRefusal.UNKNOWN,
            "invite_used_up" to MlsJoinRefusal.UNKNOWN,
            "invite_revoked" to MlsJoinRefusal.UNKNOWN,
        )
        expected.forEach { (code, reason) ->
            val refused = ok(MlsGroupMetadataReader.join(reply("""{"state":"refused","reason":"$code","params":{}}"""))) as MlsJoinMetadata.Refused
            assertEquals(code, reason, refused.reason)
        }
        val typed = ok(
            MlsGroupMetadataReader.join(reply("""{"state":"refused","reason":"rate_limited","params":{"retry_after_s":10}}"""))
        ) as MlsJoinMetadata.Refused
        assertEquals(10L, typed.retryAfterSecs)
        val member = ok(
            MlsGroupMetadataReader.join(reply("""{"state":"refused","reason":"already_member","params":{"group_id":"g9"}}"""))
        ) as MlsJoinMetadata.Refused
        assertEquals("g9", member.groupId)
        assertEquals("banana", (ok(MlsGroupMetadataReader.join(reply("""{"state":"refused","reason":"banana"}"""))) as MlsJoinMetadata.Refused).rawReason)
        assertTrue(MlsGroupMetadataReader.join(reply("""{"state":"mystery"}""")) is CoreResult.Failure)
    }

    @Test fun pendingJoinRequestsRead() {
        val rows = ok(
            MlsGroupMetadataReader.pending(
                reply("""{"requests":[{"request_id":"r","group_id":"g","host_node":"node.example","reason":"awaiting_admin","requested_at":1,"expires_at":2}]}""")
            )
        )
        assertEquals("g", rows.single().groupId)
        assertEquals(MlsPendingReason.AWAITING_ADMIN, rows.single().reason)
    }

    @Test fun membersReadRolesNullDisplayAndDevices() {
        val page = ok(
            MlsGroupMetadataReader.members(
                reply(
                    """{"rows":[{"anchor":"a","display":null,"role":"admin","ai_flag":true,"devices":3,"is_me":false},
                    {"anchor":"b","display":"Ben","role":"zzz","ai_flag":false,"devices":1,"is_me":true}],"cursor":"p2"}"""
                )
            )
        )
        assertNull(page.rows[0].display)
        assertEquals(MlsRole.ADMIN, page.rows[0].role)
        assertEquals(3L, page.rows[0].devices)
        assertEquals(MlsRole.UNKNOWN, page.rows[1].role)
        assertTrue(page.rows[1].isMe)
        assertEquals("p2", page.cursor)
    }

    @Test fun historyReadsEveryKindAndAnOwnUnsentRow() {
        val history = ok(
            MlsGroupMetadataReader.history(
                reply(
                    """{"posts":[
                    {"log_seq":1,"post_id":"p1","author":$author,"appended_at":10,"kind":"text","body":"hello","reply_to":"p0","mentions":["a1"],"state":"sent"},
                    {"log_seq":2,"post_id":"p2","author":$author,"kind":"text","body":"","state":"deleted"},
                    {"log_seq":3,"post_id":"p3","kind":"membership","state":"sent","body":{"changes":[
                      {"change":"joined","anchor":"x","display":null,"ai_flag":true,"is_me":false},
                      {"change":"removed","anchor":"y","display":"Chen","ai_flag":false,"is_me":true},
                      {"change":"role_changed","anchor":"z","display":"Dana","ai_flag":false,"role":"admin"}],"by":$author}},
                    {"log_seq":4,"post_id":"p4","kind":"settings","state":"sent","body":{"name":"New","approval":false,"by":$author}},
                    {"log_seq":5,"post_id":"p5","kind":"void","state":"sent","body":{"voided_log_seq":3,"epoch":2,"by":$author}},
                    {"log_seq":6,"post_id":"p6","kind":"poll","author":$author,"body":{"q":1},"state":"sent"},
                    {"log_seq":null,"post_id":"p7","author":$author,"appended_at":null,"kind":"text","body":"queued text","state":"pending",
                     "send":{"state":"delayed_privacy","params":{"send_after":55,"delay_s":9}}}],
                    "floor_log_seq":1,"last_log_seq":6,"more":true}"""
                )
            )
        )
        assertTrue(history.more)
        assertEquals(1L, history.floorLogSeq)
        val posts = history.posts
        assertEquals("hello", posts[0].text)
        assertEquals(listOf("a1"), posts[0].mentions)
        assertEquals(MlsPostState.Deleted, posts[1].state)
        assertEquals(MlsPostKind.MEMBERSHIP, posts[2].kind)
        assertNull(posts[2].author)
        assertEquals("a1", posts[2].by?.anchor)
        assertEquals(listOf(MlsChangeKind.JOINED, MlsChangeKind.REMOVED, MlsChangeKind.ROLE_CHANGED), posts[2].changes.map { it.change })
        assertTrue(posts[2].changes[0].aiFlag)
        assertTrue(posts[2].changes[1].isMe)
        assertEquals(MlsRole.ADMIN, posts[2].changes[2].role)
        assertEquals("New", posts[3].settings?.name)
        assertEquals(false, posts[3].settings?.approval)
        assertEquals(MlsPostKind.VOID, posts[4].kind)
        assertEquals(MlsPostKind.UNKNOWN, posts[5].kind)
        assertEquals("poll", posts[5].rawKind)
        assertNull(posts[6].logSeq)
        assertEquals(MlsPostState.Delayed(55, 9), posts[6].state)
    }

    @Test fun sendStatesAndTheDeleteResultParse() {
        fun sent(json: String) = ok(MlsGroupMetadataReader.sent(reply(json))).state
        assertEquals(MlsPostState.Sent(7), sent("""{"post_id":"p","state":"sent","params":{"log_seq":7}}"""))
        assertEquals(MlsPostState.Queued(MlsQueuedReason.CATCHING_UP), sent("""{"post_id":"p","state":"queued","params":{"reason":"catching_up"}}"""))
        assertEquals(MlsPostState.Queued(MlsQueuedReason.HOST_UNREACHABLE), sent("""{"post_id":"p","state":"queued","params":{"reason":"host_unreachable"}}"""))
        assertEquals(MlsPostState.Queued(MlsQueuedReason.FETCHING_TOKENS), sent("""{"post_id":"p","state":"queued","params":{"reason":"fetching_tokens"}}"""))
        assertEquals(MlsPostState.Queued(MlsQueuedReason.UNKNOWN), sent("""{"post_id":"p","state":"queued","params":{"reason":"x"}}"""))
        assertEquals(MlsPostState.Delayed(9, 90), sent("""{"post_id":"p","state":"delayed_privacy","params":{"send_after":9,"delay_s":90}}"""))
        val limited = sent("""{"post_id":"p","state":"rate_limited","params":{"bucket":"post","limit":20,"remaining":0,"first_day":true,"resets_at":8}}""")
        assertEquals(MlsPostState.RateLimited(MlsQuota(20, 0, true, 8), "post"), limited)
        assertEquals(MlsPostState.Failed("x"), sent("""{"post_id":"p","state":"failed","params":{"reason":"x"}}"""))
        assertEquals(MlsPostState.Unknown("parked"), sent("""{"post_id":"p","state":"parked"}"""))
        assertEquals(MlsPostState.Deleted, ok(MlsGroupMetadataReader.deleted(reply("""{"post_id":"p","state":"deleted","log_seq":4}"""))).state)
        assertEquals(
            MlsPostState.Delayed(5, null),
            ok(MlsGroupMetadataReader.deleted(reply("""{"post_id":"p","state":"delayed_privacy","params":{"send_after":5}}"""))).state,
        )
    }

    @Test fun refreshMarkReadAndCommitResultsParse() {
        val refreshed = ok(MlsGroupMetadataReader.refreshed(reply("""{"groups":[{"group_id":"g","last_log_seq":4,"new_posts":2}]}"""))).single()
        assertEquals(2L, refreshed.newPosts)
        val read = ok(MlsGroupMetadataReader.marked(reply("""{"read_log_seq":4,"unread":0,"unread_mentions":0}""")))
        assertEquals(4L, read.readLogSeq)
        assertTrue(ok(MlsGroupMetadataReader.committed(reply("""{"state":"committed","log_seq":8}"""))).committed)
        assertFalse(ok(MlsGroupMetadataReader.committed(reply("""{"state":"nope"}"""))).committed)
        assertEquals("revoked", ok(MlsGroupMetadataReader.state(reply("""{"state":"revoked"}"""))))
    }

    private fun event(json: String) = MlsGroupMetadataReader.event(reply(json))

    @Test fun everyEventKindParses() {
        val post = event("""{"method":"group.event","body":{"seq":5,"at":1,"group_id":"g","kind":"post","log_seq":3,
            "post":{"log_seq":3,"post_id":"p","author":$author,"appended_at":4,"kind":"text","body":"x","state":"sent"}}}""") as MlsEventMetadata.Post
        assertEquals(3L, post.post.logSeq)
        assertEquals("g", post.groupId)
        val state = event("""{"body":{"group_id":"g","kind":"post_state","post_id":"p","state":"sent","params":{"log_seq":3},"log_seq":3}}""") as MlsEventMetadata.PostState
        assertEquals(MlsPostState.Sent(3), state.state)
        val deleted = event("""{"body":{"group_id":"g","kind":"post_deleted","post_id":"p","post_log_seq":3,"log_seq":9}}""") as MlsEventMetadata.PostDeleted
        assertEquals(3L, deleted.postLogSeq)
        assertEquals(9L, deleted.logSeq)
        val membership = event("""{"body":{"group_id":"g","kind":"membership","log_seq":4,"body":{"changes":[{"change":"left","anchor":"y","display":null,"ai_flag":false,"is_me":true}]}}}""") as MlsEventMetadata.Service
        assertTrue(membership.post.changes.single().isMe)
        assertEquals(4L, membership.post.logSeq)
        val settings = event("""{"body":{"group_id":"g","kind":"settings","log_seq":5,"body":{"approval":true,"by":$author}}}""") as MlsEventMetadata.Service
        assertEquals(true, settings.post.settings?.approval)
        val joinedResult = event("""{"body":{"group_id":"g","kind":"join_result","request_id":"r","state":"joined"}}""") as MlsEventMetadata.JoinResult
        assertTrue(joinedResult.joined)
        val refusedResult = event("""{"body":{"group_id":"g","kind":"join_result","request_id":"r","state":"refused","reason":"request_expired","params":{"expired_at":5}}}""") as MlsEventMetadata.JoinResult
        assertEquals(MlsJoinRefusal.REQUEST_EXPIRED, refusedResult.refusal?.reason)
        val read = event("""{"body":{"group_id":"g","kind":"read","read_log_seq":3,"unread":1,"unread_mentions":0}}""") as MlsEventMetadata.Read
        assertEquals(1L, read.read.unread)
        assertEquals("somethingnew", (event("""{"body":{"group_id":"g","kind":"somethingnew"}}""") as MlsEventMetadata.Skipped).kind)
        assertNull(event("""{"method":"contact.identity_changed","body":{"group_id":"g","kind":"post"}}"""))
        assertNull(event("not json"))
    }

    @Test fun unknownEnumValuesAreKeptAsUnknown() {
        val row = ok(MlsGroupMetadataReader.info(reply("""{"group_id":"g","name":"n","my_role":"boss","push":"loud","catch_up":{"state":"weird"}}""")))
        assertEquals(MlsRole.UNKNOWN, row.myRole)
        assertEquals(MlsPush.UNKNOWN, row.push)
        assertEquals(MlsCatchUpState.IDLE, row.catchUp)
    }
    private val requestRow = """{"request_id":"rq-1","anchor":"a9","display":"Scout","ai_flag":true,"requested_at":100,"expires_at":200}"""

    @Test fun requestsPageParsesRowsCursorAndKeepsTheAiFlag() {
        val page = ok(MlsGroupMetadataReader.requests(reply("""{"requests":[$requestRow,{"request_id":"rq-2","anchor":"a8","display":null,"ai_flag":false}],"cursor":"r2"}""")))
        assertEquals("r2", page.cursor)
        assertEquals(2, page.rows.size)
        assertTrue(page.rows[0].aiFlag)
        assertNull(page.rows[1].display)
        assertEquals(200L, page.rows[0].expiresAt)
        assertFalse(page.rows[0].toString().contains("rq-1"))
        assertFalse(page.rows[0].toString().contains("Scout"))
        assertNull(ok(MlsGroupMetadataReader.requests(reply("""{"requests":[]}"""))).cursor)
        assertTrue(MlsGroupMetadataReader.requests(reply("""{"requests":[{"anchor":"a"}]}""")) is CoreResult.Failure)
    }

    @Test fun declinePushAndCatchUpResultsParse() {
        assertTrue(ok(MlsGroupMetadataReader.declined(reply("""{"state":"declined"}"""))))
        assertFalse(ok(MlsGroupMetadataReader.declined(reply("""{"state":"other"}"""))))
        assertEquals(MlsPush.ALL, ok(MlsGroupMetadataReader.push(reply("""{"push":"all"}"""))).push)
        assertEquals(MlsPush.UNKNOWN, ok(MlsGroupMetadataReader.push(reply("""{"push":"loud"}"""))).push)
        assertEquals(MlsCatchUpMetadata(MlsCatchUpState.REJOINING, 0, 0), ok(MlsGroupMetadataReader.catchUp(reply("""{"state":"rejoining"}"""))))
        assertEquals(MlsCatchUpMetadata(MlsCatchUpState.RUNNING, 4, 9), ok(MlsGroupMetadataReader.catchUp(reply("""{"state":"running","done":4,"total":9}"""))))
        val committed = ok(MlsGroupMetadataReader.committed(reply("""{"state":"committed","log_seq":301}""")))
        assertTrue(committed.committed)
        assertEquals(301L, committed.logSeq)
    }

    @Test fun refusalCodesMapToTypedRefusals() {
        fun details(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject
        assertEquals(MlsRefusalMetadata("not_owner", null), MlsGroupMetadataReader.refusal("not_admin", details("""{"required":"owner"}""")))
        assertEquals(MlsRefusalMetadata("not_admin", null), MlsGroupMetadataReader.refusal("not_admin", details("""{"required":"admin"}""")))
        assertEquals(MlsRefusalMetadata("not_admin", null), MlsGroupMetadataReader.refusal("not_admin", null))
        assertEquals(MlsRefusalMetadata("paced", 1234), MlsGroupMetadataReader.refusal("paced", details("""{"retry_at":1234}""")))
        assertEquals(MlsRefusalMetadata("paced", null), MlsGroupMetadataReader.refusal("paced", details("""{"retry_at":"soon"}""")))
        assertEquals(MlsRefusalMetadata("void_not_head", 252), MlsGroupMetadataReader.refusal("void_not_head", details("""{"head_log_seq":252}""")))
        assertEquals(MlsRefusalMetadata("owner_protected", null), MlsGroupMetadataReader.refusal("owner_protected", null))
        assertEquals(MlsRefusalMetadata("weirdcode", null), MlsGroupMetadataReader.refusal("weirdcode", null))
        assertEquals(MlsRefusalMetadata("unknown", null), MlsGroupMetadataReader.refusal("Not A Token", null))
        assertEquals(MlsRefusalMetadata("unknown", null), MlsGroupMetadataReader.refusal(null, null))
    }

    @Test fun m3EventKindsParse() {
        val pending = event("""{"body":{"group_id":"g","kind":"pending_join","seq":7,"body":$requestRow}}""") as MlsEventMetadata.PendingJoin
        assertEquals("rq-1", pending.request.requestId)
        assertEquals(7L, pending.seq)
        val catchUp = event("""{"body":{"group_id":"g","kind":"catch_up","seq":8,"body":{"state":"running","done":3,"total":10}}}""") as MlsEventMetadata.CatchUp
        assertEquals(MlsCatchUpMetadata(MlsCatchUpState.RUNNING, 3, 10), catchUp.catchUp)
        val idle = event("""{"body":{"group_id":"g","kind":"catch_up","body":{"state":"idle"}}}""") as MlsEventMetadata.CatchUp
        assertEquals(MlsCatchUpState.IDLE, idle.catchUp.state)
        assertNull(event("""{"body":{"group_id":"g","kind":"pending_join"}}"""))
        assertNull(event("""{"body":{"group_id":"g","kind":"warning","body":{"cleared":true}}}"""))
    }

    private fun warning(json: String) =
        (event("""{"body":{"group_id":"g","kind":"warning","body":$json}}""") as MlsEventMetadata.Warning).warning

    @Test fun everyWarningCodeParsesWithItsParams() {
        assertEquals(MlsWarning(MlsWarningCode.ForkAlarm(2), false), warning("""{"code":"fork_alarm","params":{"head_n":2},"cleared":false}"""))
        assertEquals(MlsWarning(MlsWarningCode.ForkAlarm(2), true), warning("""{"code":"fork_alarm","params":{"head_n":2},"cleared":true}"""))
        mapOf(
            "pruned" to MlsRejoinReason.PRUNED, "gate_rejected" to MlsRejoinReason.GATE_REJECTED, "apply_failed" to MlsRejoinReason.APPLY_FAILED,
            "welcome_expired" to MlsRejoinReason.WELCOME_EXPIRED, "state_lost" to MlsRejoinReason.STATE_LOST,
        ).forEach { (raw, reason) ->
            assertEquals(MlsWarningCode.RejoinNeeded(reason, null), warning("""{"code":"rejoin_needed","params":{"reason":"$raw"}}""").code)
        }
        assertEquals(MlsWarningCode.RejoinNeeded(MlsRejoinReason.UNKNOWN, "newreason"), warning("""{"code":"rejoin_needed","params":{"reason":"newreason"}}""").code)
        assertEquals(MlsWarningCode.RejoinNeeded(MlsRejoinReason.UNKNOWN, null), warning("""{"code":"rejoin_needed"}""").code)
        assertEquals(MlsWarningCode.Undecryptable(12, 140), warning("""{"code":"undecryptable","params":{"count":12,"from_log_seq":140}}""").code)
        assertEquals(MlsWarningCode.AdmissionNeedsOnline, warning("""{"code":"admission_needs_online","params":{}}""").code)
        assertEquals(
            MlsWarningCode.MembershipUnconfirmed,
            warning("""{"code":"membership_unconfirmed","params":{"refusals":3,"since_ms":1700000000000}}""").code
        )
        assertEquals(MlsWarningCode.MembershipUnconfirmed, warning("""{"code":"membership_unconfirmed"}""").code)
        assertEquals("membership_unconfirmed", MlsWarningCode.MembershipUnconfirmed.key)
        assertEquals(MlsWarningCode.HostUnusual(MlsHostUnusualKind.LATE_ROLL), warning("""{"code":"host_unusual","params":{"kind":"late_roll"}}""").code)
        assertEquals(MlsWarningCode.HostUnusual(MlsHostUnusualKind.UNKNOWN), warning("""{"code":"host_unusual","params":{"kind":"x"}}""").code)
        assertEquals(MlsWarningCode.HeadCommitRejected(250), warning("""{"code":"head_commit_rejected","params":{"log_seq":250}}""").code)
        assertEquals(MlsWarningCode.Unknown("weird"), warning("""{"code":"weird"}""").code)
        assertEquals("weird", warning("""{"code":"weird"}""").code.key)
        assertFalse(warning("""{"code":"host_ip_visible","params":{"host_node":"node.example"}}""").code.toString().contains("node.example"))
    }

    @Test fun bothVoidShapesGiveTheSameRow() {
        val byMe = """{"anchor":"a1","display":"Ana","ai_flag":false,"is_me":true}"""
        val asEvent = event("""{"body":{"group_id":"g","kind":"void","log_seq":251,"body":{"voided_log_seq":250,"epoch":7,"by":$byMe}}}""") as MlsEventMetadata.Service
        val asPost = (event(
            """{"body":{"group_id":"g","kind":"post","log_seq":251,"post":{"log_seq":251,"post_id":"p","kind":"void","appended_at":4,"body":{"voided_log_seq":250,"epoch":7,"by":$byMe}}}}""",
        ) as MlsEventMetadata.Post).post
        assertEquals(MlsPostKind.VOID, asEvent.post.kind)
        assertEquals(250L, asEvent.post.voidedLogSeq)
        assertEquals(7L, asEvent.post.epoch)
        assertEquals(251L, asEvent.post.logSeq)
        assertTrue(asEvent.post.by?.isMe == true)
        assertEquals(asEvent.post.copy(postId = "p", appendedAt = 4), asPost)
        val history = ok(MlsGroupMetadataReader.history(reply("""{"posts":[{"log_seq":251,"post_id":"p","kind":"void","body":{"voided_log_seq":250,"epoch":7,"by":$byMe}}],"floor_log_seq":1,"last_log_seq":251,"more":false}""")))
        assertEquals(250L, history.posts.single().voidedLogSeq)
        assertTrue(MlsGroupMetadataReader.history(reply("""{"posts":[{"log_seq":251,"post_id":"p","kind":"void","body":{}}]}""")) is CoreResult.Failure)
    }

    @Test fun coreBd16a383dShapesAndEightNewMethodsParse() {
        // group.members with devices as string[]
        val memPage = ok(MlsGroupMetadataReader.members(reply("""{"rows":[{"anchor":"a1","display":"Ann","role":"owner","ai_flag":false,"devices":["d1","d2"],"is_me":true}],"cursor":null}""")))
        assertEquals(2L, memPage.rows.single().devices)

        // group.info with dissolved, closer_unverified, avatar, pending_requests, head_commit_log_seq
        val info = ok(MlsGroupMetadataReader.info(reply(
            """{"group_id":"g1","name":"Closed","state":"dissolved","dissolved_at_log_seq":50,"owner":null,"closer_reason":"closer_unverified","pending_requests":3,"head_commit_log_seq":49,"avatar":{"avatar_id":"av1","updated_at":123},"my_role":"admin","push":"none"}""",
        )))
        assertEquals("dissolved", info.state)
        assertEquals(50L, info.dissolvedAtLogSeq)
        assertNull(info.owner)
        assertEquals("closer_unverified", info.closerReason)
        assertEquals(3L, info.pendingRequests)
        assertEquals(49L, info.headCommitLogSeq)
        assertEquals(MlsGroupAvatarMetadata("av1", 123L), info.avatar)

        // group.leave, settings.set, requests.approve (queued), void, join.cancel, unban, owner.transfer, dissolve
        assertTrue(ok(MlsGroupMetadataReader.left(reply("""{"state":"left"}"""))))
        assertEquals(MlsCommitMetadata(true, 11L), ok(MlsGroupMetadataReader.applied(reply("""{"state":"applied","log_seq":11}"""))))
        assertEquals(MlsApproveMetadata(true, false, 0L), ok(MlsGroupMetadataReader.approved(reply("""{"state":"pending","log_seq":0}"""))))
        assertEquals(MlsVoidMetadata(true, 9L), ok(MlsGroupMetadataReader.voided(reply("""{"state":"voided","epoch":9}"""))))
        assertEquals(MlsJoinCancelMetadata.Cancelled("r1"), ok(MlsGroupMetadataReader.joinCancelled(reply("""{"state":"cancelled","request_id":"r1"}"""))))
        assertEquals(MlsUnbanMetadata(true, 12L), ok(MlsGroupMetadataReader.unbanned(reply("""{"state":"applied","log_seq":12}"""))))
        assertEquals(MlsUnbanMetadata(false, null), ok(MlsGroupMetadataReader.unbanned(reply("""{"state":"unchanged"}"""))))
        val xfer = ok(MlsGroupMetadataReader.ownerTransferred(reply("""{"state":"committed","log_seq":13,"epoch":8,"owner":{"anchor":"a2"},"previous_owner":{"anchor":"a1"}}""")))
        assertTrue(xfer.committed)
        assertEquals("a2", xfer.ownerAnchor)
        assertEquals(MlsDissolveMetadata(true, 14L), ok(MlsGroupMetadataReader.dissolved(reply("""{"state":"dissolved","log_seq":14}"""))))

        // 8 new methods: avatar get/set/clear, bans.list, message.edit, message.react, agent.group.join/leave
        val avFile = ok(MlsGroupMetadataReader.avatarGet(reply("""{"avatar":{"avatar_id":"av1","updated_at":10},"path":"/a/b.png"}""")))
        assertEquals("/a/b.png", avFile.path)
        val avSet = ok(MlsGroupMetadataReader.avatarSet(reply("""{"state":"applied","log_seq":15,"avatar":{"avatar_id":"av2","updated_at":11}}""")))
        assertTrue(avSet.applied)
        assertEquals("av2", avSet.avatar?.avatarId)
        val bans = ok(MlsGroupMetadataReader.bans(reply("""{"rows":[{"anchor":"a9","display":"Eve","ai_flag":false,"banned_at":55,"by":{"pseudonym":"former"}}],"cursor":null}""")))
        assertEquals("former", bans.rows.single().by?.display)
        val ed = ok(MlsGroupMetadataReader.edited(reply("""{"post_id":"p1","state":"edited","revision":2,"edited_at":77,"log_seq":16}""")))
        assertEquals(2L, ed.revision)
        val rx = ok(MlsGroupMetadataReader.reacted(reply("""{"post_id":"p1","state":"reacted","token":"👍","remove":false,"reactions":[{"token":"👍","count":2,"mine":true,"by":["a1","a2"]}],"log_seq":17}""")))
        assertEquals(2L, rx.reactions.single().count)
        assertEquals(MlsAgentGroupMetadata("joined", "g1"), ok(MlsGroupMetadataReader.agentGroup(reply("""{"state":"joined","group_id":"g1"}"""))))

        // history with revision, edited_at, reactions, and dissolved/post_edited/reaction/settings-pseudonym events
        val hist = ok(MlsGroupMetadataReader.history(reply(
            """{"posts":[{"log_seq":20,"post_id":"p1","kind":"text","body":"hi2","revision":2,"edited_at":77,"reactions":[{"token":"🔥","count":1,"mine":true,"by":["a1"]}],"author":{"anchor":"a1","display":"Ann","ai_flag":false,"is_me":true}}],"floor_log_seq":1,"last_log_seq":20,"more":false}""",
        )))
        assertEquals(2L, hist.posts.single().revision)
        assertEquals(77L, hist.posts.single().editedAt)
        assertEquals("🔥", hist.posts.single().reactions.single().token)

        val dissEv = event("""{"body":{"group_id":"g1","kind":"dissolved","log_seq":21,"body":{"by":null,"closer_reason":"closer_unverified"}}}""") as MlsEventMetadata.Service
        assertEquals(MlsPostKind.DISSOLVED, dissEv.post.kind)
        assertEquals("closer_unverified", dissEv.post.closerReason)

        val setEv = event("""{"body":{"group_id":"g1","kind":"settings","log_seq":22,"body":{"avatar":null,"by":{"pseudonym":"ghost"}}}}""") as MlsEventMetadata.Service
        assertTrue(setEv.post.settings?.avatarCleared == true)
        assertEquals("ghost", setEv.post.by?.display)

        val editEv = event("""{"body":{"group_id":"g1","kind":"post_edited","seq":9,"body":{"post_id":"p1","text":"hi3","revision":3,"edited_at":88,"log_seq":23}}}""") as MlsEventMetadata.PostEdited
        assertEquals(3L, editEv.revision)

        val reactEv = event("""{"body":{"group_id":"g1","kind":"reaction","seq":10,"body":{"post_id":"p1","token":"👍","remove":false,"reactions":[{"token":"👍","count":1,"mine":true,"by":["a1"]}],"log_seq":24}}}""") as MlsEventMetadata.Reaction
        assertEquals("👍", reactEv.token)
    }

    @Test fun readinessAndRosterReadyAndNullableOwnerParseOnInfoAndList() {
        val pendingRow = """{"group_id":"g-sync","name":"Syncing","state":"active","owner":null,"roster_ready":false,
            "readiness":{"ready":false,"reasons":["snapshot_pending","catching_up","rejoin_pending","outbox_pending","owner_unknown"]}}"""
        val info = ok(MlsGroupMetadataReader.info(reply(pendingRow)))
        assertNull(info.owner)
        assertFalse(info.rosterReady)
        assertEquals(false, info.readiness?.ready)
        assertEquals(
            listOf("snapshot_pending", "catching_up", "rejoin_pending", "outbox_pending", "owner_unknown"),
            info.readiness?.reasons,
        )
        val page = ok(MlsGroupMetadataReader.list(reply("""{"groups":[$pendingRow]}""")))
        assertEquals(1, page.groups.size)
        assertFalse(page.groups.single().rosterReady)
        assertEquals(false, page.groups.single().readiness?.ready)

        val readyInfo = ok(MlsGroupMetadataReader.info(reply("""{"group_id":"g-ok","name":"Ready","roster_ready":true,"readiness":{"ready":true,"reasons":[]}}""")))
        assertTrue(readyInfo.rosterReady)
        assertEquals(true, readyInfo.readiness?.ready)
        assertTrue(readyInfo.readiness?.reasons?.isEmpty() == true)
    }

    @Test fun retryableRefusalsParseRetryAfterSecsAndIgnoreRetryAfterMs() {
        for (code in listOf("not_ready", "policy_not_ready", "catch_up_running")) {
            val details = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"reason_code":"$code","details":{"detail":"warming","retryable":true,"retry_after_s":2,"retry_after_ms":9999}}""",
            ) as kotlinx.serialization.json.JsonObject
            val refusal = MlsGroupMetadataReader.refusal(code, details)
            assertEquals(code, refusal.code)
            assertTrue(refusal.retryable)
            assertEquals(2L, refusal.retryAfterSecs)
            assertEquals(2L, refusal.detail)
        }
        val msOnly = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"reason_code":"not_ready","details":{"retryable":true,"retry_after_ms":5000}}""",
        ) as kotlinx.serialization.json.JsonObject
        val parsed = MlsGroupMetadataReader.refusal("not_ready", msOnly)
        assertTrue(parsed.retryable)
        assertNull(parsed.retryAfterSecs)
    }

    @Test fun mutationRefusedEventAndQueuedMutationsParseCleanly() {
        val queuedEdit = ok(MlsGroupMetadataReader.edited(reply("""{"post_id":"p1","state":"queued","params":{"reason":"catching_up"}}""")))
        assertEquals("p1", queuedEdit.postId)
        assertEquals("queued", queuedEdit.state)
        assertNull(queuedEdit.revision)

        val queuedReact = ok(MlsGroupMetadataReader.reacted(reply("""{"post_id":"p1","state":"queued","params":{"reason":"catching_up"}}""")))
        assertEquals("p1", queuedReact.postId)
        assertEquals("queued", queuedReact.state)

        val refused = event("""{"body":{"group_id":"g1","kind":"mutation_refused","seq":11,"body":{"post_id":"p1","operation_id":"op-7","reason":"reaction_capacity"}}}""") as MlsEventMetadata.MutationRefused
        assertEquals("g1", refused.groupId)
        assertEquals(11L, refused.seq)
        assertEquals("p1", refused.postId)
        assertEquals("op-7", refused.operationId)
        assertEquals("reaction_capacity", refused.reason)
    }

    @Test fun integerFirstDayQuotaEmptyLastPostAnchorAndVisibleHistoryParseAndInvalidFirstDayFailsClosed() {
        val coreRow = """{"groups":[{"group_id":"g-core","name":"QA-Group-01","tier":1000,"members":3,"leaves":3,"agents":1,
            "approval":true,"my_role":"member","host_node":"https://node.example","push":"mentions_replies",
            "catch_up":{"state":"idle","done":0,"total":0},
            "quota":{"post":{"limit":500,"remaining":499,"first_day":20},"commit":{"limit":16,"remaining":16,"first_day":16}},
            "last_log_seq":4,"last_activity_at":1700,"unread":1,"unread_mentions":0,"read_log_seq":3,
            "last_post":{"log_seq":4,"kind":"text","author":{"anchor":"","display":null,"ai_flag":false,"is_me":false},"snippet":"hello","appended_at":1700},
            "warnings":[]}],"cursor":null}"""
        val page = ok(MlsGroupMetadataReader.list(reply(coreRow)))
        val row = page.groups.single()
        assertEquals("g-core", row.groupId)
        assertEquals(500L, row.quotaPost?.limit)
        assertEquals(false, row.quotaPost?.firstDay)
        assertEquals(16L, row.quotaCommit?.limit)
        assertEquals(true, row.quotaCommit?.firstDay)
        assertEquals("", row.lastPost?.author?.anchor)
        assertEquals("hello", row.lastPost?.snippet)

        val history = ok(
            MlsGroupMetadataReader.history(
                reply(
                    """{"posts":[{"log_seq":4,"post_id":"p4","author":{"anchor":"","display":null,"ai_flag":false,"is_me":false},
                    "appended_at":1700,"kind":"text","body":"hello","state":"visible"}],
                    "floor_log_seq":1,"last_log_seq":4,"more":false}"""
                )
            )
        )
        assertEquals(MlsPostState.Sent(4), history.posts.single().state)
        assertEquals("", history.posts.single().author?.anchor)

        // Negative control: invalid non-boolean, non-unsigned `first_day` still fails closed.
        val invalidString = """{"groups":[{"group_id":"g-bad","name":"Bad","quota":{"post":{"limit":20,"remaining":20,"first_day":"bogus"}}}]}"""
        assertTrue(MlsGroupMetadataReader.list(reply(invalidString)) is CoreResult.Failure)
        val negativeInt = """{"groups":[{"group_id":"g-bad","name":"Bad","quota":{"post":{"limit":20,"remaining":20,"first_day":-1}}}]}"""
        assertTrue(MlsGroupMetadataReader.list(reply(negativeInt)) is CoreResult.Failure)
    }

    @Test fun prepareBeginParsesRequiredFieldsAndFailsClosedOnInvalidOrMissingFields() {
        val full = ok(
            MlsGroupMetadataReader.prepareBegin(
                reply("""{"prepare_id":"prep-1","generation":3,"state":"accepting","max_chunk":524288}"""),
            ),
        )
        assertEquals(MlsPrepareBeginMetadata("prep-1", 3L, "accepting", 524_288L), full)
        assertFalse(full.toString().contains("prep-1"))

        val minimal = ok(
            MlsGroupMetadataReader.prepareBegin(
                reply("""{"prepare_id":"prep-2","generation":1,"state":"accepted"}"""),
            ),
        )
        assertEquals(MlsPrepareBeginMetadata("prep-2", 1L, "accepted", null), minimal)

        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"generation":1,"state":"accepting"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"prepare_id":"p","state":"accepting"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"prepare_id":"p","generation":0,"state":"accepting"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"prepare_id":"p","generation":1}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"prepare_id":"p","generation":1,"state":"Bad State"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.prepareBegin(reply("""{"prepare_id":"p","generation":1,"state":"accepting","max_chunk":0}""")) is CoreResult.Failure)
    }

    @Test fun importBeginStatusAndReadParseValidPayloadsAndFailClosedOnMalformedInputs() {
        val begun = ok(
            MlsGroupMetadataReader.importBegin(
                reply("""{"import_id":"imp-1","generation":2,"state":"pending","plaintext_length":1024,"file_name":"photo.png","mime":"image/png"}"""),
            ),
        )
        assertEquals(MlsImportBeginMetadata("imp-1", 2L, "pending", 1024L, "photo.png", "image/png"), begun)
        assertFalse(begun.toString().contains("imp-1"))
        assertFalse(begun.toString().contains("photo.png"))

        // Absent generation defaults to 1L.
        val minimalBegin = ok(MlsGroupMetadataReader.importBegin(reply("""{"import_id":"imp-2","state":"ready"}""")))
        assertEquals(MlsImportBeginMetadata("imp-2", 1L, "ready", null, null, null), minimalBegin)

        // Negative controls for importBegin.
        assertTrue(MlsGroupMetadataReader.importBegin(reply("""{"generation":1,"state":"ready"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importBegin(reply("""{"import_id":"imp","generation":0,"state":"ready"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importBegin(reply("""{"import_id":"imp","generation":1}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importBegin(reply("""{"import_id":"imp","generation":1,"state":"Bad State"}""")) is CoreResult.Failure)

        val status = ok(
            MlsGroupMetadataReader.importStatus(
                reply("""{"import_id":"imp-1","generation":2,"state":"ready","plaintext_length":1024,"accepted_through":1024}"""),
            ),
        )
        assertEquals(MlsImportStatusMetadata("ready", 2L, 1024L, 1024L), status)
        assertTrue(MlsGroupMetadataReader.importStatus(reply("""{"import_id":"imp-1","state":"ready","generation":0}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importStatus(reply("""{"import_id":"","state":"ready"}""")) is CoreResult.Failure)

        // Full 65,536-byte chunk encodes to 87,382 unpadded Base64URL chars (> 65,536 DisplayFields text cap) and includes `-`/`_`.
        val fullChunk = ByteArray(65_536) { i ->
            when (i % 4) {
                0 -> 0xFB.toByte()
                1 -> 0xFF.toByte()
                2 -> 0xFE.toByte()
                else -> (i and 0xFF).toByte()
            }
        }
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(fullChunk)
        assertTrue(encoded.length > 65_536)
        assertTrue('-' in encoded && '_' in encoded)
        val read = ok(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"$encoded","eof":false}""")))
        assertEquals(0L, read.offset)
        assertFalse(read.eof)
        assertTrue(fullChunk.contentEquals(read.bytes))

        // Empty EOF chunk is valid.
        val emptyEof = ok(MlsGroupMetadataReader.importRead(reply("""{"offset":65536,"bytes":"","eof":true}""")))
        assertTrue(emptyEof.eof)
        assertEquals(0, emptyEof.bytes.size)

        // Negative controls for importRead: standard base64 `+`/`/`, padding `=`, invalid chars, bad length, non-bool eof.
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"ab+cd","eof":true}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"ab/cd","eof":true}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"AQID=","eof":true}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"not!base64","eof":true}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"A","eof":true}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"bytes":"AQID","eof":"yes"}""")) is CoreResult.Failure)
        assertTrue(MlsGroupMetadataReader.importRead(reply("""{"offset":0,"eof":true}""")) is CoreResult.Failure)
    }

    @Test fun groupInfoAndListParseWhenQuotaIsOmittedNullEmptyOrLegacy() {
        val absentQuotaInfo = """{"group_id":"g-absent","name":"No Quota","tier":1000,"members":3,"leaves":3,"agents":0,
            "approval":false,"my_role":"member","push":"all","catch_up":{"state":"idle","done":0,"total":0},
            "last_log_seq":4,"unread":0,"unread_mentions":0,"read_log_seq":4,"warnings":[]}"""
        val absent = ok(MlsGroupMetadataReader.info(reply(absentQuotaInfo)))
        assertEquals("g-absent", absent.groupId)
        assertNull(absent.quotaPost)
        assertNull(absent.quotaCommit)

        val nullQuotaInfo = """{"group_id":"g-null","name":"Null Quota","tier":1000,"members":3,"leaves":3,"agents":0,
            "approval":false,"my_role":"owner","push":"all","catch_up":{"state":"idle","done":0,"total":0},
            "quota":null,"last_log_seq":5,"unread":0,"unread_mentions":0,"read_log_seq":5,"warnings":[]}"""
        val nullQuota = ok(MlsGroupMetadataReader.info(reply(nullQuotaInfo)))
        assertEquals("g-null", nullQuota.groupId)
        assertNull(nullQuota.quotaPost)
        assertNull(nullQuota.quotaCommit)

        val emptyQuotaInfo = """{"group_id":"g-empty","name":"Empty Quota","quota":{},"warnings":[]}"""
        val emptyQuota = ok(MlsGroupMetadataReader.info(reply(emptyQuotaInfo)))
        assertEquals("g-empty", emptyQuota.groupId)
        assertNull(emptyQuota.quotaPost)
        assertNull(emptyQuota.quotaCommit)

        val nullBucketsInfo = """{"group_id":"g-null-buckets","name":"Null Buckets",
            "quota":{"post":null,"commit":null},"warnings":[]}"""
        val nullBuckets = ok(MlsGroupMetadataReader.info(reply(nullBucketsInfo)))
        assertEquals("g-null-buckets", nullBuckets.groupId)
        assertNull(nullBuckets.quotaPost)
        assertNull(nullBuckets.quotaCommit)

        val mixedList = """{"groups":[
            {"group_id":"g-1","name":"Absent"},
            {"group_id":"g-2","name":"Null","quota":null},
            {"group_id":"g-3","name":"Empty","quota":{}},
            {"group_id":"g-4","name":"Legacy","quota":{"post":{"limit":20,"remaining":1,"first_day":true},
                "commit":{"limit":16,"remaining":2,"first_day":16}}}
        ],"cursor":null}"""
        val list = ok(MlsGroupMetadataReader.list(reply(mixedList)))
        assertEquals(4, list.groups.size)
        assertNull(list.groups[0].quotaPost)
        assertNull(list.groups[0].quotaCommit)
        assertNull(list.groups[1].quotaPost)
        assertNull(list.groups[1].quotaCommit)
        assertNull(list.groups[2].quotaPost)
        assertNull(list.groups[2].quotaCommit)
        assertEquals(1L, list.groups[3].quotaPost?.remaining)
        assertEquals(2L, list.groups[3].quotaCommit?.remaining)

        val rateLimitedNoQuota = ok(
            MlsGroupMetadataReader.sent(reply("""{"post_id":"p1","state":"rate_limited","params":{}}""")),
        )
        assertEquals(MlsPostState.RateLimited(null, null), rateLimitedNoQuota.state)

        val rateLimitedNullLimit = ok(
            MlsGroupMetadataReader.sent(
                reply("""{"post_id":"p2","state":"rate_limited","params":{"limit":null,"bucket":"post"}}"""),
            ),
        )
        assertEquals(MlsPostState.RateLimited(null, "post"), rateLimitedNullLimit.state)
    }

    @Test fun cardPostsParseSurfaceRefAndSurfaceIdOnHistoryAndEventAndFailClosedWhenMissingOrBlank() {
        val history = ok(
            MlsGroupMetadataReader.history(
                reply(
                    """{"posts":[
                    {"log_seq":30,"post_id":"p-form","author":$author,"appended_at":1735000000000,"kind":"card",
                     "body":"{\"surfaceId\":\"qa_form_30\",\"fallbackText\":\"raw-must-not-be-read\"}",
                     "surface_ref":"ref-form-30","surface_id":"qa_form_30","state":"sent"},
                    {"log_seq":31,"post_id":"p-null","author":$author,"appended_at":1735000001000,"kind":"card",
                     "body":"{\"broken\":true","surface_ref":null,"surface_id":null,"state":"sent"},
                    {"log_seq":32,"post_id":"p-absent","author":$author,"appended_at":1735000002000,"kind":"card",
                     "body":"{}","state":"sent"},
                    {"log_seq":33,"post_id":"p-blank","author":$author,"appended_at":1735000003000,"kind":"card",
                     "body":"{}","surface_ref":"","surface_id":"   ","state":"sent"},
                    {"log_seq":34,"post_id":"p-text","author":$author,"appended_at":1735000004000,"kind":"text",
                     "body":"hello","surface_ref":"spoof-ref","surface_id":"spoof-id","state":"sent"}],
                    "floor_log_seq":1,"last_log_seq":34,"more":false}""",
                ),
            ),
        )
        assertEquals(5, history.posts.size)

        val validCard = history.posts[0]
        assertEquals(MlsPostKind.CARD, validCard.kind)
        assertEquals("ref-form-30", validCard.surfaceRef)
        assertEquals("qa_form_30", validCard.surfaceId)
        assertNull("Raw card_json body must never be decoded into text", validCard.text)
        assertFalse(validCard.toString().contains("ref-form-30"))
        assertFalse(validCard.toString().contains("qa_form_30"))

        // Negative controls: null, absent, and blank surface_ref / surface_id collapse to null.
        assertNull(history.posts[1].surfaceRef)
        assertNull(history.posts[1].surfaceId)
        assertNull(history.posts[2].surfaceRef)
        assertNull(history.posts[2].surfaceId)
        assertNull(history.posts[3].surfaceRef)
        assertNull(history.posts[3].surfaceId)
        // Non-card posts ignore surface_ref / surface_id.
        assertEquals("hello", history.posts[4].text)
        assertNull(history.posts[4].surfaceRef)
        assertNull(history.posts[4].surfaceId)

        // group.event kind == "post" with kind == "card": positive & negative controls.
        val liveCard = event(
            """{"method":"group.event","body":{"seq":40,"group_id":"g1","kind":"post","log_seq":35,
                "post":{"log_seq":35,"post_id":"p-live","author":$author,"appended_at":1735000005000,"kind":"card",
                "body":"{\"surfaceId\":\"qa_chart_35\"}","surface_ref":"ref-chart-35","surface_id":"qa_chart_35","state":"sent"}}}""",
        ) as MlsEventMetadata.Post
        assertEquals(MlsPostKind.CARD, liveCard.post.kind)
        assertEquals("ref-chart-35", liveCard.post.surfaceRef)
        assertEquals("qa_chart_35", liveCard.post.surfaceId)
        assertNull(liveCard.post.text)

        val liveBroken = event(
            """{"method":"group.event","body":{"seq":41,"group_id":"g1","kind":"post","log_seq":36,
                "post":{"log_seq":36,"post_id":"p-live-bad","author":$author,"appended_at":1735000006000,"kind":"card",
                "body":"{}","surface_ref":"   ","surface_id":null,"state":"sent"}}}""",
        ) as MlsEventMetadata.Post
        assertEquals(MlsPostKind.CARD, liveBroken.post.kind)
        assertNull(liveBroken.post.surfaceRef)
        assertNull(liveBroken.post.surfaceId)
    }

    @Test fun groupDescriptionParsesAcrossInfoListRefreshAndSettingsEventsWithNegativeControls() {
        val withDesc = ok(
            MlsGroupMetadataReader.info(
                reply("""{"group_id":"g1","name":"Core","description":"Line 1\nLine 2 • 群描述","my_role":"owner"}"""),
            ),
        )
        assertEquals("Line 1\nLine 2 • 群描述", withDesc.description)
        assertFalse(withDesc.toString().contains("Line 1"))

        val withoutDesc = ok(MlsGroupMetadataReader.info(reply("""{"group_id":"g2","name":"Legacy"}""")))
        assertEquals("", withoutDesc.description)

        val listPage = ok(
            MlsGroupMetadataReader.list(
                reply(
                    """{"groups":[
                        {"group_id":"g1","name":"Core","description":"Multiline\ndesc"},
                        {"group_id":"g2","name":"NoDesc"}
                    ]}""",
                ),
            ),
        )
        assertEquals("Multiline\ndesc", listPage.groups[0].description)
        assertEquals("", listPage.groups[1].description)

        val refreshed = ok(
            MlsGroupMetadataReader.refreshed(
                reply(
                    """{"groups":[
                        {"group_id":"g1","last_log_seq":10,"new_posts":1,"description":"Refreshed\ndesc"},
                        {"group_id":"g2","last_log_seq":5,"new_posts":0}
                    ]}""",
                ),
            ),
        )
        assertEquals("Refreshed\ndesc", refreshed[0].description)
        assertNull(refreshed[1].description)

        // group.event kind == "settings": updated description, cleared description (""), and omitted description (null).
        val updatedEv = event(
            """{"body":{"group_id":"g1","kind":"settings","log_seq":30,"body":{"description":"Rule 1\nRule 2"}}}""",
        ) as MlsEventMetadata.Service
        assertEquals("Rule 1\nRule 2", updatedEv.post.settings?.description)

        val clearedEv = event(
            """{"body":{"group_id":"g1","kind":"settings","log_seq":31,"body":{"description":""}}}""",
        ) as MlsEventMetadata.Service
        assertEquals("", clearedEv.post.settings?.description)

        // Negative control: rename-only settings event MUST keep settings.description == null (never conflate with "" clear).
        val renameOnlyEv = event(
            """{"body":{"group_id":"g1","kind":"settings","log_seq":32,"body":{"name":"New Name"}}}""",
        ) as MlsEventMetadata.Service
        assertEquals("New Name", renameOnlyEv.post.settings?.name)
        assertNull(renameOnlyEv.post.settings?.description)
    }
}
