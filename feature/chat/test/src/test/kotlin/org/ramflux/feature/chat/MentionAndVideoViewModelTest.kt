// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaAttachment
import org.ramflux.data.MediaKind
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAttachment
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupChange
import org.ramflux.data.MlsGroupChangeKind
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRead
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.StageResult
import org.ramflux.data.StagedMedia
import org.ramflux.data.TransferState
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.UiText
import org.ramflux.feature.chat.impl.R

@OptIn(ExperimentalCoroutinesApi::class)
class MentionAndVideoViewModelTest {
    private val main = StandardTestDispatcher()
    private val stamp = 1_700_000_000L

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun <T> TestScope.taking(flow: Flow<T>): MutableList<T> {
        val got = mutableListOf<T>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect { got += it } }
        return got
    }

    private fun sampleMembers(): List<MlsGroupMember> = listOf(
        MlsGroupMember("a-me", "Self User", MlsGroupRole.OWNER, aiFlag = false, devices = 1L, isMe = true),
        MlsGroupMember("a-alice", "Alice", MlsGroupRole.MEMBER, aiFlag = false, devices = 1L, isMe = false),
        MlsGroupMember("a-prx", "PRX Bot", MlsGroupRole.MEMBER, aiFlag = true, devices = 1L, isMe = false),
        MlsGroupMember("a-bob", "Bob", MlsGroupRole.ADMIN, aiFlag = false, devices = 2L, isMe = false)
    )

    private fun sampleGroup(id: String = "g1") = MlsGroup(
        groupId = id,
        name = "QA Group",
        members = 4L,
        agents = 1L,
        approval = false,
        myRole = MlsGroupRole.OWNER,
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
        lastLogSeq = 1L,
        lastActivityAt = stamp * 1_000L,
        unread = 0L,
        unreadMentions = 0L,
        readLogSeq = 1L,
        lastPost = null
    )

    private fun minimalMp4Bytes(): ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70,
        0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x02, 0x00,
        0x69, 0x73, 0x6F, 0x6D,
        0x00, 0x00, 0x00, 0x08, 0x6D, 0x6F, 0x6F, 0x76
    )

    @Test
    fun mlsInlineMentionTriggersFiltersReplacesMidStringAndTransmitsStructuredMentions() = runTest(main, timeout = 5.seconds) {
        val sentTexts = mutableListOf<Pair<String, List<String>>>()
        val sentAttachments = mutableListOf<Pair<String?, List<String>>>()
        var memberLoads = 0
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))

            override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
                memberLoads++
                return ClientResult.Ready(MlsGroupPage(sampleMembers(), null))
            }

            override suspend fun send(
                account: String,
                groupId: String,
                text: String,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> {
                sentTexts += text to mentions
                return ClientResult.Ready(MlsGroupSend("p-${sentTexts.size}", MlsGroupPostState.Sent(sentTexts.size.toLong())))
            }

            override suspend fun prepareGroupFile(
                account: String,
                groupId: String,
                fileName: String,
                mime: String,
                bytes: ByteArray,
                width: Int?,
                height: Int?,
                animated: Boolean?,
                thumbnail: MediaThumbnail?
            ) = ClientResult.Ready("prep-1")

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> {
                sentAttachments += text to mentions
                return ClientResult.Ready(MlsGroupSend("p-att", MlsGroupPostState.Sent(99L)))
            }
        }
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        taking(vm.state)
        vm.onAction(ChatAction.Load("a", "g1", "g1", "QA Group"))
        runCurrent()
        // Opening a group eagerly prefetches local Reader group.members once so typing "@" opens instantly.
        assertEquals(1, memberLoads)

        // Negative control: email address MUST NOT trigger mention autocomplete or extra member loads even after prefetch.
        vm.onAction(ChatAction.Draft("user@example.com"))
        runCurrent()
        assertNull(vm.state.value.mls?.mention)
        assertEquals(1, memberLoads)

        // Positive control: "@" at index 0 shows all non-self members immediately from prefetched cache without an extra RPC.
        vm.onAction(ChatAction.Draft("@"))
        runCurrent()
        assertEquals(1, memberLoads)
        val allRows = vm.state.value.mls?.mention?.rows.orEmpty()
        assertEquals(listOf("a-alice", "a-prx", "a-bob"), allRows.map { it.anchor })
        assertTrue(allRows.none { it.anchor == "a-me" })

        // Live case-insensitive query filtering.
        vm.onAction(ChatAction.Draft("@prx"))
        runCurrent()
        assertEquals(listOf("a-prx"), vm.state.value.mls?.mention?.rows?.map { it.anchor })

        // Negative control: unmatched query hides the overlay cleanly (no empty box).
        vm.onAction(ChatAction.Draft("@zzz"))
        runCurrent()
        assertNull(vm.state.value.mls?.mention)

        // Negative control: deleting "@" or typing whitespace hides overlay cleanly.
        vm.onAction(ChatAction.Draft("@al"))
        runCurrent()
        assertEquals(listOf("a-alice"), vm.state.value.mls?.mention?.rows?.map { it.anchor })
        vm.onAction(ChatAction.Draft("@al "))
        runCurrent()
        assertNull(vm.state.value.mls?.mention)
        vm.onAction(ChatAction.Draft(""))
        runCurrent()
        assertNull(vm.state.value.mls?.mention)

        // Mid-string cursor replacement: replaces ONLY "@al" and keeps surrounding text intact.
        vm.onAction(ChatAction.Draft("Hello @al world", cursor = 9))
        runCurrent()
        assertEquals(listOf("a-alice"), vm.state.value.mls?.mention?.rows?.map { it.anchor })
        vm.onAction(ChatAction.MentionPick("a-alice"))
        runCurrent()
        assertEquals("Hello @Alice  world", vm.state.value.draft)
        assertEquals(13, vm.state.value.draftCursor)
        assertNull(vm.state.value.mls?.mention)

        // Sending transmits structured mentions=[a-alice] and clears draft/mentions.
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(listOf("Hello @Alice  world" to listOf("a-alice")), sentTexts)
        assertEquals("", vm.state.value.draft)

        // Negative control: if user deletes the inserted @PRX Bot text before sending, mentions is empty.
        vm.onAction(ChatAction.Draft("ping @prx"))
        runCurrent()
        vm.onAction(ChatAction.MentionPick("a-prx"))
        runCurrent()
        assertEquals("ping @PRX Bot ", vm.state.value.draft)
        vm.onAction(ChatAction.Draft("ping everyone instead"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals("ping everyone instead" to emptyList<String>(), sentTexts.last())

        // MentionClose dismisses active "@" token without clearing draft.
        vm.onAction(ChatAction.Draft("hey @"))
        runCurrent()
        assertNotNull(vm.state.value.mls?.mention)
        vm.onAction(ChatAction.MentionClose)
        runCurrent()
        assertNull(vm.state.value.mls?.mention)
        assertEquals("hey @", vm.state.value.draft)

        // Media attachment post with @PRX Bot caption also emits mentions=[a-prx].
        vm.onAction(ChatAction.Draft("look @prx"))
        runCurrent()
        vm.onAction(ChatAction.MentionPick("a-prx"))
        runCurrent()
        vm.sendPickedAttachment("clip.mp4", "video/mp4", minimalMp4Bytes())
        runCurrent()
        assertEquals(listOf("look @PRX Bot" to listOf("a-prx")), sentAttachments)
    }

    @Test
    fun mlsMentionOpensImmediatelyUnderHungOrBackpressuredRefreshAndRetriesAfterTransientFailure() = runTest(main, timeout = 5.seconds) {
        // Positive 1: hung group.refresh must NOT block group.info or group.members prefetch; "@" opens immediately.
        val hungRefresh = CompletableDeferred<ClientResult<Unit>>()
        val hungRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))
            override suspend fun refresh(account: String, groupId: String) = hungRefresh.await()
            override suspend fun members(account: String, groupId: String, cursor: String?) =
                ClientResult.Ready(MlsGroupPage(sampleMembers(), null))
        }
        val hungSession = MlsGroupSession(hungRepo, backgroundScope)
        val hungVm = MlsGroupChatViewModel(hungSession, InMemoryMlsGroupNotices())
        taking(hungVm.state)
        hungVm.onAction(ChatAction.Load("a", "g1", "g1", "QA Group"))
        runCurrent()

        // Negative control: email address still yields mention == null even after loadMembers prefetch.
        hungVm.onAction(ChatAction.Draft("user@example.com"))
        runCurrent()
        assertNull(hungVm.state.value.mls?.mention)

        hungVm.onAction(ChatAction.Draft("@"))
        runCurrent()
        assertEquals(
            listOf("a-alice", "a-prx", "a-bob"),
            hungVm.state.value.mls?.mention?.rows?.map { it.anchor }
        )
        hungRefresh.complete(ClientResult.Ready(Unit))
        runCurrent()

        // Positive 2: group.refresh failing with account_command_backpressure still lets "@" open immediately,
        // and a transient initial group.members failure retries cleanly when "@" is typed.
        var memberCalls = 0
        val failingRefreshRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))
            override suspend fun refresh(account: String, groupId: String) = ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    15,
                    ClientOutcome.NONE,
                    statusName = "account_command_backpressure",
                    check = "account_command_backpressure"
                )
            )
            override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
                memberCalls++
                return if (memberCalls == 1) {
                    ClientResult.Failed(
                        ClientProblem(
                            ClientFailureKind.FAILED,
                            15,
                            ClientOutcome.NONE,
                            statusName = "account_command_backpressure",
                            check = "account_command_backpressure"
                        )
                    )
                } else {
                    ClientResult.Ready(MlsGroupPage(sampleMembers(), null))
                }
            }
        }
        val retrySession = MlsGroupSession(failingRefreshRepo, backgroundScope)
        val retryVm = MlsGroupChatViewModel(retrySession, InMemoryMlsGroupNotices())
        taking(retryVm.state)
        retryVm.onAction(ChatAction.Load("a", "g1", "g1", "QA Group"))
        runCurrent()
        assertEquals(1, memberCalls)

        retryVm.onAction(ChatAction.Draft("@"))
        runCurrent()
        assertEquals(2, memberCalls)
        assertEquals(
            listOf("a-alice", "a-prx", "a-bob"),
            retryVm.state.value.mls?.mention?.rows?.map { it.anchor }
        )
    }

    @Test
    fun mlsGroupUndownloadedGenericMimeVideoDownloadsAndAutoOpensAndCancelClearsPendingOpen() = runTest(main, timeout = 5.seconds) {
        val dir = Files.createTempDirectory("mls-vid-auto").toFile()
        try {
            val mp4File = File(dir, "hashed-no-ext-0").apply { writeBytes(minimalMp4Bytes()) }
            val gate1 = CompletableDeferred<String>()
            val gate2 = CompletableDeferred<String>()
            val posts = listOf(
                MlsGroupPost(
                    1L,
                    "p-vid-1",
                    MlsGroupAuthor("a-peer", "Peer", false, false),
                    10_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(1L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-v1", "clip.mp4", "application/octet-stream", mp4File.length(), expired = false)
                    )
                ),
                MlsGroupPost(
                    2L,
                    "p-vid-2",
                    MlsGroupAuthor("a-peer", "Peer", false, false),
                    11_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(2L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-v2", "second.mov", "application/octet-stream", mp4File.length(), expired = false)
                    )
                )
            )
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                    ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) posts else emptyList(), 1L, 2L, false))

                override suspend fun importGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    expectedSize: Long?
                ): ClientResult<String> = ClientResult.Ready(if (postId == "p-vid-1") gate1.await() else gate2.await())
            }
            val session = MlsGroupSession(repo, backgroundScope)
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
            taking(vm.state)
            vm.onAction(ChatAction.Load("a", "g1", "g1", "Team"))
            runCurrent()

            fun att(rowId: String) = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == rowId }.attachments.single()

            suspend fun waitUntil(predicate: () -> Boolean) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!predicate() && System.nanoTime() < deadline) {
                    runCurrent()
                    withContext(Dispatchers.Default) { delay(5) }
                }
                runCurrent()
            }

            // Generic octet-stream + .mp4/.mov must classify as VIDEO.
            assertEquals(AttachmentKind.VIDEO, att("l1").kind)
            assertEquals(AttachmentKind.VIDEO, att("l2").kind)

            // Tap undownloaded MLS video -> starts download, then auto-opens Viewer once ready!
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            runCurrent()
            assertEquals(AttachmentStatus.LOADING, att("l1").status)
            assertNull(vm.state.value.viewer)
            gate1.complete(mp4File.absolutePath)
            waitUntil { vm.state.value.viewer != null }
            assertEquals("l1/0", vm.state.value.viewer?.key)
            assertEquals(AttachmentKind.VIDEO, vm.state.value.viewer?.kind)
            assertEquals(mp4File.absolutePath, vm.state.value.viewer?.localPath)

            // Negative control: manual CloseViewer while second download is in-flight cancels auto-open.
            vm.onAction(ChatAction.CloseViewer)
            vm.onAction(ChatAction.OpenAttachment("l2/0"))
            runCurrent()
            assertEquals(AttachmentStatus.LOADING, att("l2").status)
            vm.onAction(ChatAction.CloseViewer)
            gate2.complete(mp4File.absolutePath)
            waitUntil { att("l2").status == AttachmentStatus.READY }
            assertNull("manual close must prevent unexpected auto-open", vm.state.value.viewer)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dmUndownloadedInboundVideoAutoOpensAndOutboundStagedVideoOpensDirectly() = runTest(main, timeout = 5.seconds) {
        val dir = Files.createTempDirectory("dm-vid-auto").toFile()
        try {
            val inboundFile = File(dir, "sha256-0").apply { writeBytes(minimalMp4Bytes()) }
            val outboundFile = File(dir, "staged-video").apply { writeBytes(minimalMp4Bytes()) }
            val video = MediaAttachment(
                "m-vid",
                0,
                MediaAttachment.kindOf("application/octet-stream", "phone.mov"),
                "application/octet-stream",
                "phone.mov",
                inboundFile.length()
            )
            assertEquals(MediaKind.VIDEO, video.kind)
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                reading = {
                    ClientResult.Ready(listOf(MessageSummary("m-vid", "peer", false, false, "", 10, attachments = listOf(video))))
                }
            }
            val downloadGate = CompletableDeferred<Unit>()
            val media = FakeChatMedia().apply {
                this.downloadGate = downloadGate
                downloadResult = { TransferState.Ready(inboundFile) }
                sendGate = CompletableDeferred()
            }
            val stager = FakeChatStager().apply {
                visualResult = { StageResult.Staged(StagedMedia(outboundFile, "VID_1.mp4", "video/mp4", 1280, 720, 5_000L)) }
            }
            val session = FakeChatSession()
            val vm = ChatViewModel(
                history,
                FakeChatAccounts(),
                session,
                FakeChatDrafts(),
                media,
                stager,
                MediaTransfers(media, session, backgroundScope),
                FakeChatCards(),
                FakeChatOutbox()
            )
            val events = taking(vm.events)
            taking(vm.state)
            runCurrent()
            vm.onAction(ChatAction.Load("a", "c"))
            runCurrent()

            // Inbound undownloaded generic-MIME .mov video classifies as VIDEO and auto-opens Viewer once Ready!
            val inboundRow = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "m-vid" }
            assertEquals(AttachmentKind.VIDEO, inboundRow.attachments.single().kind)
            vm.onAction(ChatAction.OpenAttachment("m-vid/0"))
            runCurrent()
            assertNull(vm.state.value.viewer)
            downloadGate.complete(Unit)
            runCurrent()
            assertEquals("m-vid/0", vm.state.value.viewer?.key)
            assertEquals(inboundFile.path, vm.state.value.viewer?.localPath)
            vm.onAction(ChatAction.CloseViewer)
            runCurrent()
            assertNull(vm.state.value.viewer)

            // Outbound staged video in outbox can be opened immediately AND handed to OpenElsewhere!
            vm.onAction(ChatAction.Picked(listOf("content://picked-video"), PickSource.PHOTO))
            runCurrent()
            vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            val localRow = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id.startsWith("local:") }
            val localKey = localRow.attachments.single().key
            vm.onAction(ChatAction.OpenAttachment(localKey))
            runCurrent()
            assertEquals(localKey, vm.state.value.viewer?.key)
            assertEquals(outboundFile.path, vm.state.value.viewer?.localPath)
            vm.onAction(ChatAction.OpenElsewhere(localKey))
            runCurrent()
            val fileEvent = events.filterIsInstance<ChatEvent.File>().single()
            assertEquals(outboundFile.path, fileEvent.path)
            assertEquals("video/mp4", fileEvent.mime)
            assertEquals(FileUse.OPEN, fileEvent.use)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mlsOpenAttachmentSurfacesDownloadAndHandoverErrorsAndClearsOnRecovery() = runTest(main, timeout = 5.seconds) {
        val dir = Files.createTempDirectory("mls-open-err").toFile()
        try {
            val pdfFile = File(dir, "spec.pdf").apply { writeBytes("%PDF-1.7\n".toByteArray()) }
            var mode = "fail"
            val posts = listOf(
                MlsGroupPost(
                    1L,
                    "p-file-1",
                    MlsGroupAuthor("a-peer", "Peer", false, false),
                    10_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(1L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-1", "spec.pdf", "application/pdf", pdfFile.length(), expired = false)
                    )
                )
            )
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
                override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                    ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) posts else emptyList(), 1L, 1L, false))

                override suspend fun importGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    expectedSize: Long?
                ): ClientResult<String> = when (mode) {
                    "fail" -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 14, ClientOutcome.NONE, statusName = "timeout"))
                    "missing" -> ClientResult.Ready(File(dir, "does-not-exist.pdf").absolutePath)
                    "throw" -> throw IllegalStateException("disk I/O interrupted")
                    else -> ClientResult.Ready(pdfFile.absolutePath)
                }
            }
            val session = MlsGroupSession(repo, backgroundScope)
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
            val events = taking(vm.events)
            taking(vm.state)
            vm.onAction(ChatAction.Load("a", "g1", "g1", "Team"))
            runCurrent()

            suspend fun waitUntil(predicate: () -> Boolean) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!predicate() && System.nanoTime() < deadline) {
                    runCurrent()
                    withContext(Dispatchers.Default) { delay(5) }
                }
                runCurrent()
            }

            fun att() = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "l1" }.attachments.single()

            // 1. Failed download clears LOADING and surfaces user-visible problem banner.
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { vm.state.value.problem != null }
            assertEquals(AttachmentStatus.AVAILABLE, att().status)
            assertNotNull("failed download must surface localized error notice", vm.state.value.problem)
            assertTrue(events.none { it is ChatEvent.File })

            // 2. Ready with nonexistent path fails closed with localized read-failed notice.
            mode = "missing"
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { vm.state.value.problem == UiText.Resource(R.string.group_chat_attachment_read_failed) }
            assertEquals(AttachmentStatus.AVAILABLE, att().status)

            // 3. Unexpected exception does not wedge LOADING and surfaces read-failed notice.
            mode = "throw"
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { att().status == AttachmentStatus.AVAILABLE && vm.state.value.problem != null }
            assertEquals(UiText.Resource(R.string.group_chat_attachment_read_failed), vm.state.value.problem)

            // 4. Subsequent successful download clears error, marks READY, and second tap opens external file.
            mode = "ok"
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { att().status == AttachmentStatus.READY }
            assertNull("successful download must clear error notice", vm.state.value.problem)
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { events.any { it is ChatEvent.File } }
            val opened = events.filterIsInstance<ChatEvent.File>().single()
            assertEquals(pdfFile.absolutePath, opened.path)
            assertEquals(FileUse.OPEN, opened.use)

            // 5. Handover after local file disappeared from disk surfaces read-failed error instead of silent drop.
            assertTrue(pdfFile.delete())
            vm.onAction(ChatAction.ShareAttachment("l1/0"))
            waitUntil { vm.state.value.problem == UiText.Resource(R.string.group_chat_attachment_read_failed) }
            assertEquals(1, events.filterIsInstance<ChatEvent.File>().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mlsMarkReadAdvancesAcrossServiceAndTrailingNonPostEntriesWithoutPrematureAdvance() = runTest(main, timeout = 5.seconds) {
        val marked = mutableListOf<Long>()
        val posts = listOf(
            MlsGroupPost(
                5L,
                "p-5",
                MlsGroupAuthor("a-peer", "Peer", false, false),
                10_000L,
                MlsGroupPostKind.TEXT,
                "older",
                null,
                emptyList(),
                MlsGroupPostState.Sent(5L),
                emptyList(),
                null,
                null,
                null
            ),
            MlsGroupPost(
                10L,
                "p-10",
                MlsGroupAuthor("a-peer", "Peer", false, false),
                11_000L,
                MlsGroupPostKind.MEMBERSHIP,
                null,
                null,
                emptyList(),
                MlsGroupPostState.Sent(10L),
                listOf(MlsGroupChange(MlsGroupChangeKind.JOINED, "a-bob", "Bob", false, null, false)),
                null,
                null,
                null
            )
        )
        val groupWithTrailing = sampleGroup("g1").copy(lastLogSeq = 12L, unread = 2L, readLogSeq = 4L)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(groupWithTrailing)
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) posts else emptyList(), 1L, 10L, false))

            override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                marked += logSeq
                return ClientResult.Ready(MlsGroupRead(logSeq, unread = if (logSeq >= 12L) 0L else 1L, unreadMentions = 0L))
            }
        }
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        taking(vm.state)
        vm.onAction(ChatAction.Load("a", "g1", "g1", "QA Group"))
        runCurrent()

        // Negative controls: local unsent, undecryptable placeholder, and floor rows never call markRead.
        vm.onAction(ChatAction.Shown("u1"))
        vm.onAction(ChatAction.Shown("x10"))
        vm.onAction(ChatAction.Shown("floor"))
        runCurrent()
        assertTrue(marked.isEmpty())

        // Negative control: showing older row l5 while newest is 10 marks only 5 (never jumps to group.lastLogSeq 12).
        vm.onAction(ChatAction.Shown("l5"))
        runCurrent()
        assertEquals(listOf(5L), marked)

        // Positive control: showing tail service row g10:JOINED advances markRead all the way to group.lastLogSeq (12).
        vm.onAction(ChatAction.Shown("g10:JOINED"))
        runCurrent()
        assertEquals(listOf(5L, 12L), marked)

        // Positive control 2: opening a group with unread > 0 and empty visible posts (only control commits) advances to lastLogSeq.
        val emptyMarked = mutableListOf<Long>()
        val emptyRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) =
                ClientResult.Ready(sampleGroup("g2").copy(lastLogSeq = 7L, unread = 1L, readLogSeq = 0L))

            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 0L, false))

            override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                emptyMarked += logSeq
                return ClientResult.Ready(MlsGroupRead(logSeq, unread = 0L, unreadMentions = 0L))
            }
        }
        val emptySession = MlsGroupSession(emptyRepo, backgroundScope)
        val emptyVm = MlsGroupChatViewModel(emptySession, InMemoryMlsGroupNotices())
        taking(emptyVm.state)
        emptyVm.onAction(ChatAction.Load("a", "g2", "g2", "Control Only"))
        runCurrent()
        assertEquals(listOf(7L), emptyMarked)
    }

    @Test fun mlsGroupHistoryBackpressureUsesFriendlySyncBusyCopyWhileUnknownErrorKeepsGenericCopy() = runTest(main, timeout = 5.seconds) {
        val backpressureProblem = ClientProblem(
            ClientFailureKind.FAILED,
            15,
            ClientOutcome.NONE,
            statusName = "RateLimited",
            check = "account_command_backpressure"
        )
        // Positive control: account_command_backpressure arriving via check (with statusName = RateLimited) maps both
        // timeline load failure and send failure to friendly sync-busy copy / GroupReason.SYNC_BUSY.
        val backpressureRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Failed(backpressureProblem)

            override suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>) =
                ClientResult.Failed(backpressureProblem)
        }
        val backpressureSession = MlsGroupSession(backpressureRepo, backgroundScope)
        val backpressureVm = MlsGroupChatViewModel(backpressureSession, InMemoryMlsGroupNotices())
        taking(backpressureVm.state)
        backpressureVm.onAction(ChatAction.Load("a", "g-bp", "g-bp", "Busy Group"))
        runCurrent()
        assertEquals(
            UiText.Resource(org.ramflux.core.designsystem.R.string.failure_sync_busy),
            backpressureVm.state.value.problem
        )
        backpressureVm.onAction(ChatAction.Draft("Hello busy"))
        backpressureVm.onAction(ChatAction.Send)
        runCurrent()
        val busyRow = backpressureVm.state.value.rows.filterIsInstance<MessageItem>().single()
        assertEquals(GroupReason.SYNC_BUSY, busyRow.groupDelivery?.reason)

        // Negative control: unknown error still maps to generic MLS group error copy / GroupReason.GENERIC.
        val unknownProblem = ClientProblem(
            ClientFailureKind.FAILED,
            13,
            ClientOutcome.NONE,
            statusName = "Internal",
            check = "unexpected_fault"
        )
        val unknownRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Failed(unknownProblem)

            override suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>) =
                ClientResult.Failed(unknownProblem)
        }
        val unknownSession = MlsGroupSession(unknownRepo, backgroundScope)
        val unknownVm = MlsGroupChatViewModel(unknownSession, InMemoryMlsGroupNotices())
        taking(unknownVm.state)
        unknownVm.onAction(ChatAction.Load("a", "g-err", "g-err", "Broken Group"))
        runCurrent()
        assertEquals(
            UiText.Resource(org.ramflux.feature.chat.impl.R.string.group_chat_error_generic),
            unknownVm.state.value.problem
        )
        unknownVm.onAction(ChatAction.Draft("Hello broken"))
        unknownVm.onAction(ChatAction.Send)
        runCurrent()
        val unknownRow = unknownVm.state.value.rows.filterIsInstance<MessageItem>().single()
        assertEquals(GroupReason.GENERIC, unknownRow.groupDelivery?.reason)
    }

    @Test fun mlsGroupHiddenDeviceTailAndBackpressureRollbackRetryMarkReadCleanly() = runTest(main, timeout = 5.seconds) {
        val backpressure = ClientProblem(
            ClientFailureKind.FAILED,
            15,
            ClientOutcome.NONE,
            statusName = "RateLimited",
            check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
        )
        val posts = listOf(
            MlsGroupPost(
                8L,
                "p-8",
                MlsGroupAuthor("a-peer", "Peer", false, false),
                10_000L,
                MlsGroupPostKind.TEXT,
                "latest text",
                null,
                emptyList(),
                MlsGroupPostState.Sent(8L),
                emptyList(),
                null,
                null,
                null
            ),
            // Hidden device-only membership commit at log_seq 10: does not render a visible row in MlsLines.collapse.
            MlsGroupPost(
                10L,
                "p-10",
                MlsGroupAuthor("a-peer", "Peer", false, false),
                11_000L,
                MlsGroupPostKind.MEMBERSHIP,
                null,
                null,
                emptyList(),
                MlsGroupPostState.Sent(10L),
                listOf(MlsGroupChange(MlsGroupChangeKind.DEVICE_ADDED, "a-peer", "Peer", false, null, false)),
                null,
                null,
                null
            )
        )
        var failFirst = true
        val marked = mutableListOf<Long>()
        val groupState = sampleGroup("g-tail").copy(lastLogSeq = 10L, unread = 2L, readLogSeq = 7L)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(groupState)
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) posts else emptyList(), 1L, 10L, false))

            override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                marked += logSeq
                return if (failFirst) {
                    failFirst = false
                    ClientResult.Failed(backpressure)
                } else {
                    ClientResult.Ready(MlsGroupRead(logSeq, unread = 0L, unreadMentions = 0L))
                }
            }
        }
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        taking(vm.state)
        vm.onAction(ChatAction.Load("a", "g-tail", "g-tail", "Device Tail"))
        runCurrent()

        // Showing newest visible row l8 covers hidden trailing device commit (10) -> invokes markRead(10).
        // First attempt fails with backpressure -> unread must NOT fake-zero!
        vm.onAction(ChatAction.Shown("l8"))
        runCurrent()
        assertEquals(listOf(10L), marked)
        assertEquals(2L, session.info("a", "g-tail").first().group?.unread)

        // Retry on Resume succeeds cleanly and clears unread to 0.
        vm.onAction(ChatAction.Resume)
        runCurrent()
        assertEquals(listOf(10L, 10L), marked)
        assertEquals(0L, session.info("a", "g-tail").first().group?.unread)
    }
}
