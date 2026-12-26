// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk
import org.junit.Assert.*
import org.junit.Test

class MessageHistoryMetadataTest {
    @Test fun publishedMixedTimelinePreservesOrderAndConvertsDisplayTime() {
        val raw = page(
            message("one", 10_000, """"text":"approved","author":{"device_id":"peer"}"""),
            call(11_000),
            tombstone(12_000),
        )
        val rows = read(raw)
        assertEquals(listOf("one", "call", "deleted"), rows.map { it.id })
        assertEquals(listOf(10L, 11L, 12L), rows.map { it.createdAt })
        assertEquals(listOf(10_000L, 11_000L, 12_000L), rows.map { it.hlcMs })
        assertTrue(rows[1] is CallHistoryEntry)
        assertFalse((rows[1] as CallHistoryEntry).own)
        assertNull((rows[2] as MessageHistoryEntry).text)
        assertNull((rows[2] as MessageHistoryEntry).sender)
        assertTrue(raw.all { it == 0.toByte() })
    }

    @Test fun callHistoryPreservesOwnDirection() {
        val raw = page(
            """{"id":"call-in","conversation_id":"c","kind":"call","is_own":false,"hlc_ms":1000}""",
            """{"id":"call-out","conversation_id":"c","kind":"call","is_own":true,"hlc_ms":2000}""",
        )
        val rows = read(raw)
        assertFalse((rows[0] as CallHistoryEntry).own)
        assertTrue((rows[1] as CallHistoryEntry).own)
    }

    @Test fun millisTimestampBecomesEpochSecondsAndUnknownKindStaysOnThePage() {
        val raw = page(
            message(
                "one",
                1_700_000_000_000,
                """"text":"approved","device_sequence":"00000000000000000001","author":{"device_id":"peer"}""",
            ),
            """{"id":"future","conversation_id":"c","kind":"future-kind","hlc_ms":10,"text":"hidden-kind"}""",
        )
        val rows = read(raw)
        assertEquals(1_700_000_000L, rows.first().createdAt)
        val placeholder = rows.last() as MessageHistoryEntry
        assertTrue(placeholder.placeholder)
        assertNull(placeholder.text)
        assertFalse(rows.toString().contains("hidden-kind"))
        assertFalse(rows.toString().contains("approved"))
    }

    @Test fun serviceEditReplyReactionAndReceiptRenderWithoutHiddenRows() {
        val raw = page(
            """{"id":"edit-1","conversation_id":"c","kind":"edit","revision":2,""" +
                """"content":{"edit":{"target":{"id":"one"},"revision":"2","replacement":{"text":"edited"}}}}""",
            message(
                "one",
                10,
                """"is_own":true,"text":"old","revision":0,"author":{"device_id":"self"},""" +
                    """"reactions":[{"token":"+","count":1}],"receipts":[{"device_id":"self","state":"read"}]""",
            ),
            message(
                "two",
                11,
                """"text":"reply","author":{"device_id":"peer"},"content":{"message":{"text":"reply","replyTo":{"id":"one"}}}""",
            ),
            """{"id":"svc","conversation_id":"c","kind":"service","state":"content","hlc_ms":12,"text":"member joined"}""",
        )
        val rows = read(raw)
        assertEquals(listOf("one", "two", "svc"), rows.map { it.id })
        val edited = rows[0] as MessageHistoryEntry
        assertEquals("edited", edited.text)
        assertTrue(edited.edited)
        assertEquals("+", edited.reactions.single().token)
        assertFalse(edited.reactions.single().mine)
        assertEquals("read", edited.receipts.single().state)
        val reply = rows[1] as MessageHistoryEntry
        assertEquals("edited", reply.replyPreview)
        assertEquals("member joined", (rows[2] as MessageHistoryEntry).text)
        assertTrue((rows[2] as MessageHistoryEntry).service)
    }

