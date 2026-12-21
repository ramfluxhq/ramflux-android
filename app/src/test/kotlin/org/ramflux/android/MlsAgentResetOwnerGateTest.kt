// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.AgentAccess
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.AgentLifecycle
import org.ramflux.data.AgentPage
import org.ramflux.data.AgentPersona
import org.ramflux.data.AgentSummary
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableAgentDirectory
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.WindowedPage
import org.ramflux.feature.chat.ChatAction
import org.ramflux.feature.chat.MlsGroupChatViewModel
import org.ramflux.feature.mlsgroups.MlsMembersAction
import org.ramflux.feature.mlsgroups.MlsMembersViewModel

@OptIn(ExperimentalCoroutinesApi::class)
class MlsAgentResetOwnerGateTest {
    private class FakeResetMlsRepo(
        private val myRole: MlsGroupRole,
        private val dissolved: Boolean = false
    ) : MlsGroupRepository by UnavailableMlsGroups {
        val resetCalls = mutableListOf<Triple<String, String, String>>()

        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
            MlsGroup(
                groupId = groupId,
                name = "QA Group",
                members = 3L,
                agents = 2L,
                approval = false,
                myRole = myRole,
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
                lastActivityAt = null,
                unread = 0L,
                unreadMentions = 0L,
                readLogSeq = 1L,
                lastPost = null,
                dissolved = dissolved
            )
        )

        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> =
            ClientResult.Ready(
                MlsGroupPage(
                    items = listOf(
                        MlsGroupMember("me", "Me", myRole, aiFlag = false, devices = 1L, isMe = true),
                        MlsGroupMember("agent-owned", "MyBot", MlsGroupRole.MEMBER, aiFlag = true, devices = 1L, isMe = false),
                        MlsGroupMember("agent-other", "OtherBot", MlsGroupRole.MEMBER, aiFlag = true, devices = 1L, isMe = false),
                        MlsGroupMember("agent-retired", "OldBot", MlsGroupRole.MEMBER, aiFlag = true, devices = 1L, isMe = false)
                    ),
                    cursor = null
                )
            )

        override suspend fun history(
            account: String,
            groupId: String,
            afterLogSeq: Long?,
            beforeLogSeq: Long?,
            limit: Int
        ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
            MlsGroupHistory(posts = emptyList(), floorLogSeq = 1L, lastLogSeq = 1L, more = false)
        )

