// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.toPersistentList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.conversations.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun renderFailureWithoutEmptySuccessAndEmitRefreshOnly() {
        var action: ConversationsAction? = null
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(problem = UiText.Data("Read failed")),
                    { action = it }
                )
            }
        }
        compose.onNodeWithText("Read failed").assertExists()
        compose.onNodeWithText("No conversations yet").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(ConversationsAction.Refresh, action) }
    }

    @Test fun successfulEmptyHasExplicitEmptyState() {
        var action: ConversationsAction? = null
        compose.setContent { RamfluxTheme { ConversationsScreen(ConversationsState(loaded = true), { action = it }) } }
        compose.onNodeWithText("No conversations yet").assertExists()
        compose.onNodeWithTag("conversation-search").assertDoesNotExist()
        compose.onNodeWithText("Add contact").performClick()
        compose.runOnIdle { assertEquals(ConversationsAction.Compose, action) }
    }

    @Test fun firstLoadShowsSkeletonAndFirstFailureIsCentredWithRetry() {
        var state by mutableStateOf(ConversationsState(loading = true, accountId = "a"))
        var action: ConversationsAction? = null
        compose.setContent { RamfluxTheme { ConversationsScreen(state, { action = it }, rooted = true) } }
        compose.onNodeWithTag("conversations-loading").assertExists()
        compose.runOnIdle { state = ConversationsState(accountId = "a", problem = UiText.Data("Offline")) }
        compose.onNodeWithTag("conversations-loading").assertDoesNotExist()
        compose.onNodeWithText("Cannot connect right now").assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(ConversationsAction.Refresh, action) }
    }

    @Test fun requestsRowShowsPendingCountAndOpensRequests() {
        var action: ConversationsAction? = null
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(accountId = "a", loaded = true, requests = 3),
                    { action = it },
                    rooted = true
                )
            }
        }
        compose.onNodeWithText("No conversations yet").assertDoesNotExist()
        compose.onNodeWithText("3").assertExists()
        compose.onNodeWithTag("conversations-requests").performClick()
        compose.runOnIdle { assertEquals(ConversationsAction.OpenRequests, action) }
        compose.onNodeWithContentDescription("New message").performClick()
        compose.runOnIdle { assertEquals(ConversationsAction.Compose, action) }
    }

    @Test fun exactUnreadTimestampAndManualMarkerStayInsideRowsUnderFixedAccountHeader() {
        val rows = (0..30).map { index ->
            ConversationItem(
                "c$index",
                "Team $index",
                uiText(R.string.ui_conversation),
                if (index == 0) ULong.MAX_VALUE.toString() else "0",
                true,
                UiText.Data("10:30")
            )
        }.toPersistentList()
        compose.setContent {
            RamfluxTheme { ConversationsScreen(ConversationsState(accountLabel = "Work account", loaded = true, rows = rows), {}) }
        }
        compose.onNodeWithText("Work account").assertExists()
        compose.onNodeWithContentDescription(
            java.text.NumberFormat.getIntegerInstance(
                androidx.test.core.app.ApplicationProvider
                    .getApplicationContext<android.content.Context>().resources.configuration.locales[0]
            )
                .format(java.math.BigInteger(ULong.MAX_VALUE.toString())) + " unread messages"
        ).assertExists()
        assertTrue(compose.onAllNodesWithText("10:30", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        val header = compose.onNodeWithTag("conversations-header").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("conversations-list").performScrollToIndex(20)
        assertEquals(header, compose.onNodeWithTag("conversations-header").getUnclippedBoundsInRoot())
        compose.onAllNodesWithContentDescription("Marked unread").onFirst().assertExists()
    }

    @Test fun rootedManuallyUnreadRowShowsDotInsteadOfZeroBadge() {
        val rows = listOf(
            ConversationItem("c-manual", "Manual Unread", UiText.Data("Latest note"), "0", true, UiText.Data("10:30")),
            ConversationItem("c-count", "Count Unread", UiText.Data("Two messages"), "2", true, UiText.Data("10:31"))
        ).toPersistentList()
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(accountId = "a", accountLabel = "Work", loaded = true, rows = rows),
                    {},
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("conversation-c-manual-unread-dot", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()
    }

    @Test fun rootedHeaderHasSingleComposeButtonWithoutPopupMenu() {
        val actions = mutableListOf<ConversationsAction>()
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(accountId = "a", accountLabel = "Work", loaded = true),
                    actions::add,
                    rooted = true
                )
            }
        }
        val headerButtons = compose.onAllNodes(
            hasAnyAncestor(hasTestTag("conversations-header")).and(hasClickAction())
        ).fetchSemanticsNodes()
        assertEquals(1, headerButtons.size)
        compose.onNodeWithTag("conversations-menu").assertDoesNotExist()
        compose.onNodeWithTag("conversations-compose").assertExists().performClick()
        compose.onNodeWithTag("conversations-menu-strangers").assertDoesNotExist()
        compose.onNodeWithTag("conversations-menu-contacts").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(ConversationsAction.Compose), actions) }
    }

    @Test fun rootedHeaderHidesActionWhenNoAccountIsActive() {
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(accountId = null, loaded = true),
                    {},
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("conversations-compose").assertDoesNotExist()
        compose.onNodeWithTag("conversations-menu").assertDoesNotExist()
    }

    @Test fun requestsRowHidesWhenSearchQueryIsNonBlank() {
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(
                    ConversationsState(
                        accountId = "a",
                        loaded = true,
                        requests = 2,
                        rows = listOf(ConversationItem("c1", "Alice", UiText.Data("Hi"), "0", false)).toPersistentList()
                    ),
                    {},
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("conversations-requests").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("Ali")
        compose.onNodeWithTag("conversations-requests").assertDoesNotExist()
        compose.onNodeWithTag("conversation-c1").assertExists()
    }

    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    @Test
    fun rootedRowAt360dpFitsGroupTitleWithChineseTimestampAndUnreadBadgeWhileLongTitleEllipsizesSafely() {
        fun textLayout(tag: String): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            val action = compose.onNodeWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)
            checkNotNull(action).action?.invoke(results)
            return results.single()
        }

        val rows = listOf(
            ConversationItem(
                id = "g-r4",
                title = "QA-Group-R4",
                summary = UiText.Data("QA-iOS-H1: iOS 982a R-1 unread badge check"),
                unread = "1",
                hasUnread = true,
                timestamp = UiText.Data("\u4e0a\u53483:40"),
                group = true,
                groupId = "grp-r4"
            ),
            ConversationItem(
                id = "g-r14",
                title = "QA-Group-R4-14",
                summary = UiText.Data("Muted fourteen-char group title"),
                unread = "12",
                hasUnread = true,
                timestamp = UiText.Data("\u4e0a\u53483:40"),
                muted = true,
                group = true,
                groupId = "grp-r14"
            ),
            ConversationItem(
                id = "g-long",
                title = "QA-Group-VeryLongConversationTitleThatMustEllipsize",
                summary = UiText.Data("Long title row preview"),
                unread = "9",
                hasUnread = true,
                timestamp = UiText.Data("\u4e0a\u53483:40"),
                group = true,
                groupId = "grp-long"
            )
        ).toPersistentList()

        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme {
                    Box(Modifier.width(360.dp).testTag("chats-360dp-frame")) {
                        ConversationsScreen(
                            ConversationsState(accountId = "a", accountLabel = "QA-iOS-H1", loaded = true, rows = rows),
                            {},
                            rooted = true
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithTag("chats-360dp-frame").fetchSemanticsNode().boundsInRoot

        // Positive control 1: "QA-Group-R4" renders untruncated on 360dp beside "上午3:40" + unread badge "1".
        val r4Layout = textLayout("conversation-g-r4-title")
        val r4TimeLayout = textLayout("conversation-g-r4-time")
        val r4Title = compose.onNodeWithTag("conversation-g-r4-title", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val r4Time = compose.onNodeWithTag("conversation-g-r4-time", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val r4Badge = compose.onNodeWithTag("conversation-g-r4-badge", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertFalse("QA-Group-R4 must not truncate on 360dp with unread badge", r4Layout.hasVisualOverflow)
        assertFalse("QA-Group-R4 must not ellipsize on 360dp", r4Layout.isLineEllipsized(0))
        assertEquals("QA-Group-R4".length, r4Layout.getLineEnd(0, visibleEnd = true))
        assertTrue(
            "title slot (${r4Layout.layoutInput.constraints.maxWidth}px) must use full available row width (>= 600px at xxhdpi)",
            r4Layout.layoutInput.constraints.maxWidth >= 600
        )
        assertFalse("timestamp must not ellipsize on 360dp", r4TimeLayout.isLineEllipsized(0))
        assertEquals("\u4e0a\u53483:40".length, r4TimeLayout.getLineEnd(0, visibleEnd = true))
        assertTrue("timestamp text must fit inside measured width", r4TimeLayout.getLineRight(0) <= r4TimeLayout.size.width + 1f)
        assertTrue("title ($r4Title) must not overlap timestamp ($r4Time)", r4Title.right <= r4Time.left)
        assertTrue("timestamp ($r4Time) must stay inside 360dp frame ($frame)", r4Time.right <= frame.right)
        assertTrue("badge ($r4Badge) must stay inside 360dp frame ($frame)", r4Badge.right <= frame.right)
        // Timestamp aligns cleanly to the trailing edge (matching badge trailing edge within 2 px).
        assertTrue(
            "timestamp right (${r4Time.right}) should align with badge right (${r4Badge.right})",
            kotlin.math.abs(r4Time.right - r4Badge.right) <= 2f
        )

        // Positive control 2: 14-char muted group title also fits cleanly on 360dp with unread badge "12".
        val r14Layout = textLayout("conversation-g-r14-title")
        assertFalse("14-char muted group title must not ellipsize on 360dp", r14Layout.isLineEllipsized(0))
        assertEquals("QA-Group-R4-14".length, r14Layout.getLineEnd(0, visibleEnd = true))
        assertTrue("14-char title lineRight must fit inside measured width", r14Layout.getLineRight(0) <= r14Layout.size.width + 1f)
        val r14Time = compose.onNodeWithTag("conversation-g-r14-time", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val r14Badge = compose.onNodeWithTag("conversation-g-r14-badge", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("r14 timestamp ($r14Time) must stay inside frame ($frame)", r14Time.right <= frame.right)
        assertTrue("r14 badge ($r14Badge) must stay inside frame ($frame)", r14Badge.right <= frame.right)
        assertTrue(
            "r14 timestamp right (${r14Time.right}) should align with badge right (${r14Badge.right})",
            kotlin.math.abs(r14Time.right - r14Badge.right) <= 2f
        )

        // Negative control: 51-char title ellipsizes cleanly without clipping or pushing timestamp/badge off-screen.
        val longLayout = textLayout("conversation-g-long-title")
        val longTimeLayout = textLayout("conversation-g-long-time")
        assertTrue("51-char title must ellipsize on 360dp", longLayout.hasVisualOverflow)
        assertTrue("51-char title line 0 must be ellipsized", longLayout.isLineEllipsized(0))
        assertFalse("timestamp on long-title row must not ellipsize", longTimeLayout.isLineEllipsized(0))
        assertEquals("\u4e0a\u53483:40".length, longTimeLayout.getLineEnd(0, visibleEnd = true))
        val longTitle = compose.onNodeWithTag("conversation-g-long-title", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val longTime = compose.onNodeWithTag("conversation-g-long-time", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val longBadge = compose.onNodeWithTag("conversation-g-long-badge", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("long title ($longTitle) must not overlap timestamp ($longTime)", longTitle.right <= longTime.left)
        assertTrue("long-row timestamp ($longTime) must stay inside frame ($frame)", longTime.right <= frame.right)
        assertTrue("long-row badge ($longBadge) must stay inside frame ($frame)", longBadge.right <= frame.right)
    }
}
