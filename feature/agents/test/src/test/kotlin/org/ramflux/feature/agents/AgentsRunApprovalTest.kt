// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlin.time.Duration.Companion.seconds
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.ramflux.data.AgentRunApproval
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentsRunApprovalTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun agentsScreenRendersSingleTapApproveAndDenyWithoutConfirmationModal() {
        val actions = mutableListOf<AgentsAction>()
        val state = AgentsState(
            loaded = true,
            rows = persistentListOf(
                AgentRow(
                    "nova",
                    "Nova",
                    "Research",
                    "bot",
                    org.ramflux.designsystem.UiText.Data("Active"),
                    active = true
                )
            ),
            runApprovals = persistentListOf(
                AgentRunApprovalRow(
                    approvalId = "appr-ui-1",
                    conversationId = "dm:nova",
                    agentLabel = "Nova",
                    tool = "shell",
                    preview = "git status",
                    expiresAt = "1999999999"
                )
            )
        )
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(state, actions::add)
            }
        }

        compose.onNodeWithTag("agents-run-approval:appr-ui-1").assertExists()
        compose.onNodeWithText("shell", substring = true).assertExists()
        compose.onNodeWithTag("agents-run-approval:appr-ui-1-approve", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("agents-run-approval:appr-ui-1-decline", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    AgentsAction.DecideRunApproval("appr-ui-1", approved = true),
                    AgentsAction.DecideRunApproval("appr-ui-1", approved = false)
                ),
                actions
            )
        }
    }

    @Test
    fun agentsViewModelSingleTapDismissesOptimisticallyFiltersDecidedAndEvictsStaleRefusals() = runTest(timeout = 5.seconds) {
        var listCalls = 0
        var currentApprovals = listOf(
            AgentRunApproval(
                approvalId = "appr-1",
                conversationId = "dm:nova",
                agent = "nova",
                status = "pending",
                tool = "shell",
                preview = "ls",
                expiresAt = "1999999999"
            ),
            AgentRunApproval(
                approvalId = "appr-already",
                conversationId = "dm:nova",
                agent = "nova",
                status = "pending",
                tool = "fs.write",
                preview = "write",
                expiresAt = "1999999999"
            ),
            AgentRunApproval(
                approvalId = "appr-transient-fail",
                conversationId = "dm:nova",
                agent = "nova",
                status = "pending",
                tool = "http.get",
                preview = "fetch",
                expiresAt = "1999999999"
            ),
            AgentRunApproval(
                approvalId = "appr-ghost-approved",
                conversationId = "dm:nova",
                agent = "nova",
                status = "pending",
                tool = "shell",
                preview = "old",
                expiresAt = "1999999999",
                decision = "approved"
            )
        )
        val gate = CompletableDeferred<ClientResult<AgentRunApproval>>()
        var handler: suspend (String, Boolean) -> ClientResult<AgentRunApproval> = { _, _ -> gate.await() }
        val repo = object : FakeAgentDirectory() {
            override suspend fun listApprovals(account: String, includeDecided: Boolean): ClientResult<List<AgentRunApproval>> {
                listCalls++
                return ClientResult.Ready(if (includeDecided) currentApprovals else currentApprovals.filter { it.pending })
            }

            override suspend fun decideApproval(account: String, approvalId: String, approved: Boolean): ClientResult<AgentRunApproval> =
                handler(approvalId, approved)
        }
        val vm = AgentsViewModel(repo, FakeAgentAccounts(), FakeAgentSession())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(AgentsAction.Visible(true))
        runCurrent()
        Thread.sleep(30L)
        runCurrent()

        // Ghost row with decision == "approved" is filtered out.
        assertEquals(
            listOf("appr-1", "appr-already", "appr-transient-fail"),
            vm.state.value.runApprovals.map { it.approvalId }
        )

        // 1. Single-tap Approve optimistically removes appr-1 immediately with zero review modal.
        vm.onAction(AgentsAction.DecideRunApproval("appr-1", approved = true))
        runCurrent()
        assertNull(vm.state.value.review)
        assertEquals(listOf("appr-already", "appr-transient-fail"), vm.state.value.runApprovals.map { it.approvalId })

        currentApprovals = currentApprovals.filterNot { it.approvalId == "appr-1" }
        gate.complete(
            ClientResult.Ready(
                AgentRunApproval(
                    approvalId = "appr-1",
                    conversationId = "dm:nova",
                    agent = "nova",
                    status = "approved",
                    tool = "shell",
                    preview = "ls",
                    expiresAt = "1999999999",
                    decision = "approved"
                )
            )
        )
        runCurrent()
        assertEquals(listOf("appr-already", "appr-transient-fail"), vm.state.value.runApprovals.map { it.approvalId })

        // 2. Refusal approval_already_decided keeps appr-already permanently evicted and refreshes listApprovals.
        val beforeStale = listCalls
        handler = { _, _ ->
            currentApprovals = currentApprovals.filterNot { it.approvalId == "appr-already" }
            ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "approval_already_decided",
                    check = "approval_already_decided"
                )
            )
        }
        vm.onAction(AgentsAction.DecideRunApproval("appr-already", approved = false))
        runCurrent()
        assertEquals(listOf("appr-transient-fail"), vm.state.value.runApprovals.map { it.approvalId })
        assertTrue(listCalls > beforeStale)
        assertNull(vm.state.value.problem)

        // 3. Negative control: genuine transport failure restores appr-transient-fail and surfaces problem.
        handler = { _, _ ->
            ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.UNAVAILABLE,
                    4,
                    ClientOutcome.NONE,
                    statusName = "transport_unavailable"
                )
            )
        }
        vm.onAction(AgentsAction.DecideRunApproval("appr-transient-fail", approved = true))
        runCurrent()
        assertEquals(listOf("appr-transient-fail"), vm.state.value.runApprovals.map { it.approvalId })
        assertNotNull(vm.state.value.problem)
    }
}
