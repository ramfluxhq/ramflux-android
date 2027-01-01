// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.ramflux.data.ChatSignal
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
import org.ramflux.data.MlsGroupAttachment
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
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
import org.ramflux.data.VoiceTranscriptRecord
import org.ramflux.data.VoiceTranscriptSignal
import org.ramflux.data.VoiceTranscriptStatus
import org.ramflux.data.VoiceTranscriptUiState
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

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun dmAndNotepadTranscribePositiveHydrationCollapseAndNegativeRetryControls() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            val bars = List(64) { 48 }
            val transcribeGate = CompletableDeferred<ClientResult<VoiceTranscriptRecord>>()
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                paging = {
                    ClientResult.Ready(
                        TimelinePage(
                            rows = listOf(
                                // Row 1: Already hydrated from encrypted AccountDb on chat open -> 0 extra RPCs.
                                MessageSummary(
                                    id = "m-hydrated",
                                    sender = "own-dev",
                                    own = true,
                                    deleted = false,
                                    text = "",
                                    createdAt = stamp,
                                    attachments = listOf(
                                        MediaAttachment(
                                            messageId = "m-hydrated",
                                            index = 0,
                                            kind = MediaKind.FILE,
                                            declaredMime = "audio/ogg",
                                            fileName = "cached.ogg",
                                            size = 6_144L,
                                            conversation = notepadId,
                                            durationMs = 3_000L,
                                            voiceNote = true,
                                            voicePlayed = true,
                                            waveform = bars,
                                            voiceTranscript = VoiceTranscriptRecord(
                                                status = VoiceTranscriptStatus.READY,
                                                text = "已缓存的离线记事本语音。",
                                                language = "zh",
                                                modelPack = "zh",
                                                transcribedAtMs = 1_798_700_000_111L,
                                                cached = true
                                            )
                                        )
                                    ),
                                    voicePlayed = true,
                                    voiceTranscript = VoiceTranscriptRecord(
                                        status = VoiceTranscriptStatus.READY,
                                        text = "已缓存的离线记事本语音。",
                                        language = "zh",
                                        modelPack = "zh",
                                        transcribedAtMs = 1_798_700_000_111L,
                                        cached = true
                                    )
                                ),
                                // Row 2: Untranscribed voice note -> positive control + downloading_model -> Ready + collapse/expand + copy.
                                MessageSummary(
                                    id = "m-live",
                                    sender = "own-dev",
                                    own = true,
                                    deleted = false,
                                    text = "",
                                    createdAt = stamp + 10,
                                    attachments = listOf(
                                        MediaAttachment(
                                            messageId = "m-live",
                                            index = 0,
                                            kind = MediaKind.FILE,
                                            declaredMime = "audio/mp4",
                                            fileName = "live.m4a",
                                            size = 8_192L,
                                            conversation = notepadId,
                                            durationMs = 4_200L,
                                            voiceNote = true,
                                            voicePlayed = true,
                                            waveform = bars
                                        )
                                    ),
                                    voicePlayed = true
                                ),
                                // Row 3: Negative controls ("no_speech" -> Retry(force=true) -> SDK error -> Retry(force=true) -> Ready).
                                MessageSummary(
                                    id = "m-neg",
                                    sender = "own-dev",
                                    own = true,
                                    deleted = false,
                                    text = "",
                                    createdAt = stamp + 20,
                                    attachments = listOf(
                                        MediaAttachment(
                                            messageId = "m-neg",
                                            index = 0,
                                            kind = MediaKind.FILE,
                                            declaredMime = "audio/ogg",
                                            fileName = "silent.ogg",
                                            size = 4_096L,
                                            conversation = notepadId,
                                            durationMs = 2_000L,
                                            voiceNote = true,
                                            voicePlayed = true,
                                            waveform = bars
                                        )
                                    ),
                                    voicePlayed = true
                                )
                            ),
                            older = null
                        )
                    )
                }
            }
            var negAttempt = 0
            history.transcribeHandler = { call ->
                when (call.message) {
                    "m-live" -> transcribeGate.await()
                    "m-neg" -> {
                        negAttempt += 1
                        when (negAttempt) {
                            1 -> ClientResult.Ready(VoiceTranscriptRecord(VoiceTranscriptStatus.NO_SPEECH, text = ""))
                            2 -> ClientResult.Failed(
                                ClientProblem(
                                    ClientFailureKind.FAILED,
                                    1,
                                    ClientOutcome.REFUSED,
                                    statusName = "InvalidArgument",
                                    check = "sha256_mismatch"
                                )
                            )
                            else -> ClientResult.Ready(
                                VoiceTranscriptRecord(
                                    status = VoiceTranscriptStatus.READY,
                                    text = "重试后识别成功。",
                                    language = "zh",
                                    modelPack = "zh"
                                )
                            )
                        }
                    }
                    else -> error("unexpected transcribe call for ${call.message}")
                }
            }

            val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), FakeChatMedia(), FakeChatStager())
            val copiedEvents = mutableListOf<String>()
            val stateJob = launch { vm.state.collect() }
            val eventJob = launch {
                vm.events.collect { ev ->
                    if (ev is ChatEvent.Copy) copiedEvents += ev.text
                }
            }
            vm.onAction(ChatAction.CardAppearance("zh-CN", false))
            vm.onAction(ChatAction.Load("a", notepadId))
            advanceUntilIdle()

            val uiState = mutableStateOf(vm.state.value)
            val darkTheme = mutableStateOf(false)
            val mirrorJob = launch { vm.state.collect { uiState.value = it } }
            compose.setContent {
                RamfluxTheme(dark = darkTheme.value) {
                    ChatScreen(uiState.value, vm::onAction, clock = clock)
                }
            }
            compose.waitForIdle()

            // Hydration control: m-hydrated renders transcript immediately on open with 0 transcribe RPCs.
            assertEquals(0, history.transcribeCalls.size)
            compose.onNodeWithTag("voice-transcript-text-m-hydrated", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("已缓存的离线记事本语音。", useUnmergedTree = true).assertIsDisplayed()

            // Positive control: tap ->A on m-live -> dispatches exact parameters -> downloading_model phase -> Ready.
            compose.onNodeWithTag("voice-transcribe-btn-m-live", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            assertEquals(1, history.transcribeCalls.size)
            val firstCall = history.transcribeCalls.single()
            assertEquals(notepadId, firstCall.conversation)
            assertEquals("m-live", firstCall.message)
            assertEquals("auto", firstCall.languageHint)
            assertEquals("zh-CN", firstCall.uiLocale)
            assertFalse(firstCall.force)
            compose.onNodeWithText("Transcribing…", useUnmergedTree = true).assertIsDisplayed()

            // Stream event updates phase to downloading_model -> UI renders "Preparing speech model…".
            history.signal(
                ChatSignal(
                    refresh = false,
                    voiceTranscript = VoiceTranscriptSignal(
                        conversationId = notepadId,
                        groupId = null,
                        messageId = "m-live",
                        status = VoiceTranscriptStatus.DOWNLOADING_MODEL,
                        phase = "downloading_model",
                        progressPct = 35
                    ),
                    conversationId = notepadId
                )
            )
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithText("Preparing speech model…", useUnmergedTree = true).assertIsDisplayed()

            // Settle RPC to Ready(text, "zh") -> renders transcript in Light and Dark themes.
            transcribeGate.complete(
                ClientResult.Ready(
                    VoiceTranscriptRecord(
                        status = VoiceTranscriptStatus.READY,
                        text = "今天下午四点进行离线模型联调。",
                        language = "zh",
                        modelPack = "zh",
                        transcribedAtMs = 1_798_700_005_000L
                    )
                )
            )
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-m-live", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("今天下午四点进行离线模型联调。", useUnmergedTree = true).assertIsDisplayed()

            // Adversarial post-RPC metadata-only journal notification (`status = READY, text = null`) must NEVER
            // overwrite an already-settled `Ready(text)` transcript with `Loading("transcribing")`.
            history.signal(
                ChatSignal(
                    refresh = false,
                    voiceTranscript = VoiceTranscriptSignal(
                        conversationId = notepadId,
                        groupId = null,
                        messageId = "m-live",
                        status = VoiceTranscriptStatus.READY,
                        text = null
                    ),
                    conversationId = notepadId
                )
            )
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-m-live", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("今天下午四点进行离线模型联调。", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("Transcribing…", useUnmergedTree = true).assertDoesNotExist()
            compose.runOnIdle { darkTheme.value = true }
            compose.onNodeWithTag("voice-transcript-text-m-live", useUnmergedTree = true).assertIsDisplayed()

            // Collapse and expand toggle makes 0 extra RPCs.
            compose.onNodeWithTag("voice-transcribe-btn-m-live", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-m-live", useUnmergedTree = true).assertDoesNotExist()
            assertEquals("collapse must issue 0 extra RPCs", 1, history.transcribeCalls.size)

            compose.onNodeWithTag("voice-transcribe-btn-m-live", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-m-live", useUnmergedTree = true).assertIsDisplayed()
            assertEquals("expand must issue 0 extra RPCs", 1, history.transcribeCalls.size)

            // Long-press context menu on Ready voice bubble offers "Hide transcript" and "Copy transcript".
            compose.onNodeWithTag("voice-bubble-m-live/0", useUnmergedTree = true).performTouchInput { longClick() }
            advanceUntilIdle()
            compose.waitForIdle()
            compose.onNodeWithText("Hide transcript", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("Copy transcript", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            assertEquals(listOf("今天下午四点进行离线模型联调。"), copiedEvents)

            // Negative controls on m-neg:
            // Attempt 1 -> "no_speech" renders "No clear speech detected" + Retry (force = true).
            compose.onNodeWithTag("voice-transcribe-btn-m-neg", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            assertEquals(2, history.transcribeCalls.size)
            assertFalse(history.transcribeCalls.last().force)
            compose.onNodeWithText("No clear speech detected", useUnmergedTree = true).assertIsDisplayed()

            // Tapping Retry dispatches force = true -> Attempt 2 fails with SDK error -> renders "Couldn't transcribe voice message".
            compose.onNodeWithTag("voice-transcript-retry-m-neg", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            assertEquals(3, history.transcribeCalls.size)
            assertTrue("Retry from NoSpeech must pass force = true", history.transcribeCalls.last().force)
            compose.onNodeWithText("Couldn't transcribe voice message", useUnmergedTree = true).assertIsDisplayed()

            // Tapping Retry from Failed dispatches force = true -> Attempt 3 succeeds and renders transcript.
            compose.onNodeWithTag("voice-transcript-retry-m-neg", useUnmergedTree = true).performClick()
            advanceUntilIdle()
            compose.waitForIdle()
            assertEquals(4, history.transcribeCalls.size)
            assertTrue("Retry from Failed must pass force = true", history.transcribeCalls.last().force)
            compose.onNodeWithText("重试后识别成功。", useUnmergedTree = true).assertIsDisplayed()

            mirrorJob.cancel()
            eventJob.cancel()
            stateJob.cancel()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun mlsGroupTranscribePositiveHydrationStreamPhaseCollapseMenuAndNegativeControls() {
        val unconfined = UnconfinedTestDispatcher()
        Dispatchers.setMain(unconfined)
        val sessionScope = CoroutineScope(SupervisorJob() + unconfined)
        try {
            val bars = List(64) { 60 }
            val mlsSignals = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)
            val mlsTranscribeCalls = mutableListOf<Triple<String, String, Boolean>>()
            val liveGate = CompletableDeferred<ClientResult<VoiceTranscriptRecord>>()
            var errorAttempt = 0
            val author = MlsGroupAuthor("peer-bob", "Bob", aiFlag = false, isMe = false)

            val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "ASR MLS Team",
                        members = 4L,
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
                        lastLogSeq = 3L,
                        lastActivityAt = stamp,
                        unread = 0L,
                        unreadMentions = 0L,
                        readLogSeq = 3L,
                        lastPost = null
                    )
                )

                override suspend fun history(
                    account: String,
                    groupId: String,
                    afterLogSeq: Long?,
                    beforeLogSeq: Long?,
                    limit: Int
                ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                    MlsGroupHistory(
                        posts = listOf(
                            MlsGroupPost(
                                logSeq = 1L,
                                postId = "p-mls-cached",
                                author = author,
                                appendedAt = stamp * 1000L,
                                kind = MlsGroupPostKind.ATTACHMENT,
                                text = null,
                                replyTo = null,
                                mentions = emptyList(),
                                state = MlsGroupPostState.Sent(1L),
                                changes = emptyList(),
                                settingsName = null,
                                settingsApproval = null,
                                by = null,
                                attachments = listOf(
                                    MlsGroupAttachment(
                                        attachmentId = "att-1",
                                        name = "v1.ogg",
                                        mime = "audio/ogg",
                                        size = 4_096L,
                                        expired = false,
                                        durationMs = 2_400L,
                                        voiceNote = true,
                                        voicePlayed = true,
                                        waveform = bars,
                                        voiceTranscript = VoiceTranscriptRecord(
                                            status = VoiceTranscriptStatus.READY,
                                            text = "MLS 群组历史自动加载的转写文字",
                                            language = "zh",
                                            modelPack = "zh"
                                        )
                                    )
                                ),
                                voiceTranscript = VoiceTranscriptRecord(
                                    status = VoiceTranscriptStatus.READY,
                                    text = "MLS 群组历史自动加载的转写文字",
                                    language = "zh",
                                    modelPack = "zh"
                                )
                            ),
                            MlsGroupPost(
                                logSeq = 2L,
                                postId = "p-mls-live",
                                author = author,
                                appendedAt = (stamp + 5) * 1000L,
                                kind = MlsGroupPostKind.ATTACHMENT,
                                text = null,
                                replyTo = null,
                                mentions = emptyList(),
                                state = MlsGroupPostState.Sent(2L),
                                changes = emptyList(),
                                settingsName = null,
                                settingsApproval = null,
                                by = null,
                                attachments = listOf(
                                    MlsGroupAttachment(
                                        attachmentId = "att-2",
                                        name = "v2.m4a",
                                        mime = "audio/mp4",
                                        size = 7_168L,
                                        expired = false,
                                        durationMs = 3_800L,
                                        voiceNote = true,
                                        voicePlayed = true,
                                        waveform = bars
                                    )
                                )
                            ),
                            MlsGroupPost(
                                logSeq = 3L,
                                postId = "p-mls-err",
                                author = author,
                                appendedAt = (stamp + 10) * 1000L,
                                kind = MlsGroupPostKind.ATTACHMENT,
                                text = null,
                                replyTo = null,
                                mentions = emptyList(),
                                state = MlsGroupPostState.Sent(3L),
                                changes = emptyList(),
                                settingsName = null,
                                settingsApproval = null,
                                by = null,
                                attachments = listOf(
                                    MlsGroupAttachment(
                                        attachmentId = "att-3",
                                        name = "v3.ogg",
                                        mime = "audio/ogg",
                                        size = 5_120L,
                                        expired = false,
                                        durationMs = 1_900L,
                                        voiceNote = true,
                                        voicePlayed = true,
                                        waveform = bars
                                    )
                                )
                            )
                        ),
                        floorLogSeq = 1L,
                        lastLogSeq = 3L,
                        more = false
                    )
                )

                override suspend fun members(
                    account: String,
                    groupId: String,
                    cursor: String?
                ): ClientResult<MlsGroupPage<org.ramflux.data.MlsGroupMember>> = ClientResult.Ready(MlsGroupPage(emptyList(), null))

                override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)

                override fun events(account: String): Flow<MlsGroupSignal> = mlsSignals

                override suspend fun transcribeVoiceNote(
                    account: String,
                    groupId: String,
                    postId: String,
                    uiLocale: String,
                    languageHint: String,
                    force: Boolean,
                    operationId: String
                ): ClientResult<VoiceTranscriptRecord> {
                    mlsTranscribeCalls += Triple(groupId, postId, force)
                    return when (postId) {
                        "p-mls-live" -> liveGate.await()
                        "p-mls-err" -> {
                            errorAttempt += 1
                            if (errorAttempt == 1) {
                                ClientResult.Failed(
                                    ClientProblem(
                                        ClientFailureKind.FAILED,
                                        1,
                                        ClientOutcome.REFUSED,
                                        statusName = "InvalidArgument",
                                        check = "attachment_unavailable_offline"
                                    )
                                )
                            } else {
                                ClientResult.Ready(VoiceTranscriptRecord(VoiceTranscriptStatus.NO_SPEECH, text = ""))
                            }
                        }
                        else -> error("unexpected MLS postId $postId")
                    }
                }
            }

            val mlsSession = MlsGroupSession(mlsRepo, sessionScope)
            val mlsVm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
            val copied = mutableListOf<String>()
            val eventJob = sessionScope.launch {
                mlsVm.events.collect { ev ->
                    if (ev is ChatEvent.Copy) copied += ev.text
                }
            }
            mlsVm.onAction(ChatAction.Load("a", "g-asr", "g-asr", "ASR MLS Team"))

            compose.setContent {
                val s = mlsVm.state.collectAsState().value
                RamfluxTheme {
                    ChatScreen(s, mlsVm::onAction, clock = clock)
                }
            }
            compose.waitForIdle()

            // 1. Hydration control: logSeq=1 ("l1") renders cached transcript immediately with 0 RPCs.
            assertEquals(0, mlsTranscribeCalls.size)
            compose.onNodeWithTag("voice-transcript-text-l1", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("MLS 群组历史自动加载的转写文字", useUnmergedTree = true).assertIsDisplayed()

            // 2. Long-press menu on untried MLS voice bubble ("l2") offers "Transcribe"; tapping invokes p-mls-live (force=false).
            compose.onNodeWithTag("voice-bubble-l2/0", useUnmergedTree = true).performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithText("Transcribe", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            assertEquals(listOf(Triple("g-asr", "p-mls-live", false)), mlsTranscribeCalls)

            // Stream phase "downloading_model" transitions MLS bubble status to "Preparing speech model…".
            assertTrue(
                mlsSignals.tryEmit(
                    MlsGroupSignal.VoiceTranscript(
                        groupId = "g-asr",
                        postId = "p-mls-live",
                        update = VoiceTranscriptSignal(
                            conversationId = "mls:g-asr",
                            groupId = "g-asr",
                            messageId = "p-mls-live",
                            status = VoiceTranscriptStatus.DOWNLOADING_MODEL,
                            phase = "downloading_model"
                        )
                    )
                )
            )
            compose.waitForIdle()
            val l2Item = mlsVm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l2" }
            assertEquals(VoiceTranscriptUiState.Loading("downloading_model"), l2Item.voiceTranscript)
            compose.onNodeWithText("Preparing speech model…", useUnmergedTree = true).assertIsDisplayed()

            // RPC settles to Ready -> renders transcript, collapse/expand makes 0 extra RPCs, Copy transcript copies plaintext.
            liveGate.complete(
                ClientResult.Ready(
                    VoiceTranscriptRecord(
                        status = VoiceTranscriptStatus.READY,
                        text = "On-device MLS voice transcription works offline.",
                        language = "en",
                        modelPack = "en-ru-uk"
                    )
                )
            )
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-l2", useUnmergedTree = true).assertIsDisplayed()

            // Adversarial post-RPC metadata-only MLS journal frame (`status = READY, text = null`) must preserve Ready(text).
            assertTrue(
                mlsSignals.tryEmit(
                    MlsGroupSignal.VoiceTranscript(
                        groupId = "g-asr",
                        postId = "p-mls-live",
                        update = VoiceTranscriptSignal(
                            conversationId = "mls:g-asr",
                            groupId = "g-asr",
                            messageId = "p-mls-live",
                            status = VoiceTranscriptStatus.READY,
                            text = null
                        )
                    )
                )
            )
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-l2", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("Transcribing…", useUnmergedTree = true).assertDoesNotExist()

            compose.onNodeWithTag("voice-transcribe-btn-l2", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-l2", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(1, mlsTranscribeCalls.size)

            compose.onNodeWithTag("voice-transcribe-btn-l2", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("voice-transcript-text-l2", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(1, mlsTranscribeCalls.size)

            compose.onNodeWithTag("voice-bubble-l2/0", useUnmergedTree = true).performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithText("Copy transcript", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            assertEquals(listOf("On-device MLS voice transcription works offline."), copied)

            // 3. Negative controls on l3 (p-mls-err): offline SDK error -> localized offline notice -> Retry (force=true) -> NoSpeech.
            compose.onNodeWithTag("voice-transcribe-btn-l3", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            assertEquals(Triple("g-asr", "p-mls-err", false), mlsTranscribeCalls.last())
            compose.onNodeWithText(
                "Offline — download this voice message when back online to transcribe",
                useUnmergedTree = true
            ).assertIsDisplayed()

            compose.onNodeWithTag("voice-transcript-retry-l3", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            assertEquals(Triple("g-asr", "p-mls-err", true), mlsTranscribeCalls.last())
            compose.onNodeWithText("No clear speech detected", useUnmergedTree = true).assertIsDisplayed()

            eventJob.cancel()
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun dmAndMlsAutoPrecacheAsyncOutboundPersistenceAndOfflineRestartHydration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val tempRoot = Files.createTempDirectory("vn-e2e-offline-vm").toFile()
        try {
            val dmMediaRoot = File(tempRoot, "dm-media").apply { mkdirs() }
            val dmOutboxRoot = File(tempRoot, "dm-outbox").apply { mkdirs() }
            val mlsMediaRoot = File(tempRoot, "mls-media").apply { mkdirs() }
            val bars = List(64) { (it * 100) / 63 }
            val aesKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val cipher = org.ramflux.data.AesGcmDraftCipher { aesKey }
            val m4aBytes = byteArrayOf(
                0x00, 0x00, 0x00, 0x18,
                0x66, 0x74, 0x79, 0x70,
                0x4D, 0x34, 0x41, 0x20,
                0x00, 0x00, 0x02, 0x00,
                0x69, 0x73, 0x6F, 0x6D,
                0x6D, 0x70, 0x34, 0x32
            ) + ByteArray(512) { 0x42 }
            val oggBytes = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02) + ByteArray(512) { 0x24 }

            var offline = false
            var ownMlsLanded = false
            var remoteDownloadCalls = 0
            val sentDmOperations = mutableListOf<String>()

            fun newDiskDmMedia(): org.ramflux.data.MediaRepository = object : org.ramflux.data.MediaRepository {
                override val gate = org.ramflux.data.MediaGate()

                private fun storedFile(attachment: MediaAttachment): File =
                    File(dmMediaRoot, attachment.messageId.replace(':', '_') + "-" + attachment.index)

                private fun sidecar(file: File): File =
                    File(file.parentFile, file.name + org.ramflux.data.VoiceCacheIntegrity.DIGEST_SUFFIX)

                override fun outbox(account: String): File = File(dmMediaRoot, "outbox").apply { mkdirs() }

                override suspend fun copyToOutbox(
                    account: String,
                    source: File,
                    fileName: String,
                    mime: String
                ): org.ramflux.data.StagedMedia? {
                    if (!source.isFile) return null
                    val dst = File.createTempFile("vn-out-", ".bin", outbox(account))
                    source.copyTo(dst, overwrite = true)
                    return org.ramflux.data.StagedMedia(dst, fileName, mime)
                }

                override fun localFile(account: String, attachment: MediaAttachment): File? {
                    val file = storedFile(attachment)
                    if (!file.exists()) return null
                    val sc = sidecar(file)
                    val okSize = org.ramflux.data.VoiceCacheIntegrity.isRegularFile(file) &&
                        file.length() > 0L &&
                        (attachment.size <= 0L || file.length() == attachment.size)
                    val okAudio = !attachment.voiceNote || org.ramflux.data.VoiceCacheIntegrity.hasValidAudioHeader(file)
                    val recorded = if (sc.isFile) org.ramflux.data.VoiceCacheIntegrity.decodeSidecarPayload(sc.readText()) else null
                    val actual = org.ramflux.data.VoiceCacheIntegrity.blake3File(file)
                    if (!okSize || !okAudio || (sc.exists() && (recorded == null || recorded != actual))) {
                        file.delete()
                        sc.delete()
                        return null
                    }
                    return file
                }

                override suspend fun persistOutbound(
                    account: String,
                    conversation: String,
                    messageId: String,
                    items: List<org.ramflux.data.StagedMedia>
                ) {
                    items.forEachIndexed { idx, item ->
                        if (!item.file.isFile || item.file.length() <= 0L) return@forEachIndexed
                        if (item.voiceNote && !org.ramflux.data.VoiceCacheIntegrity.hasValidAudioHeader(item.file)) {
                            return@forEachIndexed
                        }
                        val att = MediaAttachment(
                            messageId = messageId,
                            index = idx,
                            kind = MediaKind.FILE,
                            declaredMime = item.mime,
                            fileName = item.fileName,
                            size = item.file.length(),
                            conversation = conversation,
                            voiceNote = item.voiceNote
                        )
                        val dst = storedFile(att)
                        val tmp = File(dst.parentFile, dst.name + ".tmp." + System.nanoTime())
                        item.file.copyTo(tmp, overwrite = true)
                        val b3 = org.ramflux.data.VoiceCacheIntegrity.blake3File(tmp) ?: run {
                            tmp.delete()
                            return@forEachIndexed
                        }
                        val sc = sidecar(dst)
                        val scTmp = File(sc.parentFile, sc.name + ".tmp." + System.nanoTime())
                        scTmp.writeText(org.ramflux.data.VoiceCacheIntegrity.encodeSidecarPayload(b3.first, b3.second))
                        scTmp.renameTo(sc)
                        tmp.renameTo(dst)
                    }
                }

                override suspend fun download(
                    account: String,
                    attachment: MediaAttachment,
                    progress: (org.ramflux.data.TransferState) -> Unit
                ): org.ramflux.data.TransferState {
                    localFile(account, attachment)?.let { return org.ramflux.data.TransferState.Ready(it) }
                    remoteDownloadCalls += 1
                    if (offline) {
                        return org.ramflux.data.TransferState.Failed(14, retryable = true, reason = "networking_pending")
                    }
                    val dst = storedFile(attachment)
                    val tmp = File(dst.parentFile, dst.name + ".tmp." + System.nanoTime())
                    tmp.writeBytes(oggBytes)
                    val b3 = org.ramflux.data.VoiceCacheIntegrity.blake3File(tmp)!!
                    val sc = sidecar(dst)
                    val scTmp = File(sc.parentFile, sc.name + ".tmp." + System.nanoTime())
                    scTmp.writeText(org.ramflux.data.VoiceCacheIntegrity.encodeSidecarPayload(b3.first, b3.second))
                    scTmp.renameTo(sc)
                    tmp.renameTo(dst)
                    return org.ramflux.data.TransferState.Ready(dst)
                }

                override suspend fun send(
                    account: String,
                    destination: org.ramflux.data.MediaDestination,
                    caption: String,
                    items: List<org.ramflux.data.StagedMedia>,
                    operationId: String,
                    prepared: suspend (org.ramflux.data.PreparedSend) -> ClientResult<Unit>,
                    delivered: (String) -> Unit,
                    progress: (org.ramflux.data.TransferState) -> Unit
                ): ClientResult<SendReceipt> {
                    val prep = org.ramflux.data.PreparedSend(
                        listOf("p-$operationId"),
                        listOf(1L),
                        """{"conversation_id":"${destination.conversation}","text":"","prepares":[{"prepare_id":"p-$operationId"}]}"""
                    )
                    when (val stored = prepared(prep)) {
                        is ClientResult.Ready -> Unit
                        is ClientResult.Failed -> return stored
                        is ClientResult.Unavailable -> return stored
                    }
                    sentDmOperations += operationId
                    return ClientResult.Ready(
                        SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-async-vn", reason = "submitting")
                    )
                }

                override suspend fun revoke(account: String, message: String): ClientResult<Unit> = ClientResult.Ready(Unit)
                override suspend fun purge(account: String, message: String) = Unit
                override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) = Unit
                override suspend fun usage(account: String): Long = 0L
            }

            fun newDiskMlsRepo(): MlsGroupRepository = object : MlsGroupRepository by UnavailableMlsGroups {
                private fun fileFor(postId: String, index: Int): File = File(mlsMediaRoot, "$postId-$index.audio")
                private fun sidecar(file: File): File =
                    File(file.parentFile, file.name + org.ramflux.data.VoiceCacheIntegrity.DIGEST_SUFFIX)

                override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "Offline MLS",
                        members = 2L,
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
                        lastLogSeq = 2L,
                        lastActivityAt = stamp,
                        unread = 0L,
                        unreadMentions = 0L,
                        readLogSeq = 2L,
                        lastPost = null
                    )
                )

                override suspend fun members(
                    account: String,
                    groupId: String,
                    cursor: String?
                ): ClientResult<MlsGroupPage<org.ramflux.data.MlsGroupMember>> = ClientResult.Ready(MlsGroupPage(emptyList(), null))

                override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)

                override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()

                override suspend fun history(
                    account: String,
                    groupId: String,
                    afterLogSeq: Long?,
                    beforeLogSeq: Long?,
                    limit: Int
                ): ClientResult<MlsGroupHistory> {
                    val posts = buildList {
                        add(
                            MlsGroupPost(
                                logSeq = 1L,
                                postId = "post-peer-mls",
                                author = MlsGroupAuthor("peer-bob", "Bob", aiFlag = false, isMe = false),
                                appendedAt = stamp * 1000L,
                                kind = MlsGroupPostKind.ATTACHMENT,
                                text = null,
                                replyTo = null,
                                mentions = emptyList(),
                                state = MlsGroupPostState.Sent(1L),
                                changes = emptyList(),
                                settingsName = null,
                                settingsApproval = null,
                                by = null,
                                attachments = listOf(
                                    MlsGroupAttachment(
                                        attachmentId = "att-p1",
                                        name = "peer.ogg",
                                        mime = "audio/ogg",
                                        size = oggBytes.size.toLong(),
                                        expired = false,
                                        durationMs = 2_400L,
                                        voiceNote = true,
                                        voicePlayed = false,
                                        waveform = bars
                                    )
                                )
                            )
                        )
                        if (ownMlsLanded) {
                            add(
                                MlsGroupPost(
                                    logSeq = 2L,
                                    postId = "post-own-mls",
                                    author = MlsGroupAuthor("me", "Me", aiFlag = false, isMe = true),
                                    appendedAt = (stamp + 5) * 1000L,
                                    kind = MlsGroupPostKind.ATTACHMENT,
                                    text = null,
                                    replyTo = null,
                                    mentions = emptyList(),
                                    state = MlsGroupPostState.Sent(2L),
                                    changes = emptyList(),
                                    settingsName = null,
                                    settingsApproval = null,
                                    by = null,
                                    attachments = listOf(
                                        MlsGroupAttachment(
                                            attachmentId = "att-p2",
                                            name = "own.m4a",
                                            mime = "audio/mp4",
                                            size = m4aBytes.size.toLong(),
                                            expired = false,
                                            durationMs = 3_100L,
                                            voiceNote = true,
                                            voicePlayed = true,
                                            waveform = bars
                                        )
                                    )
                                )
                            )
                        }
                    }
                    val lastSeq = if (ownMlsLanded) 2L else 1L
                    return ClientResult.Ready(MlsGroupHistory(posts = posts, floorLogSeq = 1L, lastLogSeq = lastSeq, more = false))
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
                    thumbnail: org.ramflux.data.MediaThumbnail?,
                    durationMs: Long?,
                    voiceNote: Boolean,
                    waveform: List<Int>?
                ): ClientResult<String> = ClientResult.Ready("prep-mls-own")

                override suspend fun sendWithPrepares(
                    account: String,
                    groupId: String,
                    prepareIds: List<String>,
                    text: String?,
                    replyTo: String?,
                    mentions: List<String>
                ): ClientResult<MlsGroupSend> {
                    ownMlsLanded = true
                    return ClientResult.Ready(MlsGroupSend("post-own-mls", MlsGroupPostState.Sent(2L)))
                }

                override suspend fun cacheSentGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    bytes: ByteArray,
                    voiceNote: Boolean
                ): ClientResult<String> {
                    val dst = fileFor(postId, index)
                    val tmp = File(dst.parentFile, dst.name + ".tmp." + System.nanoTime())
                    tmp.writeBytes(bytes)
                    val sc = sidecar(dst)
                    val scTmp = File(sc.parentFile, sc.name + ".tmp." + System.nanoTime())
                    scTmp.writeText(
                        org.ramflux.data.VoiceCacheIntegrity.encodeSidecarPayload(
                            bytes.size.toLong(),
                            org.ramflux.data.VoiceCacheIntegrity.blake3Hex(bytes)
                        )
                    )
                    scTmp.renameTo(sc)
                    tmp.renameTo(dst)
                    return ClientResult.Ready(dst.absolutePath)
                }

                override fun cachedGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    expectedSize: Long?,
                    voiceNote: Boolean
                ): String? {
                    val dst = fileFor(postId, index)
                    if (!dst.exists()) return null
                    val sc = sidecar(dst)
                    val okSize = org.ramflux.data.VoiceCacheIntegrity.isRegularFile(dst) &&
                        dst.length() > 0L &&
                        (expectedSize == null || expectedSize <= 0L || dst.length() == expectedSize)
                    val okAudio = !voiceNote || org.ramflux.data.VoiceCacheIntegrity.hasValidAudioHeader(dst)
                    val recorded = if (sc.isFile) org.ramflux.data.VoiceCacheIntegrity.decodeSidecarPayload(sc.readText()) else null
                    val actual = org.ramflux.data.VoiceCacheIntegrity.blake3File(dst)
                    if (!okSize || !okAudio || (sc.exists() && (recorded == null || recorded != actual))) {
                        dst.delete()
                        sc.delete()
                        return null
                    }
                    return dst.absolutePath
                }

                override suspend fun importGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    expectedSize: Long?,
                    voiceNote: Boolean
                ): ClientResult<String> {
                    cachedGroupAttachment(account, groupId, postId, index, fileName, mime, expectedSize, voiceNote)?.let {
                        return ClientResult.Ready(it)
                    }
                    remoteDownloadCalls += 1
                    if (offline) {
                        return ClientResult.Failed(
                            ClientProblem(
                                ClientFailureKind.UNAVAILABLE,
                                14,
                                ClientOutcome.NONE,
                                statusName = "NetworkingPending",
                                check = "NetworkingPending"
                            )
                        )
                    }
                    val dst = fileFor(postId, index)
                    val tmp = File(dst.parentFile, dst.name + ".tmp." + System.nanoTime())
                    tmp.writeBytes(oggBytes)
                    val b3 = org.ramflux.data.VoiceCacheIntegrity.blake3File(tmp)!!
                    val sc = sidecar(dst)
                    val scTmp = File(sc.parentFile, sc.name + ".tmp." + System.nanoTime())
                    scTmp.writeText(org.ramflux.data.VoiceCacheIntegrity.encodeSidecarPayload(b3.first, b3.second))
                    scTmp.renameTo(sc)
                    tmp.renameTo(dst)
                    return ClientResult.Ready(dst.absolutePath)
                }
            }

            val peerDmVoice = MediaAttachment(
                messageId = "m-peer-auto",
                index = 0,
                kind = MediaKind.FILE,
                declaredMime = "audio/ogg",
                fileName = "peer.ogg",
                size = oggBytes.size.toLong(),
                conversation = "dm:offline",
                durationMs = 2_400L,
                voiceNote = true,
                voicePlayed = false,
                waveform = bars
            )
            val ownDmVoice = MediaAttachment(
                messageId = "m-own-async",
                index = 0,
                kind = MediaKind.FILE,
                declaredMime = "audio/mp4",
                fileName = "own-async.m4a",
                size = m4aBytes.size.toLong(),
                conversation = "dm:offline",
                durationMs = 3_100L,
                voiceNote = true,
                voicePlayed = true,
                waveform = bars
            )
            var ownDmLanded = false
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                paging = {
                    val rows = buildList {
                        add(
                            MessageSummary(
                                id = "m-peer-auto",
                                sender = "peer-dev",
                                senderName = "Bob",
                                own = false,
                                deleted = false,
                                text = "",
                                createdAt = stamp,
                                attachments = listOf(peerDmVoice),
                                voicePlayed = false
                            )
                        )
                        if (ownDmLanded) {
                            add(
                                MessageSummary(
                                    id = "m-own-async",
                                    sender = "own-dev",
                                    own = true,
                                    deleted = false,
                                    text = "",
                                    createdAt = stamp + 5,
                                    attachments = listOf(ownDmVoice),
                                    voicePlayed = true
                                )
                            )
                        }
                    }
                    ClientResult.Ready(TimelinePage(rows = rows, older = null))
                }
            }

            // --- Phase 1 (Online): Auto-precache incoming DM voice note + send async outbound DM voice note ---
            val session1 = FakeChatSession()
            val mediaRepo1 = newDiskDmMedia()
            val outboxRepo1 = org.ramflux.data.EncryptedChatOutboxRepository(dmOutboxRoot, cipher)
            val coordinator1 = org.ramflux.data.ChatOutboxCoordinator(outboxRepo1, backgroundScope)
            val queue1 = org.ramflux.data.MediaTransfers(mediaRepo1, session1, backgroundScope, coordinator1)
            val networkFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            var isOnlineNow = true
            val network = object : org.ramflux.data.NetworkConnectivity {
                override fun isOnline(): Boolean = isOnlineNow
                override val networkChanges = networkFlow
            }
            val dmVm1 = ChatViewModel(
                history = history,
                accounts = FakeChatAccounts(),
                session = session1,
                drafts = FakeChatDrafts(),
                media = mediaRepo1,
                stager = FakeChatStager(),
                queue = queue1,
                cards = FakeChatCards(),
                store = coordinator1,
                network = network
            )
            val dmJob1 = launch { dmVm1.state.collect() }
            dmVm1.onAction(ChatAction.Load("a", "dm:offline"))
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (
                        dmVm1.state.value.rows.filterIsInstance<MessageItem>()
                            .firstOrNull { it.id == "m-peer-auto" }
                            ?.attachments?.firstOrNull()?.status != AttachmentStatus.READY
                    ) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            val autoCachedPeer = dmVm1.state.value.rows.filterIsInstance<MessageItem>()
                .first { it.id == "m-peer-auto" }.attachments.single()
            assertEquals(AttachmentStatus.READY, autoCachedPeer.status)
            assertFalse("auto-precache must NEVER mark incoming voice note played", autoCachedPeer.voicePlayed)
            assertTrue(history.markedVoicePlayed.isEmpty())

            // Send async pending outbound voice note -> settle via conversation.send.changed(SUBMITTED).
            val recDmFile = File(tempRoot, "rec-dm.m4a").apply { writeBytes(m4aBytes) }
            dmVm1.onAction(ChatAction.SendVoiceNote(recDmFile.absolutePath, "own-async.m4a", "audio/mp4", 3_100L, bars))
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (sentDmOperations.isEmpty()) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            val sentOpId = sentDmOperations.last()
            ownDmLanded = true
            history.signal(
                ChatSignal(
                    refresh = true,
                    sendChanged = org.ramflux.data.SendChangedSignal(
                        operationId = sentOpId,
                        clientMessageId = "cmi-async-vn",
                        conversationId = "dm:offline",
                        deliveryState = org.ramflux.data.SendDeliveryState.SUBMITTED,
                        messageId = "m-own-async"
                    ),
                    conversationId = "dm:offline"
                )
            )
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (mediaRepo1.localFile("a", ownDmVoice) == null) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            dmJob1.cancel()

            // --- Phase 2 (Online MLS): Auto-precache incoming MLS voice note + send outbound MLS voice note ---
            val mlsRepo1 = newDiskMlsRepo()
            val mlsSession1 = MlsGroupSession(mlsRepo1, backgroundScope)
            val mlsVm1 = MlsGroupChatViewModel(mlsSession1, InMemoryMlsGroupNotices())
            val mlsJob1 = launch { mlsVm1.state.collect() }
            val recMlsFile = File(tempRoot, "rec-mls.m4a").apply { writeBytes(m4aBytes) }
            mlsVm1.onAction(ChatAction.Load("a", "g-off", "g-off", "Offline MLS"))
            advanceUntilIdle()
            mlsVm1.onAction(ChatAction.SendVoiceNote(recMlsFile.absolutePath, "own.m4a", "audio/mp4", 3_100L, bars))
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (
                        mlsVm1.state.value.rows.filterIsInstance<MessageItem>()
                            .firstOrNull { it.id == "l1" }?.attachments?.firstOrNull()?.status != AttachmentStatus.READY ||
                        mlsRepo1.cachedGroupAttachment(
                            account = "a",
                            groupId = "g-off",
                            postId = "post-own-mls",
                            index = 0,
                            fileName = "own.m4a",
                            mime = "audio/mp4",
                            expectedSize = m4aBytes.size.toLong(),
                            voiceNote = true
                        ) == null
                    ) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            val mlsAutoPeer = mlsVm1.state.value.rows.filterIsInstance<MessageItem>()
                .first { it.id == "l1" }.attachments.single()
            assertEquals(AttachmentStatus.READY, mlsAutoPeer.status)
            assertFalse("MLS auto-precache must NEVER mark incoming voice note played", mlsAutoPeer.voicePlayed)
            mlsJob1.cancel()

            // --- Phase 3 (100% Offline Restart): Fresh repositories & fresh ViewModels, 0 remote download calls! ---
            offline = true
            isOnlineNow = false
            remoteDownloadCalls = 0

            val session2 = FakeChatSession()
            val mediaRepo2 = newDiskDmMedia()
            val outboxRepo2 = org.ramflux.data.EncryptedChatOutboxRepository(dmOutboxRoot, cipher)
            val coordinator2 = org.ramflux.data.ChatOutboxCoordinator(outboxRepo2, backgroundScope)
            val queue2 = org.ramflux.data.MediaTransfers(mediaRepo2, session2, backgroundScope, coordinator2)
            val dmVm2 = ChatViewModel(
                history = history,
                accounts = FakeChatAccounts(),
                session = session2,
                drafts = FakeChatDrafts(),
                media = mediaRepo2,
                stager = FakeChatStager(),
                queue = queue2,
                cards = FakeChatCards(),
                store = coordinator2,
                network = network
            )
            val dmJob2 = launch { dmVm2.state.collect() }
            dmVm2.onAction(ChatAction.Load("a", "dm:offline"))
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (
                        dmVm2.state.value.rows.filterIsInstance<MessageItem>().size < 2 ||
                        dmVm2.state.value.rows.filterIsInstance<MessageItem>()
                            .any { it.attachments.firstOrNull()?.status != AttachmentStatus.READY }
                    ) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            val dmRowsOffline = dmVm2.state.value.rows.filterIsInstance<MessageItem>()
            assertEquals(2, dmRowsOffline.size)
            assertTrue(
                dmRowsOffline.all { row ->
                    val att = row.attachments.single()
                    att.status == AttachmentStatus.READY && !att.localPath.isNullOrEmpty()
                }
            )

            val mlsRepo2 = newDiskMlsRepo()
            val mlsSession2 = MlsGroupSession(mlsRepo2, backgroundScope)
            val mlsVm2 = MlsGroupChatViewModel(mlsSession2, InMemoryMlsGroupNotices())
            val mlsJob2 = launch { mlsVm2.state.collect() }
            mlsVm2.onAction(ChatAction.Load("a", "g-off", "g-off", "Offline MLS"))
            withContext(Dispatchers.Default) {
                withTimeout(3_000L) {
                    while (
                        mlsVm2.state.value.rows.filterIsInstance<MessageItem>().filter { it.attachments.isNotEmpty() }.size < 2 ||
                        mlsVm2.state.value.rows.filterIsInstance<MessageItem>()
                            .filter { it.attachments.isNotEmpty() }
                            .any { it.attachments.single().status != AttachmentStatus.READY }
                    ) {
                        advanceUntilIdle()
                        delay(10L)
                    }
                }
            }
            assertEquals("restarted DM & MLS ViewModels must issue 0 remote downloads when cached on disk", 0, remoteDownloadCalls)
            dmJob2.cancel()
            mlsJob2.cancel()
        } finally {
            Dispatchers.resetMain()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun uncachedOfflineAndExpiredVoicePlaybackAndTranscribeRenderDistinct6LocaleCopyWithoutStuckSpinner() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Verify exact canonical 6-locale copy table across en, zh-CN, zh-TW, ja, ko, es!
        data class ExpectedVoiceCopy(
            val tag: String,
            val playOffline: String,
            val playExpired: String,
            val asrOffline: String,
            val asrExpired: String
        )
        val expectedLocales = listOf(
            ExpectedVoiceCopy(
                tag = "en",
                playOffline = "Offline — voice message isn't cached on this device",
                playExpired = "Voice message expired and isn't cached on this device",
                asrOffline = "Offline — download this voice message when back online to transcribe",
                asrExpired = "Voice message expired and can't be transcribed"
            ),
            ExpectedVoiceCopy(
                tag = "zh-CN",
                playOffline = "当前离线，此语音未在本地缓存",
                playExpired = "语音已过期，且未在本地缓存",
                asrOffline = "当前离线且语音未缓存，恢复联网后可转文字",
                asrExpired = "语音已过期，无法转文字"
            ),
            ExpectedVoiceCopy(
                tag = "zh-TW",
                playOffline = "目前離線，此語音未在本機快取",
                playExpired = "語音已過期，且未在本機快取",
                asrOffline = "目前離線且語音未快取，恢復連線後可轉文字",
                asrExpired = "語音已過期，無法轉文字"
            ),
            ExpectedVoiceCopy(
                tag = "ja",
                playOffline = "オフラインのため再生できません（端末に未保存）",
                playExpired = "音声メッセージの保存期限が切れ、端末にも残っていません",
                asrOffline = "オフラインで音声が未保存のため、オンライン復帰後に文字起こしできます",
                asrExpired = "音声メッセージの期限が切れているため文字起こしできません"
            ),
            ExpectedVoiceCopy(
                tag = "ko",
                playOffline = "오프라인 상태이며 이 기기에 캐시되지 않은 음성입니다",
                playExpired = "음성 메시지 보관 기간이 만료되었으며 기기에 캐시되어 있지 않습니다",
                asrOffline = "오프라인 상태에서 캐시되지 않은 음성이므로 연결 복구 후 텍스트로 변환할 수 있습니다",
                asrExpired = "음성 메시지가 만료되어 텍스트로 변환할 수 없습니다"
            ),
            ExpectedVoiceCopy(
                tag = "es",
                playOffline = "Sin conexión: este mensaje de voz no está en caché en este dispositivo",
                playExpired = "El mensaje de voz caducó y no está en caché en este dispositivo",
                asrOffline = "Sin conexión y sin copia local: conéctate para transcribir este mensaje de voz",
                asrExpired = "El mensaje de voz caducó y no se puede transcribir"
            )
        )
        for (entry in expectedLocales) {
            val cfg = android.content.res.Configuration(context.resources.configuration).apply {
                setLocale(java.util.Locale.forLanguageTag(entry.tag))
            }
            val localized = context.createConfigurationContext(cfg).resources
            assertEquals(
                entry.tag,
                entry.playOffline,
                localized.getString(org.ramflux.feature.chat.impl.R.string.chat_voice_offline_uncached)
            )
            assertEquals(
                entry.tag,
                entry.playExpired,
                localized.getString(org.ramflux.feature.chat.impl.R.string.chat_voice_expired_uncached)
            )
            assertEquals(
                entry.tag,
                entry.asrOffline,
                localized.getString(org.ramflux.feature.chat.impl.R.string.chat_voice_transcribe_offline)
            )
            assertEquals(
                entry.tag,
                entry.asrExpired,
                localized.getString(org.ramflux.feature.chat.impl.R.string.chat_voice_transcribe_expired)
            )
        }

        // 2. Compose UI verification: tap Play while offline -> LOADING -> FAILED clears pendingAutoPlayKey immediately,
        // renders distinct offline vs expired copy for both Play and ->A Transcribe, and allows tap-Play retry!
        val bars = List(64) { 45 }.toPersistentList()
        val offlineStatus = mutableStateOf(AttachmentStatus.AVAILABLE)
        val offlineNote = mutableStateOf<UiText?>(null)
        val offlineTranscript = mutableStateOf<VoiceTranscriptUiState>(VoiceTranscriptUiState.Idle)
        val expiredTranscript = mutableStateOf<VoiceTranscriptUiState>(VoiceTranscriptUiState.Failed("attachment_expired"))
        val dispatched = mutableListOf<ChatAction>()

        compose.setContent {
            val offlineAtt = AttachmentItem(
                messageId = "m-offline-vn",
                index = 0,
                kind = AttachmentKind.FILE,
                fileName = "offline.ogg",
                size = 8_192L,
                aspect = 1f,
                status = offlineStatus.value,
                localPath = null,
                mime = "audio/ogg",
                durationMs = 4_000L,
                note = offlineNote.value,
                voiceNote = true,
                voicePlayed = false,
                waveform = bars
            )
            val expiredAtt = AttachmentItem(
                messageId = "m-expired-vn",
                index = 0,
                kind = AttachmentKind.FILE,
                fileName = "ancient.ogg",
                size = 6_144L,
                aspect = 1f,
                status = AttachmentStatus.EXPIRED,
                localPath = null,
                mime = "audio/ogg",
                durationMs = 9_000L,
                voiceNote = true,
                voicePlayed = false,
                waveform = bars
            )
            val rows = persistentListOf<TimelineItem>(
                MessageItem(
                    id = "m-offline-vn",
                    sender = "Alice",
                    own = false,
                    deleted = false,
                    content = UiText.Data(""),
                    sentAt = stamp,
                    attachments = persistentListOf(offlineAtt),
                    voiceTranscript = offlineTranscript.value
                ),
                MessageItem(
                    id = "m-expired-vn",
                    sender = "Bob",
                    own = false,
                    deleted = false,
                    content = UiText.Data(""),
                    sentAt = stamp + 5,
                    attachments = persistentListOf(expiredAtt),
                    voiceTranscript = expiredTranscript.value
                )
            )
            RamfluxTheme {
                ChatScreen(
                    ChatState(conversationId = "dm:ux", loaded = true, canSend = true, rows = rows),
                    onAction = { action ->
                        dispatched += action
                        if (action is ChatAction.FetchVoiceNote && action.key == "m-offline-vn/0") {
                            offlineStatus.value = AttachmentStatus.LOADING
                        }
                    },
                    clock = clock
                )
            }
        }
        compose.waitForIdle()

        // Ancient expired uncached voice note shows distinct expired playback & expired transcribe copy (and omits dead Retry).
        compose.onNodeWithTag("voice-status-note-m-expired-vn/0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Voice message expired and isn't cached on this device", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Voice message expired and can't be transcribed", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("voice-transcript-retry-m-expired-vn", useUnmergedTree = true).assertDoesNotExist()

        // Tapping Play on uncached voice note starts FetchVoiceNote (LOADING), then when offline FAILED arrives,
        // pendingAutoPlayKey clears immediately, inline offline notice appears, and tapping Play again retries!
        compose.onNodeWithTag("voice-play-m-offline-vn/0", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(1, dispatched.count { it == ChatAction.FetchVoiceNote("m-offline-vn/0") })

        compose.runOnIdle {
            offlineStatus.value = AttachmentStatus.FAILED
            offlineNote.value = UiText.Resource(org.ramflux.feature.chat.impl.R.string.chat_voice_offline_uncached)
            offlineTranscript.value = VoiceTranscriptUiState.Failed("networking_pending")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-status-note-m-offline-vn/0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Offline — voice message isn't cached on this device", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(
            "Offline — download this voice message when back online to transcribe",
            useUnmergedTree = true
        ).assertIsDisplayed()
        compose.onNodeWithTag("voice-transcript-retry-m-offline-vn", useUnmergedTree = true).assertIsDisplayed()

        // Single-tap Play on FAILED voice bubble retries FetchVoiceNote when back online!
        compose.onNodeWithTag("voice-play-m-offline-vn/0", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(2, dispatched.count { it == ChatAction.FetchVoiceNote("m-offline-vn/0") })

        // Tapping Play on a READY voice bubble whose cached file vanished from disk (or WAITING)
        // MUST re-fetch instead of silently ignoring the tap!
        compose.runOnIdle {
            offlineStatus.value = AttachmentStatus.READY
            offlineNote.value = null
        }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-play-m-offline-vn/0", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(3, dispatched.count { it == ChatAction.FetchVoiceNote("m-offline-vn/0") })

        compose.runOnIdle {
            offlineStatus.value = AttachmentStatus.WAITING
        }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-play-m-offline-vn/0", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(4, dispatched.count { it == ChatAction.FetchVoiceNote("m-offline-vn/0") })
    }
}
