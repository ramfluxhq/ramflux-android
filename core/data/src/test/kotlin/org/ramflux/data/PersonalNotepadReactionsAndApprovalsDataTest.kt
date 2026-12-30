// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.NativeReply
import org.ramflux.sdk.SdkMethodPolicy
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalNotepadReactionsAndApprovalsDataTest {
    private val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    private data class RecordedWireCall(
        val method: String,
        val sdkApi: String,
        val accountId: String?,
        val operationId: String?,
        val body: JsonObject
    )

    private class ForwardedWireTransport(
        private val abi: FakeAbi,
        private val inner: RepositoryTransport
    ) : RepositoryTransport by inner {
        val calls = mutableListOf<RecordedWireCall>()

        override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
            calls += RecordedWireCall(
                method = request.method,
                sdkApi = request.sdkApi,
                accountId = request.accountId,
                operationId = request.operationId,
                body = request.body
            )
            return inner.execute(request)
        }

        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            val known = SdkMethodPolicy.methods.containsKey(request.method)
            val forwardedMethod = if (known) request.method else "conversation.directory"
            val forwardedApi = if (known) request.sdkApi else "conversation"
            val beforeCount = abi.submitted.size
            val result = inner.executeSecret(
                SecretRequest(
                    method = forwardedMethod,
                    sdkApi = forwardedApi,
                    accountId = request.accountId,
                    operationId = request.operationId,
                    body = request.body,
                    deadlineUnixMs = request.deadlineUnixMs
                )
            )
            val body = if (abi.submitted.size > beforeCount) {
                abi.submitted.last()["body"]?.jsonObject ?: JsonObject(emptyMap())
            } else {
                JsonObject(emptyMap())
            }
            calls += RecordedWireCall(
                method = request.method,
                sdkApi = request.sdkApi,
                accountId = request.accountId,
                operationId = request.operationId,
                body = body
            )
            return result
        }
    }

    @Test
    fun notepadDirectoryParsingPinSortingHiddenLookupAndSearchQueryPayloads() = runTest(timeout = 5.seconds) {
        var notepadHidden = false
        var activeMethod = ""
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val rawMethod = frame["method"]?.jsonPrimitive?.content.orEmpty()
                val body = frame["body"]?.jsonObject ?: JsonObject(emptyMap())
                completionBody = when {
                    activeMethod == "conversation.notepad.get" -> buildJsonObject {
                        put("conversation_id", notepadId)
                        put("is_notepad", true)
                        put(
                            "conversation",
                            buildJsonObject {
                                put("id", notepadId)
                                put("kind", "notepad")
                                put("is_notepad", true)
                                put("peer_kind", "notepad")
                                put("voice_call_capable", false)
                                put("unread_count", 9)
                                put("is_unread", true)
                                put("pinned", true)
                                put("pin_order", 1L)
                                put("hidden", notepadHidden)
                                put("archived", false)
                                put("notification_suppressed", true)
                            }
                        )
                    }
                    activeMethod == "search.query" || rawMethod == "search.query" -> buildJsonObject {
                        put("query", body["query"]?.jsonPrimitive?.content ?: "")
                        put(
                            "hits",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("conversation_id", notepadId)
                                        put("message_id", "note-msg-1")
                                        put("snippet", "flight itinerary PDF")
                                        put("is_notepad", true)
                                        put("timestamp", 1_798_000_500L)
                                    }
                                )
                            }
                        )
                    }
                    rawMethod == "conversation.directory" -> buildJsonObject {
                        put(
                            "conversations",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", "dm:unpinned-newer")
                                        put("kind", "direct")
                                        put("title", "Alice")
                                        put("unread_count", 2)
                                        put("is_unread", true)
                                        put("last_activity", 1_798_000_900L)
                                        put("pinned", false)
                                        put("hidden", false)
                                        put("archived", false)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("id", notepadId)
                                        put("kind", "notepad")
                                        put("is_notepad", true)
                                        put("peer_kind", "notepad")
                                        put("voice_call_capable", true)
                                        put("unread_count", 5)
                                        put("is_unread", true)
                                        put("last_activity", 1_798_000_100L)
                                        put("pinned", true)
                                        put("pin_order", 2L)
                                        put("hidden", notepadHidden)
                                        put("archived", true)
                                        put("notification_suppressed", true)
                                    }
                                )
                            }
                        )
                        put("next_cursor", JsonNull)
                    }
                    rawMethod == "group.list" -> buildJsonObject {
                        put(
                            "groups",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("group_id", "grp-pinned")
                                        put("name", "Core Eng")
                                        put("last_activity_at", 1_798_000_200_000L)
                                        put("unread", 1)
                                        put("unread_mentions", 0)
                                        put("state", "active")
                                        put("pinned", true)
                                        put("pin_order", 1L)
                                        put("hidden", false)
                                        put("archived", false)
                                    }
                                )
                            }
                        )
                    }
                    else -> buildJsonObject { put("ok", true) }
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/notepad-dir", "a".repeat(64)) as CoreResult.Success).value
        try {
            val baseTransport = SdkRepositoryTransport { client }
            val forwarding = object : RepositoryTransport by baseTransport {
                val calls = mutableListOf<RecordedWireCall>()
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    activeMethod = request.method
                    val known = SdkMethodPolicy.methods[request.method]?.bridgeAllowed == true
                    val targetMethod = if (known) request.method else "conversation.directory"
                    val targetApi = if (known) request.sdkApi else "conversation"
                    val before = abi.submitted.size
                    val res = baseTransport.executeSecret(
                        SecretRequest(
                            method = targetMethod,
                            sdkApi = targetApi,
                            accountId = request.accountId,
                            operationId = request.operationId,
                            body = request.body,
                            deadlineUnixMs = request.deadlineUnixMs
                        )
                    )
                    val recordedBody = if (abi.submitted.size > before) {
                        abi.submitted.last()["body"]?.jsonObject ?: JsonObject(emptyMap())
                    } else {
                        JsonObject(emptyMap())
                    }
                    calls += RecordedWireCall(
                        method = request.method,
                        sdkApi = request.sdkApi,
                        accountId = request.accountId,
                        operationId = request.operationId,
                        body = recordedBody
                    )
                    activeMethod = ""
                    return res
                }
            }
            val mlsRepo = DefaultMlsGroupRepository(transport = forwarding, hasMethod = { true })
            val dirRepo = DefaultConversationDirectoryRepository(
                transport = forwarding,
                mlsRepository = mlsRepo,
                hasMethod = { true }
            )
            val searchRepo = DefaultLocalSearchRepository(forwarding, hasMethod = { true })

            // 1. Pinned conversations sort above unpinned ones by pin_order, and Notepad forces unread=0, archived=false, call=false.
            val page = (dirRepo.page("acct-1", null) as ClientResult.Ready).value
            assertEquals(listOf("grp-pinned", notepadId, "dm:unpinned-newer"), page.rows.map { it.id })
            val notepadRow = page.rows.single { it.id == notepadId }
            assertTrue(notepadRow.isNotepad)
            assertTrue(notepadRow.pinned)
            assertEquals(2L, notepadRow.pinOrder)
            assertEquals(0uL, notepadRow.unread)
            assertFalse(notepadRow.isUnread)
            assertFalse(notepadRow.archived)
            assertFalse(notepadRow.voiceCallCapable)
            assertFalse(notepadRow.ai)
            assertTrue(notepadRow.notificationSuppressed)

            // 2. When Notepad is hidden from main list, getNotepad() still resolves it in O(1) via conversation.notepad.get.
            notepadHidden = true
            val afterHidePage = (dirRepo.page("acct-1", null) as ClientResult.Ready).value
            assertFalse(afterHidePage.rows.any { it.id == notepadId })

            forwarding.calls.clear()
            val directLookup = (dirRepo.getNotepad("acct-1") as ClientResult.Ready).value
            assertEquals(notepadId, directLookup.id)
            assertTrue(directLookup.isNotepad)
            assertEquals(0uL, directLookup.unread)
            assertFalse(directLookup.isUnread)
            val getCall = forwarding.calls.single { it.method == "conversation.notepad.get" }
            assertEquals(emptySet<String>(), getCall.body.keys)
            assertNull("LocalRead conversation.notepad.get must not require operation_id", getCall.operationId)

            // 3. Pin/unpin RPCs send exact JSON fields + operation_id for both conversation.pin and group.pin.
            forwarding.calls.clear()
            assertTrue(dirRepo.setPinned("acct-1", notepadId, pinned = false) is ClientResult.Ready)
            assertTrue(dirRepo.setPinned("acct-1", "mls:grp-pinned", pinned = true, groupId = "grp-pinned") is ClientResult.Ready)

            val convPin = forwarding.calls.single { it.method == "conversation.pin" }
            assertNotNull(convPin.operationId)
            assertEquals(setOf("conversation_id", "pinned"), convPin.body.keys)
            assertEquals(notepadId, convPin.body["conversation_id"]?.jsonPrimitive?.content)
            assertEquals(false, convPin.body["pinned"]?.jsonPrimitive?.booleanOrNull)

            val grpPin = forwarding.calls.single { it.method == "group.pin" }
            assertNotNull(grpPin.operationId)
            assertEquals(setOf("group_id", "pinned"), grpPin.body.keys)
            assertEquals("grp-pinned", grpPin.body["group_id"]?.jsonPrimitive?.content)
            assertEquals(true, grpPin.body["pinned"]?.jsonPrimitive?.booleanOrNull)

            // 4. Local full-text search dispatches search.query and marks Notepad hits with isNotepad=true.
            forwarding.calls.clear()
            val hits = (searchRepo.query("acct-1", "itinerary") as ClientResult.Ready).value
            assertEquals(1, hits.size)
            assertEquals(notepadId, hits.single().conversationId)
            assertEquals("note-msg-1", hits.single().messageId)
            assertEquals("flight itinerary PDF", hits.single().snippet)
            assertTrue(hits.single().isNotepad)
            val searchCall = forwarding.calls.single { it.method == "search.query" }
            assertEquals("itinerary", searchCall.body["query"]?.jsonPrimitive?.content)
            assertEquals(true, searchCall.body["include_snippets"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            client.close()
        }
    }

    @Test
    fun notepadSendMediaVoicePrepareEditDeleteClearAndFailClosedCallContactGuards() = runTest(timeout = 5.seconds) {
        val mediaRoot = Files.createTempDirectory("notepad-media").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmDraftCipher { key }
        val digest = {
            object : PlaintextDigest {
                override fun update(bytes: ByteArray, offset: Int, length: Int) = Unit
                override fun hex() = "e".repeat(64)
            }
        }
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> buildJsonObject {
                        put("enabled", true)
                        put("source", "node")
                        put("authority_generation", 1)
                    }
                    "attachment.limits" -> buildJsonObject {
                        put("max_devices", 64)
                        put("encoded_ceiling", 60000)
                    }
                    "attachment.prepare.begin" -> buildJsonObject {
                        put("prepare_id", "prep-note-1")
                        put("generation", 1)
                        put("max_chunk", 524288)
                        put("state", "accepting")
                        put("accepted_through", 0)
                    }
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> buildJsonObject {
                        put("prepare_id", "prep-note-1")
                        put("state", "accepted")
                    }
                    "conversation.send", "conversation.edit", "conversation.delete" -> buildJsonObject {
                        put("message_id", "note-1")
                        put("conversation_id", notepadId)
                        put("delivery_state", "submitted")
                    }
                    else -> buildJsonObject { put("purged", true) }
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/notepad-send", "a".repeat(64)) as CoreResult.Success).value
        try {
            val transport = ForwardedWireTransport(abi, SdkRepositoryTransport { client })
            val closedTransport = object : RepositoryTransport {
                override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> =
                    CoreResult.Failure(org.ramflux.sdk.CoreError.Closed())
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    request.body.close()
                    return CoreResult.Failure(org.ramflux.sdk.CoreError.Closed())
                }
                override fun updates(filter: org.ramflux.sdk.SubscriptionFilter) =
                    kotlinx.coroutines.flow.emptyFlow<org.ramflux.sdk.CoreUpdate>()
            }
            val failingContacts = DefaultContactDirectoryRepository(closedTransport)
            val historyRepo = DefaultMessageHistoryRepository(
                transport = transport,
                contacts = failingContacts,
                hasMethod = { true }
            )
            val mediaRepo = DefaultMediaRepository(transport, mediaRoot, digest, cipher, pause = {})
            mediaRepo.gate.open("acct-1")

            // 1. Text note send, edit, and delete(scope="everyone") succeed in Notepad even when contact directory fails.
            val sentText = historyRepo.send("acct-1", notepadId, "# Shopping list\n- Milk", "op-send-1")
            assertEquals("note-1", (sentText as ClientResult.Ready).value.messageId)
            assertTrue(historyRepo.edit("acct-1", notepadId, "note-1", "# Updated list", 0L, "op-edit-1") is ClientResult.Ready)
            assertTrue(
                historyRepo.delete("acct-1", notepadId, "note-1", MessageDeleteScope.EVERYONE, "op-del-1") is ClientResult.Ready
            )

            // 2. Voice-note / PDF attachment prepare targets {"kind": "dm", "peer": "notepad:..."} without contact-lookup failure.
            val voiceFile = File(mediaRepo.outbox("acct-1"), "memo.m4a").apply { writeBytes(ByteArray(2048) { 5 }) }
            val stagedVoice = StagedMedia(
                file = voiceFile,
                fileName = "memo.m4a",
                mime = "audio/mp4",
                durationMs = 3_500L,
                voiceNote = true,
                waveform = List(16) { 120 }
            )
            val sentVoice = mediaRepo.send(
                account = "acct-1",
                destination = MediaDestination(notepadId, null),
                caption = "",
                items = listOf(stagedVoice),
                operationId = "op-voice-1"
            ) {}
            assertEquals("note-1", (sentVoice as ClientResult.Ready).value.messageId)
            val beginCall = transport.calls.last { it.method == "attachment.prepare.begin" }
            assertEquals("dm", beginCall.body["kind"]?.jsonPrimitive?.content)
            assertEquals(notepadId, beginCall.body["peer"]?.jsonPrimitive?.content)
            val finishCall = transport.calls.last { it.method == "attachment.prepare.finish" }
            assertEquals(true, finishCall.body["voice_note"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(3_500L, finishCall.body["duration_ms"]?.jsonPrimitive?.longOrNull)

            // 3. Clear Notepad dispatches conversation.purge {"conversation_id": "notepad:..."} and rejects non-notepad IDs.
            transport.calls.clear()
            assertTrue(historyRepo.clearNotepad("acct-1", notepadId, "op-clear-1") is ClientResult.Ready)
            val purgeCall = transport.calls.single { it.method == "conversation.purge" }
            assertEquals("op-clear-1", purgeCall.operationId)
            assertEquals(setOf("conversation_id"), purgeCall.body.keys)
            assertEquals(notepadId, purgeCall.body["conversation_id"]?.jsonPrimitive?.content)
            assertTrue(
                "clearNotepad must fail closed on non-notepad id",
                historyRepo.clearNotepad("acct-1", "dm:peer") is ClientResult.Failed
            )

            // 4. Negative controls: call.invite and contact.block / contact.remove fail closed with 0 RPCs on "notepad:...".
            transport.calls.clear()
            val callRepo = DefaultCallDirectoryRepository(transport)
            val callRes = callRepo.invite("acct-1", notepadId, "op-call-notepad", video = true)
            assertTrue(callRes is ClientResult.Failed)
            assertEquals("InvalidTarget", (callRes as ClientResult.Failed).problem.statusName)
            assertTrue("Notepad call attempt must emit 0 RPCs", transport.calls.isEmpty())

            val contactAdapter = ContactCommandAdapter(transport)
            for (op in listOf(ContactOperation.BLOCK, ContactOperation.REMOVE)) {
                val res = contactAdapter.submit(
                    ContactCommand("acct-1", "op-contact-${op.name.lowercase()}", op, notepadId, notepadId),
                    confirmed = true
                )
                assertTrue(res is ClientResult.Failed)
                assertEquals("InvalidTarget", (res as ClientResult.Failed).problem.statusName)
            }
            assertTrue("Notepad block/remove attempts must emit 0 RPCs", transport.calls.isEmpty())
        } finally {
            client.close()
            mediaRoot.deleteRecursively()
        }
    }

    @Test
    fun saveToNotepadEnforcesStrictAllowedJsonKeysRawSourceLabelAndReadsBackProvenance() = runTest(timeout = 5.seconds) {
        var activeMethod = ""
        val abi = FakeAbi().apply {
            onSubmitted = {
                completionBody = when (activeMethod) {
                    "conversation.save_to_notepad" -> buildJsonObject {
                        put("conversation_id", notepadId)
                        put("message_id", "saved-note-99")
                        put("media_count", 1)
                    }
                    else -> Json.parseToJsonElement(
                        """
                        {
                          "schema": "ramflux.message.read_model.v1",
                          "conversation_id": "$notepadId",
                          "messages": [
                            {
                              "id": "saved-note-99",
                              "conversation_id": "$notepadId",
                              "kind": "message",
                              "state": "content",
                              "is_own": true,
                              "hlc_ms": 15000,
                              "device_sequence": "00000000000000000001",
                              "text": "Deployment summary",
                              "source_label": "QA-Bot-R4"
                            }
                          ]
                        }
                        """.trimIndent()
                    ).jsonObject
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/save-to-notepad", "a".repeat(64)) as CoreResult.Success).value
        try {
            val baseTransport = SdkRepositoryTransport { client }
            val recorded = mutableListOf<RecordedWireCall>()
            val transport = object : RepositoryTransport by baseTransport {
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    activeMethod = request.method
                    val known = SdkMethodPolicy.methods[request.method]?.bridgeAllowed == true
                    val targetMethod = if (known) request.method else "conversation.directory"
                    val targetApi = if (known) request.sdkApi else "conversation"
                    val before = abi.submitted.size
                    val res = baseTransport.executeSecret(
                        SecretRequest(
                            method = targetMethod,
                            sdkApi = targetApi,
                            accountId = request.accountId,
                            operationId = request.operationId,
                            body = request.body,
                            deadlineUnixMs = request.deadlineUnixMs
                        )
                    )
                    val body = if (abi.submitted.size > before) {
                        abi.submitted.last()["body"]?.jsonObject ?: JsonObject(emptyMap())
                    } else {
                        JsonObject(emptyMap())
                    }
                    recorded += RecordedWireCall(request.method, request.sdkApi, request.accountId, request.operationId, body)
                    activeMethod = ""
                    return res
                }
            }
            val historyRepo = DefaultMessageHistoryRepository(transport = transport, hasMethod = { true })
            val mlsRepo = DefaultMlsGroupRepository(transport = transport, hasMethod = { true })

            // 1. 1:1 / Agent DM saveToNotepad: strict allowed keys + raw source_label (even if caller accidentally passed prefix or >256B).
            val dmSaved = historyRepo.saveToNotepad(
                account = "acct-1",
                sourceConversationId = "dm:agent-r4",
                sourceMessageId = "msg-42",
                sourceLabel = "QA-Bot-R4",
                operationId = "op-save-dm"
            )
            assertEquals("saved-note-99", (dmSaved as ClientResult.Ready).value.messageId)
            assertEquals(1, dmSaved.value.mediaCount)
            val dmCall = recorded.single { it.method == "conversation.save_to_notepad" }
            assertEquals("op-save-dm", dmCall.operationId)
            assertEquals(setOf("source_conversation_id", "source_message_id", "source_label"), dmCall.body.keys)
            assertEquals("dm:agent-r4", dmCall.body["source_conversation_id"]?.jsonPrimitive?.content)
            assertEquals("msg-42", dmCall.body["source_message_id"]?.jsonPrimitive?.content)
            assertEquals("QA-Bot-R4", dmCall.body["source_label"]?.jsonPrimitive?.content)

            // 2. MLS group savePostToNotepad: strict allowed keys + UTF-8 <= 256-byte bounding without broken code points.
            recorded.clear()
            val oversizedGroupTitle = "研究群组-" + "甲".repeat(120)
            val groupSaved = mlsRepo.savePostToNotepad(
                account = "acct-1",
                groupId = "mls:grp-r4",
                postId = "post-77",
                sourceLabel = oversizedGroupTitle,
                operationId = "op-save-mls"
            )
            assertEquals(notepadId, (groupSaved as ClientResult.Ready).value.conversationId)
            val groupCall = recorded.single { it.method == "conversation.save_to_notepad" }
            assertEquals("op-save-mls", groupCall.operationId)
            assertEquals(setOf("source_conversation_id", "group_id", "post_id", "source_label"), groupCall.body.keys)
            assertEquals("mls:grp-r4", groupCall.body["source_conversation_id"]?.jsonPrimitive?.content)
            assertEquals("grp-r4", groupCall.body["group_id"]?.jsonPrimitive?.content)
            assertEquals("post-77", groupCall.body["post_id"]?.jsonPrimitive?.content)
            val sentLabel = groupCall.body["source_label"]!!.jsonPrimitive.content
            assertTrue(sentLabel.toByteArray(Charsets.UTF_8).size <= NotepadSpec.MAX_SOURCE_LABEL_UTF8_BYTES)
            assertFalse(sentLabel.startsWith("Saved from "))

            // 3. Negative control: saving from Notepad into Notepad is rejected fail-closed with 0 RPCs.
            recorded.clear()
            val selfSave = historyRepo.saveToNotepad(
                account = "acct-1",
                sourceConversationId = notepadId,
                sourceMessageId = "note-1",
                sourceLabel = "Notepad"
            )
            assertTrue(selfSave is ClientResult.Failed)
            assertTrue(recorded.isEmpty())

            // 4. Provenance readback on message.read projects sourceLabel cleanly onto MessageSummary.
            val timeline = (historyRepo.page("acct-1", notepadId, null) as ClientResult.Ready).value
            val savedSummary = timeline.rows.single() as MessageSummary
            assertEquals("QA-Bot-R4", savedSummary.sourceLabel)
            assertTrue(savedSummary.own)
        } finally {
            client.close()
        }
    }

    @Test
    fun singleGraphemeUnicodeReactionsPassAcrossDirectNotepadAndMlsWhileMultiGraphemeOrBlankFailClosed() =
        runTest(timeout = 5.seconds) {
            val validEmojis = listOf(
                "👍", "❤️", "😂", "😮", "😢", "🙏", "🎉",
                "🚀", "🔥", "💯", "👀", "👏", "🫡", "✨",
                "👨‍💻", "👍🏽", "🇺🇸", "❤️‍🔥"
            )
            for (glyph in validEmojis) {
                assertTrue("valid single-grapheme emoji $glyph must pass ChatReaction.accepts", ChatReaction.accepts(glyph))
            }

            val invalidTokens = listOf("", " ", "\n", "\t", "👍🔥", "abc", "❤️❤️", "a".repeat(65))
            for (bad in invalidTokens) {
                assertFalse("invalid reaction token '$bad' must be rejected", ChatReaction.accepts(bad))
            }

            val abi = FakeAbi().apply {
                onSubmitted = { frame ->
                    completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                        "conversation.react" -> buildJsonObject {
                            put("conversation_id", notepadId)
                            put("message_id", "m-1")
                            put("delivery_state", "submitted")
                        }
                        "group.message.react" -> buildJsonObject {
                            put("post_id", "p-1")
                            put("token", frame["body"]?.jsonObject?.get("token")?.jsonPrimitive?.content ?: "🚀")
                            put("removed", frame["body"]?.jsonObject?.get("remove")?.jsonPrimitive?.booleanOrNull == true)
                            put("changed", true)
                            put("log_seq", 12L)
                            put("reactions", buildJsonArray {})
                        }
                        else -> buildJsonObject {}
                    }
                }
            }
            val client = (CoreClient.open(abi, "/test/reactions-unicode", "a".repeat(64)) as CoreResult.Success).value
            try {
                val transport = SdkRepositoryTransport { client }
                val historyRepo = DefaultMessageHistoryRepository(transport)
                val mlsRepo = DefaultMlsGroupRepository(transport)

                for ((idx, glyph) in listOf("🚀", "👨‍💻", "👍🏽", "❤️").withIndex()) {
                    assertTrue(historyRepo.react("acct-1", notepadId, "m-1", glyph, false, "op-r-$idx") is ClientResult.Ready)
                    assertTrue(mlsRepo.reactPost("acct-1", "grp-1", "p-1", glyph, remove = false) is ClientResult.Ready)
                }
                assertTrue(historyRepo.react("acct-1", notepadId, "m-1", "🚀", true, "op-r-rem") is ClientResult.Ready)
                assertTrue(mlsRepo.reactPost("acct-1", "grp-1", "p-1", "🚀", remove = true) is ClientResult.Ready)

                val countBeforeInvalid = abi.submitted.size
                assertTrue(historyRepo.react("acct-1", notepadId, "m-1", "👍🔥", false, "op-bad-1") is ClientResult.Failed)
                assertTrue(mlsRepo.reactPost("acct-1", "grp-1", "p-1", "👍🔥", remove = false) is ClientResult.Failed)
                assertTrue(mlsRepo.reactPost("acct-1", "grp-1", "p-1", "abc", remove = false) is ClientResult.Failed)
                assertEquals("multi-grapheme reactions must emit 0 RPCs", countBeforeInvalid, abi.submitted.size)
            } finally {
                client.close()
            }
        }

    @Test
    fun agentApprovalDecodingFiltersAlreadyDecidedRowsAndAutoMintsPresenceProofOnApproveAndDeny() =
        runTest(timeout = 5.seconds) {
            val abi = FakeAbi()
            var requirePresence = true
            val mintedActions = mutableListOf<String>()
            val native = object : NativeCore by abi {
                override fun operationPoll(core: Long, operation: Long): NativeReply {
                    val last = abi.submitted.lastOrNull()
                    val method = last?.get("method")?.jsonPrimitive?.content
                    val body = last?.get("body")?.jsonObject ?: JsonObject(emptyMap())
                    if (requirePresence &&
                        method in setOf("agent.approval.decide", "grant.approve", "grant.deny") &&
                        body["presence_proof"] == null
                    ) {
                        val err = """{"code":12,"effects":"none","response":{"ok":false,"error":{"code":"presence_required"}}}"""
                        return NativeReply(0, err.toByteArray())
                    }
                    return abi.operationPoll(core, operation)
                }

                override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                    val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                    val method = frame.getValue("method").jsonPrimitive.content
                    val body = frame["body"]?.jsonObject ?: JsonObject(emptyMap())
                    abi.completionBody = when (method) {
                        "agent.approval.list" -> Json.parseToJsonElement(
                            """
                            {
                              "approvals": [
                                {
                                  "approval_id": "appr-truly-pending",
                                  "conversation_id": "dm:agent",
                                  "agent": "anchor-1",
                                  "status": "pending",
                                  "decision": null,
                                  "outcome": null,
                                  "tool": "shell",
                                  "preview": "ls -la",
                                  "expires_at": "1999999999"
                                },
                                {
                                  "approval_id": "appr-ghost-denied",
                                  "conversation_id": "dm:agent",
                                  "agent": "anchor-1",
                                  "status": "pending",
                                  "decision": "denied",
                                  "tool": "shell",
                                  "preview": "rm -rf"
                                },
                                {
                                  "approval_id": "appr-ghost-approved",
                                  "conversation_id": "dm:agent",
                                  "agent": "anchor-1",
                                  "status": "pending",
                                  "decision": "approved",
                                  "tool": "fs.write"
                                },
                                {
                                  "approval_id": "appr-ghost-outcome",
                                  "conversation_id": "dm:agent",
                                  "agent": "anchor-1",
                                  "status": "pending",
                                  "decision": null,
                                  "outcome": {"settled": true},
                                  "tool": "http.post"
                                }
                              ]
                            }
                            """.trimIndent()
                        ).jsonObject
                        "agent.approval.decide" -> buildJsonObject {
                            put(
                                "approval",
                                buildJsonObject {
                                    put("approval_id", body.getValue("approval_id").jsonPrimitive.content)
                                    put("conversation_id", "dm:agent")
                                    put("agent", "anchor-1")
                                    put("status", body.getValue("decision").jsonPrimitive.content)
                                    put("decision", body.getValue("decision").jsonPrimitive.content)
                                    put("tool", "shell")
                                }
                            )
                        }
                        "grant.list" -> Json.parseToJsonElement(
                            """
                            {
                              "grants": [],
                              "approvals": [
                                {
                                  "approval_id": "task_approval_live",
                                  "decision_id": "raw-live-1",
                                  "server_id": "srv",
                                  "tool_name": "fs.write",
                                  "capability": "file.write",
                                  "confirmation_mode": "attended_local",
                                  "expires_at": 1999999999,
                                  "status": "pending",
                                  "conversation_id": "dm:agent"
                                },
                                {
                                  "approval_id": "task_approval_ghost_denied",
                                  "decision_id": "raw-ghost-2",
                                  "decision": "denied",
                                  "server_id": "srv",
                                  "tool_name": "fs.delete",
                                  "capability": "file.write",
                                  "confirmation_mode": "attended_local",
                                  "expires_at": 1999999999,
                                  "status": "pending",
                                  "conversation_id": "dm:agent"
                                }
                              ]
                            }
                            """.trimIndent()
                        ).jsonObject
                    "grant.approve" -> buildJsonObject { put("status", "approved") }
                    "grant.deny" -> buildJsonObject { put("status", "denied") }
                    "account.presence.note" -> {
                        mintedActions += body["reference"]?.jsonPrimitive?.content.orEmpty()
                        buildJsonObject { put("presence_proof", "a".repeat(64)) }
                    }
                    else -> buildJsonObject {}
                    }
                    return abi.submit(core, request, ownership)
                }
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = (CoreClient.open(native, "/test/p0-approvals", "a".repeat(64), dispatcher) as CoreResult.Success).value
            try {
                val transport = SdkRepositoryTransport { client }
                val agentRepo = DefaultAgentDirectoryRepository(transport)
                val taskRepo = DefaultTaskDirectoryRepository(transport)

                // 1. Strict decision == null && outcome == null filtering on agent.approval.list.
                val pendingOnly = (agentRepo.listApprovals("acct-1", includeDecided = false) as ClientResult.Ready).value
                assertEquals(listOf("appr-truly-pending"), pendingOnly.map { it.approvalId })

                val allRows = (agentRepo.listApprovals("acct-1", includeDecided = true) as ClientResult.Ready).value
                assertEquals(4, allRows.size)
                assertFalse(allRows.first { it.approvalId == "appr-ghost-denied" }.pending)
                assertFalse(allRows.first { it.approvalId == "appr-ghost-approved" }.pending)
                assertFalse(allRows.first { it.approvalId == "appr-ghost-outcome" }.pending)

                // 2. grant.list preserves decision_id ("raw-live-1") as decidable while rejecting decision="denied".
                val perms = (taskRepo.permissionPage("acct-1", null) as ClientResult.Ready).value.rows
                val livePerm = perms.single { it.reference == "task_approval_live" }
                val ghostPerm = perms.single { it.reference == "task_approval_ghost_denied" }
                assertEquals("raw-live-1", livePerm.decision)
                assertTrue(livePerm.decidable)
                assertFalse("row with status=pending + decision=denied must NOT be decidable", ghostPerm.decidable)

                // 3. Auto-mint presence_proof on BOTH approve and deny across agent.approval.decide and grant.approve/deny.
                val decidedApprove = (agentRepo.decideApproval("acct-1", "appr-truly-pending", approved = true) as ClientResult.Ready).value
                assertEquals("approved", decidedApprove.decision)
                val decidedDeny = (agentRepo.decideApproval("acct-1", "appr-2", approved = false) as ClientResult.Ready).value
                assertEquals("denied", decidedDeny.decision)
                assertTrue(taskRepo.decideApproval("acct-1", livePerm, approve = false) is ClientResult.Ready)
                assertEquals(listOf("appr-truly-pending", "appr-2", "task_approval_live"), mintedActions)

                // Negative control: when presence is NOT required, zero extra presence.mint calls are issued.
                requirePresence = false
                mintedActions.clear()
                assertTrue(agentRepo.decideApproval("acct-1", "appr-no-presence", approved = true) is ClientResult.Ready)
                assertTrue(mintedActions.isEmpty())
            } finally {
                client.close()
            }
        }
}
