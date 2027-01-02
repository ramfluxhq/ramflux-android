// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.abs
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskStep
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.generated.RFDesign
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class ChatPolishUiTest {
    @get:Rule val compose = createComposeRule()

    private val stamp = 1_775_644_800L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp), ZoneOffset.UTC)

    @Test fun chatHeaderAvatarMappingUsesAgentSquircleForAiPeersAndCircleForPeopleAndGroups() {
        assertEquals(KitAvatarKind.Agent, chatHeaderAvatarKind(isGroup = false, isAi = true, hasInitial = true))
        assertEquals(KitAvatarKind.Agent, chatHeaderAvatarKind(isGroup = false, isAi = true, hasInitial = false))
        assertEquals(KitAvatarKind.Person, chatHeaderAvatarKind(isGroup = false, isAi = false, hasInitial = true))
        assertEquals(KitAvatarKind.Channel, chatHeaderAvatarKind(isGroup = false, isAi = false, hasInitial = false))
        assertEquals(KitAvatarKind.Channel, chatHeaderAvatarKind(isGroup = true, isAi = false, hasInitial = true))
        // Negative control: group threads remain circular channels even if titleAi were accidentally true.
        assertEquals(KitAvatarKind.Channel, chatHeaderAvatarKind(isGroup = true, isAi = true, hasInitial = true))

        var isAi by mutableStateOf(true)
        compose.setContent {
            RamfluxTheme(dark = false) {
                ChatScreen(
                    state = ChatState(
                        conversationId = "bot-dm",
                        title = UiText.Data("QA-Bot-R4"),
                        titleAi = isAi,
                        loaded = true
                    ),
                    onAction = {},
                    clock = clock
                )
            }
        }
        compose.onNodeWithTag("chat-header-avatar", useUnmergedTree = true).assertExists()
        // AI agent squircle renders the orbit glyph, never the person initial letter "Q".
        compose.onNodeWithText("Q", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("AI", useUnmergedTree = true).assertExists()

        // Negative control: switching to a human DM renders the circular person initial "Q" and hides the AI marker.
        compose.runOnIdle { isAi = false }
        compose.onNodeWithText("Q", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("AI", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun reactionChipsAlwaysDisplayCountOneOnBothOutgoingAndIncomingBubbles() {
        assertTrue(shouldShowReactionCount(1))
        assertTrue(shouldShowReactionCount(2))
        assertFalse(shouldShowReactionCount(0))

        val rows = persistentListOf<TimelineItem>(
            MessageItem(
                id = "m-own",
                sender = "Me",
                own = true,
                deleted = false,
                content = UiText.Data("Outgoing message"),
                sentAt = stamp,
                reactions = persistentListOf(
                    ReactionCount("❤️", 1, mine = true, actors = persistentListOf("me")),
                    ReactionCount("👍", 1, mine = false, actors = persistentListOf("peer"))
                )
            ),
            MessageItem(
                id = "m-in",
                sender = "Peer",
                own = false,
                deleted = false,
                content = UiText.Data("Incoming message"),
                sentAt = stamp + 10L,
                reactions = persistentListOf(
                    ReactionCount("🎉", 1, mine = false, actors = persistentListOf("peer"))
                )
            )
        )
        compose.setContent {
            RamfluxTheme(dark = false) {
                ChatScreen(
                    state = ChatState(conversationId = "g1", groupId = "g1", loaded = true, rows = rows),
                    onAction = {},
                    clock = clock
                )
            }
        }
        compose.onNodeWithTag("reaction-pill-m-own-❤️").assertTextEquals("❤️ 1")
        compose.onNodeWithTag("reaction-pill-m-own-👍").assertTextEquals("👍 1")
        compose.onNodeWithTag("reaction-pill-m-in-🎉").assertTextEquals("🎉 1")
    }

    @Test fun voiceNoteAlignsMetadataControlsOnOneRowAndUsesVisibleDarkDivider() {
        val darkDivider = voiceTranscriptDividerColor(isDarkBubble = true, lineColor = RFDesign.light.line)
        val lightDivider = voiceTranscriptDividerColor(isDarkBubble = false, lineColor = RFDesign.light.line)
        assertEquals(Color.White.copy(alpha = 0.20f), darkDivider)
        assertEquals(RFDesign.light.line, lightDivider)
        assertNotEquals(darkDivider, lightDivider)

        val voiceRow = MessageItem(
            id = "m-voice-1",
            sender = "Me",
            own = true,
            deleted = false,
            content = UiText.Data(""),
            sentAt = stamp,
            receipt = Receipt.READ,
            voiceTranscript = VoiceTranscriptUiState.Ready("Offline voice transcription verified."),
            attachments = persistentListOf(
                AttachmentItem(
                    messageId = "m-voice-1",
                    index = 0,
                    kind = AttachmentKind.FILE,
                    fileName = "voice.m4a",
                    size = 4096L,
                    aspect = 1f,
                    status = AttachmentStatus.READY,
                    mime = "audio/mp4",
                    durationMs = 4000L,
                    waveform = List(64) { (it * 7) % 100 }.toImmutableList(),
                    voiceNote = true
                )
            )
        )
        compose.setContent {
            RamfluxTheme(dark = false) {
                Box(Modifier.size(393.dp, 852.dp)) {
                    ChatScreen(
                        state = ChatState(conversationId = "g1", groupId = "g1", loaded = true, rows = persistentListOf(voiceRow)),
                        onAction = {},
                        clock = clock
                    )
                }
            }
        }
        compose.waitForIdle()

        val waveform = compose.onNodeWithTag("voice-waveform-m-voice-1/0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val duration = compose.onNodeWithTag("voice-duration-m-voice-1/0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val speed = compose.onNodeWithTag("voice-speed-m-voice-1/0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val transcribe = compose.onNodeWithTag("voice-transcribe-btn-m-voice-1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val stampBounds = compose.onNodeWithTag("voice-stamp-m-voice-1/0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val divider = compose.onNodeWithTag("voice-transcript-divider-m-voice-1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        // All metadata controls share one horizontal row beneath the full-width waveform.
        assertTrue("duration sits below waveform", duration.top >= waveform.bottom - 1f)
        assertTrue("speed pill sits below waveform", speed.top >= waveform.bottom - 1f)
        assertTrue("transcribe button sits below waveform", transcribe.top >= waveform.bottom - 1f)
        assertTrue("speed and duration align vertically", abs(speed.center.y - duration.center.y) <= 6f)
        assertTrue("transcribe and speed align vertically", abs(transcribe.center.y - speed.center.y) <= 6f)
        assertTrue("timestamp and speed align vertically", abs(stampBounds.center.y - speed.center.y) <= 6f)
        // Divider sits cleanly between the metadata row and the transcript body.
        assertTrue("divider sits below metadata row", divider.top >= speed.bottom - 1f)
        compose.onNodeWithText("Offline voice transcription verified.", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun completedSingleStepTaskCardStaysCompactAndUsesInlineSingleLineResult() {
        assertTrue(isCompactSingleLineResult("done", expanded = false))
        assertFalse(isCompactSingleLineResult("done", expanded = true))
        assertFalse(isCompactSingleLineResult("line 1\nline 2", expanded = false))
        assertFalse(isCompactSingleLineResult("a".repeat(64), expanded = false))

        val completedTask = TaskItem(
            id = "task:t-shell",
            sentAt = stamp,
            task = TaskRecord(
                id = "t-shell",
                conversation = "c1",
                version = 2uL,
                title = "shell",
                state = "done",
                requester = "human",
                assignee = "agent-1",
                steps = listOf(TaskStep("s1", "printf ok", "done", null)),
                result = "done",
                pendingResolution = false,
                stalled = false
            )
        )
        compose.setContent {
            RamfluxTheme(dark = false) {
                Box(Modifier.size(393.dp, 852.dp)) {
                    ChatScreen(
                        state = ChatState(conversationId = "c1", loaded = true, rows = persistentListOf(completedTask)),
                        onAction = {},
                        clock = clock
                    )
                }
            }
        }
        compose.waitForIdle()
        val cardBounds = compose.onNodeWithTag("chat-task-t-shell", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val toggleBounds = compose.onNodeWithTag("chat-task-toggle-steps", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val resultBounds = compose.onNodeWithTag("chat-task-result", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        // Compact proportional card geometry: zero bloated ~150 dp white voids on a 1-step shell result.
        assertTrue("completed 1-step task card height (${cardBounds.height}) must stay compact (< 120 dp)", cardBounds.height < 120f)
        val gap = resultBounds.top - toggleBounds.bottom
        assertTrue("gap between steps disclosure and result ($gap) must stay tight", gap <= 10f)
    }
}
