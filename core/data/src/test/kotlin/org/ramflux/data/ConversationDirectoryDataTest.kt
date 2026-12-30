// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*
class ConversationDirectoryDataTest {
    @Test fun directoryMapsSdkVisibilityCountsAndScopedCursorViaRealBridge() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = buildJsonObject {
            put("conversations", buildJsonArray { for ((id, hidden) in listOf("visible" to false, "hidden" to true)) add(buildJsonObject {
                put("id", id); put("title", "Team"); put("unread_count", 7); put("is_unread", true); put("last_activity", 1700000000); put("archived", true); put("hidden", hidden)
            }) }); put("next_cursor", "opaque-next")
        } }
        val client = (CoreClient.open(abi, "/test/directory", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultConversationDirectoryRepository(SdkRepositoryTransport { client })
            val activeWhileArchived = (repo.page("account", "opaque-current") as ClientResult.Ready).value
            assertTrue("primary page excludes archived and hidden rows", activeWhileArchived.rows.isEmpty())
            assertEquals("opaque-next", activeWhileArchived.nextCursor)
            val archivedPage = (repo.archivedPage("account", "opaque-current") as ClientResult.Ready).value
            assertEquals(listOf(ConversationSummary("visible", "Team", 7u, true, true, 1700000000)), archivedPage.rows)
            assertEquals("opaque-next", archivedPage.nextCursor)
            abi.completionBody = buildJsonObject {
                put("conversations", buildJsonArray { add(buildJsonObject {
                    put("id", "stale-flag"); put("title", "StaleFlag"); put("unread_count", 0); put("is_unread", true)
                    put("last_activity", 1700000000); put("archived", false); put("hidden", false)
                }) }); put("next_cursor", JsonNull)
            }
            val cleared = (repo.page("account", null) as ClientResult.Ready).value.rows.single()
            assertEquals(0uL, cleared.unread); assertFalse(cleared.isUnread); assertEquals(1700000000L, cleared.lastActivity)
            val request = abi.submitted.first()
            assertEquals("conversation.directory", request["method"]?.jsonPrimitive?.content)
            assertEquals("account", request["account_id"]?.jsonPrimitive?.content)
            assertEquals("opaque-current", request["body"]?.jsonObject?.get("cursor")?.jsonPrimitive?.content)
            assertEquals(100, request["body"]?.jsonObject?.get("limit")?.jsonPrimitive?.int)
            assertTrue(repo.searchAvailability() is ClientResult.Unavailable)
            assertTrue(repo.openAvailability("account", "visible") is ClientResult.Ready)
        } finally { client.close() }
    }
    private class NamedContacts(var rows: List<ContactSummary>) : ContactDirectoryRepository {
        var reads = 0
        override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> {
            reads++
            return ClientResult.Ready(rows)
        }
        override suspend fun requests(account: String): ClientResult<List<ContactRequestSummary>> = ClientResult.Ready(emptyList())
        override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = error("unused")
        override fun attempts(account: String): List<ContactAttempt> = emptyList()
        override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = error("unused")
    }

    @Test fun directRowsAreNamedFromContactsInOneReadAndFallBackToAShortIdentifier() = runTest(timeout = 5.seconds) {
        val alice = "a1".repeat(32)
        val stranger = "b2".repeat(32)
        fun row(id: String, extra: JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("id", id); put("unread_count", 0); put("is_unread", false); put("archived", false); put("hidden", false); extra()
        }
        val abi = FakeAbi().apply { completionBody = buildJsonObject {
            put("conversations", buildJsonArray {
                add(row("dm:alice") { put("direct_route", buildJsonObject { put("recipient_principal_commitment", alice) }) })
                add(row("dm:stranger") { put("direct_route", buildJsonObject { put("recipient_principal_commitment", stranger) }) })
                add(row("dm:Zq9xLongConversationHash") {})
                add(row("dm:named") { put("title", "Named by the SDK") })
                add(row("group-1") { put("kind", "group"); put("group_id", "g1") })
            })
        } }
        val client = (CoreClient.open(abi, "/test/directory-titles", "a".repeat(64)) as CoreResult.Success).value
        try {
            val contacts = NamedContacts(listOf(ContactSummary("link-a", "principal-alice", "Alice", false, alice)))
            val repo = DefaultConversationDirectoryRepository(SdkRepositoryTransport { client }, contacts)
            val rows = (repo.page("account", null) as ClientResult.Ready).value.rows
            assertEquals(listOf("Alice", "b2b2b2b2b2\u2026", "Zq9xLongCo\u2026", "Named by the SDK", "group-1"), rows.map { it.title })
            assertEquals(listOf(false, true, true, false, false), rows.map { it.titleIsIdentifier })
            assertTrue("no title is the raw dm: id", rows.none { it.title.startsWith("dm:") })
            repo.page("account", null)
            assertEquals("a second page in the reuse window reads no contacts", 1, contacts.reads)
        } finally { client.close() }
    }

    @Test fun malformedDirectoryAndClosedHostRemainTypedFailures() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/directory-invalid", "a".repeat(64)) as CoreResult.Success).value
        val repo = DefaultConversationDirectoryRepository(SdkRepositoryTransport { client })
        assertTrue(repo.page("account", null) is ClientResult.Failed)
        client.close(); assertTrue(repo.page("account", null) is ClientResult.Failed)
    }

    @Test fun changesUseSpecificTopicsAndMapRowsRemovalRequestsAndUnusableFrames() {
        assertFalse("*" in DefaultConversationDirectoryRepository.TOPICS)
        assertTrue(DefaultConversationDirectoryRepository.TOPICS.containsAll(listOf("conversation.changed", "message.received", "contact.requested")))
        val repo = DefaultConversationDirectoryRepository(object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Failure(CoreError.Closed())
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                request.body.close()
                return CoreResult.Failure(CoreError.Closed())
            }
            override fun updates(filter: SubscriptionFilter) = kotlinx.coroutines.flow.emptyFlow<CoreUpdate>()
        })
        val row = ConversationDirectoryEntry("c1", null, 2u, false, false, true, 9, "group", muted = true)
        val upsert = repo.change(ConversationDirectoryEvent("conversation.changed", row)) as ConversationChange.Upsert
        assertEquals(ConversationSummary("c1", "c1", 2u, false, true, 9, muted = true, group = true), upsert.row)
        assertFalse(upsert.titled)
        assertEquals(ConversationChange.Remove("c1"), repo.change(ConversationDirectoryEvent("conversation.changed", row.copy(hidden = true))))
        assertEquals(ConversationChange.Requests, repo.change(ConversationDirectoryEvent("contact.requested", null)))
        assertEquals(ConversationChange.Reload, repo.change(ConversationDirectoryEvent("message.received", null)))
    }

    @Test fun mergedMlsGroupsNormalizeMillisecondActivitySortWithDirectsAndMapAttachmentPreviews() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "conversation.directory" -> buildJsonObject {
                        put("conversations", buildJsonArray {
                            add(buildJsonObject {
                                put("id", "dm:older"); put("title", "Older DM"); put("unread_count", 0)
                                put("is_unread", false); put("last_activity", 1_797_940_500L); put("archived", false); put("hidden", false)
                            })
                            add(buildJsonObject {
                                put("id", "dm:newer"); put("title", "Newer DM"); put("unread_count", 0)
                                put("is_unread", false); put("last_activity", 1_797_940_680L); put("archived", false); put("hidden", false)
                            })
                        })
                        put("next_cursor", JsonNull)
                    }
                    "group.list" -> buildJsonObject {
                        put("groups", buildJsonArray {
                            add(buildJsonObject {
                                put("group_id", "g:ms"); put("name", "MLS Group"); put("last_activity_at", 1_797_940_620_000L)
                                put("unread", 1); put("unread_mentions", 0); put("state", "active")
                                put("last_post", buildJsonObject {
                                    put("log_seq", 42); put("kind", "attachment"); put("snippet", JsonNull)
                                    put("appended_at", 1_797_940_620_000L)
                                })
                            })
                            add(buildJsonObject {
                                put("group_id", "g:caption"); put("name", "MLS Caption"); put("last_activity_at", 1_797_940_550_000L)
                                put("unread", 0); put("unread_mentions", 0); put("state", "active")
                                put("last_post", buildJsonObject {
                                    put("log_seq", 43); put("kind", "attachment"); put("snippet", "Photo note")
                                    put("author", buildJsonObject { put("anchor", "a1"); put("display", "Alice") })
                                    put("appended_at", 1_797_940_550_000L)
                                })
                            })
                        })
                    }
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/directory-mls-time", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultConversationDirectoryRepository(SdkRepositoryTransport { client })
            val rows = (repo.page("account", null) as ClientResult.Ready).value.rows
            assertEquals(listOf("dm:newer", "g:ms", "g:caption", "dm:older"), rows.map { it.id })
            assertEquals(listOf(1_797_940_680L, 1_797_940_620L, 1_797_940_550L, 1_797_940_500L), rows.map { it.lastActivity })
            assertEquals(ConversationPreview.Attachment, rows[1].preview)
            assertEquals(ConversationPreview.Text("Alice: Photo note"), rows[2].preview)
        } finally { client.close() }
    }
}
