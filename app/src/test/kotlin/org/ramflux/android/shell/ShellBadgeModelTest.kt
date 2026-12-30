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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupListState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRead
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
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
            rows = listOf(
                mlsGroup("g-1", unread = 1L),
                mlsGroup("g-2", unread = 2L),
                mlsGroup("g-muted", unread = 9L, push = MlsGroupPush.NONE),
                mlsGroup("g-archived", unread = 11L).copy(archived = true, unreadMentions = 4L),
                mlsGroup("g-hidden", unread = 7L).copy(hidden = true, unreadMentions = 2L)
            ),
            loaded = true
        )
        assertEquals(ShellBadges(messages = 6uL, groups = 3uL), computeShellBadges(rows, loadedGroups))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun shellBadgeModelClearsMlsGroupBeforeGroupsTabLoadsWhilePreservingUnreadDm() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = object : ClientSessionRepository {
                override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN))
                override suspend fun foreground() = Unit
                override suspend fun background() = Unit
                override suspend fun availability(feature: ClientFeature) = ClientResult.Ready(Unit)
            }
            val accounts = object : AccountAccessRepository {
                override val revisions: Flow<Int> = MutableSharedFlow()
                override suspend fun list() = ClientResult.Ready(
                    AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a")
                )
                override suspend fun select(id: String) = ClientResult.Ready(Unit)
                override suspend fun setup(action: AccountSetupAction) = ClientResult.Ready(Unit)
            }
            val dmUnread = ConversationSummary("dm-1", "Alice", 1uL, archived = false, isUnread = true, lastActivity = 100L)
            val groupUnread = ConversationSummary(
                "g-1",
                "Team",
                1uL,
                archived = false,
                isUnread = true,
                lastActivity = 200L,
                group = true,
                groupId = "g-1"
            )
            val changesFlow = MutableSharedFlow<ClientResult<ConversationChange>>()
            var pageResult: ClientResult<ConversationPage> = ClientResult.Ready(ConversationPage(listOf(dmUnread, groupUnread), null))
            val directory = object : ConversationDirectoryRepository {
                override suspend fun page(account: String, cursor: String?) = pageResult
                override suspend fun searchAvailability() = ClientResult.Ready(Unit)
                override suspend fun openAvailability(account: String, conversation: String) = ClientResult.Ready(Unit)
                override fun changes(account: String): Flow<ClientResult<ConversationChange>> = changesFlow
            }
            var failMarkRead = true
            val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> =
                    if (failMarkRead) {
                        ClientResult.Failed(
                            ClientProblem(
                                ClientFailureKind.FAILED,
                                15,
                                ClientOutcome.NONE,
                                statusName = "RateLimited",
                                check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                            )
                        )
                    } else {
                        ClientResult.Ready(MlsGroupRead(logSeq, unread = 0L, unreadMentions = 0L))
                    }
            }
            val mlsSession = MlsGroupSession(mlsRepo, backgroundScope)
            val model = ShellBadgeModel(session, accounts, directory, mlsSession)
            val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.badges.collect() }
            runCurrent()
            assertEquals(ShellBadges(messages = 2uL, groups = 1uL), model.badges.value)

            // Negative control 1: failed Core group.mark_read must NOT fake-zero either tab.
            mlsSession.markRead("a", "g-1", 10L)
            runCurrent()
            assertEquals(ShellBadges(messages = 2uL, groups = 1uL), model.badges.value)

            // Positive control 1: confirmed group.mark_read clears g-1 immediately across BOTH tabs EVEN BEFORE
            // Groups tab ever calls loadGroups() AND without a directory reload, while the genuine unread DM stays 1!
            failMarkRead = false
            mlsSession.markRead("a", "g-1", 10L)
            runCurrent()
            assertEquals(ShellBadges(messages = 1uL, groups = 0uL), model.badges.value)

            // Positive control 2: when DM is later marked read via conversation.changed Upsert and directory.page()
            // transiently fails with backpressure, ShellBadgeModel applies the Upsert and clears Chats tab to 0
            // without resurrecting the already-read MLS group.
            pageResult = ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    15,
                    ClientOutcome.NONE,
                    statusName = "RateLimited",
                    check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                )
            )
            val dmRead = dmUnread.copy(unread = 0uL, isUnread = false)
            changesFlow.emit(ClientResult.Ready(ConversationChange.Upsert(dmRead, titled = true)))
            runCurrent()
            assertEquals(ShellBadges(messages = 0uL, groups = 0uL), model.badges.value)
            job.cancel()
        } finally {
            Dispatchers.resetMain()
        }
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

    private fun mlsGroup(id: String, unread: Long, push: MlsGroupPush = MlsGroupPush.ALL) = MlsGroup(
        groupId = id,
        name = "Group $id",
        members = 3L,
        agents = 0L,
        approval = false,
        myRole = MlsGroupRole.MEMBER,
        hostNode = null,
        hostIpVisible = false,
        push = push,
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
