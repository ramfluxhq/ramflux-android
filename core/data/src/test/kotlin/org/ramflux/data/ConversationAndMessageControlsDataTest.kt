// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationAndMessageControlsDataTest {
    private data class RecordedSecretCall(
        val method: String,
        val sdkApi: String,
        val accountId: String?,
        val body: JsonObject
    )

    private class ForwardedSecretTransport(
        private val abi: FakeAbi,
        private val inner: RepositoryTransport
    ) : RepositoryTransport by inner {
        val calls = mutableListOf<RecordedSecretCall>()

        override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = inner.execute(request)

        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            val forwardedMethod = if (org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(request.method)) {
                request.method
            } else {
                "conversation.mute"
            }
            val beforeCount = abi.submitted.size
            val result = inner.executeSecret(
                SecretRequest(
                    method = forwardedMethod,
                    sdkApi = request.sdkApi,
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
            calls += RecordedSecretCall(request.method, request.sdkApi, request.accountId, body)
            return result
        }
    }

    private fun sampleGroup(role: MlsGroupRole, archived: Boolean = false, hidden: Boolean = false) = MlsGroup(
        groupId = "grp-1",
        name = "Core Team",
        members = 4L,
        agents = 1L,
        approval = false,
        myRole = role,
        hostNode = null,
        hostIpVisible = false,
        push = MlsGroupPush.ALL,
        catchUp = MlsGroupCatchUp.IDLE,
        catchUpDone = 0L,
        catchUpTotal = 0L,
        privacyDelayArmed = false,
        privacySendAfter = null,
        quotaPost = null,
        quotaCommit = null,
        lastLogSeq = 20L,
        lastActivityAt = 1_797_940_000_000L,
        unread = 0L,
        unreadMentions = 0L,
        readLogSeq = 20L,
        lastPost = null,
        archived = archived,
        hidden = hidden
    )

    private fun peerPost(logSeq: Long, postId: String) = MlsGroupPost(
        logSeq = logSeq,
        postId = postId,
        author = MlsGroupAuthor(anchor = "peer-anchor", display = "Peer", aiFlag = false, isMe = false),
        appendedAt = 1_797_940_000_000L,
        kind = MlsGroupPostKind.TEXT,
        text = "Peer message to moderate",
        replyTo = null,
        mentions = emptyList(),
        state = MlsGroupPostState.Sent(logSeq),
        changes = emptyList(),
        settingsName = null,
        settingsApproval = null,
        by = null
    )

    private fun ownPost(logSeq: Long, postId: String) = peerPost(logSeq, postId).copy(
        author = MlsGroupAuthor(anchor = "me-anchor", display = "Me", aiFlag = false, isMe = true),
        text = "My own message"
    )

    @Test
    fun mlsGroupSessionAllowsOwnerAndAdminPeerDeleteWhileRejectingNonAdminPeerDelete() = runTest(timeout = 5.seconds) {
        for (privilegedRole in listOf(MlsGroupRole.OWNER, MlsGroupRole.ADMIN)) {
            val deletedPostIds = mutableListOf<String>()
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                    ClientResult.Ready(sampleGroup(privilegedRole))

                override suspend fun history(
                    account: String,
                    groupId: String,
                    afterLogSeq: Long?,
                    beforeLogSeq: Long?,
                    limit: Int
                ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                    MlsGroupHistory(posts = listOf(peerPost(10L, "post-peer")), floorLogSeq = 1L, lastLogSeq = 10L, more = false)
                )

                override suspend fun delete(
                    account: String,
                    groupId: String,
                    postId: String
                ): ClientResult<MlsGroupSend> {
                    deletedPostIds += postId
                    return ClientResult.Ready(MlsGroupSend(postId, MlsGroupPostState.Deleted))
                }

                override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
            }
            val session = MlsGroupSession(repo, backgroundScope)
            session.openGroup("acct-1", "grp-1")
            runCurrent()

            session.deletePost("acct-1", "grp-1", "post-peer")
            runCurrent()
            assertEquals("role $privilegedRole must delete peer post", listOf("post-peer"), deletedPostIds)
            val updated = session.timeline("acct-1", "grp-1").first().window.posts.single { it.postId == "post-peer" }
            assertEquals(MlsGroupPostState.Deleted, updated.state)
        }

        // Negative control: ordinary MEMBER attempting to delete a peer's post is rejected fail-closed with 0 RPC calls,
        // while still able to delete their own post.
        val memberDeletedIds = mutableListOf<String>()
        val memberRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                ClientResult.Ready(sampleGroup(MlsGroupRole.MEMBER))

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                MlsGroupHistory(
                    posts = listOf(peerPost(10L, "post-peer"), ownPost(11L, "post-own")),
                    floorLogSeq = 1L,
                    lastLogSeq = 11L,
                    more = false
                )
            )

            override suspend fun delete(
                account: String,
                groupId: String,
                postId: String
            ): ClientResult<MlsGroupSend> {
                memberDeletedIds += postId
                return ClientResult.Ready(MlsGroupSend(postId, MlsGroupPostState.Deleted))
            }

            override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
        }
        val memberSession = MlsGroupSession(memberRepo, backgroundScope)
        memberSession.openGroup("acct-1", "grp-1")
        runCurrent()

        memberSession.deletePost("acct-1", "grp-1", "post-peer")
        runCurrent()
        assertTrue("non-admin member must emit zero delete RPCs for peer post", memberDeletedIds.isEmpty())
        val peerState = memberSession.timeline("acct-1", "grp-1").first().window.posts.single { it.postId == "post-peer" }.state
        assertEquals(MlsGroupPostState.Sent(10L), peerState)

        memberSession.deletePost("acct-1", "grp-1", "post-own")
        runCurrent()
        assertEquals("member can still delete own post", listOf("post-own"), memberDeletedIds)
    }

    @Test
    fun directorySeparatesActiveArchivedAndHiddenRowsAndDispatchesArchiveHidePurgeRpcs() = runTest(timeout = 5.seconds) {
        val cacheRoot = Files.createTempDirectory("mls-purge-cache").toFile()
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "conversation.directory" -> buildJsonObject {
                        put(
                            "conversations",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", "dm:active")
                                        put("title", "Active DM")
                                        put("unread_count", 1)
                                        put("is_unread", true)
                                        put("last_activity", 1_797_940_900L)
                                        put("archived", false)
                                        put("hidden", false)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("id", "dm:archived")
                                        put("title", "Archived DM")
                                        put("unread_count", 4)
                                        put("is_unread", true)
                                        put("last_activity", 1_797_940_800L)
                                        put("archived", true)
                                        put("hidden", false)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("id", "dm:hidden")
                                        put("title", "Hidden DM")
                                        put("unread_count", 2)
                                        put("is_unread", true)
                                        put("last_activity", 1_797_940_950L)
                                        put("archived", false)
                                        put("hidden", true)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("id", "dm:archived-hidden")
                                        put("title", "Archived+Hidden DM")
                                        put("unread_count", 3)
                                        put("is_unread", true)
                                        put("last_activity", 1_797_940_850L)
                                        put("archived", true)
                                        put("hidden", true)
                                    }
                                )
                            }
                        )
                        put("next_cursor", JsonNull)
                    }
                    "group.list" -> buildJsonObject {
                        put(
                            "groups",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("group_id", "g:active")
                                        put("name", "Active Group")
                                        put("last_activity_at", 1_797_940_880_000L)
                                        put("unread", 1)
                                        put("unread_mentions", 0)
                                        put("state", "active")
                                        put("archived", false)
                                        put("hidden", false)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("group_id", "g:archived")
                                        put("name", "Archived Group")
                                        put("last_activity_at", 1_797_940_870_000L)
                                        put("unread", 2)
                                        put("unread_mentions", 1)
                                        put("state", "active")
                                        put("archived", true)
                                        put("hidden", false)
                                    }
                                )
                                add(
                                    buildJsonObject {
                                        put("group_id", "g:hidden")
                                        put("name", "Hidden Group")
                                        put("last_activity_at", 1_797_940_990_000L)
                                        put("unread", 5)
                                        put("unread_mentions", 2)
                                        put("state", "active")
                                        put("archived", false)
                                        put("hidden", true)
                                    }
                                )
                            }
                        )
                    }
                    else -> buildJsonObject {}
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/cmc-directory", "a".repeat(64)) as CoreResult.Success).value
        try {
            val transport = ForwardedSecretTransport(abi, SdkRepositoryTransport { client })
            val mlsRepo = DefaultMlsGroupRepository(
                transport = transport,
                downloadRoot = cacheRoot,
                hasMethod = { true }
            )
            val directoryRepo = DefaultConversationDirectoryRepository(
                transport = transport,
                mlsRepository = mlsRepo,
                hasMethod = { true }
            )

            val activeRows = (directoryRepo.page("acct-1", null) as ClientResult.Ready).value.rows
            assertEquals(listOf("dm:active", "g:active"), activeRows.map { it.id })

            val archivedRows = (directoryRepo.archivedPage("acct-1", null) as ClientResult.Ready).value.rows
            assertEquals(listOf("g:archived", "dm:archived"), archivedRows.map { it.id })

            // Dispatches exact conversation.* and group.* payloads for archive, hide, and purge.
            assertTrue(directoryRepo.setArchived("acct-1", "dm:active", archived = true) is ClientResult.Ready)
            assertTrue(directoryRepo.setHidden("acct-1", "dm:active", hidden = true) is ClientResult.Ready)
            assertTrue(directoryRepo.purge("acct-1", "dm:active") is ClientResult.Ready)

            // Seed a cached group attachment file and verify purgeGroup erases it from disk.
            val actualGroupDir = File(
                cacheRoot,
                java.security.MessageDigest.getInstance("SHA-256").digest("acct-1".toByteArray())
                    .joinToString("") { "%02x".format(it) } + "/" +
                    java.security.MessageDigest.getInstance("SHA-256").digest("g:active".toByteArray())
                        .joinToString("") { "%02x".format(it) }
            ).apply {
                mkdirs()
                File(this, "cached.bin").writeBytes(byteArrayOf(9, 8, 7))
            }
            assertTrue(actualGroupDir.exists())

            assertTrue(directoryRepo.setArchived("acct-1", "g:active", archived = true, groupId = "g:active") is ClientResult.Ready)
            assertTrue(directoryRepo.setHidden("acct-1", "g:active", hidden = true, groupId = "g:active") is ClientResult.Ready)
            assertTrue(directoryRepo.purge("acct-1", "g:active", groupId = "g:active") is ClientResult.Ready)
            assertFalse("group purge must erase local group attachment cache directory", actualGroupDir.exists())

            val controlCalls = transport.calls.filter {
                it.method in setOf(
                    "conversation.archive",
                    "conversation.hide",
                    "conversation.purge",
                    "group.archive",
                    "group.hide",
                    "group.purge"
                )
            }
            assertEquals(
                listOf(
                    "conversation.archive",
                    "conversation.hide",
                    "conversation.purge",
                    "group.archive",
                    "group.hide",
                    "group.purge"
                ),
                controlCalls.map { it.method }
            )
            assertEquals("dm:active", controlCalls[0].body["conversation_id"]?.jsonPrimitive?.content)
            assertEquals(true, controlCalls[0].body["archived"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("dm:active", controlCalls[1].body["conversation_id"]?.jsonPrimitive?.content)
            assertEquals(true, controlCalls[1].body["hidden"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(setOf("conversation_id"), controlCalls[2].body.keys)
            assertEquals("g:active", controlCalls[3].body["group_id"]?.jsonPrimitive?.content)
            assertEquals(true, controlCalls[3].body["archived"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("g:active", controlCalls[4].body["group_id"]?.jsonPrimitive?.content)
            assertEquals(true, controlCalls[4].body["hidden"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(setOf("group_id"), controlCalls[5].body.keys)

            // Opening a hidden DM automatically calls conversation.hide {hidden: false}, while opening a visible DM does not.
            transport.calls.clear()
            val historyRepo = DefaultMessageHistoryRepository(
                transport = transport,
                hasMethod = { true }
            )
            assertTrue(historyRepo.header("acct-1", "dm:active") is ClientResult.Ready)
            assertTrue(
                "visible DM open must emit zero conversation.hide calls",
                transport.calls.none { it.method == "conversation.hide" }
            )

            val unhiddenHeader = (historyRepo.header("acct-1", "dm:hidden") as ClientResult.Ready).value
            assertFalse(unhiddenHeader.hidden)
            val unhideCall = transport.calls.single { it.method == "conversation.hide" }
            assertEquals("dm:hidden", unhideCall.body["conversation_id"]?.jsonPrimitive?.content)
            assertEquals(false, unhideCall.body["hidden"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            client.close()
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun openingHiddenMlsGroupAutomaticallyUnhidesWhileVisibleGroupEmitsZeroHideRpc() = runTest(timeout = 5.seconds) {
        val unhideCalls = mutableListOf<Pair<String, Boolean>>()
        var currentGroup = sampleGroup(MlsGroupRole.MEMBER, hidden = false)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                ClientResult.Ready(currentGroup)

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                MlsGroupHistory(posts = listOf(peerPost(1L, "p1")), floorLogSeq = 1L, lastLogSeq = 1L, more = false)
            )

            override suspend fun setHidden(account: String, groupId: String, hidden: Boolean): ClientResult<Unit> {
                unhideCalls += groupId to hidden
                currentGroup = currentGroup.copy(hidden = hidden)
                return ClientResult.Ready(Unit)
            }

            override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
        }
        val session = MlsGroupSession(repo, backgroundScope)

        // Negative control: opening an already-visible group emits zero setHidden calls.
        session.openGroup("acct-1", "grp-1")
        runCurrent()
        assertTrue(unhideCalls.isEmpty())

        // Positive control: opening a hidden group unhides it and preserves historical posts intact.
        currentGroup = sampleGroup(MlsGroupRole.MEMBER, hidden = true)
        session.openGroup("acct-1", "grp-1")
        runCurrent()
        assertEquals(listOf("grp-1" to false), unhideCalls)
        assertEquals(listOf("p1"), session.timeline("acct-1", "grp-1").first().window.posts.map { it.postId })
    }

    @Test
    fun messageHistoryRepositoryParsesReactionActorsAndDirectSurfaceReactionsAndTombstones() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            completionBody = Json.parseToJsonElement(
                """
                {
                  "schema": "ramflux.message.read_model.v1",
                  "conversation_id": "conv-1",
                  "messages": [
                    {
                      "id": "msg-card-deleted",
                      "conversation_id": "conv-1",
                      "kind": "surface",
                      "state": "tombstone",
                      "is_own": true,
                      "hlc_ms": 13000,
                      "device_sequence": "00000000000000000003"
                    },
                    {
                      "id": "msg-card-live",
                      "conversation_id": "conv-1",
                      "kind": "surface",
                      "state": "content",
                      "is_own": false,
                      "hlc_ms": 12000,
                      "device_sequence": "00000000000000000002",
                      "reactions": [
                        {"token": "🎉", "count": 1, "mine": true, "actors": ["me"]}
                      ]
                    },
                    {
                      "id": "msg-text-1",
                      "conversation_id": "conv-1",
                      "kind": "message",
                      "state": "content",
                      "is_own": false,
                      "hlc_ms": 11000,
                      "device_sequence": "00000000000000000001",
                      "text": "Hello",
                      "reactions": [
                        {"token": "👍", "count": 2, "mine": true, "actors": ["me", "peer-a"]},
                        {"token": "🔥", "count": 1, "mine": false, "by": ["peer-b"]}
                      ]
                    }
                  ]
                }
                """.trimIndent()
            ).jsonObject
        }
        val client = (CoreClient.open(abi, "/test/cmc-history", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            val page = (repo.page("acct-1", "conv-1", null) as ClientResult.Ready).value
            val textEntry = page.rows.single() as MessageSummary
            assertEquals(listOf("me", "peer-a"), textEntry.reactions[0].actors)
            assertEquals(listOf("peer-b"), textEntry.reactions[1].actors)
            assertEquals(false, page.surfaceOwn["msg-card-live"])
            assertEquals("🎉", page.surfaceReactions.getValue("msg-card-live").single().token)
            assertEquals(true, page.surfaceReactions.getValue("msg-card-live").single().mine)
            assertEquals(setOf("msg-card-deleted"), page.tombstonedSurfaceMessageIds)
        } finally {
            client.close()
        }
    }
}
