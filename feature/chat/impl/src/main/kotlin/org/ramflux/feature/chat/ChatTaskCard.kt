// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskStep
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.render
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

/**
 * Renders a direct-chat task and any linked tool approvals inside the timeline.
 * All peer/agent-controlled fields (task title, step titles, interventions, result summary, approval tool,
 * server, scope, and reason) are rendered strictly via [UntrustedText].
 */
@Composable
internal fun ChatTaskCard(item: TaskItem, cap: Dp, modifier: Modifier, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val cardShape = RoundedCornerShape(theme.radius_card.dp)
    val task = item.task
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Column(
            Modifier
                .widthIn(max = cap)
                .fillMaxWidth()
                .border(Dp.Hairline, theme.line, cardShape)
                .background(theme.surface_white, cardShape)
                .padding(gap.dp)
                .testTag("chat-task-" + task.id),
            verticalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp)
        ) {
            if (!item.standaloneApproval) {
                TaskHeader(task.title, task.state)
                if (task.stalled) {
                    KitTipBar(
                        stringResource(R.string.chat_task_stalled),
                        "clock-3",
                        tag = "chat-task-stalled"
                    )
                }
                if (task.pendingResolution) {
                    KitMeta(
                        stringResource(R.string.chat_task_pending_resolution),
                        tag = "chat-task-pending-resolution"
                    )
                }
                if (task.steps.isNotEmpty()) {
                    TaskStepsSection(
                        taskId = task.id,
                        taskState = task.state,
                        steps = task.steps,
                        expanded = item.expanded,
                        onAction = onAction
                    )
                }
                task.result?.takeIf { it.isNotBlank() }?.let { result ->
                    TaskResultSection(result)
                }
            }
            if (item.approvals.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp)) {
                    item.approvals.forEach { approval ->
                        TaskApprovalBlock(
                            taskId = task.id,
                            approval = approval,
                            busy = item.busy,
                            onAction = onAction
                        )
                    }
                }
            }
            item.notice?.let { notice ->
                KitTipBar(notice.render(), "circle-alert", tag = "chat-task-notice")
            }
            if (!item.standaloneApproval) {
                when {
                    task.decidable -> Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp)
                    ) {
                        Box(Modifier.weight(1f)) {
                            KitButton(
                                label = stringResource(R.string.chat_task_accept),
                                onClick = { onAction(ChatAction.TaskAccept(task.id)) },
                                modifier = Modifier.fillMaxWidth(),
                                kind = KitButtonKind.Primary,
                                size = KitButtonSize.Compact,
                                enabled = !item.busy,
                                loading = item.busy && !item.declining,
                                tag = "chat-task-accept",
                                tagTarget = true
                            )
                        }
                        Box(Modifier.weight(1f)) {
                            KitButton(
                                label = stringResource(R.string.chat_task_decline),
                                onClick = { onAction(ChatAction.TaskDecline(task.id)) },
                                modifier = Modifier.fillMaxWidth(),
                                kind = KitButtonKind.Secondary,
                                size = KitButtonSize.Compact,
                                enabled = !item.busy,
                                loading = item.busy && item.declining,
                                tag = "chat-task-decline",
                                tagTarget = true
                            )
                        }
                    }
                    task.cancellable -> KitButton(
                        label = stringResource(R.string.chat_task_cancel),
                        onClick = { onAction(ChatAction.TaskRequestCancel(task.id)) },
                        modifier = Modifier.fillMaxWidth(),
                        kind = KitButtonKind.Destructive,
                        size = KitButtonSize.Compact,
                        enabled = !item.busy,
                        loading = item.busy,
                        tag = "chat-task-cancel",
                        tagTarget = true
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskHeader(title: String, state: String) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val chipShape = RoundedCornerShape(theme.radius_chip.dp)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f)) {
            if (title.isNotBlank()) {
                UntrustedText(
                    value = title,
                    kind = UntrustedKind.Name,
                    style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, TASK_LINE_TITLE)
                )
            } else {
                KitText(
                    text = stringResource(R.string.chat_task_untitled),
                    style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, TASK_LINE_TITLE)
                )
            }
        }
        Box(
            Modifier
                .background(theme.surface, chipShape)
                .padding(horizontal = (gap * TASK_HALF).dp, vertical = (gap * TASK_QUARTER).dp)
        ) {
            KitText(
                text = taskStateLabel(state),
                style = kitStyle(theme.size_meta, FontWeight.Medium, theme.text, TASK_LINE_TITLE)
            )
        }
    }
}

