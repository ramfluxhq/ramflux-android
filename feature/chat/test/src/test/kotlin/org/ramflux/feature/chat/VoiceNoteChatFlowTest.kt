// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.DirectConversationId
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaAttachment
import org.ramflux.data.MediaKind
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.SendReceipt
import org.ramflux.data.SendStatusSummary
import org.ramflux.data.TimelinePage
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceNoteChatFlowTest {
    @get:Rule val compose = createComposeRule()

    private val clock = Clock.fixed(Instant.parse("2026-12-26T12:00:00Z"), ZoneOffset.UTC)
    private val stamp = Instant.parse("2026-12-26T11:45:00Z").epochSecond

    @Test fun emptyComposerRendersMicrophoneAndTypingSwitchesSmoothlyToSend() {
        val state = mutableStateOf(ChatState(loaded = true, canSend = true, draft = ""))
        compose.setContent {
            RamfluxTheme {
                ChatScreen(state.value, {}, clock = clock)
            }
        }
        compose.onNodeWithContentDescription("Record voice message", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Send", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { state.value = state.value.copy(draft = "Hello") }
        compose.onNodeWithContentDescription("Send", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Record voice message", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun voiceNoteBubbleRendersUnheardDotSpeedCycleAndAutoFetchInLightAndDarkThemes() {
        val actions = mutableListOf<ChatAction>()
        val bars = List(64) { (it * 100) / 63 }.toPersistentList()
        val unplayedIncoming = AttachmentItem(
            messageId = "m-in",
            index = 0,
            kind = AttachmentKind.FILE,
            fileName = "voice-1.m4a",
            size = 24_576L,
            aspect = 1f,
            status = AttachmentStatus.AVAILABLE,
            localPath = null,
            mime = "audio/mp4",
            durationMs = 12_400L,
            voiceNote = true,
            voicePlayed = false,
            waveform = bars
        )
        val ownSent = AttachmentItem(
            messageId = "m-own",
            index = 0,
            kind = AttachmentKind.FILE,
            fileName = "voice-2.m4a",
            size = 18_000L,
            aspect = 1f,
            status = AttachmentStatus.READY,
            localPath = "/nonexistent/own.m4a",
            mime = "audio/mp4",
            durationMs = 650L,
            voiceNote = true,
            voicePlayed = true,
            waveform = bars
        )
        val rows = persistentListOf<TimelineItem>(
            MessageItem(
                id = "m-in",
                sender = "Alice",
                own = false,
                deleted = false,
                content = UiText.Data(""),
                sentAt = stamp,
                attachments = persistentListOf(unplayedIncoming)
            ),
            MessageItem(
                id = "m-own",
                sender = "",
                own = true,
                deleted = false,
                content = UiText.Data(""),
                sentAt = stamp + 10,
                receipt = Receipt.READ,
                attachments = persistentListOf(ownSent)
            )
        )
        val darkMode = mutableStateOf(false)
        compose.setContent {
            RamfluxTheme(dark = darkMode.value) {
                ChatScreen(
                    ChatState(conversationId = "c1", loaded = true, canSend = true, rows = rows),
                    { actions += it },
                    clock = clock
                )
            }
        }

        // Incoming unplayed voice note shows unheard accent dot + 0:12 duration; own voice note shows 0:01 (650ms ceil) and NO unheard dot.
        compose.onNodeWithTag("voice-bubble-m-in/0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("voice-unheard-m-in/0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("voice-unheard-m-own/0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("0:12", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("0:01", useUnmergedTree = true).assertIsDisplayed()

        // Speed pill cycles 1x -> 1.5x -> 2x -> 1x across Light and Dark themes.
        compose.onNodeWithTag("voice-speed-m-in/0", useUnmergedTree = true).performClick()
        compose.onAllNodesWithText("1.5x", useUnmergedTree = true).onFirst().assertIsDisplayed()
        compose.runOnIdle { darkMode.value = true }
        compose.onNodeWithTag("voice-speed-m-in/0", useUnmergedTree = true).performClick()
        compose.onAllNodesWithText("2x", useUnmergedTree = true).onFirst().assertIsDisplayed()
        compose.onNodeWithTag("voice-speed-m-in/0", useUnmergedTree = true).performClick()
        compose.onAllNodesWithText("1x", useUnmergedTree = true).onFirst().assertIsDisplayed()

        // Tapping Play on uncached AVAILABLE voice note dispatches FetchVoiceNote (never OpenAttachment / external app chooser).
        compose.onNodeWithTag("voice-play-m-in/0", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(
                listOf<ChatAction>(ChatAction.FetchVoiceNote("m-in/0")),
                actions.filterNot { it is ChatAction.Shown || it is ChatAction.CardAppearance }
            )
        }
    }

    @Test fun sequentialAutoPlayAdvancesChronologicallySkipsDeletedOrExpiredAndStopsAtEnd() {
        fun voiceRow(id: String, deleted: Boolean = false, status: AttachmentStatus = AttachmentStatus.READY): MessageItem {
            return MessageItem(
                id = id,
                sender = "Alice",
                own = false,
                deleted = deleted,
                content = UiText.Data(""),
                sentAt = stamp,
                attachments = persistentListOf(
                    AttachmentItem(
                        messageId = id,
                        index = 0,
                        kind = AttachmentKind.FILE,
                        fileName = "v.m4a",
                        size = 4_096L,
                        aspect = 1f,
                        status = status,
                        localPath = "/app/v-$id.m4a",
                        mime = "audio/mp4",
                        durationMs = 3_000L,
                        voiceNote = true
                    )
                )
            )
        }

        val textRow = MessageItem(
            id = "m-text",
            sender = "Bob",
            own = false,
            deleted = false,
            content = UiText.Data("Interleaved text"),
            sentAt = stamp
        )
        val regularFileRow = MessageItem(
            id = "m-pdf",
            sender = "Bob",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            sentAt = stamp,
            attachments = persistentListOf(
                AttachmentItem(
                    messageId = "m-pdf",
                    index = 0,
                    kind = AttachmentKind.FILE,
                    fileName = "spec.pdf",
                    size = 2048L,
                    aspect = 1f,
                    status = AttachmentStatus.READY,
                    localPath = "/app/spec.pdf",
                    mime = "application/pdf",
                    voiceNote = false
                )
            )
        )
        val timeline = listOf<TimelineItem>(
            voiceRow("v1"),
            textRow,
            regularFileRow,
            voiceRow("v2-deleted", deleted = true),
            voiceRow("v3-expired", status = AttachmentStatus.EXPIRED),
            voiceRow("v4-valid"),
            voiceRow("v5-last")
        )

        assertEquals("v4-valid/0", nextChronologicalVoiceNoteKey(timeline, "v1/0"))
        assertEquals("v5-last/0", nextChronologicalVoiceNoteKey(timeline, "v4-valid/0"))
        assertNull("must stop cleanly after final chronological voice note", nextChronologicalVoiceNoteKey(timeline, "v5-last/0"))
        assertNull("unknown key must never jump randomly", nextChronologicalVoiceNoteKey(timeline, "missing/0"))
    }

    @Test fun directAndMlsViewModelsSendVoiceNoteAndMarkVoicePlayedMonotonically() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val tempDir = Files.createTempDirectory("vm-voice-note").toFile()
        try {
            // 1. Direct / Agent DM ChatViewModel: SendVoiceNote + MarkVoicePlayed
            val incomingVoiceAttachment = MediaAttachment(
                messageId = "m-peer-vn",
                index = 0,
                kind = MediaKind.FILE,
                declaredMime = "audio/ogg",
                fileName = "voice.ogg",
                size = 8_192L,
                conversation = "c",
                durationMs = 4_500L,
                voiceNote = true,
                voicePlayed = false,
                waveform = List(64) { 42 }
            )
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                paging = {
                    ClientResult.Ready(
                        TimelinePage(
                            rows = listOf(
                                MessageSummary(
                                    id = "m-peer-vn",
                                    sender = "peer-device",
                                    senderName = "Peer",
                                    own = false,
                                    deleted = false,
                                    text = null,
                                    createdAt = stamp,
                                    attachments = listOf(incomingVoiceAttachment),
                                    voicePlayed = false
                                )
                            ),
                            older = null
                        )
                    )
                }
            }
            val media = FakeChatMedia()
            val dmVm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, FakeChatStager())
            val dmJob = launch { dmVm.state.collect() }
            dmVm.onAction(ChatAction.Load("a", "c"))
            advanceUntilIdle()

            val loadedPeerVoice = (dmVm.state.value.rows.single() as MessageItem).attachments.single()
            assertTrue(loadedPeerVoice.voiceNote)
            assertFalse(loadedPeerVoice.voicePlayed)

            dmVm.onAction(ChatAction.MarkVoicePlayed("m-peer-vn"))
            advanceUntilIdle()
            assertEquals(listOf("m-peer-vn"), history.markedVoicePlayed)
            assertTrue(
                "MarkVoicePlayed must optimistically clear unheard state on the timeline row",
                (dmVm.state.value.rows.single() as MessageItem).attachments.single().voicePlayed
            )

            val dmRecFile = File(tempDir, "dm-voice.m4a").apply { writeBytes(ByteArray(2_048) { 0x11 }) }
            val bars = List(64) { (it * 100) / 63 }
            dmVm.onAction(ChatAction.SendVoiceNote(dmRecFile.absolutePath, "voice-dm.m4a", "audio/mp4", 3_200L, bars))
            advanceUntilIdle()
            assertEquals(1, media.sent.size)
            val sentStaged = media.sent.single().single()
            assertTrue(sentStaged.voiceNote)
            assertEquals(3_200L, sentStaged.durationMs)
            assertEquals(bars, sentStaged.waveform)
            assertNull(sentStaged.width)
            assertNull(sentStaged.height)
            dmJob.cancel()

            // 2. MLS Group MlsGroupChatViewModel: SendVoiceNote forwards voiceNote=true, durationMs, waveform & deletes temp file
            var mlsSentVoiceNote = false
            var mlsSentDuration: Long? = null
            var mlsSentWaveform: List<Int>? = null
            val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "Voice MLS",
                        members = 3L,
                        agents = 0L,
                        approval = false,
                        myRole = MlsGroupRole.MEMBER,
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
                        lastActivityAt = stamp,
                        unread = 0L,
                        unreadMentions = 0L,
                        readLogSeq = 1L,
                        lastPost = null
                    )
                )

                override suspend fun history(
                    account: String,
                    groupId: String,
                    afterLogSeq: Long?,
                    beforeLogSeq: Long?,
                    limit: Int
                ): ClientResult<MlsGroupHistory> = ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))

                override suspend fun members(
                    account: String,
                    groupId: String,
                    cursor: String?
                ): ClientResult<MlsGroupPage<org.ramflux.data.MlsGroupMember>> = ClientResult.Ready(MlsGroupPage(emptyList(), null))

                override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()

                override suspend fun prepareGroupFile(
                    account: String,
                    groupId: String,
                    fileName: String,
                    mime: String,
                    bytes: ByteArray,
                    width: Int?,
                    height: Int?,
                    animated: Boolean?,
                    thumbnail: org.ramflux.data.MediaThumbnail?,
                    durationMs: Long?,
                    voiceNote: Boolean,
                    waveform: List<Int>?
                ): ClientResult<String> {
                    mlsSentVoiceNote = voiceNote
                    mlsSentDuration = durationMs
                    mlsSentWaveform = waveform
                    return ClientResult.Ready("prep-vn-1")
                }

                override suspend fun sendWithPrepares(
                    account: String,
                    groupId: String,
                    prepareIds: List<String>,
                    text: String?,
                    replyTo: String?,
                    mentions: List<String>
                ): ClientResult<MlsGroupSend> = ClientResult.Ready(MlsGroupSend("post-vn-1", MlsGroupPostState.Sent(2L)))

                override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            }
            val mlsSession = MlsGroupSession(mlsRepo, backgroundScope)
            val mlsVm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
            val mlsJob = launch { mlsVm.state.collect() }
            mlsVm.onAction(ChatAction.Load("a", "g1", "g1", "Voice MLS"))
            advanceUntilIdle()

            val mlsRecFile = File(tempDir, "mls-voice.m4a").apply { writeBytes(ByteArray(3_072) { 0x22 }) }
            mlsVm.onAction(ChatAction.SendVoiceNote(mlsRecFile.absolutePath, "voice-mls.m4a", "audio/mp4", 5_400L, bars))
            withContext(Dispatchers.Default) {
                withTimeout(2_000L) {
                    while (!mlsSentVoiceNote || mlsRecFile.exists()) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            advanceUntilIdle()
            assertTrue(mlsSentVoiceNote)
            assertEquals(5_400L, mlsSentDuration)
            assertEquals(bars, mlsSentWaveform)
            assertFalse("MLS SendVoiceNote must delete temporary recording cache file after upload", mlsRecFile.exists())
            mlsJob.cancel()
        } finally {
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test fun unstartedDmVoiceNoteRefusalsDeterministicallySettleToFailedAndRetryDeliversFirstMessage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val tempDir = Files.createTempDirectory("vn-unstarted-vm").toFile()
        try {
            val aliceRoot = "0NDQ0NDQ0NDQ0NDQ0NDQ0NDQ0NDQ0NDQ0NDQ0NDQ0NA"
            val bobRoot = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            val unstartedDmId = requireNotNull(DirectConversationId.derive(aliceRoot, bobRoot))
            val bars = List(64) { 40 }

            var deliveredOnServer = false
            var sendStatusCalls = 0
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                // Brand-new unstarted DM: 0 existing messages until Retry succeeds after contact acceptance.
                paging = {
                    val serverRows = if (deliveredOnServer) {
                        listOf(
                            MessageSummary(
                                id = "m-vn-delivered-1",
                                sender = "own-device",
                                own = true,
                                deleted = false,
                                text = "",
                                createdAt = stamp,
                                receipts = listOf(org.ramflux.data.MessageReceipt("peer-dev", "sent")),
                                attachments = listOf(
                                    MediaAttachment(
                                        messageId = "m-vn-delivered-1",
                                        index = 0,
                                        kind = MediaKind.FILE,
                                        declaredMime = "audio/mp4",
                                        fileName = "vn-1.m4a",
                                        size = 1_536L,
                                        conversation = unstartedDmId,
                                        durationMs = 1_600L,
                                        voiceNote = true,
                                        voicePlayed = true,
                                        waveform = bars
                                    )
                                ),
                                voicePlayed = true
                            )
                        )
                    } else {
                        emptyList()
                    }
                    ClientResult.Ready(TimelinePage(rows = serverRows, older = null))
                }
                sendStatusFor = {
                    sendStatusCalls++
                    if (sendStatusCalls == 1) {
                        // Negative control: transient backpressure on poll #0 must NOT abort reconciliation!
                        ClientResult.Failed(
                            ClientProblem(
                                ClientFailureKind.FAILED,
                                18,
                                ClientOutcome.NONE,
                                statusName = "AccountBusy",
                                check = "account_command_backpressure"
                            )
                        )
                    } else {
                        ClientResult.Ready(
                            SendStatusSummary(
                                phase = "failed",
                                delivered = false,
                                effects = "none",
                                cancelled = false,
                                messageId = null,
                                errorCode = "conversation_absent"
                            )
                        )
                    }
                }
            }
            val media = FakeChatMedia()
            val session = FakeChatSession()
            val vm = ChatViewModel(history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager())
            val collectJob = launch { vm.state.collect() }
            vm.onAction(ChatAction.Load("a", unstartedDmId))
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.isEmpty())

            // 1. Synchronous C-ABI InvalidArgument + conversation_absent refusal -> deterministically FAILED (never SENDING/QUEUED).
            media.sendResult = ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.NONE,
                    statusName = "InvalidArgument",
                    check = "conversation_absent"
                )
            )
            val rec1 = File(tempDir, "vn-absent.m4a").apply { writeBytes(ByteArray(1_536) { 0x31 }) }
            vm.onAction(ChatAction.SendVoiceNote(rec1.absolutePath, "vn-1.m4a", "audio/mp4", 1_600L, bars))
            advanceUntilIdle()

            val row1 = vm.state.value.rows.single() as MessageItem
            assertEquals("conversation_absent must deterministically settle to FAILED", LocalDelivery.FAILED, row1.delivery)
            assertEquals(AttachmentStatus.UNSENT, row1.attachments.single().status)
            assertEquals(unstartedDmId, media.destinations.single().conversation)

            // 2. Synchronous C-ABI InvalidArgument + ContactRequestPending refusal -> deterministically FAILED with contact-pending copy.
            media.sendResult = ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "InvalidArgument",
                    check = "ContactRequestPending"
                )
            )
            val rec2 = File(tempDir, "vn-pending-contact.m4a").apply { writeBytes(ByteArray(1_536) { 0x32 }) }
            vm.onAction(ChatAction.SendVoiceNote(rec2.absolutePath, "vn-2.m4a", "audio/mp4", 2_100L, bars))
            advanceUntilIdle()

            val row2 = vm.state.value.rows[1] as MessageItem
            assertEquals("ContactRequestPending must deterministically settle to FAILED", LocalDelivery.FAILED, row2.delivery)
            assertEquals(AttachmentStatus.UNSENT, row2.attachments.single().status)
            assertEquals(
                org.ramflux.designsystem.uiText(org.ramflux.core.designsystem.R.string.failure_contact_request_pending),
                vm.state.value.problem
            )

            // 3. Async pending reply followed by transient sendStatus backpressure then failed status -> settles to FAILED (never stuck).
            media.sendResult = ClientResult.Ready(
                SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-vn-3", reason = "submitting")
            )
            val rec3 = File(tempDir, "vn-async-fail.m4a").apply { writeBytes(ByteArray(1_536) { 0x33 }) }
            vm.onAction(ChatAction.SendVoiceNote(rec3.absolutePath, "vn-3.m4a", "audio/mp4", 1_900L, bars))
            advanceUntilIdle()

            val row3 = vm.state.value.rows[2] as MessageItem
            assertTrue("sendStatus must retry past transient poll #0 failure", sendStatusCalls >= 2)
            assertEquals("async failed sendStatus must settle voice bubble to FAILED", LocalDelivery.FAILED, row3.delivery)
            assertEquals(AttachmentStatus.UNSENT, row3.attachments.single().status)

            // 4. Positive control: once contact is accepted, tapping Retry on row1 delivers the first-message voice note cleanly.
            deliveredOnServer = true
            media.sendResult = ClientResult.Ready(SendReceipt("m-vn-delivered-1", pending = false))
            vm.onAction(ChatAction.Retry(row1.id))
            advanceUntilIdle()

            assertEquals("delivered retry must replace optimistic row without duplicate", 3, vm.state.value.rows.size)
            val retriedRow1 = vm.state.value.rows.first { it.id == "m-vn-delivered-1" } as MessageItem
            assertNull("delivered voice note must clear local pending/failed delivery state", retriedRow1.delivery)
            assertEquals(Receipt.SENT, retriedRow1.receipt)
            assertTrue(retriedRow1.attachments.single().voiceNote)
            collectJob.cancel()
        } finally {
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test fun zeroDurationAndNaNProgressVoiceScrubberExposesFiniteAccessibilitySemantics() {
        val progressState = mutableFloatStateOf(Float.NaN)
        val zeroDurationVoice = AttachmentItem(
            messageId = "m-zero",
            index = 0,
            kind = AttachmentKind.FILE,
            fileName = "voice-zero.m4a",
            size = 1_024L,
            aspect = 1f,
            status = AttachmentStatus.UNSENT,
            localPath = "/nonexistent/zero.m4a",
            mime = "audio/mp4",
            durationMs = 0L,
            voiceNote = true,
            voicePlayed = true,
            waveform = List(64) { 50 }.toPersistentList()
        )
        val failedRow = MessageItem(
            id = "local:zero",
            sender = "",
            own = true,
            deleted = false,
            content = UiText.Data(""),
            sentAt = stamp,
            delivery = LocalDelivery.FAILED,
            attachments = persistentListOf(zeroDurationVoice)
        )

        compose.setContent {
            RamfluxTheme {
                VoiceWaveformScrubber(
                    bars = List(64) { 50 },
                    progress = progressState.floatValue,
                    playedColor = Color.Black,
                    unplayedColor = Color.Gray,
                    enabled = false,
                    label = "Voice message position",
                    onScrub = {},
                    modifier = Modifier.width(180.dp).height(28.dp).testTag("raw-nan-scrubber")
                )
                ChatScreen(
                    ChatState(
                        conversationId = "dm:zero",
                        loaded = true,
                        canSend = true,
                        rows = persistentListOf(failedRow)
                    ),
                    {},
                    clock = clock
                )
            }
        }

        // NaN progress -> finite 0f ProgressBarRangeInfo and "0%" StateDescription (never "nan" or crash).
        compose.onNodeWithTag("raw-nan-scrubber", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0%"))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo(current = 0f, range = 0f..1f)
                )
            )

        // Failed 0ms voice bubble renders "0:00", retry action, and finite "0%" waveform semantics.
        compose.onNodeWithText("0:00", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("chat-retry-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("voice-waveform-m-zero/0", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0%"))

        // Sensitivity positive control: finite 0.65f updates accessibility semantics to "65%".
        compose.runOnIdle { progressState.floatValue = 0.65f }
        compose.onNodeWithTag("raw-nan-scrubber", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "65%"))
    }
}
