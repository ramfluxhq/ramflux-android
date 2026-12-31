// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.TaskRecord
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalNotepadReactionsChatUiTest {
    @get:Rule val compose = createComposeRule()

    private val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val stamp = 1_775_644_800L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp), ZoneOffset.UTC)

    @Test
    fun notepadChatHeaderEmptyStateProvenanceHidesCallBlockControlsAndSupportsPdfEmojiPickerAndReactorSheet() {
        val emitted = mutableListOf<ChatAction>()
        val pdfAttachment = AttachmentItem(
            messageId = "note-pdf-1",
            index = 0,
            kind = AttachmentKind.FILE,
            fileName = "architecture-spec.pdf",
            size = 128_000L,
            aspect = 1f,
            status = AttachmentStatus.AVAILABLE,
            mime = "application/pdf"
        )
        val savedPdfNote = MessageItem(
            id = "note-pdf-1",
            sender = "",
            own = true,
            deleted = false,
            content = UiText.Data(""),
            sentAt = stamp,
            attachments = persistentListOf(pdfAttachment),
            reactions = persistentListOf(
                ReactionCount("🚀", 2, mine = true, actors = persistentListOf("self-anchor", "agent-r4")),
                ReactionCount("👍", 1, mine = false, actors = persistentListOf("alice-anchor"))
            ),
            sourceLabel = "QA-Bot-R4"
        )
        var state by mutableStateOf(
            ChatState(
                conversationId = notepadId,
                loaded = true,
                isNotepad = true,
                agentVoiceCallCapable = false,
                rows = persistentListOf(),
                selfPrincipals = persistentSetOf("self-anchor"),
                reactorDirectory = persistentMapOf(
                    "alice-anchor" to ReactorProfile("Alice Chen", ai = false),
                    "agent-r4" to ReactorProfile("QA-Bot-R4", ai = true)
                )
            )
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(state, emitted::add, clock = clock)
            }
        }

        // 1. Notepad header, empty state, composer placeholder, authored avatar badge, and ZERO audio/video call buttons.
        compose.onNodeWithText("Notepad").assertExists()
        compose.onNodeWithText("End-to-end encrypted personal notes & files").assertExists()
        compose.onNodeWithTag("chat-header-notepad-avatar", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Your personal encrypted Notepad").assertExists()
        compose.onNodeWithText("Write a note…").assertExists()
        compose.onNodeWithContentDescription("Call").assertDoesNotExist()
        compose.onNodeWithTag("chat-video-call").assertDoesNotExist()

        // 2. Render saved PDF note with "Saved from QA-Bot-R4" provenance + custom reaction chip 🚀.
        compose.runOnIdle {
            state = state.copy(rows = persistentListOf(savedPdfNote))
        }
        compose.onNodeWithText("Saved from QA-Bot-R4", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("reaction-pill-note-pdf-1-🚀").assertIsSelected()

        // 3. Long-pressing PDF attachment card opens Floating Quick-Reaction Pill (7 defaults + custom mine 🚀 + `+`)
        //    and OMITS "Save to Notepad" inside Notepad itself!
        emitted.clear()
        compose.onNodeWithTag("attachment-note-pdf-1/0").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(ChatAction.Select("note-pdf-1"), emitted.last())
            state = state.copy(selectedId = "note-pdf-1")
        }
        for (glyph in listOf("👍", "❤️", "😂", "😮", "😢", "🙏", "🎉", "🚀")) {
            compose.onNodeWithContentDescription("React with $glyph").assertExists()
        }
        compose.onNodeWithText("Save to Notepad").assertDoesNotExist()

        // 4. Tapping `+` opens full searchable multi-category Emoji Picker bottom sheet and selects custom emoji 🔥.
        compose.onNodeWithTag("message-reactions-more").performScrollTo().performClick()
        compose.onNodeWithTag("emoji-picker").assertExists()
        compose.onNode(hasSetTextAction() and hasParent(hasTestTag("emoji-picker-search"))).performTextInput("fire")
        compose.onNodeWithTag("emoji-cell-🔥").performClick()
        compose.runOnIdle {
            assertEquals(ChatAction.React("🔥"), emitted.last())
            state = state.copy(selectedId = null)
        }

        // 5. Long-pressing reaction chip opens Reactor Attribution sheet showing You, Alice Chen, and AI Agent QA-Bot-R4.
        compose.onNodeWithTag("reaction-pill-note-pdf-1-🚀").performTouchInput { longClick() }
        compose.onNodeWithTag("reaction-details-sheet").assertExists()
        compose.onNodeWithText("You").assertExists()
        compose.onNodeWithText("Alice Chen").assertExists()
        compose.onNodeWithText("QA-Bot-R4").assertExists()
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun chineseNotepadProvenanceSaveActionAndDetailsSheetHideBlockAndRemove() {
        val dmRow = MessageItem(
            id = "m-dm-1",
            sender = "QA-Bot-R4",
            own = false,
            deleted = false,
            content = UiText.Data("Agent summary"),
            sentAt = stamp,
            senderAi = true
        )
        var chatState by mutableStateOf(
            ChatState(
                conversationId = "dm:agent",
                loaded = true,
                title = UiText.Data("QA-Bot-R4"),
                titleAi = true,
                rows = persistentListOf(dmRow),
                selectedId = "m-dm-1"
            )
        )
        var showNotepadDetails by mutableStateOf(false)
        compose.setContent {
            RamfluxTheme {
                if (!showNotepadDetails) {
                    ChatScreen(chatState, {}, clock = clock)
                } else {
                    DirectDetailsScreen(
                        state = DirectDetailsState(
                            loading = false,
                            conversationId = notepadId,
                            isNotepad = true
                        ),
                        onAction = {},
                        onGallery = {},
                        onReview = {},
                        onClose = {}
                    )
                }
            }
        }

        // 1:1 / Agent DM long-press sheet shows "存入记事本".
        compose.onNodeWithText("存入记事本").assertExists()

        // Inside Notepad in zh-CN: header, provenance "转存自 QA-Bot-R4", placeholder "写下笔记…", and omitted "存入记事本".
        compose.runOnIdle {
            chatState = ChatState(
                conversationId = notepadId,
                loaded = true,
                isNotepad = true,
                rows = persistentListOf(dmRow.copy(id = "note-1", own = true, sourceLabel = "QA-Bot-R4")),
                selectedId = null
            )
        }
        compose.onNodeWithText("记事本").assertExists()
        compose.onNodeWithText("个人端到端加密笔记与跨端传文件").assertExists()
        compose.onNodeWithText("转存自 QA-Bot-R4", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("写下笔记…").assertExists()
        compose.runOnIdle {
            chatState = chatState.copy(selectedId = "note-1")
        }
        compose.onNodeWithText("存入记事本").assertDoesNotExist()

        // Dismiss action sheet, open Notepad header "更多" menu -> shows "清空记事本", and confirm dialog shows "清空记事本？".
        compose.runOnIdle {
            chatState = chatState.copy(selectedId = null)
        }
        compose.onNodeWithContentDescription("更多").performClick()
        compose.onNodeWithText("清空记事本").assertExists()
        compose.runOnIdle {
            chatState = chatState.copy(confirmClearNotepad = true)
        }
        compose.onNodeWithText("清空记事本？").assertExists()

        // Notepad Details screen renders localized Notepad identity/avatar and hides Mute / Block / Remove contact!
        compose.runOnIdle { showNotepadDetails = true }
        compose.onNodeWithTag("direct-details-notepad-avatar", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("记事本").assertExists()
        compose.onNodeWithText("个人端到端加密笔记与跨端传文件").assertExists()
        compose.onNodeWithTag("direct-details-mute").assertDoesNotExist()
        compose.onNodeWithTag("direct-block").assertDoesNotExist()
        compose.onNodeWithTag("direct-remove").assertDoesNotExist()
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun inlineApprovalSuppressesDualPrxCardAndTypingBannersAndMlsWhoReactedDeduplicatesBareSelfAnchor() {
        val bareOwnAnchor = "ABg155OwnBareAnchor000000000000000000000000"
        val prefixedOwnAnchor = "principal-$bareOwnAnchor"
        val peerBotBareAnchor = "CDx999BotBareAnchor000000000000000000000000"

        val prxWrapperItem = TaskItem(
            id = "task:prx-shell-wrapper",
            sentAt = stamp,
            task = TaskRecord(
                id = "prx-shell-wrapper",
                conversation = "dm:agent",
                version = 1uL,
                title = "shell",
                state = "proposed",
                requester = "bot-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false
            )
        )
        val regularTaskItem = TaskItem(
            id = "task:regular-1",
            sentAt = stamp + 1L,
            task = TaskRecord(
                id = "regular-1",
                conversation = "dm:agent",
                version = 1uL,
                title = "普通协作任务",
                state = "proposed",
                requester = "peer-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false
            )
        )
        val mlsMsg = MessageItem(
            id = "l10",
            sender = "QA-Bot-R4",
            own = false,
            deleted = false,
            content = UiText.Data("MLS reactions check"),
            sentAt = stamp + 2L,
            senderAi = true,
            reactions = persistentListOf(
                ReactionCount("👨‍💻", 1, mine = true, actors = persistentListOf(bareOwnAnchor)),
                ReactionCount("🔥", 2, mine = true, actors = persistentListOf(bareOwnAnchor, peerBotBareAnchor))
            )
        )
        val inlineApproval = InlineAgentApprovalUi(
            approvalId = "appr-1",
            agentLabel = "QA-Bot-R4",
            tool = "shell",
            preview = "echo R21-OPPO-ALLOW-OK-07147",
            expiresAt = "1999999999"
        )
        var chatState by mutableStateOf(
            ChatState(
                conversationId = "dm:agent",
                loaded = true,
                title = UiText.Data("QA-Bot-R4"),
                titleAi = true,
                peerTyping = true,
                rows = persistentListOf(prxWrapperItem, regularTaskItem, mlsMsg),
                agentApprovals = persistentListOf(inlineApproval),
                // Deliberately pass only principal-prefixed own anchor in selfPrincipals while actors carries bare anchor!
                selfPrincipals = persistentSetOf(prefixedOwnAnchor),
                reactorDirectory = persistentMapOf(
                    bareOwnAnchor to ReactorProfile("QA-iOS-H1", ai = false),
                    prefixedOwnAnchor to ReactorProfile("QA-iOS-H1", ai = false),
                    peerBotBareAnchor to ReactorProfile("QA-Bot-R4", ai = true)
                )
            )
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(chatState, {}, clock = clock)
            }
        }

        // 1. While inlineAgentApprovals is non-empty:
        //    - Inline approval card ("需要审批") + regular non-prx TaskCard ("chat-task-regular-1") ARE shown;
        //    - Redundant prx-* wrapper TaskCard ("chat-task-prx-shell-wrapper"), "对方正在输入。", and "智能体正在回复…" ARE suppressed!
        compose.onNodeWithTag("chat-agent-approval-appr-1").assertExists()
        compose.onNodeWithTag("chat-task-regular-1").assertExists()
        compose.onNodeWithText("普通协作任务").assertExists()
        compose.onNodeWithTag("chat-task-prx-shell-wrapper").assertDoesNotExist()
        compose.onNodeWithText("对方正在输入。").assertDoesNotExist()
        compose.onNodeWithText("智能体正在回复…").assertDoesNotExist()

        // 2. Once inlineAgentApprovals becomes empty, live agentProgress ("智能体正在回复…") resumes and sensitivity holds!
        compose.runOnIdle {
            chatState = chatState.copy(agentApprovals = persistentListOf())
        }
        compose.onNodeWithTag("chat-task-prx-shell-wrapper").assertExists()
        compose.onNodeWithText("智能体正在回复…").assertExists()

        // 3. Long-press MLS reaction chip into "表情回应" -> bare self anchor deduplicates cleanly to "你" (ZERO "QA-iOS-H1" rows),
        //    while peer AI reactor "QA-Bot-R4" still renders normally!
        compose.onNodeWithTag("reaction-pill-l10-👨‍💻").performTouchInput { longClick() }
        compose.onNodeWithTag("reaction-details-sheet").assertExists()
        compose.onNodeWithText("QA-iOS-H1").assertDoesNotExist()
        compose.onNode(hasText("QA-Bot-R4") and hasAnyAncestor(hasTestTag("reaction-details-sheet"))).assertExists()
    }
}
