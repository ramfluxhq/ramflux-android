// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskStep
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatTaskScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun approval(reference: String, confirmation: String) = TaskPermission(
        id = "perm-$reference",
        reference = reference,
        kind = TaskPermissionKind.APPROVAL,
        server = "workspace-mcp",
        tool = "fs.write",
        status = "pending",
        expires = 1_900_000_000L,
        scope = "write:/report.md",
        revoked = false,
        fullDelegation = false,
        capabilities = listOf("fs.write"),
        registryHash = null,
        manifestHash = null,
        argumentsHash = "h1",
        decision = null,
        grant = null,
        conversation = "c",
        task = "task-needs-me",
        step = "s1",
        openingRevision = 3uL,
        requester = "human",
        assignee = "agent-1",
        executor = "agent-1",
        delivery = null,
        reason = "Write audit report",
        confirmation = confirmation
    )

    private val proposedItem = TaskItem(
        id = "task:task-proposed",
        sentAt = null,
        task = TaskRecord(
            id = "task-proposed",
            conversation = "c",
            version = 7uL,
            title = "Prepare release notes",
            state = "proposed",
            requester = "human",
            assignee = "agent-1",
            steps = listOf(TaskStep("s1", "Collect commits", "pending", null)),
            result = null,
            pendingResolution = false,
            stalled = false
        )
    )

    private fun needsMeItem(confirmation: String) = TaskItem(
        id = "task:task-needs-me",
        sentAt = null,
        task = TaskRecord(
            id = "task-needs-me",
            conversation = "c",
            version = 3uL,
            title = "Run verification job",
            state = "needs_me",
            requester = "human",
            assignee = "agent-1",
            steps = listOf(TaskStep("s2", "Write report", "needs_me", "Requires approval")),
            result = null,
            pendingResolution = false,
            stalled = false
        ),
        approvals = persistentListOf(approval("appr-1", confirmation))
    )

    @Test fun dmWithTasksAndZeroMessagesRendersTasksInsteadOfEmptyStateAndWiresActions() {
        val actions = mutableListOf<ChatAction>()
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    state = ChatState(
                        conversationId = "c",
                        loaded = true,
                        rows = persistentListOf(proposedItem, needsMeItem("attended_local"))
                    ),
                    onAction = actions::add
                )
            }
        }
        // Must NOT show empty-chat placeholder when tasks exist.
        compose.onNodeWithText("No messages in this chat yet.").assertDoesNotExist()

        // Verify the needs_me task + attended_local approval card and its buttons.
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("chat-task-task-needs-me"))
        compose.onNodeWithText("Run verification job", substring = true).assertExists()
        compose.onNodeWithText("fs.write", substring = true).assertExists()
        compose.onNodeWithText("workspace-mcp", substring = true).assertExists()
        compose.onNodeWithTag("chat-task-approval-approve").performClick()
        compose.onNodeWithTag("chat-task-approval-deny").performClick()
        compose.onNodeWithTag("chat-task-cancel").performClick()

        // Scroll to the proposed task card in the reversed LazyColumn and verify Accept/Decline.
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("chat-task-task-proposed"))
        compose.onNodeWithText("Prepare release notes", substring = true).assertExists()
        compose.onNodeWithTag("chat-task-accept").performClick()
        compose.onNodeWithTag("chat-task-decline").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    ChatAction.Shown("task:task-needs-me"),
                    ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-1", approve = true),
                    ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-1", approve = false),
                    ChatAction.TaskRequestCancel("task-needs-me"),
                    ChatAction.TaskAccept("task-proposed"),
                    ChatAction.TaskDecline("task-proposed")
                ),
                actions
            )
        }
    }

    @Test fun negativeControlRemoteAppApprovalHidesApproveShowsSigningNoteAndAllowsOnlyDeny() {
        val actions = mutableListOf<ChatAction>()
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    state = ChatState(
                        conversationId = "c",
                        loaded = true,
                        rows = persistentListOf(needsMeItem(TaskPermission.REMOTE_APP))
                    ),
                    onAction = actions::add
                )
            }
        }
        // Approve MUST NOT exist for remote_app approvals (zero fake approve button!).
        compose.onNodeWithTag("chat-task-approval-approve").assertDoesNotExist()
        compose.onNodeWithTag("chat-task-approval-remote-note").assertIsDisplayed()
        compose.onNodeWithTag("chat-task-approval-deny").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ChatAction.Shown("task:task-needs-me"),
                    ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-1", approve = false)
                ),
                actions
            )
        }
    }

    @Test fun taskConfirmationDialogEmitsConfirmAndAutoDismissesWhenAppLockCovered() {
        val actions = mutableListOf<ChatAction>()
        val confirm = TaskConfirm.DecideApproval("task-needs-me", approval("appr-1", "attended_local"), approve = true)
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    state = ChatState(
                        conversationId = "c",
                        loaded = true,
                        rows = persistentListOf(needsMeItem("attended_local")),
                        pendingTaskConfirm = confirm
                    ),
                    onAction = actions::add
                )
            }
        }
        compose.onNodeWithTag("chat-task-confirm").assertExists()
        compose.onNodeWithTag("chat-task-confirm-confirm").performClick()
        compose.runOnIdle { assertTrue(ChatAction.TaskConfirmAction in actions) }
    }

    @Test fun taskConfirmationDialogAutoDismissesUnderAppLockCover() {
        val actions = mutableListOf<ChatAction>()
        val confirm = TaskConfirm.CancelTask("task-needs-me", "Run verification job")
        compose.setContent {
            CompositionLocalProvider(LocalAppLockCovered provides true) {
                RamfluxTheme {
                    ChatScreen(
                        state = ChatState(
                            conversationId = "c",
                            loaded = true,
                            rows = persistentListOf(needsMeItem("attended_local")),
                            pendingTaskConfirm = confirm
                        ),
                        onAction = actions::add
                    )
                }
            }
        }
        compose.onNodeWithTag("chat-task-confirm").assertDoesNotExist()
        compose.runOnIdle { assertTrue(ChatAction.TaskDismissConfirm in actions) }
    }

    @Test fun prxBridgeApprovalShowsUnwrappedToolAndNeverLeaksBridgeIdentifiers() {
        val unwrapped = approval("appr-prx", TaskPermission.REMOTE_APP).copy(
            server = null,
            tool = "shell",
            scope = null,
            reason = null
        )
        val rawFallback = approval("appr-prx-raw", TaskPermission.REMOTE_APP).copy(
            server = "ramflux-prx-bridge",
            tool = "prx_pending_approval",
            scope = "prx_pending_approval",
            reason = null
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    state = ChatState(
                        conversationId = "c",
                        loaded = true,
                        rows = persistentListOf(
                            needsMeItem(TaskPermission.REMOTE_APP).copy(
                                approvals = persistentListOf(unwrapped, rawFallback)
                            )
                        )
                    ),
                    onAction = {}
                )
            }
        }
        compose.onNodeWithText("shell", substring = true).assertExists()
        compose.onNodeWithText("ramflux-prx-bridge", substring = true).assertDoesNotExist()
        compose.onNodeWithText("prx_pending_approval", substring = true).assertDoesNotExist()
    }
}