@Composable
private fun TaskStepsSection(taskId: String, taskState: String, steps: List<TaskStep>, expanded: Boolean, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val showAll = expanded || taskState == TASK_STATE_PROPOSED
    val visibleSteps = if (showAll) {
        steps
    } else {
        steps.filter { step ->
            step.state in ACTIVE_STEP_STATES || !step.intervention.isNullOrBlank()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy((gap * TASK_QUARTER).dp)) {
        visibleSteps.forEach { step ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(theme.surface, RoundedCornerShape(theme.radius_sm.dp))
                    .padding(horizontal = (gap * TASK_HALF).dp, vertical = (gap * TASK_QUARTER).dp),
                verticalArrangement = Arrangement.spacedBy((gap * TASK_EIGHTH).dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.weight(1f)) {
                        UntrustedText(
                            value = step.title,
                            kind = UntrustedKind.Excerpt,
                            style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, TASK_LINE_BODY)
                        )
                    }
                    KitMeta(stepStateLabel(step.state))
                }
                step.intervention?.takeIf { it.isNotBlank() }?.let { intervention ->
                    UntrustedText(
                        value = intervention,
                        kind = UntrustedKind.Excerpt,
                        style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, TASK_LINE_BODY)
                    )
                }
            }
        }
        if (taskState != TASK_STATE_PROPOSED) {
            KitButton(
                label = if (expanded) {
                    stringResource(R.string.chat_task_hide_steps)
                } else {
                    uiText(R.string.chat_task_show_steps, UiText.Number(steps.size.toLong())).render()
                },
                onClick = { onAction(ChatAction.TaskToggleSteps(taskId)) },
                kind = KitButtonKind.Text,
                size = KitButtonSize.Compact,
                tag = "chat-task-toggle-steps",
                tagTarget = true
            )
        }
    }
}

@Composable
private fun TaskResultSection(result: String) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    Column(
        Modifier
            .fillMaxWidth()
            .background(theme.surface, RoundedCornerShape(theme.radius_md.dp))
            .padding((gap * TASK_HALF).dp),
        verticalArrangement = Arrangement.spacedBy((gap * TASK_QUARTER).dp)
    ) {
        KitText(
            text = stringResource(R.string.chat_task_result_label),
            style = kitStyle(theme.size_meta, FontWeight.Medium, theme.secondary, TASK_LINE_TITLE)
        )
        UntrustedText(
            value = result,
            kind = UntrustedKind.Excerpt,
            style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, TASK_LINE_BODY)
        )
    }
}

