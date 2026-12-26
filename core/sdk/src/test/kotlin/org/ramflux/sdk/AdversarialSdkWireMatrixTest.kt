// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdversarialSdkWireMatrixTest {

    @Test
    fun permissionMetadataDecodesTaskRemoteApprovalsAndPrxBridgeBindingsAndFailsClosedOnMalformedInput() {
        val raw = (
            """{"grants":[],"approvals":[""" +
                """{"approval_id":"task_approval_pkt1","id":"task_approval_pkt1","server_id":"ramflux-prx-bridge",""" +
                """"tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval",""" +
                """"capability":"external_tool_invoke","confirmation_mode":"task_requester","status":"pending",""" +
                """"expires_at":1950000000,"conversation_id":"dm:agent-conv-1","decision_id":"native-appr-1",""" +
                """"grant_id":"grant_native-appr-1","task_binding":{"conversation_id":"dm:agent-conv-1",""" +
                """"task_id":"prx-task-1","step_id":"approval","opening_revision":9,"requester":"human-root",""" +
                """"assignee":"agent-root","executor_device_id":"desk-1"},"details":{"arguments_hash":"arg-hash-1",""" +
                """"requested_grant_id":"grant_native-appr-1","arguments":{"decision_id":"remote-prx-id",""" +
                """"pending_tool":"bash.exec","arguments_summary":{"conversation_id":"dm:agent-conv-1",""" +
                """"pending_tool":"bash.exec","risk":"high"}}}},""" +
                """{"approval_id":"native-appr-2","server_id":"ramflux-prx-bridge","tool_name":"prx_pending_approval",""" +
                """"capability":"external_tool_invoke","confirmation_mode":"attended_local","status":"pending",""" +
                """"expires_at":1950000000,"details":{"arguments_hash":"arg-hash-2","requested_grant_id":"grant_2",""" +
                """"arguments":{"pending_tool":"fs.write","arguments_summary":{"conversation_id":"dm:agent-conv-2",""" +
                """"pending_tool":"fs.write"}}}}""" +
                """]}"""
            ).toByteArray()
        val decoded = (PermissionMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertTrue(raw.all { it == 0.toByte() })
        assertEquals(2, decoded.size)

        val remoteTask = decoded[0]
        assertEquals(PermissionDisplayKind.APPROVAL, remoteTask.kind)
        assertEquals("task_approval_pkt1", remoteTask.reference)
        assertEquals("bash.exec", remoteTask.tool)
        assertNull(remoteTask.server)
        assertEquals("native-appr-1", remoteTask.decision)
        assertEquals("grant_native-appr-1", remoteTask.grant)
        assertEquals("dm:agent-conv-1", remoteTask.conversation)
        assertEquals("prx-task-1", remoteTask.task)
        assertEquals("approval", remoteTask.step)
        assertEquals(9uL, remoteTask.openingRevision)
        assertEquals("human-root", remoteTask.requester)
        assertEquals("agent-root", remoteTask.assignee)
        assertEquals("desk-1", remoteTask.executor)
        assertEquals("task_requester", remoteTask.confirmation)

        val localPrx = decoded[1]
        assertEquals("native-appr-2", localPrx.reference)
        assertEquals("fs.write", localPrx.tool)
        assertEquals("dm:agent-conv-2", localPrx.conversation)
        assertEquals("grant_2", localPrx.grant)
        assertNull(localPrx.task)
        assertEquals("attended_local", localPrx.confirmation)

        // Negative control: negative expires_at or duplicate approval ids must fail closed.
        val dupRaw = (
            """{"grants":[],"approvals":[""" +
                """{"approval_id":"dup","server_id":"s","tool_name":"t","capability":"c","status":"pending","expires_at":100},""" +
                """{"approval_id":"dup","server_id":"s","tool_name":"t","capability":"c","status":"pending","expires_at":100}""" +
                """]}"""
            ).toByteArray()
        assertTrue(PermissionMetadataReader.read(SecretReply(SecretBytes.take(dupRaw))) is CoreResult.Failure)
        assertTrue(dupRaw.all { it == 0.toByte() })
    }

    @Test
    fun messageHistorySignalDecodesAgentProgressAndAsyncSendChangedAndRejectsInvalidControlFrames() {
        val progressRaw = (
            """{"method":"agent.progress","body":{"conversation_id":"dm:dZJZneH8KvI1gUEhTdk_GFxprXrAMZGXppGU8nEXBI4",""" +
                """"run_id":"run-99","idx":2,"kind":"tool","state":"thinking","tool":"cargo test",""" +
                """"task_id":"turn-99.cargo_test-1","turn_id":"turn-99","agent":"agent-anchor-1"}}"""
            ).toByteArray()
        val progressSig = MessageHistoryMetadataReader.signal(SecretReply(SecretBytes.take(progressRaw)), 1_760_000_000_000L)
        assertTrue(progressRaw.all { it == 0.toByte() })
        assertTrue(progressSig.transient)
        val progress = progressSig.agentProgress
        assertNotNull(progress)
        assertEquals("dm:dZJZneH8KvI1gUEhTdk_GFxprXrAMZGXppGU8nEXBI4", progress?.conversationId)
        assertEquals("run-99", progress?.runId)
        assertEquals("tool", progress?.kind)
        assertEquals("cargo test", progress?.tool)
        assertEquals("turn-99.cargo_test-1", progress?.taskId)
        assertEquals("turn-99", progress?.turnId)

        // Negative control: unknown kind or control char in tool drops invalid field/progress without crashing stream.
        val badKindRaw = """{"method":"agent.progress","body":{"conversation_id":"dm:1","run_id":"r","kind":"bogus"}}""".toByteArray()
        val badKindSig = MessageHistoryMetadataReader.signal(SecretReply(SecretBytes.take(badKindRaw)), 0L)
        assertNull(badKindSig.agentProgress)
        assertTrue(badKindSig.transient)

        val controlToolRaw = (
            """{"method":"agent.progress","body":{"conversation_id":"dm:1","run_id":"r","kind":"tool","tool":"bad\u0007tool"}}"""
            ).toByteArray()
        val controlToolSig = MessageHistoryMetadataReader.signal(SecretReply(SecretBytes.take(controlToolRaw)), 0L)
        assertNotNull(controlToolSig.agentProgress)
        assertNull(controlToolSig.agentProgress?.tool)

        // Async send.changed where sealed wire message_id != client_message_id.
        val sendChangedRaw = (
            """{"method":"conversation.send.changed","body":{"operation_id":"op-1","client_message_id":"cmi-1",""" +
                """"conversation_id":"dm:1","delivery_state":"submitted","message_id":"wire-msg-1","deliveries":[]}}"""
            ).toByteArray()
        val sendSig = MessageHistoryMetadataReader.signal(SecretReply(SecretBytes.take(sendChangedRaw)), 0L)
        assertEquals("cmi-1", sendSig.sendChanged?.clientMessageId)
        assertEquals("wire-msg-1", sendSig.sendChanged?.messageId)
        assertFalse(sendSig.sendChanged?.clientMessageId == sendSig.sendChanged?.messageId)
    }

    @Test
    fun conversationDirectoryMetadataDropsZeroEpochAndPreservesSignedAndMillisecondTimestamps() {
        val raw = (
            """{"conversations":[""" +
                """{"id":"c-zero","title":"Zero","unread_count":0,"archived":false,""" +
                """"hidden":false,"is_unread":false,"last_activity":0},""" +
                """{"id":"c-neg","title":"Neg","unread_count":0,"archived":false,""" +
                """"hidden":false,"is_unread":false,"last_activity":-1},""" +
                """{"id":"c-ms","title":"Ms","unread_count":1,"archived":false,""" +
                """"hidden":false,"is_unread":true,"last_activity":1766000000123}""" +
                """],"next_cursor":null}"""
            ).toByteArray()
        val page = (ConversationDirectoryMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertNull(page.rows[0].lastActivity)
        assertEquals(-1L, page.rows[1].lastActivity)
        assertEquals(1_766_000_000L, page.rows[2].lastActivity)
    }

    @Test
    fun bugR908VerbatimMlsGroupEventSchemasParseBothBusWrappedAndRawAndRejectMalformedFrames() {
        fun decode(json: String): MlsEventMetadata? {
            val bytes = json.toByteArray()
            val parsed = MlsGroupMetadataReader.event(SecretReply(SecretBytes.take(bytes)))
            assertTrue("SecretReply must wipe event bytes after decode", bytes.all { it == 0.toByte() })
            return parsed
        }
        fun busWrap(seq: Long, eventJson: String): String =
            """{"bus_protocol":"ramflux.local_bus.v1","kind":"event","method":"group.event",""" +
                """"account_id":"a","subscription_generation":1,"seq":$seq,"body":$eventJson}"""

        // 1. Verbatim `"reaction"` (`mutation.rs:512-519`): no top-level log_seq, no is_me/by object, has actor + body.log_seq + reactions.
        val reactionRaw = """{"kind":"reaction","group_id":"<GID>","body":{"post_id":"<PID>","token":"👍","remove":false,""" +
            """"actor":"<ACTOR_ANCHOR_STRING>","log_seq":12,"reactions":[{"token":"👍","count":1,"mine":true,"by":["<ANCHOR>"]}]}}"""
        for ((seqExpected, payload) in listOf(null to reactionRaw, 91L to busWrap(91L, reactionRaw))) {
            val ev = decode(payload) as MlsEventMetadata.Reaction
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals("<PID>", ev.postId)
            assertEquals("👍", ev.token)
            assertFalse(ev.remove)
            assertEquals("<ACTOR_ANCHOR_STRING>", ev.actor)
            assertEquals(12L, ev.logSeq)
            assertEquals(listOf(MlsReactionMetadata("👍", 1L, true, listOf("<ANCHOR>"))), ev.reactions)
        }

        // 2. Verbatim `"post_edited"` (`mutation.rs:505-510`): revision=1, log_seq inside body.
        val editedRaw = """{"kind":"post_edited","group_id":"<GID>","body":{"post_id":"<PID>",""" +
            """"text":"edited body","revision":1,"edited_at":1798000000123,"log_seq":15}}"""
        for ((seqExpected, payload) in listOf(null to editedRaw, 92L to busWrap(92L, editedRaw))) {
            val ev = decode(payload) as MlsEventMetadata.PostEdited
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals("<PID>", ev.postId)
            assertEquals("edited body", ev.text)
            assertEquals(1L, ev.revision)
            assertEquals(1_798_000_000_123L, ev.editedAt)
            assertEquals(15L, ev.logSeq)
        }

        // 3. Verbatim `"post_deleted"` (`events.rs:157-177`): top-level post_id, post_log_seq, log_seq.
        val deletedRaw = """{"kind":"post_deleted","group_id":"<GID>","post_id":"<PID>","post_log_seq":10,"log_seq":16}"""
        for ((seqExpected, payload) in listOf(null to deletedRaw, 93L to busWrap(93L, deletedRaw))) {
            val ev = decode(payload) as MlsEventMetadata.PostDeleted
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals("<PID>", ev.postId)
            assertEquals(10L, ev.postLogSeq)
            assertEquals(16L, ev.logSeq)
        }

        // 4. Verbatim `"post"` with `reply_to`: nested post object with body + reply_to + log_seq.
        val postRaw = """{"kind":"post","group_id":"<GID>","post":{"kind":"text","post_id":"<PID>",""" +
            """"body":"reply hello","reply_to":"<TARGET_PID>","log_seq":11,"appended_at":1798000000000,""" +
            """"author":{"anchor":"a-peer","display":"QA-B","ai_flag":false,"is_me":false}}}"""
        for ((seqExpected, payload) in listOf(null to postRaw, 94L to busWrap(94L, postRaw))) {
            val ev = decode(payload) as MlsEventMetadata.Post
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals("<PID>", ev.post.postId)
            assertEquals("reply hello", ev.post.text)
            assertEquals("<TARGET_PID>", ev.post.replyTo)
            assertEquals(11L, ev.post.logSeq)
            assertEquals(MlsPostState.Sent(11L), ev.post.state)
        }

        // 5. Verbatim `"membership"` & `"settings"` (no post_id, including empty anchor before roster resolution).
        val membershipRaw = """{"kind":"membership","group_id":"<GID>","log_seq":4,"body":{"changes":[""" +
            """{"change":"joined","anchor":"a-bob","display":"Bob","ai_flag":false,"is_me":false},""" +
            """{"change":"device_added","anchor":"","display":null,"ai_flag":false,"is_me":false}],""" +
            """"by":{"anchor":"a-admin","display":"Admin","ai_flag":false,"is_me":true}}}"""
        for ((seqExpected, payload) in listOf(null to membershipRaw, 95L to busWrap(95L, membershipRaw))) {
            val ev = decode(payload) as MlsEventMetadata.Service
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals(MlsPostKind.MEMBERSHIP, ev.post.kind)
            assertEquals(4L, ev.post.logSeq)
            assertEquals("", ev.post.postId)
            assertEquals(listOf(MlsChangeKind.JOINED, MlsChangeKind.DEVICE_ADDED), ev.post.changes.map { it.change })
            assertEquals(listOf("a-bob", ""), ev.post.changes.map { it.anchor })
            assertEquals("a-admin", ev.post.by?.anchor)
        }

        val settingsRaw = """{"kind":"settings","group_id":"<GID>","log_seq":5,"body":{"name":"Ops Room","approval":true,""" +
            """"by":{"anchor":"a-admin","display":"Admin","ai_flag":false,"is_me":true}}}"""
        for ((seqExpected, payload) in listOf(null to settingsRaw, 96L to busWrap(96L, settingsRaw))) {
            val ev = decode(payload) as MlsEventMetadata.Service
            assertEquals("<GID>", ev.groupId)
            assertEquals(seqExpected, ev.seq)
            assertEquals(MlsPostKind.SETTINGS, ev.post.kind)
            assertEquals(5L, ev.post.logSeq)
            assertEquals("Ops Room", ev.post.settings?.name)
            assertEquals(true, ev.post.settings?.approval)
            assertEquals("a-admin", ev.post.by?.anchor)
        }

        // Negative controls: missing required post_id on reaction/post_edited/post_deleted or wrong method topic must return null.
        assertNull(decode("""{"kind":"reaction","group_id":"<GID>","body":{"token":"👍","remove":false,"log_seq":12,"reactions":[]}}"""))
        assertNull(decode("""{"kind":"post_edited","group_id":"<GID>","body":{"text":"no id","revision":1,"log_seq":15}}"""))
        assertNull(decode("""{"kind":"post_deleted","group_id":"<GID>","post_log_seq":10,"log_seq":16}"""))
        assertNull(decode("""{"method":"conversation.changed","seq":99,"body":$reactionRaw}"""))
    }

    @Test
    fun round15SdkWireMatrixCoversMlsAttachmentCaptionsAiMarkersUnsupportedHiddenRowsAndTaskTimestamps() {
        // 1. MLS `kind: "attachment"` posts carry string `body` captions on the wire.
        val mlsHistoryRaw = (
            """{"posts":[""" +
                """{"kind":"attachment","post_id":"att-str","log_seq":21,"appended_at":1798198700000,""" +
                """"body":"R15-CAPTION-IMG","author":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true},""" +
                """"media":[{"index":0,"kind":"image","mime":"image/png","file_name":"cap.png","plaintext_length":1024}]},""" +
                """{"kind":"attachment","post_id":"att-obj","log_seq":22,"appended_at":1798198701000,""" +
                """"body":{"caption":"R15-OBJ-CAPTION"},"author":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true},""" +
                """"media":[{"index":0,"kind":"video","mime":"video/mp4","file_name":"clip.mp4","plaintext_length":2048}]},""" +
                """{"kind":"attachment","post_id":"att-empty","log_seq":23,"appended_at":1798198702000,""" +
                """"body":"","author":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true},""" +
                """"media":[{"index":0,"kind":"file","mime":"application/pdf","file_name":"doc.pdf","plaintext_length":4096}]}""" +
                """],"more":false,"floor_log_seq":1}"""
            ).toByteArray()
        val mlsHistory = (MlsGroupMetadataReader.history(SecretReply(SecretBytes.take(mlsHistoryRaw))) as CoreResult.Success).value
        assertEquals(3, mlsHistory.posts.size)
        assertEquals("R15-CAPTION-IMG", mlsHistory.posts[0].text)
        assertEquals("R15-OBJ-CAPTION", mlsHistory.posts[1].text)
        // Negative control: empty string `body` on attachment post produces null caption.
        assertNull(mlsHistory.posts[2].text)

        // 2. ContactDirectoryMetadataReader recognizes live Core `ai_flag` and `kind_verified + kind_asserted`.
        val contactsRaw = (
            """{"contacts":[""" +
                """{"link_id":"l-ai-flag","principal_id":"rfp1bot","display_name":"QA-Bot-R4","state":"accepted",""" +
                """"blocked":false,"verified":true,"root_commitment":"root-bot","ai_flag":true,"kind_asserted":"headless_ai","kind_verified":true},""" +
                """{"link_id":"l-ai-kind","principal_id":"rfp1bot2","display_name":"Agent-2","state":"accepted",""" +
                """"blocked":false,"verified":true,"root_commitment":"root-bot2","kind_asserted":"headless_ai","kind_verified":true},""" +
                """{"link_id":"l-spoof","principal_id":"rfp1spoof","display_name":"Spoof","state":"accepted",""" +
                """"blocked":false,"verified":false,"root_commitment":"root-spoof","ai_flag":false,"kind_asserted":"headless_ai","kind_verified":false}""" +
                """]}"""
            ).toByteArray()
        val contacts = kotlinx.coroutines.runBlocking {
            (ContactDirectoryMetadataReader.contacts(SecretReply(SecretBytes.take(contactsRaw))) as CoreResult.Success).value
        }
        assertTrue(contacts.first { it.principal == "rfp1bot" }.ai)
        assertTrue(contacts.first { it.principal == "rfp1bot2" }.ai)
        // Negative control: unverified `kind_asserted: "headless_ai"` with `kind_verified: false, ai_flag: false` MUST stay ai = false!
        assertFalse(contacts.first { it.principal == "rfp1spoof" }.ai)

        // 3. Internal `"unsupported"` frames are hidden from timeline bubbles while advancing `trailingPeerReadId`,
        // whereas unknown future kinds (`"future-kind"`) still render placeholder rows (negative control).
        // Note: Core `message.read` orders `messages[]` newest-first!
        val dmRaw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"dm:bot","messages":[""" +
                """{"id":"m-unsup-tail","conversation_id":"dm:bot","sender_device_id":"bot-dev","device_sequence":4,""" +
                """"kind":"unsupported","state":"unsupported","is_own":false,"created_at":1798198710},""" +
                """{"id":"m-future-3","conversation_id":"dm:bot","sender_device_id":"bot-dev","device_sequence":3,""" +
                """"kind":"future-kind","state":"delivered","is_own":false,"created_at":1798198706},""" +
                """{"id":"m-unsup-2","conversation_id":"dm:bot","sender_device_id":"bot-dev","device_sequence":2,""" +
                """"kind":"unsupported","state":"unsupported","is_own":false,"created_at":1798198705},""" +
                """{"id":"m-text-1","conversation_id":"dm:bot","sender_device_id":"bot-dev","device_sequence":1,""" +
                """"kind":"text","state":"delivered","is_own":false,"created_at":1798198700,"content":{"message":{"text":"Hello"}}}""" +
                """],"next_before":null}"""
            ).toByteArray()
        val dmPage = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(dmRaw))) as CoreResult.Success).value
        assertEquals(listOf("m-future-3", "m-text-1"), dmPage.rows.map { it.id })
        assertTrue((dmPage.rows.first { it.id == "m-future-3" } as MessageHistoryEntry).placeholder)
        assertEquals("m-unsup-tail", dmPage.trailingPeerReadId)

        // 4. TaskMetadataReader decodes Unix-second and Unix-millisecond `created_at` normalized to seconds.
        val tasksRaw = (
            """{"tasks":[""" +
                """{"task_id":"t-sec","conversation_id":"dm:bot","version":1,"title":"Sec Task","state":"done",""" +
                """"requester":"r-me","assignee":"r-bot","created_at":1798198710,"steps":[]},""" +
                """{"task_id":"t-ms","conversation_id":"dm:bot","version":1,"title":"Ms Task","state":"running",""" +
                """"requester":"r-me","assignee":"r-bot","created_at":1798198720000,"steps":[]}""" +
                """],"next_cursor":null}"""
            ).toByteArray()
        val taskPage = (TaskMetadataReader.page(SecretReply(SecretBytes.take(tasksRaw))) as CoreResult.Success).value
        assertEquals(1_798_198_710L, taskPage.rows[0].createdAt)
        assertEquals(1_798_198_720L, taskPage.rows[1].createdAt)
    }
}
