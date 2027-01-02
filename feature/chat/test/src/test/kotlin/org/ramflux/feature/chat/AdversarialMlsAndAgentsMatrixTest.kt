// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AgentAccess
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.AgentLifecycle
import org.ramflux.data.AgentPage
import org.ramflux.data.AgentPersona
import org.ramflux.data.AgentProgressSignal
import org.ramflux.data.AgentSummary
import org.ramflux.data.ChatSignal
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactAttempt
import org.ramflux.data.ContactCommand
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactIdentityRepository
import org.ramflux.data.ContactOperation
import org.ramflux.data.ContactRequestSummary
import org.ramflux.data.ContactSummary
import org.ramflux.data.ConversationHeader
import org.ramflux.data.ConversationSecurity
import org.ramflux.data.ConversationUsage
import org.ramflux.data.IdentityChange
import org.ramflux.data.IdentityState
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaAttachment
import org.ramflux.data.MediaKind
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaStorage
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAttachment
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupEdit
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupReact
import org.ramflux.data.MlsGroupReaction
import org.ramflux.data.MlsGroupRead
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.NoMediaStager
import org.ramflux.data.TaskAttempt
import org.ramflux.data.TaskContext
import org.ramflux.data.TaskDirectoryRepository
import org.ramflux.data.TaskOutcome
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskStep
import org.ramflux.data.TaskTopic
import org.ramflux.data.TimelinePage
import org.ramflux.data.UnavailableAgentDirectory
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.UnavailableReason
import org.ramflux.data.WindowedPage
import org.ramflux.data.cards.UnavailableCardSessionRepository
import org.ramflux.designsystem.UiText