@Composable
private fun TaskApprovalBlock(taskId: String, approval: TaskPermission, busy: Boolean, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val blockShape = RoundedCornerShape(theme.radius_md.dp)
    val chipShape = RoundedCornerShape(theme.radius_chip.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .border(Dp.Hairline, theme.line, blockShape)
            .background(theme.surface, blockShape)
            .padding((gap * TASK_HALF).dp)
            .testTag("chat-task-approval-" + approval.reference),
        verticalArrangement = Arrangement.spacedBy((gap * TASK_QUARTER).dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KitText(
                text = stringResource(
                    if (approval.decidable) R.string.chat_task_approval_title else R.string.chat_task_approval_heading
                ),
                modifier = Modifier.weight(1f),
                style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, TASK_LINE_TITLE)
            )
            Box(
                Modifier
                    .background(theme.surface_white, chipShape)
                    .padding(horizontal = (gap * TASK_HALF).dp, vertical = (gap * TASK_EIGHTH).dp)
            ) {
                KitText(
                    text = approvalStatusLabel(approval.status),
                    style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, TASK_LINE_TITLE)
                )
            }
        }
        displayApprovalField(approval.tool)?.let { tool ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_tool), tool, UntrustedKind.Name)
        }
        displayApprovalField(approval.server)?.let { server ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_server), server, UntrustedKind.Name)
        }
        displayApprovalField(approval.scope)?.let { scope ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_scope), scope, UntrustedKind.Excerpt)
        }
        approval.reason?.takeIf { it.isNotBlank() }?.let { reason ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_reason), reason, UntrustedKind.Excerpt)
        }
        if (approval.expires > 0L) {
            KitMeta(uiText(R.string.chat_task_approval_expires, UiText.DateTime(approval.expires)).render())
        }
        if (approval.decidable) {
            if (approval.approvable) {
                Row(
                    Modifier.fillMaxWidth().padding(top = (gap * TASK_QUARTER).dp),
                    horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp)
                ) {
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            label = stringResource(R.string.chat_task_approval_approve),
                            onClick = {
                                onAction(ChatAction.TaskRequestApprovalDecision(taskId, approval.reference, approve = true))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Primary,
                            size = KitButtonSize.Compact,
                            enabled = !busy,
                            tag = "chat-task-approval-approve",
                            tagTarget = true
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            label = stringResource(R.string.chat_task_approval_deny),
                            onClick = {
                                onAction(ChatAction.TaskRequestApprovalDecision(taskId, approval.reference, approve = false))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            size = KitButtonSize.Compact,
                            enabled = !busy,
                            tag = "chat-task-approval-deny",
                            tagTarget = true
                        )
                    }
                }
            } else {
                KitTipBar(
                    stringResource(R.string.chat_task_approval_remote_app_only),
                    "shield-alert",
                    tag = "chat-task-approval-remote-note"
                )
                KitButton(
                    label = stringResource(R.string.chat_task_approval_deny),
                    onClick = {
                        onAction(ChatAction.TaskRequestApprovalDecision(taskId, approval.reference, approve = false))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    size = KitButtonSize.Compact,
                    enabled = !busy,
                    tag = "chat-task-approval-deny",
                    tagTarget = true
                )
            }
        }
    }
}

@Composable
private fun ApprovalFieldRow(label: String, value: String, kind: UntrustedKind) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    Column(verticalArrangement = Arrangement.spacedBy((gap * TASK_EIGHTH).dp)) {
        KitText(
            text = label,
            style = kitStyle(theme.size_meta, FontWeight.Medium, theme.secondary, TASK_LINE_TITLE)
        )
        UntrustedText(
            value = value,
            kind = kind,
            style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, TASK_LINE_BODY)
        )
    }
}

