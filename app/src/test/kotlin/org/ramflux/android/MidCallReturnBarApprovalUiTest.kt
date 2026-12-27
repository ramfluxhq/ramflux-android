// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.collections.immutable.persistentListOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.feature.calls.CallReturnBar
import org.ramflux.feature.calls.CallStage
import org.ramflux.feature.chat.ChatAction
import org.ramflux.feature.chat.ChatScreen
import org.ramflux.feature.chat.ChatState
import org.ramflux.feature.chat.TaskConfirm
import org.ramflux.feature.chat.TaskItem
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MidCallReturnBarApprovalUiTest {
    @get:Rule val compose = createComposeRule()

    @After fun clearGuard() {
        ActiveCallGuard.setActive(false)
    }

    @Test fun minimizedCallReturnBarCoexistsWithLiveNeedsMeApprovalFlowWithoutDroppingCall() {
        ActiveCallGuard.setActive(true)
        var endCallCount = 0
        var toggleMuteCount = 0
        val actions = mutableListOf<ChatAction>()
        val permission = TaskPermission(
            id = "perm-midcall",
            reference = "ref-midcall",
            kind = TaskPermissionKind.APPROVAL,
            server = "workspace-mcp",
            tool = "deploy.status",
            status = "pending",
            expires = 1_900_000_000L,
            scope = "prod:read",
            revoked = false,
            fullDelegation = false,
            capabilities = listOf("deploy.status"),
            registryHash = null,
            manifestHash = null,
            argumentsHash = "h1",
            decision = null,
            grant = null,
            conversation = "dm:bot",
            task = "task-1",
            step = "s1",
            openingRevision = 1uL,
            requester = "owner",
            assignee = "bot-1",
            executor = "bot-1",
            delivery = null,
            reason = "Read deployment status while speaking on call",
            confirmation = "host"
        )
        val taskItem = TaskItem(
            id = "task:task-1",
            sentAt = 1_798_000_100L,
            task = TaskRecord(
                id = "task-1",
                conversation = "dm:bot",
                version = 1uL,
                title = "Inspect deployment",
                state = "needs_me",
                requester = "owner",
                assignee = "bot-1",
                steps = emptyList(),
                result = null,
                pendingResolution = true,
                stalled = false,
                createdAt = 1_798_000_100L
            ),
            approvals = persistentListOf(permission)
        )
        var pendingConfirm by mutableStateOf<TaskConfirm?>(null)

        compose.setContent {
            RamfluxTheme {
                Column(Modifier.fillMaxSize()) {
                    CallReturnBar(
                        peer = "QA-Bot-R4",
                        stage = CallStage.IN_CALL,
                        answeredAtMonotonicMs = 1_000L,
                        muted = false,
                        onOpenCall = {},
                        onToggleMute = { toggleMuteCount++ },
                        onEndCall = { endCallCount++ }
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ChatScreen(
                            state = ChatState(
                                conversationId = "dm:bot",
                                loaded = true,
                                canSend = true,
                                title = UiText.Data("QA-Bot-R4"),
                                titleAi = true,
                                agentVoiceCallCapable = true,
                                rows = persistentListOf(taskItem),
                                pendingTaskConfirm = pendingConfirm
                            ),
                            onAction = { action ->
                                actions += action
                                if (action is ChatAction.TaskRequestApprovalDecision) {
                                    pendingConfirm = TaskConfirm.DecideApproval(action.taskId, permission, action.approve)
                                } else if (action == ChatAction.TaskConfirmAction) {
                                    pendingConfirm = null
                                }
                            },
                            showCall = true,
                            showVideoCall = true,
                            showDetails = true
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("return-to-call-bar").assertIsDisplayed()
        compose.onNodeWithTag("chat-task-approval-approve").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-task-confirm-confirm").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ChatAction.TaskRequestApprovalDecision("task-1", "ref-midcall", approve = true),
                    ChatAction.TaskConfirmAction
                ),
                actions.filter { it is ChatAction.TaskRequestApprovalDecision || it == ChatAction.TaskConfirmAction }
            )
            assertEquals(0, endCallCount)
            assertEquals(0, toggleMuteCount)
            assertTrue(ActiveCallGuard.isActive)
        }
    }
}
