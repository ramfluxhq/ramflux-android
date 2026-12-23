// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class ChatComposerLayoutTest {
    @get:Rule val compose = createComposeRule()

    private val stamp = 1_700_000_000L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp + 600), ZoneOffset.UTC)

    private fun sampleRows(count: Int = 12) = (1..count).map { index ->
        MessageItem(
            id = "m-$index",
            sender = if (index % 2 == 0) "You" else "Ana",
            own = index % 2 == 0,
            deleted = false,
            content = UiText.Data("Message row $index for layout verification"),
            sentAt = stamp + index * 60L
        )
    }.toPersistentList()

    @Test fun composerNeverCoversNewestMessageIdleWithImeReplyMultilineOrTray() {
        var bottomInset by mutableStateOf(WindowInsets(bottom = 34.dp))
        var state by mutableStateOf(
            ChatState(loaded = true, canSend = true, rows = sampleRows())
        )
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp).testTag("frame")) {
                    ChatScreen(state, { action ->
                        if (action is ChatAction.Draft) state = state.copy(draft = action.text)
                    }, clock = clock, bottomInset = bottomInset)
                }
            }
        }
        fun assertNewestClearAboveComposer(phase: String) {
            compose.waitForIdle()
            val newest = compose.onNodeWithTag("m-12", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val composer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(
                "$phase: newest bottom (${newest.bottom}) must stay above composer top (${composer.top})",
                newest.bottom < composer.top
            )
        }

        // 1. Idle with navigation bar inset.
        assertNewestClearAboveComposer("idle")

        // 2. IME opens (safeDrawing bottom grows from 34 dp to 300 dp).
        bottomInset = WindowInsets(bottom = 300.dp)
        assertNewestClearAboveComposer("ime-open")

        // 3. Reply banner opens while IME is open.
        state = state.copy(composer = ComposerMode.REPLY, actionTarget = "m-11")
        assertNewestClearAboveComposer("ime+reply")

        // 4. Multiline draft (8 lines) grows composer to cap while IME + reply are active.
        state = state.copy(draft = (1..8).joinToString("\n") { "Multiline composer line $it" })
        assertNewestClearAboveComposer("ime+reply+multiline")

        // 5. Expression tray opens (IME hides back to nav bar).
        bottomInset = WindowInsets(bottom = 34.dp)
        compose.onNodeWithTag("composer-expression", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("expression-tray", useUnmergedTree = true).assertIsDisplayed()
        assertNewestClearAboveComposer("expression-tray")
    }

    @Test fun mlsGroupChatInlineMentionOverlayFloatsAboveComposerWithoutRedundantPill() {
        var bottomInset by mutableStateOf(WindowInsets(bottom = 34.dp))
        val state = ChatState(
            conversationId = "g1",
            groupId = "g1",
            title = UiText.Data("Team"),
            loaded = true,
            canSend = true,
            draft = "@",
            draftCursor = 1,
            rows = sampleRows(),
            mls = MlsChatUi(
                mention = MentionSheet(
                    rows = persistentListOf(
                        MentionRow("a-alice", "Alice", ai = false),
                        MentionRow("a-prx", "PRX Bot", ai = true)
                    )
                )
            )
        )
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp)) {
                    ChatScreen(state, {}, clock = clock, bottomInset = bottomInset)
                }
            }
        }
        bottomInset = WindowInsets(bottom = 300.dp)
        compose.waitForIdle()
        compose.onNodeWithTag("mls-mention", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("mls-mention-picker", useUnmergedTree = true).assertDoesNotExist()
        val overlay = compose.onNodeWithTag("mls-mention-overlay", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("inline mention overlay (${overlay.bottom}) sits above composer (${composer.top})", overlay.bottom <= composer.top + 1f)
        assertTrue("inline mention overlay height (${overlay.height}) is bounded", overlay.height <= 230f)
    }

    @Test fun nonImeBottomInsetsExcludesKeyboardAndKeepsStableNavBarInset() {
        val density = Density(1f)
        val nav = WindowInsets(bottom = 34.dp)
        // IME fully open: safeDrawing = max(34, 300) = 300.
        assertEquals(34, NonImeBottomInsets(WindowInsets(bottom = 300.dp), WindowInsets(bottom = 300.dp), nav).getBottom(density))
        // Mid-dismissal animation: safeDrawing = 180, ime = 180 -> still constant 34.
        assertEquals(34, NonImeBottomInsets(WindowInsets(bottom = 180.dp), WindowInsets(bottom = 180.dp), nav).getBottom(density))
        // Tail of dismissal animation: safeDrawing = 34, ime = 12 -> still constant 34.
        assertEquals(34, NonImeBottomInsets(WindowInsets(bottom = 34.dp), WindowInsets(bottom = 12.dp), nav).getBottom(density))
        // IME closed: returns source inset (also preserves test insets when nav == 0).
        assertEquals(34, NonImeBottomInsets(WindowInsets(bottom = 34.dp), WindowInsets(0), WindowInsets(0)).getBottom(density))
        // Zero source inset stays zero even if nav is non-zero.
        assertEquals(0, NonImeBottomInsets(WindowInsets(0), WindowInsets(bottom = 300.dp), nav).getBottom(density))
        // Horizontal/top sides are always zero.
        val inset = NonImeBottomInsets(WindowInsets(10.dp, 20.dp, 30.dp, 34.dp), WindowInsets(0), nav)
        assertEquals(0, inset.getLeft(density, LayoutDirection.Ltr))
        assertEquals(0, inset.getTop(density))
        assertEquals(0, inset.getRight(density, LayoutDirection.Ltr))
    }

    @Test fun expressionTrayStaysMountedAndKeepsBottomInsetWhileSending() {
        var state by mutableStateOf(ChatState(loaded = true, canSend = true, sending = false, rows = sampleRows(3)))
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp).testTag("frame")) {
                    ChatScreen(state, {}, clock = clock, bottomInset = WindowInsets(bottom = 34.dp))
                }
            }
        }
        compose.onNodeWithTag("composer-expression", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("expression-tray", useUnmergedTree = true).assertIsDisplayed()
        val beforeComposer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        // Simulate an in-flight send (e.g. tapping Send after inserting an emoji): tray must not flicker away
        // and composer must not drop under the navigation bar with WindowInsets(0).
        state = state.copy(sending = true)
        compose.waitForIdle()
        compose.onNodeWithTag("expression-tray", useUnmergedTree = true).assertIsDisplayed()
        val duringComposer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(beforeComposer.top, duringComposer.top, 0.5f)
        assertEquals(beforeComposer.bottom, duringComposer.bottom, 0.5f)
    }

    @Test fun expressionTrayCapsHeightOnShortLandscapeFrames() {
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(640.dp, 360.dp)) {
                    ChatScreen(
                        ChatState(loaded = true, canSend = true, rows = sampleRows(4)),
                        {},
                        clock = clock,
                        bottomInset = WindowInsets(bottom = 24.dp)
                    )
                }
            }
        }
        compose.onNodeWithTag("composer-expression", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        val tray = compose.onNodeWithTag("expression-tray", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val timeline = compose.onNodeWithTag("chat-timeline", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("tray height (${tray.height}) must be capped below 292 dp on 360 dp frame", tray.height < 260f)
        assertTrue("timeline must keep visible height (${timeline.height}) above composer", timeline.height > 40f)
        assertTrue("composer (${composer.bottom}) sits cleanly above tray (${tray.top})", composer.bottom <= tray.top + 0.5f)
    }

    @Test fun multilineDraftCapsHeightAndKeepsControlsBottomAligned() {
        var state by mutableStateOf(ChatState(loaded = true, canSend = true, draft = "One line", rows = sampleRows(4)))
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp)) {
                    ChatScreen(state, {}, clock = clock)
                }
            }
        }
        val singleHeight = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        state = state.copy(draft = (1..4).joinToString("\n") { "Line $it" })
        compose.waitForIdle()
        val fourLineHeight = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        state = state.copy(draft = (1..10).joinToString("\n") { "Line $it" })
        compose.waitForIdle()
        val tenLineHeight = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height

        assertTrue("4-line composer ($fourLineHeight) grows taller than 1-line ($singleHeight)", fourLineHeight > singleHeight)
        assertEquals("10-line composer must cap at 4-line height", fourLineHeight, tenLineHeight, 1f)

        val composer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val sendIcon = compose.onNodeWithTag("composer-send-icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // Send icon (32 dp) and Attach control stay anchored near the bottom of the expanded composer, not mid-height.
        assertTrue(
            "send icon bottom (${sendIcon.bottom}) stays near composer bottom (${composer.bottom})",
            composer.bottom - sendIcon.bottom < 20f
        )
        assertTrue(
            "attach bottom (${attach.bottom}) stays near composer bottom (${composer.bottom})",
            composer.bottom - attach.bottom < 20f
        )
    }

    @Test fun externalDraftAppendMovesCursorToEndSoSubsequentTypingAppendsAfterEmoji() {
        var state by mutableStateOf(ChatState(loaded = true, canSend = true, draft = "Hi"))
        compose.setContent {
            RamfluxTheme {
                ChatScreen(state, { action ->
                    if (action is ChatAction.Draft) state = state.copy(draft = action.text)
                }, clock = clock)
            }
        }
        // Simulate external insertion from the emoji picker or MLS mention picker.
        state = state.copy(draft = "Hi\uD83D\uDE00")
        compose.waitForIdle()
        compose.onNodeWithText("Hi\uD83D\uDE00").performTextInput("!")
        compose.runOnIdle { assertEquals("Hi\uD83D\uDE00!", state.draft) }
    }

    @Test fun smallScreenAndScaledFontKeepComposerSingleLineAndUnclipped() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                RamfluxTheme {
                    Box(Modifier.size(360.dp, 640.dp).testTag("frame")) {
                        ChatScreen(ChatState(loaded = true, canSend = true, rows = sampleRows(4)), {}, clock = clock)
                    }
                }
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithTag("frame").fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val expr = compose.onNodeWithTag("composer-expression", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithTag("composer-send-icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        assertTrue("attach stays inside left edge", attach.left >= frame.left - 4f)
        assertTrue("send stays inside right edge (${send.right} <= ${frame.right})", send.right <= frame.right)
        assertTrue("expression sits to the left of send (${expr.left} < ${send.left})", expr.left < send.left)
        assertTrue("empty composer stays compact single-line at 1.3x font scale (${composer.height})", composer.height < 80f)
    }

    @Test fun sendPreviewAndMlsBottomSheetsRespectBottomInset() {
        val imeHeight = 300.dp
        val preview = SendPreview(
            items = persistentListOf(PreviewItem(0, AttachmentKind.IMAGE, "photo.jpg", "photo.jpg", 42_000L)),
            caption = "",
            preparing = false
        )
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp).testTag("frame")) {
                    ChatScreen(
                        ChatState(loaded = true, canSend = true, preview = preview),
                        {},
                        clock = clock,
                        bottomInset = WindowInsets(bottom = imeHeight)
                    )
                }
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithTag("frame").fetchSemanticsNode().boundsInRoot
        val caption = compose.onNodeWithTag("preview-caption", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithTag("preview-send", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val keyboardTop = frame.bottom - 300f
        assertTrue("preview send button (${send.bottom}) must stay above IME top ($keyboardTop)", send.bottom <= keyboardTop + 1f)
        assertTrue("preview caption (${caption.bottom}) must stay above preview send (${send.top})", caption.bottom <= send.top)
    }

    @Test fun mlsSkipAndVoidSheetsRespectBottomNavInset() {
        var state by mutableStateOf(
            ChatState(loaded = true, groupId = "g1", mls = MlsChatUi(confirmSkip = true))
        )
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp).testTag("frame")) {
                    ChatScreen(state, {}, clock = clock, bottomInset = WindowInsets(bottom = 34.dp))
                }
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithTag("frame").fetchSemanticsNode().boundsInRoot
        val navTop = frame.bottom - 34f
        val skipCancel = compose.onNodeWithTag("mls-skip-cancel", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("skip cancel (${skipCancel.bottom}) stays above nav bar ($navTop)", skipCancel.bottom <= navTop + 1f)

        state = state.copy(mls = MlsChatUi(confirmVoid = true))
        compose.waitForIdle()
        val voidCancel = compose.onNodeWithTag("mls-void-cancel", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("void cancel (${voidCancel.bottom}) stays above nav bar ($navTop)", voidCancel.bottom <= navTop + 1f)
    }
}
