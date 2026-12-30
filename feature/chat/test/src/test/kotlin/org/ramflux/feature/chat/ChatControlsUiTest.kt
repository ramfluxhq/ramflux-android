// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.MessageDeleteScope
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatControlsUiTest {
    @get:Rule val compose = createComposeRule()

    private val stamp = 1_775_644_800L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp), ZoneOffset.UTC)

    private fun sampleCardState(ref: String = "surf-1"): CardState = CardState(
        ref = ref,
        lifecycle = CardLifecycle.UNAVAILABLE,
        fallback = "Agent report card",
        renderAllowed = true,
        tree = null,
        resumed = true,
        hostRequest = null,
        awaitingDecision = false,
        draftConflict = false
    )

    @Test
    fun canonicalQuickReactionsAndInteractiveReactionPillsToggleAcrossAllMessageAndCardKinds() {
        val canonicalQuickReactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏", "🎉")
        val emitted = mutableListOf<ChatAction>()
        val rows = persistentListOf<TimelineItem>(
            MessageItem(
                id = "m-text",
                sender = "Peer",
                own = false,
                deleted = false,
                content = UiText.Data("Text message"),
                sentAt = stamp,
                reactions = persistentListOf(
                    ReactionCount("👍", 2, mine = true, actors = persistentListOf("me", "peer")),
                    ReactionCount("🔥", 1, mine = false, actors = persistentListOf("peer"))
                )
            ),
            MessageItem(
                id = "m-voice",
                sender = "Peer",
                own = false,
                deleted = false,
                content = UiText.Data(""),
                sentAt = stamp + 10L,
                attachments = persistentListOf(
                    AttachmentItem(
                        messageId = "m-voice",
                        index = 0,
                        kind = AttachmentKind.FILE,
                        fileName = "voice.m4a",
                        size = 4096L,
                        aspect = 1f,
                        status = AttachmentStatus.AVAILABLE,
                        mime = "audio/mp4",
                        durationMs = 4000L,
                        voiceNote = true
                    )
                ),
                reactions = persistentListOf(ReactionCount("🎉", 1, mine = false))
            ),
            CardItem(
                id = "card:surf-1",
                sentAt = stamp + 20L,
                ref = "surf-1",
                state = sampleCardState("surf-1"),
                messageId = "wire-card-1",
                own = false,
                reactions = persistentListOf(ReactionCount("👀", 1, mine = false))
            )
        )
        var uiState by mutableStateOf(ChatState(conversationId = "c1", loaded = true, rows = rows))
        compose.setContent {
            RamfluxTheme {
                ChatScreen(uiState, emitted::add, clock = clock)
            }
        }

        // Mine reaction pill exposes Selected = true; peer-only pill exposes Selected = false.
        compose.onNodeWithTag("reaction-pill-m-text-👍").assertIsSelected()
        compose.onNodeWithTag("reaction-pill-m-text-🔥").assertIsNotSelected()

        // Tapping reaction pills under text, voice note, and 1:1 card rows emits targeted ChatAction.React(token, rowId).
        compose.onNodeWithTag("reaction-pill-m-text-👍").performClick()
        compose.onNodeWithTag("reaction-pill-m-voice-🎉").performClick()
        compose.onNodeWithTag("reaction-pill-card:surf-1-👀").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ChatAction.React("👍", "m-text"),
                    ChatAction.React("🎉", "m-voice"),
                    ChatAction.React("👀", "card:surf-1")
                ),
                emitted.filterIsInstance<ChatAction.React>()
            )
        }

        // Long-press on 1:1 CardItem with confirmed wire messageId opens reaction bar with all 6 canonical emojis + delete actions.
        emitted.clear()
        compose.onNodeWithTag("card:surf-1", useUnmergedTree = true).performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(ChatAction.Select("card:surf-1"), emitted.last())
            uiState = uiState.copy(selectedId = "card:surf-1")
        }
        for (glyph in canonicalQuickReactions) {
            compose.onNodeWithContentDescription("React with $glyph").assertExists()
        }
        for (nonDefault in listOf("👀", "🔥")) {
            compose.onNodeWithContentDescription("React with $nonDefault").assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("More reactions").assertExists()
        compose.onNodeWithText("Delete for everyone").assertExists()
        compose.onNodeWithText("Delete for me").assertExists()

        // Negative control: in a read-only MLS group, reaction pills are non-clickable and emit zero React mutations.
        emitted.clear()
        compose.runOnIdle {
            uiState = uiState.copy(
                groupId = "g1",
                selectedId = null,
                mls = MlsChatUi(readOnly = GroupReadOnly.LEFT)
            )
        }
        val readOnlyNode = compose.onNodeWithTag("reaction-pill-m-text-🔥").fetchSemanticsNode()
        assertNull(readOnlyNode.config.getOrNull(SemanticsActions.OnClick))
        assertTrue(emitted.filterIsInstance<ChatAction.React>().isEmpty())
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun chineseDeleteCopyDistinguishesBidirectionalDirectChatFromMlsGroupDelete() {
        var screenState by mutableStateOf(
            ChatState(
                conversationId = "dm-1",
                loaded = true,
                rows = persistentListOf(MessageItem("p1", "Peer", false, false, UiText.Data("Hi"), stamp)),
                selectedId = "p1"
            )
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(screenState, {}, clock = clock)
            }
        }
        // 1:1 DM menu shows "双向删除", then confirmation dialog shows "双向删除此消息？" + "双向删除" button.
        compose.onNodeWithText("双向删除").assertExists()
        compose.runOnIdle {
            screenState = screenState.copy(
                selectedId = null,
                confirmDelete = DeleteConfirm("p1", MessageDeleteScope.EVERYONE)
            )
        }
        compose.onNodeWithText("双向删除此消息？").assertExists()
        compose.onNodeWithText("双向删除").assertExists()

        // MLS Group menu shows "全员删除", then confirmation sheet shows "为所有成员删除此消息？".
        compose.runOnIdle {
            screenState = ChatState(
                conversationId = "g1",
                groupId = "g1",
                loaded = true,
                rows = persistentListOf(MessageItem("l5", "Peer", false, false, UiText.Data("Hi"), stamp, deletable = true)),
                selectedId = "l5",
                mls = MlsChatUi(confirmDelete = false)
            )
        }
        compose.onNodeWithText("全员删除").assertExists()
        compose.runOnIdle {
            screenState = screenState.copy(
                selectedId = null,
                mls = MlsChatUi(confirmDelete = true)
            )
        }
        compose.onNodeWithText("要为所有人删除这条消息吗？").assertExists()
    }
}
