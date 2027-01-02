// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.annotation.VisibleForTesting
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
import org.ramflux.designsystem.kit.KitDisclosureRow
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitStatusPill
import org.ramflux.designsystem.kit.KitStatusTone
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitMonoStyle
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
    // Rule 2.4-6: a compact white card with a soft hairline; a one-step tool call must not outweigh the conversation.
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Column(
            Modifier
                .widthIn(max = cap)
                .fillMaxWidth()
                .border(TASK_HAIRLINE.dp, theme.line_soft, cardShape)
                .background(theme.surface_white, cardShape)
                .testTag("chat-task-" + task.id)
                .padding(horizontal = TASK_PAD_H.dp, vertical = TASK_PAD_V.dp),
            verticalArrangement = Arrangement.spacedBy((gap * TASK_SECTION_GAP).dp)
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
                    TaskResultSection(result, expanded = item.expanded)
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
                                size = KitButtonSize.Card,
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
                                size = KitButtonSize.Card,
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
                        kind = KitButtonKind.DestructiveTonal,
                        size = KitButtonSize.Card,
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
    // Header row: tool icon, the title (tool names in mono) and a status pill in the state's tone.
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitIcon(if (state == TASK_STATE_PROPOSED) "list-checks" else "wrench", TASK_ICON, theme.secondary)
        Box(Modifier.weight(1f)) {
            if (title.isNotBlank()) {
                UntrustedText(
                    value = title,
                    kind = UntrustedKind.Name,
                    style = if (looksLikeToolName(title)) {
                        kitMonoStyle(theme.size_button, theme.text, FontWeight.SemiBold, TASK_LINE_TITLE)
                    } else {
                        kitStyle(theme.size_button, FontWeight.SemiBold, theme.text, TASK_LINE_TITLE)
                    }
                )
            } else {
                KitText(
                    text = stringResource(R.string.chat_task_untitled),
                    style = kitStyle(theme.size_button, FontWeight.SemiBold, theme.text, TASK_LINE_TITLE)
                )
            }
        }
        KitStatusPill(taskStateLabel(state), taskStateTone(state), tag = "chat-task-state")
    }
}

/** A title that is an identifier (`shell`, `web.fetch`, `fs/read`) is a tool name and is set in mono. */
internal fun looksLikeToolName(title: String): Boolean {
    val trimmed = title.trim()
    return trimmed.isNotEmpty() &&
        trimmed.length <= TOOL_NAME_MAX &&
        trimmed.all { (it.isLetterOrDigit() && it.code < ASCII_LIMIT) || it in TOOL_NAME_PUNCTUATION }
}

internal fun taskStateTone(state: String): KitStatusTone = when (state) {
    "done", "completed" -> KitStatusTone.Success
    "needs_me", "proposed" -> KitStatusTone.Warning
    "failed" -> KitStatusTone.Danger
    else -> KitStatusTone.Neutral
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
            // A left-aligned disclosure row, not a centred button (R5).
            KitDisclosureRow(
                label = if (expanded) {
                    stringResource(R.string.chat_task_hide_steps)
                } else {
                    uiText(R.string.chat_task_show_steps, UiText.Number(steps.size.toLong())).render()
                },
                expanded = expanded,
                onClick = { onAction(ChatAction.TaskToggleSteps(taskId)) },
                tag = "chat-task-toggle-steps"
            )
        }
    }
}

/** True when a task result fits cleanly on one compact horizontal row instead of a tall stacked block. */
@VisibleForTesting
fun isCompactSingleLineResult(result: String, expanded: Boolean): Boolean {
    if (expanded) return false
    val trimmed = result.trim()
    return trimmed.isNotEmpty() && trimmed.indexOf(TASK_LINE_BREAK) < 0 && trimmed.length <= RESULT_INLINE_MAX_CHARS
}