/** Confirmation dialog for cancelling a task or answering a linked approval; always uses [KitConfirmDialog] (CoverAwareDialog). */
@Composable
internal fun TaskConfirmDialog(confirm: TaskConfirm, onAction: (ChatAction) -> Unit) {
    when (confirm) {
        is TaskConfirm.CancelTask -> {
            val body = if (confirm.title.isNotBlank()) {
                uiText(R.string.chat_task_cancel_body, UiText.Untrusted(confirm.title)).render()
            } else {
                stringResource(R.string.chat_task_cancel_body_untitled)
            }
            KitConfirmDialog(
                title = stringResource(R.string.chat_task_cancel_title),
                body = body,
                confirm = stringResource(R.string.chat_task_cancel),
                dismiss = stringResource(R.string.ui_cancel),
                onConfirm = { onAction(ChatAction.TaskConfirmAction) },
                onDismiss = { onAction(ChatAction.TaskDismissConfirm) },
                tag = "chat-task-confirm",
                destructive = true
            )
        }
        is TaskConfirm.DecideApproval -> {
            val lines = buildList {
                add(
                    uiText(
                        if (confirm.approve) {
                            R.string.chat_task_approval_confirm_approve_lead
                        } else {
                            R.string.chat_task_approval_confirm_deny_lead
                        }
                    )
                )
                displayApprovalField(confirm.permission.tool)?.let { tool ->
                    add(uiText(R.string.chat_task_approval_detail_line, uiText(R.string.chat_task_approval_tool), UiText.Untrusted(tool)))
                }
                displayApprovalField(confirm.permission.server)?.let { server ->
                    add(
                        uiText(
                            R.string.chat_task_approval_detail_line,
                            uiText(R.string.chat_task_approval_server),
                            UiText.Untrusted(server)
                        )
                    )
                }
                displayApprovalField(confirm.permission.scope)?.let { scope ->
                    add(
                        uiText(
                            R.string.chat_task_approval_detail_line,
                            uiText(R.string.chat_task_approval_scope),
                            UiText.Untrusted(scope, UntrustedKind.Excerpt)
                        )
                    )
                }
                confirm.permission.reason?.takeIf { it.isNotBlank() }?.let { reason ->
                    add(
                        uiText(
                            R.string.chat_task_approval_detail_line,
                            uiText(R.string.chat_task_approval_reason),
                            UiText.Untrusted(reason, UntrustedKind.Excerpt)
                        )
                    )
                }
                if (confirm.permission.expires > 0L) {
                    add(uiText(R.string.chat_task_approval_expires, UiText.DateTime(confirm.permission.expires)))
                }
            }
            KitConfirmDialog(
                title = stringResource(
                    if (confirm.approve) {
                        R.string.chat_task_approval_confirm_approve_title
                    } else {
                        R.string.chat_task_approval_confirm_deny_title
                    }
                ),
                body = lines.map { it.render() }.joinToString(TASK_LINE_BREAK.toString()),
                confirm = stringResource(
                    if (confirm.approve) R.string.chat_task_approval_approve else R.string.chat_task_approval_deny
                ),
                dismiss = stringResource(R.string.ui_cancel),
                onConfirm = { onAction(ChatAction.TaskConfirmAction) },
                onDismiss = { onAction(ChatAction.TaskDismissConfirm) },
                tag = "chat-task-confirm",
                destructive = !confirm.approve
            )
        }
    }
}

@Composable
private fun taskStateLabel(state: String): String = stringResource(
    when (state) {
        "proposed" -> R.string.chat_task_state_proposed
        "running" -> R.string.chat_task_state_running
        "needs_me" -> R.string.chat_task_state_needs_me
        "done", "completed" -> R.string.chat_task_state_done
        "failed" -> R.string.chat_task_state_failed
        "cancelled", "canceled" -> R.string.chat_task_state_cancelled
        else -> R.string.chat_task_state_unknown
    }
)

@Composable
private fun stepStateLabel(state: String): String = stringResource(
    when (state) {
        "pending" -> R.string.chat_task_step_pending
        "running" -> R.string.chat_task_step_running
        "needs_me" -> R.string.chat_task_step_needs_me
        "done", "completed" -> R.string.chat_task_step_done
        "failed" -> R.string.chat_task_step_failed
        "cancelled", "canceled" -> R.string.chat_task_step_cancelled
        "skipped" -> R.string.chat_task_step_skipped
        else -> R.string.chat_task_state_unknown
    }
)

@Composable
private fun approvalStatusLabel(status: String?): String = stringResource(
    when (status) {
        "pending", "approval_required" -> R.string.chat_task_approval_status_pending
        "approved", "granted" -> R.string.chat_task_approval_status_approved
        "denied", "rejected" -> R.string.chat_task_approval_status_denied
        "expired" -> R.string.chat_task_approval_status_expired
        "revoked" -> R.string.chat_task_approval_status_revoked
        else -> R.string.chat_task_state_unknown
    }
)

private fun displayApprovalField(value: String?): String? = value
    ?.trim()
    ?.takeIf { it.isNotEmpty() && it != PRX_BRIDGE_SERVER_ID && it != PRX_BRIDGE_TOOL_NAME }

private const val PRX_BRIDGE_SERVER_ID = "ramflux-prx-bridge"
private const val PRX_BRIDGE_TOOL_NAME = "prx_pending_approval"
private const val TASK_STATE_PROPOSED = "proposed"
private val ACTIVE_STEP_STATES = setOf("running", "needs_me", "failed")
private const val TASK_HALF = 0.5f
private const val TASK_QUARTER = 0.25f
private const val TASK_EIGHTH = 0.125f
private const val TASK_LINE_TITLE = 1.3f
private const val TASK_LINE_BODY = 1.4f
private const val TASK_LINE_BREAK = '\n'