        override suspend fun send(
            account: String,
            groupId: String,
            text: String,
            replyTo: String?,
            mentions: List<String>
        ): ClientResult<MlsGroupSend> {
            if (text == "/new" && mentions.size == 1) {
                resetCalls += Triple(account, groupId, mentions.single())
            }
            return ClientResult.Ready(MlsGroupSend("post-1", MlsGroupPostState.Sent(2L)))
        }
    }

    private class FakeOwnedAgents(private val rows: List<AgentSummary>) : AgentDirectoryRepository by UnavailableAgentDirectory {
        override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> = ClientResult.Ready(
            AgentPage(WindowedPage(rows, next = null, previous = null), journal = "j1")
        )
    }

    private fun agent(anchor: String, lifecycle: AgentLifecycle) = AgentSummary(
        anchor = anchor,
        persona = AgentPersona("Bot", "", "Help"),
        lifecycle = lifecycle,
        role = "agent",
        access = AgentAccess("owner", "owner", 0)
    )

    @Test fun nonAdminAgentOwnerCanResetOwnedActiveAgentButNotOtherOrRetiredAgents() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val repo = FakeResetMlsRepo(MlsGroupRole.MEMBER)
        val owned = FakeOwnedAgents(
            listOf(
                agent("agent-owned", AgentLifecycle.ACTIVE),
                agent("agent-retired", AgentLifecycle.RETIRED)
            )
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                withTimeout(10_000L) {
                    val session = MlsGroupSession(repo, scope)
                    val membersVm = MlsMembersViewModel(session, contacts = null, agents = owned)
                    membersVm.onAction(MlsMembersAction.Open("acc-1", "grp-1"))
                    val ready = membersVm.state.first { state ->
                        state.loaded && state.rows.any { it.anchor == "agent-owned" && it.canResetAgent }
                    }
                    assertTrue(ready.rows.first { it.anchor == "agent-owned" }.canResetAgent)
                    assertFalse(
                        "non-admin must not reset unowned agent",
                        ready.rows.first { it.anchor == "agent-other" }.canResetAgent
                    )
                    assertFalse(
                        "retired owned agent must not be resettable",
                        ready.rows.first { it.anchor == "agent-retired" }.canResetAgent
                    )

                    // Positive: owner resets their own active agent from Members.
                    membersVm.onAction(MlsMembersAction.AskResetAgent("agent-owned", "MyBot"))
                    val asked = membersVm.state.first { it.resetAgent?.anchor == "agent-owned" }
                    assertEquals("MyBot", asked.resetAgent?.display)
                    membersVm.onAction(MlsMembersAction.ConfirmResetAgent)
                    assertEquals(listOf(Triple("acc-1", "grp-1", "agent-owned")), repo.resetCalls)

                    // Negative control: asking to reset someone else's agent is ignored.
                    membersVm.onAction(MlsMembersAction.AskResetAgent("agent-other", "OtherBot"))
                    assertNull(membersVm.state.value.resetAgent)

                    // Chat ViewModel: non-admin owner can reset owned agent, cannot reset unowned/retired.
                    val chatVm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), agents = owned)
                    chatVm.onAction(ChatAction.Load("acc-1", "grp-1", groupId = "grp-1", title = "QA Group"))
                    chatVm.state.first { it.loaded }
                    chatVm.onAction(ChatAction.MlsResetAgent("agent-other", "OtherBot"))
                    assertNull("chat must refuse reset of unowned agent", chatVm.state.value.mls?.confirmResetAgent)
                    chatVm.onAction(ChatAction.MlsResetAgent("agent-retired", "OldBot"))
                    assertNull("chat must refuse reset of retired agent", chatVm.state.value.mls?.confirmResetAgent)
                    chatVm.onAction(ChatAction.MlsResetAgent("agent-owned", "MyBot"))
                    assertEquals("MyBot", chatVm.state.first { it.mls?.confirmResetAgent == "MyBot" }.mls?.confirmResetAgent)
                    chatVm.onAction(ChatAction.MlsConfirmResetAgent)
                    assertEquals(2, repo.resetCalls.size)
                    assertEquals(Triple("acc-1", "grp-1", "agent-owned"), repo.resetCalls.last())
                }
            }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun groupAdminCanStillResetNonOwnedAgentAndDissolvedGroupBlocksOwnerReset() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val adminRepo = FakeResetMlsRepo(MlsGroupRole.ADMIN)
        val dissolvedRepo = FakeResetMlsRepo(MlsGroupRole.MEMBER, dissolved = true)
        val owned = FakeOwnedAgents(listOf(agent("agent-owned", AgentLifecycle.ACTIVE)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                withTimeout(10_000L) {
                    val adminSession = MlsGroupSession(adminRepo, scope)
                    val adminMembers = MlsMembersViewModel(adminSession, contacts = null, agents = UnavailableAgentDirectory)
                    adminMembers.onAction(MlsMembersAction.Open("acc-1", "grp-1"))
                    val adminReady = adminMembers.state.first { state ->
                        state.loaded && state.rows.any { it.anchor == "agent-other" && it.canResetAgent }
                    }
                    assertTrue(adminReady.rows.first { it.anchor == "agent-other" }.canResetAgent)

                    // Negative control: dissolved (read-only) group blocks even the agent owner from resetting.
                    val dissolvedSession = MlsGroupSession(dissolvedRepo, scope)
                    val dissolvedChat = MlsGroupChatViewModel(dissolvedSession, InMemoryMlsGroupNotices(), agents = owned)
                    dissolvedChat.onAction(ChatAction.Load("acc-1", "grp-1", groupId = "grp-1", title = "QA Group"))
                    dissolvedChat.state.first { it.mls?.readOnly != null }
                    dissolvedChat.onAction(ChatAction.MlsResetAgent("agent-owned", "MyBot"))
                    assertNull(dissolvedChat.state.value.mls?.confirmResetAgent)
                    assertTrue(dissolvedRepo.resetCalls.isEmpty())
                }
            }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }
}