@Composable
private fun TaskResultSection(result: String, expanded: Boolean) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val blockShape = RoundedCornerShape(theme.radius_md.dp)
    if (isCompactSingleLineResult(result, expanded)) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(theme.surface, blockShape)
                .testTag("chat-task-result")
                .padding(horizontal = (gap * TASK_HALF).dp, vertical = (gap * TASK_RESULT_INLINE_PAD_V).dp),
            horizontalArrangement = Arrangement.spacedBy((gap * TASK_HALF).dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KitText(
                text = stringResource(R.string.chat_task_result_label),
                style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.secondary, TASK_LINE_TITLE),
                maxLines = 1
            )
            UntrustedText(
                value = result.trim(),
                kind = UntrustedKind.Excerpt,
                style = kitMonoStyle(theme.size_meta, theme.text, line = TASK_LINE_TITLE),
                maxLines = 1
            )
        }
        return
    }
    // Multi-line or long results stay stacked as a mono block, capped until expanded.
    Column(
        Modifier
            .fillMaxWidth()
            .background(theme.surface, blockShape)
            .testTag("chat-task-result")
            .padding(horizontal = (gap * TASK_HALF).dp, vertical = (gap * TASK_THIRD).dp),
        verticalArrangement = Arrangement.spacedBy((gap * TASK_EIGHTH).dp)
    ) {
        KitText(
            text = stringResource(R.string.chat_task_result_label),
            style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.secondary, TASK_LINE_TITLE)
        )
        UntrustedText(
            value = result,
            kind = UntrustedKind.Excerpt,
            style = kitMonoStyle(theme.size_meta, theme.text, line = TASK_LINE_BODY),
            maxLines = if (expanded) Int.MAX_VALUE else RESULT_COLLAPSED_LINES
        )
    }
}

@Composable
private fun TaskApprovalBlock(taskId: String, approval: TaskPermission, busy: Boolean, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val blockShape = RoundedCornerShape(theme.radius_md.dp)
    Column(
        Modifier
            .fillMaxWidth()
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
            KitStatusPill(approvalStatusLabel(approval.status), approvalStatusTone(approval.status))
        }
        displayApprovalField(approval.tool)?.let { tool ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_tool), tool, UntrustedKind.Name, mono = true)
        }
        displayApprovalField(approval.server)?.let { server ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_server), server, UntrustedKind.Name)
        }
        displayApprovalField(approval.scope)?.let { scope ->
            ApprovalFieldRow(stringResource(R.string.chat_task_approval_scope), scope, UntrustedKind.Excerpt, mono = true)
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
                            size = KitButtonSize.Card,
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
                            size = KitButtonSize.Card,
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
                    size = KitButtonSize.Card,
                    enabled = !busy,
                    tag = "chat-task-approval-deny",
                    tagTarget = true
                )
            }
        }
    }
}

@Composable
private fun ApprovalFieldRow(label: String, value: String, kind: UntrustedKind, mono: Boolean = false) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    Column(verticalArrangement = Arrangement.spacedBy((gap * TASK_EIGHTH).dp)) {
        KitText(
            text = label,
            style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.secondary, TASK_LINE_TITLE)
        )
        UntrustedText(
            value = value,
            kind = kind,
            style = if (mono) {
                kitMonoStyle(theme.size_meta, theme.text, line = TASK_LINE_BODY)
            } else {
                kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, TASK_LINE_BODY)
            }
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

internal fun approvalStatusTone(status: String?): KitStatusTone = when (status) {
    "pending", "approval_required" -> KitStatusTone.Warning
    "approved", "granted" -> KitStatusTone.Success
    "denied", "rejected" -> KitStatusTone.Danger
    else -> KitStatusTone.Neutral
}

private fun displayApprovalField(value: String?): String? = value
    ?.trim()
    ?.takeIf { it.isNotEmpty() && it != PRX_BRIDGE_SERVER_ID && it != PRX_BRIDGE_TOOL_NAME }

private const val PRX_BRIDGE_SERVER_ID = "ramflux-prx-bridge"
private const val PRX_BRIDGE_TOOL_NAME = "prx_pending_approval"
private const val TASK_STATE_PROPOSED = "proposed"
private val ACTIVE_STEP_STATES = setOf("running", "needs_me", "failed")
private const val TASK_HALF = 0.5f
private const val TASK_SECTION_GAP = 0.375f
private const val TASK_QUARTER = 0.25f
private const val TASK_EIGHTH = 0.125f
private const val TASK_RESULT_INLINE_PAD_V = 0.3125f
private const val TASK_LINE_TITLE = 1.3f
private const val TASK_LINE_BODY = 1.4f
private const val TASK_LINE_BREAK = '\n'
private const val TASK_THIRD = 0.375f
private const val TASK_PAD_H = 12f
private const val TASK_PAD_V = 10f
private const val TASK_HAIRLINE = 0.75f
private const val TASK_ICON = 16f
private const val RESULT_COLLAPSED_LINES = 4
private const val RESULT_INLINE_MAX_CHARS = 40
private const val TOOL_NAME_MAX = 48
private const val ASCII_LIMIT = 128
private const val TOOL_NAME_PUNCTUATION = "_.:/-"