@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialMlsAndAgentsMatrixTest {

    @get:Rule
    val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun matrix3MlsFiveMessageBurstReplyEditReactDeleteMentionsAttachmentsAndTabSwitchMonotonicRead() {
        runTest(timeout = 10.seconds) {
            val tempDir = Files.createTempDirectory("rf-mls-adv").toFile()
            try {
                val cachedPhoto = File(tempDir, "cached.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 32)
                val sendGates = Array(6) { CompletableDeferred<Unit>() }
                var sendIndex = 0
                val myRole = MlsGroupRole.MEMBER
                val sentPayloads = mutableListOf<Triple<String, String?, List<String>>>()
                val editedPosts = mutableListOf<Triple<String, String, Long>>()
                val reactedPosts = mutableListOf<Triple<String, String, Boolean>>()
                val deletedPosts = mutableListOf<String>()
                val markedByGroup = linkedMapOf<String, MutableList<Long>>()
                val groupPosts = linkedMapOf<String, MutableList<MlsGroupPost>>(
                    "g-alpha" to mutableListOf(
                        MlsGroupPost(
                            logSeq = 1L,
                            postId = "p-seed",
                            author = MlsGroupAuthor("qa-b-anchor", "QA-B", aiFlag = false, isMe = false),
                            appendedAt = 1_766_000_000_000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Seed from QA-B",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(1L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null,
                            attachments = listOf(
                                MlsGroupAttachment("att-1", "cached.png", "image/png", 3L, expired = false, width = 64, height = 64)
                            )
                        )
                    ),
                    "g-beta" to mutableListOf(
                        MlsGroupPost(
                            logSeq = 8L,
                            postId = "p-beta-8",
                            author = MlsGroupAuthor("qa-b-anchor", "QA-B", aiFlag = false, isMe = false),
                            appendedAt = 1_766_000_001_000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Beta msg",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(8L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                    )
                )

                val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                    override fun events(account: String) = events
                    override suspend fun info(account: String, groupId: String) = ClientResult.Ready(
                        MlsGroup(
                            groupId = groupId,
                            name = groupId,
                            members = 4L,
                            agents = 1L,
                            approval = false,
                            myRole = myRole,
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
                            lastLogSeq = groupPosts[groupId]?.maxOfOrNull { it.logSeq ?: 0L } ?: 0L,
                            lastActivityAt = 1_766_000_002_000L,
                            unread = 2L,
                            unreadMentions = 0L,
                            readLogSeq = 0L,
                            lastPost = null
                        )
                    )

                    override suspend fun members(account: String, groupId: String, cursor: String?) = ClientResult.Ready(
                        MlsGroupPage(
                            items = listOf(
                                MlsGroupMember("me-anchor", "Me", myRole, aiFlag = false, devices = 1, isMe = true),
                                MlsGroupMember("qa-b-anchor", "QA-B", MlsGroupRole.MEMBER, aiFlag = false, devices = 1, isMe = false),
                                MlsGroupMember("prx-owned", "Atlas-AI", MlsGroupRole.MEMBER, aiFlag = true, devices = 1, isMe = false),
                                MlsGroupMember("prx-other", "Other-AI", MlsGroupRole.MEMBER, aiFlag = true, devices = 1, isMe = false)
                            ),
                            cursor = null
                        )
                    )

                    override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                        ClientResult.Ready(
                            MlsGroupHistory(
                                posts = groupPosts[groupId].orEmpty().filter { row ->
                                    val seq = row.logSeq ?: 0L
                                    (afterLogSeq == null || seq > afterLogSeq) && (beforeLogSeq == null || seq < beforeLogSeq)
                                },
                                floorLogSeq = 1L,
                                lastLogSeq = groupPosts[groupId]?.maxOfOrNull { it.logSeq ?: 0L } ?: 0L,
                                more = false
                            )
                        )

                    override suspend fun send(
                        account: String,
                        groupId: String,
                        text: String,
                        replyTo: String?,
                        mentions: List<String>
                    ): ClientResult<MlsGroupSend> {
                        sentPayloads += Triple(text, replyTo, mentions)
                        if (text == "/new") {
                            return ClientResult.Ready(MlsGroupSend("p-reset", MlsGroupPostState.Sent(50L)))
                        }
                        val idx = sendIndex++
                        if (idx < sendGates.size) sendGates[idx].await()
                        if (text == "fail-same") {
                            return ClientResult.Ready(MlsGroupSend("p-fail", MlsGroupPostState.Failed("host_unreachable")))
                        }
                        val seq = 2L + idx
                        val post = MlsGroupPost(
                            logSeq = seq,
                            postId = "p-burst-${idx + 1}",
                            author = MlsGroupAuthor("me-anchor", "Me", aiFlag = false, isMe = true),
                            appendedAt = 1_766_000_010_000L + idx * 100L,
                            kind = MlsGroupPostKind.TEXT,
                            text = text,
                            replyTo = replyTo,
                            mentions = mentions,
                            state = MlsGroupPostState.Sent(seq),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                        if (groupPosts[groupId]!!.none { it.postId == post.postId }) {
                            groupPosts[groupId]!!.add(post)
                        }
                        return ClientResult.Ready(MlsGroupSend(post.postId, MlsGroupPostState.Sent(seq)))
                    }

                    override suspend fun editPost(
                        account: String,
                        groupId: String,
                        postId: String,
                        text: String,
                        expectedRevision: Long
                    ): ClientResult<MlsGroupEdit> {
                        editedPosts += Triple(postId, text, expectedRevision)
                        return ClientResult.Ready(MlsGroupEdit(postId, expectedRevision + 1L, 1_766_000_020_000L, 2L, queued = false))
                    }

                    override suspend fun reactPost(
                        account: String,
                        groupId: String,
                        postId: String,
                        token: String,
                        remove: Boolean
                    ): ClientResult<MlsGroupReact> {
                        reactedPosts += Triple(postId, token, remove)
                        return ClientResult.Ready(
                            MlsGroupReact(postId, token, remove, changed = true, reactions = emptyList(), logSeq = 2L, queued = false)
                        )
                    }

                    override suspend fun delete(account: String, groupId: String, postId: String): ClientResult<MlsGroupSend> {
                        deletedPosts += postId
                        return ClientResult.Ready(MlsGroupSend(postId, MlsGroupPostState.Deleted))
                    }

                    override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                        markedByGroup.getOrPut(groupId) { mutableListOf() }.add(logSeq)
                        return ClientResult.Ready(MlsGroupRead(readLogSeq = logSeq, unread = 0L, unreadMentions = 0L))
                    }

                    override fun cachedGroupAttachment(
                        account: String,
                        groupId: String,
                        postId: String,
                        index: Int,
                        fileName: String?,
                        mime: String?,
                        expectedSize: Long?
                    ): String? = if (postId == "p-seed") cachedPhoto.path else null
                }

                val fakeAgents = object : AgentDirectoryRepository by UnavailableAgentDirectory {
                    override suspend fun agentPage(account: String, cursor: String?) = ClientResult.Ready(
                        AgentPage(
                            WindowedPage(
                                listOf(
                                    AgentSummary(
                                        anchor = "prx-owned",
                                        persona = AgentPersona("Atlas-AI", "", "Coder"),
                                        lifecycle = AgentLifecycle.ACTIVE,
                                        role = "assistant",
                                        access = AgentAccess("owner", "owner", 1)
                                    )
                                ),
                                null,
                                null
                            ),
                            "j1"
                        )
                    )
                }

                val session = MlsGroupSession(repo, backgroundScope, clock = { 1_766_000_010_000L })
                val vm = MlsGroupChatViewModel(
                    session = session,
                    notices = InMemoryMlsGroupNotices(),
                    clock = { 1_766_000_010_000L },
                    agents = fakeAgents
                )
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }

                vm.onAction(ChatAction.Load("a", "g-alpha", "g-alpha", "Core QA"))
                runCurrent()

                val seedRow = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "l1" }
                assertEquals(AttachmentStatus.READY, seedRow.attachments.single().status)
                assertEquals(cachedPhoto.path, seedRow.attachments.single().localPath)

                vm.onAction(ChatAction.Draft("Contact user@example.com please", cursor = 24))
                runCurrent()
                assertNull("email address must NEVER trigger @mention overlay", vm.state.value.mls?.mention)

                vm.onAction(ChatAction.Draft("Hey @QA-B", cursor = 9))
                runCurrent()
                assertEquals(listOf("qa-b-anchor"), vm.state.value.mls?.mention?.rows?.map { it.anchor })
                vm.onAction(ChatAction.MentionPick("qa-b-anchor", "QA-B"))
                runCurrent()
                assertEquals("Hey @QA-B ", vm.state.value.draft)

                val burstTexts = listOf(vm.state.value.draft.trim(), "mls-2", "mls-3", "mls-4", "mls-5")
                vm.onAction(ChatAction.Send)
                runCurrent()
                for (i in 1 until 5) {
                    vm.onAction(ChatAction.Draft(burstTexts[i]))
                    vm.onAction(ChatAction.Send)
                    runCurrent()
                }

                val unsealedMlsRow = vm.state.value.rows.filterIsInstance<MessageItem>().last()
                assertTrue(unsealedMlsRow.id.startsWith("u"))
                vm.onAction(ChatAction.Select(unsealedMlsRow.id))
                vm.onAction(ChatAction.Reply)
                assertEquals(ComposerMode.SEND, vm.state.value.composer)
                vm.onAction(ChatAction.Select(unsealedMlsRow.id))
                vm.onAction(ChatAction.Edit)
                assertEquals(ComposerMode.SEND, vm.state.value.composer)

                for (idx in listOf(1, 3)) {
                    val seq = 2L + idx
                    val earlyPost = MlsGroupPost(
                        logSeq = seq,
                        postId = "p-burst-${idx + 1}",
                        author = MlsGroupAuthor("me-anchor", "Me", aiFlag = false, isMe = true),
                        appendedAt = 1_766_000_010_000L + idx * 100L,
                        kind = MlsGroupPostKind.TEXT,
                        text = burstTexts[idx],
                        replyTo = null,
                        mentions = emptyList(),
                        state = MlsGroupPostState.Sent(seq),
                        changes = emptyList(),
                        settingsName = null,
                        settingsApproval = null,
                        by = null
                    )
                    groupPosts["g-alpha"]!!.add(earlyPost)
                    events.emit(MlsGroupSignal.Post("g-alpha", earlyPost))
                    runCurrent()
                    assertEquals(6, vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }.size)
                }

                for (idx in listOf(4, 2, 0, 3, 1)) {
                    sendGates[idx].complete(Unit)
                    runCurrent()
                }
                val settledRows = vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }
                assertEquals(6, settledRows.size)
                assertEquals(listOf("Seed from QA-B") + burstTexts, settledRows.map { (it.content as UiText.Data).value })
                assertEquals(listOf("qa-b-anchor"), sentPayloads.first().third)

                sendGates[5].complete(Unit)
                vm.onAction(ChatAction.Draft("fail-same"))
                vm.onAction(ChatAction.Send)
                runCurrent()
                val withFailed = vm.state.value.rows.filterIsInstance<MessageItem>().last()
                assertEquals(LocalDelivery.FAILED, withFailed.delivery)
                vm.onAction(ChatAction.Discard(withFailed.id))
                runCurrent()

                vm.onAction(ChatAction.Select("l1"))
                vm.onAction(ChatAction.Reply)
                assertEquals(ComposerMode.REPLY, vm.state.value.composer)
                vm.onAction(ChatAction.CancelComposer)

                vm.onAction(ChatAction.Select("l2"))
                vm.onAction(ChatAction.Edit)
                assertEquals(ComposerMode.EDIT, vm.state.value.composer)
                vm.onAction(ChatAction.Draft("Hey @QA-B edited"))
                vm.onAction(ChatAction.Send)
                runCurrent()
                assertEquals(Triple("p-burst-1", "Hey @QA-B edited", 1L), editedPosts.single())
                assertTrue(
                    "synchronous editPost reply must mark row edited even before group.event arrives",
                    vm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l2" }.edited
                )
                events.emit(
                    MlsGroupSignal.PostEdited("g-alpha", "p-burst-1", "Hey @QA-B edited rev1", 1L, 1_766_000_021_000L, 20L)
                )
                runCurrent()
                val editedRow = vm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l2" }
                assertTrue(editedRow.edited)
                assertEquals("Hey @QA-B edited rev1", (editedRow.content as UiText.Data).value)

                vm.onAction(ChatAction.Select("l2"))
                vm.onAction(ChatAction.React("🔥"))
                runCurrent()
                assertEquals(Triple("p-burst-1", "🔥", false), reactedPosts.last())
                events.emit(
                    MlsGroupSignal.Reaction(
                        "g-alpha",
                        "p-burst-1",
                        "🔥",
                        remove = false,
                        reactions = listOf(
                            MlsGroupReaction("🔥", 1L, mine = true, by = listOf("me-anchor")),
                            MlsGroupReaction("👻", 0L, mine = false, by = emptyList())
                        ),
                        logSeq = 21L,
                        actor = "me-anchor"
                    )
                )
                runCurrent()
                assertEquals(
                    "zero-count reactions must be suppressed while active reaction renders",
                    listOf(ReactionCount("🔥", 1, mine = true, kotlinx.collections.immutable.persistentListOf("me-anchor"))),
                    vm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l2" }.reactions
                )
                vm.onAction(ChatAction.Select("l2"))
                vm.onAction(ChatAction.React("🔥"))
                runCurrent()
                assertEquals(Triple("p-burst-1", "🔥", true), reactedPosts.last())

                vm.onAction(ChatAction.Select("l3"))
                vm.onAction(ChatAction.DeleteForEveryone)
                assertTrue(vm.state.value.mls?.confirmDelete == true)
                vm.onAction(ChatAction.ConfirmDelete)
                runCurrent()
                assertEquals(listOf("p-burst-2"), deletedPosts)

                // Multi-agent group `/new` reset gate: non-admin can reset owned `prx-owned`, but CANNOT reset `prx-other`.
                vm.onAction(ChatAction.MlsResetAgent("prx-other", "Other-AI"))
                runCurrent()
                assertNull("non-admin non-owner must NEVER open /new reset confirmation", vm.state.value.mls?.confirmResetAgent)

                vm.onAction(ChatAction.MlsResetAgent("prx-owned", "Atlas-AI"))
                runCurrent()
                assertEquals("Atlas-AI", vm.state.value.mls?.confirmResetAgent)
                vm.onAction(ChatAction.MlsConfirmResetAgent)
                runCurrent()
                assertEquals(Triple("/new", null, listOf("prx-owned")), sentPayloads.last())

                vm.onAction(ChatAction.Shown("l6"))
                vm.onAction(ChatAction.Shown("l4"))
                vm.onAction(ChatAction.Load("a", "g-beta", "g-beta", "Beta"))
                runCurrent()
                vm.onAction(ChatAction.Shown("l8"))
                vm.onAction(ChatAction.Load("a", "g-alpha", "g-alpha", "Core QA"))
                runCurrent()
                vm.onAction(ChatAction.Shown("l5"))
                runCurrent()

                val alphaMarks = markedByGroup["g-alpha"].orEmpty()
                assertTrue(alphaMarks.isNotEmpty())
                assertEquals(alphaMarks.sorted().distinct(), alphaMarks)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun matrix4AgentProgressNoGhostSpinnerDetailsGalleryAndSupervisedApprovalsDedupAndCleanup() {
        runTest(timeout = 10.seconds) {
            val serverRows = mutableListOf(
                MessageSummary(
                    id = "m-img",
                    sender = "agent-1",
                    own = false,
                    deleted = false,
                    text = "Chart",
                    createdAt = 1_766_000_000L,
                    attachments = listOf(MediaAttachment("m-img", 0, MediaKind.IMAGE, "image/png", "chart.png", 120L, null, null))
                ),
                MessageSummary(
                    id = "m-doc",
                    sender = "agent-1",
                    own = false,
                    deleted = false,
                    text = "Report",
                    createdAt = 1_766_000_001L,
                    attachments = listOf(MediaAttachment("m-doc", 0, MediaKind.FILE, "application/pdf", "audit.pdf", 512L, null, null))
                )
            )
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                heading = ClientResult.Ready(ConversationHeader("PRX Coder", peer = "agent-1", ai = true))
                paging = { ClientResult.Ready(TimelinePage(serverRows.toList(), null)) }
            }

            val stoppedTurns = mutableListOf<Triple<String, String, String?>>()
            val agents = object : AgentDirectoryRepository by UnavailableAgentDirectory {
                override suspend fun stopTurn(
                    account: String,
                    agentAccountId: String,
                    conversationId: String,
                    turnId: String?
                ): ClientResult<Boolean> {
                    stoppedTurns += Triple(agentAccountId, conversationId, turnId)
                    return ClientResult.Ready(true)
                }
            }

            val taskUpdates = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 8)
            val liveTasks = mutableListOf(
                TaskRecord(
                    id = "prx-task-live",
                    conversation = "dm:agent",
                    version = 2uL,
                    title = "Run test suite",
                    state = "needs_me",
                    requester = "human",
                    assignee = "agent-1",
                    steps = listOf(TaskStep("approval", "Execute bash", "needs_me", "approval")),
                    result = null,
                    pendingResolution = false,
                    stalled = false
                ),
                TaskRecord(
                    id = "prx-task-done",
                    conversation = "dm:agent",
                    version = 5uL,
                    title = "Completed task",
                    state = "done",
                    requester = "human",
                    assignee = "agent-1",
                    steps = emptyList(),
                    result = "All green",
                    pendingResolution = false,
                    stalled = false
                )
            )
            val livePerms = mutableListOf(
                TaskPermission(
                    id = "approval:raw-dup-1",
                    reference = "raw-dup-1",
                    kind = TaskPermissionKind.APPROVAL,
                    server = null,
                    tool = "bash.exec",
                    status = "pending",
                    expires = 1_900_000_000L,
                    scope = null,
                    revoked = null,
                    fullDelegation = null,
                    capabilities = listOf("external_tool_invoke"),
                    registryHash = null,
                    manifestHash = null,
                    argumentsHash = "h1",
                    decision = null,
                    grant = "grant_raw-dup-1",
                    conversation = "dm:agent",
                    task = "prx-task-live",
                    step = "approval",
                    openingRevision = 2uL,
                    requester = "human",
                    assignee = "agent-1",
                    executor = "desk-1",
                    delivery = null,
                    reason = null,
                    confirmation = "attended_local"
                ),
                TaskPermission(
                    id = "approval:task_approval_1",
                    reference = "task_approval_1",
                    kind = TaskPermissionKind.APPROVAL,
                    server = null,
                    tool = "bash.exec",
                    status = "pending",
                    expires = 1_900_000_000L,
                    scope = null,
                    revoked = null,
                    fullDelegation = null,
                    capabilities = listOf("external_tool_invoke"),
                    registryHash = null,
                    manifestHash = null,
                    argumentsHash = "h1",
                    decision = "raw-dup-1",
                    grant = "grant_raw-dup-1",
                    conversation = "dm:agent",
                    task = "prx-task-live",
                    step = "approval",
                    openingRevision = 2uL,
                    requester = "human",
                    assignee = "agent-1",
                    executor = "desk-1",
                    delivery = null,
                    reason = null,
                    confirmation = "task_requester"
                ),
                TaskPermission(
                    id = "approval:task_approval_retired",
                    reference = "task_approval_retired",
                    kind = TaskPermissionKind.APPROVAL,
                    server = null,
                    tool = "fs.delete",
                    status = "pending",
                    expires = 1_900_000_000L,
                    scope = null,
                    revoked = null,
                    fullDelegation = null,
                    capabilities = listOf("external_tool_invoke"),
                    registryHash = null,
                    manifestHash = null,
                    argumentsHash = "h2",
                    decision = "raw-retired",
                    grant = "grant_retired",
                    conversation = "dm:agent",
                    task = "prx-task-missing",
                    step = "approval",
                    openingRevision = 1uL,
                    requester = "human",
                    assignee = "agent-1",
                    executor = "desk-1",
                    delivery = null,
                    reason = null,
                    confirmation = "task_requester"
                ),
                TaskPermission(
                    id = "approval:expired-standalone",
                    reference = "expired-standalone",
                    kind = TaskPermissionKind.APPROVAL,
                    server = null,
                    tool = "net.fetch",
                    status = "pending",
                    expires = 1_700_000_000L,
                    scope = null,
                    revoked = null,
                    fullDelegation = null,
                    capabilities = listOf("external_tool_invoke"),
                    registryHash = null,
                    manifestHash = null,
                    argumentsHash = "h3",
                    decision = null,
                    grant = null,
                    conversation = "dm:agent",
                    task = null,
                    step = null,
                    openingRevision = null,
                    requester = "human",
                    assignee = "agent-1",
                    executor = null,
                    delivery = null,
                    reason = null,
                    confirmation = "attended_local"
                ),
                TaskPermission(
                    id = "approval:stale-done",
                    reference = "stale-done",
                    kind = TaskPermissionKind.APPROVAL,
                    server = null,
                    tool = "git.push",
                    status = "pending",
                    expires = 1_900_000_000L,
                    scope = null,
                    revoked = null,
                    fullDelegation = null,
                    capabilities = listOf("external_tool_invoke"),
                    registryHash = null,
                    manifestHash = null,
                    argumentsHash = "h4",
                    decision = null,
                    grant = null,
                    conversation = "dm:agent",
                    task = "prx-task-done",
                    step = "approval",
                    openingRevision = 5uL,
                    requester = "human",
                    assignee = "agent-1",
                    executor = null,
                    delivery = null,
                    reason = null,
                    confirmation = "task_requester"
                )
            )
            val decisions = mutableListOf<Pair<String, Boolean>>()
            val tasksRepo = object : TaskDirectoryRepository {
                override suspend fun contextPage(account: String, cursor: String?) =
                    ClientResult.Ready(WindowedPage(emptyList<TaskContext>(), null, null))

                override suspend fun taskPage(account: String, conversation: String, cursor: String?) =
                    ClientResult.Ready(WindowedPage(liveTasks.toList(), null, null))

                override suspend fun detail(account: String, conversation: String, task: String) =
                    liveTasks.firstOrNull { it.id == task }?.let { ClientResult.Ready(it) }
                        ?: ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))

                override suspend fun permissionPage(account: String, cursor: String?) =
                    ClientResult.Ready(WindowedPage(livePerms.toList(), null, null))

                override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String) =
                    livePerms.firstOrNull { it.reference == reference }?.let { ClientResult.Ready(it) }
                        ?: ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))

                override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> {
                    decisions += expected.reference to approve
                    val idx = livePerms.indexOfFirst { it.reference == expected.reference }
                    if (idx >= 0) livePerms[idx] = livePerms[idx].copy(status = if (approve) "approved" else "denied")
                    return ClientResult.Ready(Unit)
                }

                override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> =
                    ClientResult.Unavailable(ClientFeature.TASKS, UnavailableReason.UNSUPPORTED_BY_CORE)

                override fun pending(account: String): TaskAttempt? = null
                override suspend fun contextualAvailability() =
                    ClientResult.Unavailable(ClientFeature.TASKS, UnavailableReason.FEATURE_NOT_INSTALLED)

                override fun updates(account: String, topics: Set<TaskTopic>) = taskUpdates
            }

            val media = FakeChatMedia()
            val session = FakeChatSession()
            val vm = ChatViewModel(
                history = history,
                accounts = FakeChatAccounts(),
                session = session,
                drafts = FakeChatDrafts(),
                media = media,
                stager = NoMediaStager,
                queue = MediaTransfers(media, session, backgroundScope),
                cards = UnavailableCardSessionRepository(),
                store = FakeChatOutbox(),
                agents = agents,
                tasks = tasksRepo
            )
            vm.clockMs = { 1_766_000_050_000L }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }

            vm.onAction(ChatAction.Load("a", "dm:agent"))
            runCurrent()

            val taskItems = vm.state.value.rows.filterIsInstance<TaskItem>()
            assertTrue("orphan/expired approvals must NEVER render standalone cards", taskItems.none { it.standaloneApproval })
            val liveCard = taskItems.single { it.task.id == "prx-task-live" }
            assertEquals(
                "raw-dup-1 must deduplicate in favor of task_approval_1",
                listOf("task_approval_1"),
                liveCard.approvals.map { it.reference }
            )
            val doneCard = taskItems.single { it.task.id == "prx-task-done" }
            assertTrue("terminal task must NEVER expose pending decidable approval", doneCard.approvals.isEmpty())

            vm.onAction(ChatAction.TaskRequestApprovalDecision("prx-task-live", "task_approval_1", approve = true))
            vm.onAction(ChatAction.TaskConfirmAction)
            runCurrent()
            assertEquals(listOf("task_approval_1" to true), decisions)
            val approvedCard = vm.state.value.rows.filterIsInstance<TaskItem>().single { it.task.id == "prx-task-live" }
            assertFalse(approvedCard.busy)
            assertEquals("approved", approvedCard.approvals.single().status)

            livePerms += livePerms[1].copy(
                id = "approval:task_approval_2",
                reference = "task_approval_2",
                status = "pending",
                decision = null
            )
            taskUpdates.emit(ClientResult.Ready(Unit))
            runCurrent()
            vm.onAction(ChatAction.TaskRequestApprovalDecision("prx-task-live", "task_approval_2", approve = false))
            vm.onAction(ChatAction.TaskConfirmAction)
            runCurrent()
            assertEquals("task_approval_2" to false, decisions.last())
            assertFalse(vm.state.value.rows.filterIsInstance<TaskItem>().single { it.task.id == "prx-task-live" }.busy)

            history.signal(
                ChatSignal(
                    refresh = false,
                    conversationId = "dm:agent",
                    agentProgress = AgentProgressSignal("dm:agent", "run-1", "typing", state = "thinking", turnId = "turn-77")
                )
            )
            runCurrent()
            assertTrue(vm.state.value.peerTyping)

            vm.onAction(ChatAction.StopAgentTurn(null, null))
            runCurrent()
            assertEquals(listOf(Triple("agent-1", "dm:agent", "turn-77")), stoppedTurns)
            assertFalse(vm.state.value.peerTyping)

            history.signal(
                ChatSignal(
                    refresh = false,
                    conversationId = "dm:agent",
                    agentProgress = AgentProgressSignal(
                        "dm:agent",
                        "run-2",
                        "tool",
                        state = "thinking",
                        tool = "pytest",
                        taskId = "turn-78.pytest-1",
                        turnId = "turn-78"
                    )
                )
            )
            runCurrent()
            assertTrue(vm.state.value.peerTyping)

            history.signal(
                ChatSignal(
                    refresh = false,
                    conversationId = "dm:agent",
                    agentProgress = AgentProgressSignal("dm:agent", "run-2", "final", state = "done", turnId = "turn-78")
                )
            )
            runCurrent()
            assertFalse("terminal agent.progress must immediately clear peerTyping spinner", vm.state.value.peerTyping)

            history.signal(
                ChatSignal(
                    refresh = false,
                    conversationId = "dm:agent",
                    agentProgress = AgentProgressSignal("dm:agent", "run-3", "delta", turnId = "turn-79")
                )
            )
            runCurrent()
            assertTrue(vm.state.value.peerTyping)
            serverRows += MessageSummary(
                "m-reply-3",
                "agent-1",
                own = false,
                deleted = false,
                text = "Multi-turn answer",
                createdAt = 1_766_000_060L
            )
            history.signal(ChatSignal(refresh = true, conversationId = "dm:agent"))
            runCurrent()
            assertFalse("incoming agent message must immediately clear peerTyping spinner", vm.state.value.peerTyping)

            vm.onAction(ChatAction.OpenGallery)
            runCurrent()
            assertEquals(listOf("m-img/0"), vm.state.value.gallery?.items?.map { it.key })
            vm.onAction(ChatAction.GalleryTab(GalleryTab.FILES))
            runCurrent()
            assertEquals(listOf("m-doc/0"), vm.state.value.gallery?.items?.map { it.key })
            vm.onAction(ChatAction.CloseGallery)
            runCurrent()
            assertNull(vm.state.value.gallery)

            val detailsContacts = object : ContactDirectoryRepository {
                override suspend fun contacts(account: String) =
                    ClientResult.Ready(listOf(ContactSummary("link-1", "p-agent", "PRX Coder", false, "agent-1", ai = true)))
                override suspend fun requests(account: String) = ClientResult.Ready(emptyList<ContactRequestSummary>())
                override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = error("unused")
                override fun attempts(account: String): List<ContactAttempt> = emptyList()
                override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = error("unused")
            }
            val detailsIdentity = object : ContactIdentityRepository {
                override suspend fun identity(account: String, contact: String) =
                    ClientResult.Ready(IdentityState.VERIFIED to (null as IdentityChange?))
                override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
                    ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
                override suspend fun accept(account: String, contact: String, newAnchor: String) = error("unused")
            }
            val detailsMedia = object : MediaRepository by FakeChatMedia() {
                override suspend fun storage(account: String) = MediaStorage(632L, 0L, listOf(ConversationUsage("dm:agent", 632L)))
                override suspend fun conversationStorageBytes(account: String, conversation: String): Long =
                    if (conversation == "dm:agent") 632L else 0L
            }
            val detailsVm = DirectDetailsViewModel(history, detailsContacts, FakeChatSession(), detailsMedia, detailsIdentity)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { detailsVm.state.collect() }
            detailsVm.open("a", "dm:agent", "PRX Coder")
            runCurrent()
            assertTrue(detailsVm.state.value.ai)
            assertEquals("PRX Coder", detailsVm.state.value.name)
            assertEquals(632L, detailsVm.state.value.storageBytes)
        }
    }
}