    @Test fun reactionsParseMineFlagsAndKeepPeerOnlyFalse() {
        val raw = page(
            message(
                "rx-row",
                15_000,
                """"text":"hi","author":{"device_id":"peer"},""" +
                    """"reactions":[{"token":"👍","count":2,"mine":true},{"token":"🔥","count":1,"is_me":true},{"token":"❤️","count":1,"mine":false}]""",
            ),
        )
        val entry = read(raw).single() as MessageHistoryEntry
        assertEquals(
            listOf(
                TimelineReaction("👍", 2, mine = true),
                TimelineReaction("🔥", 1, mine = true),
                TimelineReaction("❤️", 1, mine = false),
            ),
            entry.reactions,
        )
    }

    @Test fun erasureAndBadSequencePlaceholderDoNotFailAValidSibling() {
        val raw = page(
            message("one", 10, """"text":"approved","author":{"device_id":"peer"}"""),
            """{"id":"gone","conversation_id":"c","kind":"message","state":"content","hlc_ms":11,""" +
                """"erasure":{"scope":"everyone"},"text":"must-hide","author":{"device_id":"must-hide"}}""",
            """{"id":"bad-seq","conversation_id":"c","kind":"message","state":"content",""" +
                """"hlc_ms":12,"device_sequence":1,"text":"must-hide"}""",
        )
        val rows = read(raw)
        assertEquals("approved", (rows[0] as MessageHistoryEntry).text)
        assertTrue((rows[1] as MessageHistoryEntry).deleted)
        assertNull((rows[1] as MessageHistoryEntry).sender)
        assertTrue((rows[2] as MessageHistoryEntry).placeholder)
        assertNull((rows[2] as MessageHistoryEntry).text)
    }

