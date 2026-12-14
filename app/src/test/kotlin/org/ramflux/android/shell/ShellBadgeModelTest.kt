// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupListState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRole
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.feature.agents.api.AgentsRoute
import org.ramflux.feature.appshell.api.MoreRoute
import org.ramflux.feature.conversations.api.ConversationsRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupsRoute
import org.ramflux.navigation.rememberTopLevelNavigator
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h900dp-mdpi")
class ShellBadgeModelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun formatTabBadgeHandlesZeroRangeAndCap() {
        assertNull(formatTabBadge(0uL, "99+"))
        assertEquals("1", formatTabBadge(1uL, "99+"))
        assertEquals("99", formatTabBadge(99uL, "99+"))
        assertEquals("99+", formatTabBadge(100uL, "99+"))
        assertEquals("99+", formatTabBadge(ULong.MAX_VALUE, "99+"))
    }

    @Test fun computeShellBadgesCountsDirectAndGroupUnreadAndIgnoresArchived() {
        val rows = listOf(
            ConversationSummary(id = "dm-1", title = "Alice", unread = 2uL, archived = false, isUnread = true),
            ConversationSummary(id = "dm-manual", title = "Bob", unread = 0uL, archived = false, isUnread = true),
            ConversationSummary(id = "dm-muted", title = "Muted", unread = 7uL, archived = false, muted = true, isUnread = true),
            ConversationSummary(id = "dm-arch", title = "Old", unread = 9uL, archived = true, isUnread = true),
            ConversationSummary(id = "g-1", title = "Team", unread = 4uL, archived = false, isUnread = true, group = true, groupId = "g-1")
        )
        assertEquals(ShellBadges(messages = 7uL, groups = 4uL), computeShellBadges(rows, mlsGroups = null))
    }

    @Test fun computeShellBadgesPrefersLoadedMlsGroupStateOverDirectorySnapshot() {
        val rows = listOf(
            ConversationSummary(id = "dm-1", title = "Alice", unread = 3uL, archived = false, isUnread = true),
            ConversationSummary(id = "g-1", title = "Team", unread = 5uL, archived = false, isUnread = true, group = true, groupId = "g-1")
        )
        val loadedGroups = MlsGroupListState(
            rows = listOf(mlsGroup("g-1", unread = 1L), mlsGroup("g-2", unread = 2L)),
            loaded = true
        )
        assertEquals(ShellBadges(messages = 6uL, groups = 3uL), computeShellBadges(rows, loadedGroups))
    }

    @Test fun computeShellBadgesSaturatesWithoutOverflow() {
        val rows = listOf(
            ConversationSummary(id = "dm-1", title = "Alice", unread = ULong.MAX_VALUE, archived = false, isUnread = true),
            ConversationSummary(id = "dm-2", title = "Bob", unread = 5uL, archived = false, isUnread = true)
        )
        assertEquals(ShellBadges(messages = ULong.MAX_VALUE, groups = 0uL), computeShellBadges(rows, null))
    }

    @Test fun ramfluxShellRendersUnreadBadgesAndHidesZeroBadges() {
        compose.setContent {
            val navigator = rememberTopLevelNavigator(SHELL_TAB_ROOTS)
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(393.dp, 800.dp))) {
                RamfluxTheme {
                    RamfluxShell(
                        navigator = navigator,
                        policy = SHELL_ROUTE_POLICY,
                        navigateGlobal = {},
                        insets = WindowInsets(0, 0, 0, 0),
                        badges = ShellBadges(messages = 3uL, groups = 120uL)
                    ) {
                        entry<ConversationsRoute> { BasicText("conversations") }
                        entry<MlsGroupsRoute> { BasicText("groups") }
                        entry<AgentsRoute> { BasicText("agents") }
                        entry<MoreRoute> { BasicText("more") }
                    }
                }
            }
        }
        compose.onNodeWithText("3", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("99+", useUnmergedTree = true).assertExists()
    }

    private fun mlsGroup(id: String, unread: Long) = MlsGroup(
        groupId = id,
        name = "Group $id",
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
        lastLogSeq = 10L,
        lastActivityAt = 100L,
        unread = unread,
        unreadMentions = 0L,
        readLogSeq = 10L - unread,
        lastPost = null
    )
}