    @Test fun badSchemaAndDuplicateNormalizedIdsFailClosedAndZeroize() {
        val schema = """{"schema":"other","conversation_id":"c","messages":[]}""".toByteArray()
        assertTrue(MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(schema))) is CoreResult.Failure)
        assertTrue(schema.all { it == 0.toByte() })
        val invalid = page(
            message("ab+c", 10, """"text":"approved""""),
            message("ab-c", 11, """"text":"other""""),
        )
        assertTrue(MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(invalid))) is CoreResult.Failure)
        assertTrue(invalid.all { it == 0.toByte() })
    }

    @Test fun deliveryRecognizesPartialAndTypingDoesNotFail() {
        val partial = (
            """{"message_id":"m","conversation_id":"c","delivery_state":"submitted",""" +
                """"deliveries":[{"state":"submitted"},{"state":"failed"}]}"""
            ).toByteArray()
        val decoded = MessageHistoryMetadataReader.delivery(SecretReply(SecretBytes.take(partial)), "c", "m")
        val delivery = (decoded as CoreResult.Success).value
        assertTrue(delivery.partial)
        assertTrue(partial.all { it == 0.toByte() })
    }

    @Test fun transientEventUsesBodyConversationAndFiltersAccountGeneration() {
        val now = 1_700_000_000_000L
        val shown = typingOf("acct", 7u, "c", active = true, expiresAt = "1700000005", now)
        assertEquals("c", shown?.conversationId)
        assertEquals(true, shown?.active)
        assertEquals(1_700_000_005_000L, shown?.expiresAtMs)
        assertNull(filtered("acct", 7u, "other", 7u))
        assertNull(filtered("acct", 7u, "acct", 8u))
        assertEquals(false, typingOf("acct", 7u, "c", active = null, expiresAt = "1700000005", now)?.active)
        assertEquals(false, typingOf("acct", 7u, "c", active = true, expiresAt = "1699999999", now)?.active)
        assertEquals("other", typingOf("acct", 7u, "other", active = true, expiresAt = "1700000005", now)?.conversationId)
        val guessed = event("acct", "7", update("c", true, "1700000005"), "guess")
        val accepted = ReplyCodec.decodeEvent(NativeReply(0, guessed), "acct", 7u) as CoreResult.Success
        val secret = checkNotNull(accepted.value)
        assertEquals("c", MessageHistoryMetadataReader.peerTyping(secret, now)?.conversationId)
        val bare = update("c", true, "1700000005").toByteArray()
        assertNull(MessageHistoryMetadataReader.peerTyping(SecretReply(SecretBytes.take(bare)), now))
        val message = event("acct", "7", """{"identity":{"conversationId":"c"},"content":{"message":{"text":"hi"}}}""")
        val delivered = ReplyCodec.decodeEvent(NativeReply(0, message), "acct", 7u) as CoreResult.Success
        assertNull(MessageHistoryMetadataReader.peerTyping(checkNotNull(delivered.value), now))
    }

    @Test fun aPrxHistoryEraseStepIsReadAndAnOutOfRangeAttemptIsIgnored() {
        fun signal(body: String): EventSignal {
            val frame = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f","kind":"event","request_id":"","account_id":"acct",""" +
                    """"sdk_api":"prx","method":"prx.history.erase.changed","body":$body,"subscription_generation":"7"}"""
                ).toByteArray()
            val secret = checkNotNull((ReplyCodec.decodeEvent(NativeReply(0, frame), "acct", 7u) as CoreResult.Success).value)
            return MessageHistoryMetadataReader.signal(secret, 0)
        }
        assertEquals(
            HistoryErase("c", "agent", 3, HistoryErase.FAILED_FINAL),
            signal("""{"conversation_id":"c","agent_id":"agent","attempt":3,"state":"failed_final"}""").erase
        )
        assertEquals(HistoryErase("c", null, 1, HistoryErase.IN_PROGRESS), signal("""{"conversation_id":"c","agent_id":null,"attempt":1,"state":"in_progress"}""").erase)
        assertNull(signal("""{"conversation_id":"c","agent_id":null,"attempt":9,"state":"completed"}""").erase)
        assertNull(signal("""{"conversation_id":"c","agent_id":null,"attempt":1,"state":"unknown"}""").erase)
    }

    @Test fun asyncPendingSendDeliveryAndSendChangedEventsParseExactWirePayloads() {
        // Async conversation.send pending response.
        val pendingRaw = (
            """{"client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a","deliveries":[],""" +
                """"delivery_state":"pending","message_id":null,"reason":"submitting"}"""
            ).toByteArray()
        val pending = (MessageHistoryMetadataReader.delivery(SecretReply(SecretBytes.take(pendingRaw)), "dm:OXhDd7a", null) as CoreResult.Success).value
        assertEquals("pending", pending.state)
        assertNull(pending.messageId)
        assertEquals("VT3bvEhz", pending.clientMessageId)
        assertEquals("submitting", pending.reason)
        assertFalse(pending.partial)
        assertTrue(pendingRaw.all { it == 0.toByte() })

        // Sync submitted with null message_id still fails closed.
        val badSubmitted = """{"conversation_id":"dm:OXhDd7a","delivery_state":"submitted","message_id":null}""".toByteArray()
        assertTrue(MessageHistoryMetadataReader.delivery(SecretReply(SecretBytes.take(badSubmitted)), "dm:OXhDd7a", null) is CoreResult.Failure)

        // Failed delivery with null message_id, error_code, and submitting target row.
        val failedRaw = (
            """{"conversation_id":"dm:OXhDd7a","delivery_state":"failed","message_id":null,"error_code":"expired",""" +
                """"deliveries":[{"target":"device-_","state":"submitting","error_code":"NetworkingPending"}]}"""
            ).toByteArray()
        val failed = (MessageHistoryMetadataReader.delivery(SecretReply(SecretBytes.take(failedRaw)), "dm:OXhDd7a", null) as CoreResult.Success).value
        assertEquals("failed", failed.state)
        assertNull(failed.messageId)
        assertEquals("expired", failed.errorCode)
        assertFalse(failed.partial)

        // Exact captured conversation.send.changed events.
        fun sendChangedSignal(body: String): SendChanged? {
            val frame = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f","kind":"event","request_id":"","account_id":"acct",""" +
                    """"method":"conversation.send.changed","sdk_api":"stream","seq":55,"at":1796825096,""" +
                    """"body":$body,"subscription_generation":"7"}"""
                ).toByteArray()
            val secret = checkNotNull((ReplyCodec.decodeEvent(NativeReply(0, frame), "acct", 7u) as CoreResult.Success).value)
            return MessageHistoryMetadataReader.signal(secret, 0).sendChanged
        }

        val submitted = checkNotNull(
            sendChangedSignal(
                """{"operation_id":"lat-a48e","client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a",""" +
                    """"delivery_state":"submitted","message_id":"n7TX9YtG",""" +
                    """"deliveries":[{"target":"device-_","state":"submitted","message_id":"n7TX9YtG"},""" +
                    """{"target":"tvNmi-8A","state":"submitted","message_id":"n7TX9YtG"}]}"""
            )
        )
        assertEquals("lat-a48e", submitted.operationId)
        assertEquals("VT3bvEhz", submitted.clientMessageId)
        assertEquals("dm:OXhDd7a", submitted.conversationId)
        assertEquals(SendChanged.SUBMITTED, submitted.deliveryState)
        assertEquals("n7TX9YtG", submitted.messageId)
        assertFalse(submitted.partial)
        assertEquals(2, submitted.deliveries.size)
        assertFalse(submitted.toString().contains("n7TX9YtG"))

        val parked = checkNotNull(
            sendChangedSignal(
                """{"operation_id":"lat-a48e","client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a",""" +
                    """"delivery_state":"pending","message_id":null,"reason":"awaiting_device_add","deliveries":[]}"""
            )
        )
        assertEquals(SendChanged.PENDING, parked.deliveryState)
        assertEquals("awaiting_device_add", parked.reason)
        assertNull(parked.messageId)

        val asyncFailed = checkNotNull(
            sendChangedSignal(
                """{"operation_id":"lat-a48e","client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a",""" +
                    """"delivery_state":"failed","message_id":null,"error_code":"NetworkingPending",""" +
                    """"deliveries":[{"target":"device-_","state":"submitting","error_code":"NetworkingPending"}]}"""
            )
        )
        assertEquals(SendChanged.FAILED, asyncFailed.deliveryState)
        assertEquals("NetworkingPending", asyncFailed.errorCode)
        assertEquals("submitting", asyncFailed.deliveries.single().state)
        assertEquals("NetworkingPending", asyncFailed.deliveries.single().errorCode)
    }

    @Test fun sendStatusReaderHandlesCompletedAndFailedPhasesCleanly() {
        val completedRaw = (
            """{"phase":"completed","delivered":true,"effects":"submitted","message_id":"n7TX9YtG",""" +
                """"cancelled":false,"attachments":[]}"""
            ).toByteArray()
        val completed = (SendStatusMetadataReader.status(SecretReply(SecretBytes.take(completedRaw))) as CoreResult.Success).value
        assertEquals("completed", completed.phase)
        assertEquals(true, completed.delivered)
        assertEquals("submitted", completed.effects)
        assertEquals("n7TX9YtG", completed.messageId)
        assertFalse(completed.cancelled)
        assertTrue(completed.isCompleted)
        assertFalse(completed.isFailed)
        assertTrue(completedRaw.all { it == 0.toByte() })

        val failedRaw = (
            """{"phase":"failed","delivered":false,"effects":"none","message_id":null,"cancelled":false,"attachments":[]}"""
            ).toByteArray()
        val failed = (SendStatusMetadataReader.status(SecretReply(SecretBytes.take(failedRaw))) as CoreResult.Success).value
        assertEquals("failed", failed.phase)
        assertEquals(false, failed.delivered)
        assertNull(failed.messageId)
        assertFalse(failed.cancelled)
        assertTrue(failed.isFailed)
        assertFalse(failed.isCompleted)
    }

    @Test fun earlyEpochMillisStayMillisecondsAndAQuotedTimestampFailsClosed() {
        val early = page(message("one", 1000, """"text":"approved","author":{"device_id":"peer"}"""))
        assertEquals(1L, read(early).single().createdAt)
        val quoted = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[""" +
                """{"id":"one","conversation_id":"c","kind":"message","state":"content","hlc_ms":"1000","text":"x"}]}"""
            ).toByteArray()
        assertTrue(MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(quoted))) is CoreResult.Failure)
        assertTrue(quoted.all { it == 0.toByte() })
        val huge = page(message("one", 253_402_300_799_001, """"text":"approved""""))
        assertTrue(MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(huge))) is CoreResult.Failure)
    }

    @Test fun pageReturnsTheCursorAndBoundedAttachmentReferences() {
        val thumb = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val media = (0 until 20).joinToString(",") { index ->
            if (index == 0) {
                """{"mimeType":"image/png","size":"2048","fileName":"a.png",""" +
                    """"inlineThumbnail":{"mimeType":"image/png","width":4,"height":3,"encodedImage":"$thumb"},""" +
                    """"largeManifest":{"expiresAt":"1700000000"},"width":1280,"height":720,"durationMs":"30500","animated":false}"""
            } else if (index == 1) {
                // A width without a height, a malformed flag and a length beyond a day drop those fields and keep the item.
                """{"mime_type":"application/pdf","size":7,"file_name":"f$index.pdf","width":9,"animated":"yes","durationMs":"86400001"}"""
            } else {
                """{"mime_type":"application/pdf","size":7,"file_name":"f$index.pdf"}"""
            }
        }
        val raw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","next_before":{"hlc_ms":"9","id":"x"},""" +
                """"messages":[${message("one", 10_000, """"content":{"message":{"text":"hi","media":[$media]}}""")},""" +
                """${tombstone(11_000)}]}"""
            ).toByteArray()
        val page = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals("""{"hlc_ms":"9","id":"x"}""", page.nextBefore)
        val first = page.rows[0] as MessageHistoryEntry
        assertEquals(MessageHistoryMetadataReader.MAX_ATTACHMENTS, first.attachments.size)
        assertEquals("image/png", first.attachments[0].mimeType)
        assertEquals(2048L, first.attachments[0].size)
        assertEquals(1_700_000_000L, first.attachments[0].expiresAt)
        assertEquals(4, first.attachments[0].thumbnail?.width)
        assertEquals(1280, first.attachments[0].width)
        assertEquals(720, first.attachments[0].height)
        assertEquals(30_500L, first.attachments[0].durationMs)
        assertEquals(false, first.attachments[0].animated)
        assertEquals("f1.pdf", first.attachments[1].fileName)
        assertNull(first.attachments[1].width)
        assertNull(first.attachments[1].height)
        assertNull(first.attachments[1].animated)
        assertNull(first.attachments[1].durationMs)
        assertEquals(7L, first.attachments[1].size)
        assertTrue((page.rows[1] as MessageHistoryEntry).attachments.isEmpty())
        assertTrue(raw.all { it == 0.toByte() })
        val last = page("""{"id":"z","conversation_id":"c","kind":"message","state":"content","hlc_ms":1,"text":"t"}""")
        assertNull((MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(last))) as CoreResult.Success).value.nextBefore)
    }

    @Test fun trailingPeerTaskAndSurfaceReadThroughCoverageDistinguishesReadAndUnreadVisibleMessages() {
        val rowsJson = listOf(
            """{"id":"u-tail","conversation_id":"c","kind":"message","state":"content","is_own":true,"hlc_ms":400,"text":"Prompt"}""",
            """{"id":"task-3","conversation_id":"c","kind":"task","state":"content","is_own":false,"hlc_ms":350}""",
            """{"id":"surface-2","conversation_id":"c","kind":"surface","state":"content","is_own":false,"hlc_ms":320}""",
            """{"id":"m-newest","conversation_id":"c","kind":"message","state":"content","is_own":false,"hlc_ms":200,"text":"Newest"}""",
            """{"id":"m-old","conversation_id":"c","kind":"message","state":"content","is_own":false,"hlc_ms":100,"text":"Older"}""",
        ).joinToString(",")

        // Negative control 1: no `read_through_message_id` -> visible incoming rows are unread (`allVisibleIncomingRead == false`).
        val noCursorRaw =
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[$rowsJson]}""".toByteArray()
        val noCursor = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(noCursorRaw))) as CoreResult.Success).value
        assertEquals("task-3", noCursor.trailingPeerReadId)
        assertFalse(noCursor.allVisibleIncomingRead)

        // Negative control 2: `read_through_message_id` only covers `m-old` while `m-newest` is newer -> `allVisibleIncomingRead == false`.
        val partialCursorRaw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c",""" +
                """"read_through_message_id":"m-old","messages":[$rowsJson]}"""
            ).toByteArray()
        val partialCursor = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(partialCursorRaw))) as CoreResult.Success).value
        assertEquals("task-3", partialCursor.trailingPeerReadId)
        assertFalse(partialCursor.allVisibleIncomingRead)

        // Positive control 1: `read_through_message_id` already covers `m-newest` -> only trailing hidden rows are unread.
        val coveredRaw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c",""" +
                """"read_through_message_id":"m-newest","messages":[$rowsJson]}"""
            ).toByteArray()
        val covered = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(coveredRaw))) as CoreResult.Success).value
        assertEquals("task-3", covered.trailingPeerReadId)
        assertTrue(covered.allVisibleIncomingRead)

        // Positive control 2: `read_through_message_id` already advanced to `surface-2` -> `allVisibleIncomingRead == true` for `task-3`.
        val hiddenCoveredRaw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c",""" +
                """"read_through_message_id":"surface-2","messages":[$rowsJson]}"""
            ).toByteArray()
        val hiddenCovered = (MessageHistoryMetadataReader.page(SecretReply(SecretBytes.take(hiddenCoveredRaw))) as CoreResult.Success).value
        assertEquals("task-3", hiddenCovered.trailingPeerReadId)
        assertTrue(hiddenCovered.allVisibleIncomingRead)
    }

    private fun read(raw: ByteArray) =
        (MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value

    private fun page(vararg rows: String) =
        """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[${rows.joinToString(",")}]}""".toByteArray()

    private fun message(id: String, hlc: Long, extra: String) =
        """{"id":"$id","conversation_id":"c","kind":"message","state":"content","hlc_ms":$hlc,$extra}"""

    private fun call(hlc: Long) = """{"id":"call","conversation_id":"c","kind":"call","hlc_ms":$hlc}"""

    private fun tombstone(hlc: Long) =
        """{"id":"deleted","conversation_id":"c","kind":"message","state":"tombstone","is_own":true,""" +
            """"hlc_ms":$hlc,"text":"must-hide","author":{"device_id":"must-hide"}}"""

    private fun typingOf(
        account: String,
        generation: ULong,
        conversation: String,
        active: Boolean?,
        expiresAt: String?,
        now: Long,
    ): PeerTyping? {
        val decoded = ReplyCodec.decodeEvent(
            NativeReply(0, event(account, generation.toString(), update(conversation, active, expiresAt))),
            account,
            generation
        )
        val secret = (decoded as CoreResult.Success).value
        return MessageHistoryMetadataReader.peerTyping(checkNotNull(secret), now)
    }

    private fun filtered(account: String, generation: ULong, caller: String, callerGeneration: ULong): SecretReply? {
        val decoded = ReplyCodec.decodeEvent(
            NativeReply(0, event(account, generation.toString(), update("c", true, "1700000005"))),
            caller,
            callerGeneration
        )
        return (decoded as CoreResult.Success).value
    }

    private fun update(conversation: String, active: Boolean?, expiresAt: String?): String {
        val fields = ArrayList<String>()
        if (active != null) fields.add("\"active\":$active")
        if (expiresAt != null) fields.add("\"expiresAt\":\"$expiresAt\"")
        return """{"identity":{"conversationId":"$conversation"},"content":{"typing":{${fields.joinToString(",")}}}}"""
    }

    private fun event(account: String, generation: String, body: String, rootConversation: String? = null): ByteArray {
        val extra = if (rootConversation == null) "" else ""","conversationId":"$rootConversation""""
        return (
            """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"transient","kind":"event","request_id":"",""" +
                """"account_id":"$account","sdk_api":"message","method":"message.transient","body":$body$extra,""" +
                """"subscription_generation":"$generation"}"""
            ).toByteArray()
    }
}
