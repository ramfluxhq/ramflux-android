// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.*
import org.ramflux.feature.agents.impl.R

@Composable
fun AgentsScreen(state: AgentsState, onAction: (AgentsAction) -> Unit, modifier: Modifier = Modifier, rooted: Boolean = false) {
    val theme = LocalRFTheme.current
    val title = stringResource(
        when (state.page) {
            AgentsPage.LIST -> R.string.agents_shell_title
            AgentsPage.PROFILE -> R.string.agents_profile
            AgentsPage.EDIT -> R.string.agents_edit
        }
    )
    Scaffold(modifier = modifier, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.fillMaxSize()) {
                if (rooted && state.page == AgentsPage.LIST) {
                    KitPageHeader(title, large = true, tag = "agents-header")
                } else if (rooted) {
                    KitPageHeader(title, onBack = { onAction(AgentsAction.Back) }, tag = "agents-header")
                } else {
                    val subtitle = state.account?.takeIf { it.isNotBlank() }
                        ?: if (state.loaded) stringResource(R.string.agents_account_fallback) else null
                    KitPageHeader(
                        title,
                        subtitle = subtitle,
                        onBack = { onAction(AgentsAction.Back) }
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                    LazyColumn(
                        Modifier.widthIn(max = theme.column_max.dp).fillMaxSize(),
                        contentPadding = PaddingValues(
                            top = theme.gap.dp,
                            bottom = theme.gap.dp + LocalKitFloatingBarClearance.current
                        ),
                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                    ) {
                        notices(state, onAction)
                        when (state.page) {
                            AgentsPage.LIST -> if (!state.accountRequired) list(state, onAction)
                            AgentsPage.PROFILE -> state.selected?.let { profile(it, state, onAction) }
                            AgentsPage.EDIT -> edit(state, onAction)
                        }
                    }
                }
            }
        }
    }
    state.review?.let { review -> Review(review, state, onAction) }
}

private fun LazyListScope.notices(state: AgentsState, onAction: (AgentsAction) -> Unit) {
    val initialBusy = state.busy && !state.loaded && state.selected == null && state.page != AgentsPage.LIST
    if (initialBusy) item("busy", contentType = "notice") { KitEmpty("loader-circle", stringResource(R.string.agents_loading), "") }
    state.notice?.let { item("notice", contentType = "notice") { Notice(it.render(), "agents-notice") } }
    // A failed first read is a centred failure with retry, never an empty directory or stuck skeleton.
    state.problem?.let { problem ->
        if (!state.loaded && !state.loading) {
            item("problem", contentType = "notice") {
                KitEmpty(
                    "circle-alert",
                    stringResource(R.string.agents_unavailable),
                    problem.render(),
                    action = stringResource(R.string.agents_try_again),
                    onAction = { onAction(AgentsAction.Refresh) },
                    tag = "agents-error",
                    actionTag = "agents-retry"
                )
            }
        } else if (state.loaded) {
            item("problem", contentType = "notice") {
                Notice(problem.render())
            }
        }
    }
    if (state.accountRequired) {
        item("account", contentType = "notice") {
            KitEmpty(
                "user-round",
                stringResource(R.string.agents_account),
                "",
                action = stringResource(R.string.agents_setup),
                onAction = { onAction(AgentsAction.SetupAccount) },
                tag = "agents-account"
            )
        }
    }
}

@Composable
private fun Notice(text: String, tag: String? = null) {
    val theme = LocalRFTheme.current
    KitTipBar(
        text = text,
        icon = "info",
        modifier = Modifier.padding(horizontal = theme.gap.dp),
        tag = tag
    )
}

/** MOB-D01 directory, D01E (no match), D20 (none yet) and D21 (list states). */
private fun LazyListScope.list(state: AgentsState, onAction: (AgentsAction) -> Unit) {
    state.pending?.let { pending ->
        item("pending:" + pending.id, contentType = "pending") {
            Box(Modifier.padding(horizontal = LocalRFTheme.current.gap.dp)) {
                KitApprovalCard(
                    requester = stringResource(R.string.agents_pending_requester),
                    status = pending.state.render(),
                    title = pending.name?.let { uiText(R.string.agents_pending_named, UiText.Untrusted(it)).render() }
                        ?: stringResource(R.string.agents_pending_title),
                    scopeLabel = stringResource(
                        if (pending.canDecide) R.string.agents_pending_scope_ready else R.string.agents_pending_scope
                    ),
                    scopeDetail = pendingScopeLines(pending).map { it.render() }.joinToString(LINE_BREAK.toString()),
                    decline = stringResource(R.string.agents_pending_decline),
                    approve = stringResource(R.string.agents_pending_approve),
                    onDecline = { onAction(AgentsAction.DeclinePending) },
                    onApprove = { onAction(AgentsAction.ApprovePending) },
                    result = pending.expiry?.let { uiText(R.string.agents_pending_expires, it).render() },
                    actions = pending.canDecide && !state.busy,
                    tag = "agents-pending"
                )
            }
        }
    }
    state.runApprovals.forEach { approval ->
        item("run-approval:" + approval.approvalId, contentType = "pending") {
            val requester = approval.agentLabel.takeIf { it.isNotBlank() }?.let { untrustedDisplay(it, UntrustedKind.Name) }
                ?: stringResource(R.string.agents_unnamed)
            val titleText = approval.tool.takeIf { it.isNotBlank() }?.let {
                stringResource(R.string.agents_run_approval_tool, untrustedDisplay(it, UntrustedKind.Excerpt))
            } ?: stringResource(R.string.agents_run_approval_heading)
            val detailText = approval.preview.takeIf { it.isNotBlank() }?.let { untrustedDisplay(it, UntrustedKind.Excerpt) }.orEmpty()
            Box(Modifier.padding(horizontal = LocalRFTheme.current.gap.dp)) {
                KitApprovalCard(
                    requester = requester,
                    status = stringResource(R.string.agents_pending_waiting),
                    title = titleText,
                    scopeLabel = stringResource(R.string.agents_run_approval_heading),
                    scopeDetail = detailText,
                    decline = stringResource(R.string.agents_run_approval_deny),
                    approve = stringResource(R.string.agents_run_approval_allow),
                    onDecline = { onAction(AgentsAction.DecideRunApproval(approval.approvalId, approved = false)) },
                    onApprove = { onAction(AgentsAction.DecideRunApproval(approval.approvalId, approved = true)) },
                    result = approval.expiresAt.takeIf { it.isNotBlank() }?.let {
                        stringResource(R.string.agents_pending_expires, untrustedDisplay(it, UntrustedKind.Excerpt))
                    },
                    actions = true,
                    tag = "agents-run-approval:" + approval.approvalId
                )
            }
        }
    }
    if (state.loaded && state.loadedCount == 0 && state.runApprovals.isEmpty() && state.problem == null) {
        item("empty", contentType = "notice") {
            // Placed as on the board: three parts of the free space above, seven below.
            Column(Modifier.fillParentMaxSize().padding(horizontal = LocalRFTheme.current.gap.dp)) {
                Spacer(Modifier.weight(EMPTY_ABOVE))
                KitEmpty(
                    "bot",
                    stringResource(R.string.agents_empty_title),
                    stringResource(R.string.agents_empty_body),
                    tag = "agents-empty"
                )
                KitTipBar(stringResource(R.string.agents_create_on_desktop), "monitor", tag = "agents-desktop")
                Spacer(Modifier.weight(EMPTY_BELOW))
            }
        }
        return
    }
    if (state.loaded && (state.loadedCount > 0 || state.query.isNotBlank())) {
        item("search", contentType = "search") {
            Box(Modifier.padding(horizontal = LocalRFTheme.current.gap.dp)) {
                KitSearchField(
                    state.query,
                    { onAction(AgentsAction.Query(it)) },
                    stringResource(R.string.agents_search),
                    tag = "agents-search"
                )
            }
        }
    }
    if (state.loading && !state.loaded) {
        items(SKELETON_ROWS, key = { "skeleton:$it" }, contentType = { "skeleton" }) { KitSkeletonRow(it, tag = "agents-skeleton") }
        return
    }
    if (state.loaded && state.rows.isEmpty() && state.query.isNotBlank()) {
        item("no-match", contentType = "notice") {
            KitEmpty(
                "search-x",
                stringResource(R.string.agents_no_match),
                stringResource(R.string.agents_no_match_body),
                tag = "agents-no-match"
            )
        }
    }
    if (state.query.isNotBlank() && (state.hasMore || state.hasBefore)) {
        item("loaded-only", contentType = "notice") { Notice(stringResource(R.string.agents_filter_loaded_only)) }
    }
    if (state.hasBefore) {
        item("before", contentType = "more") {
            // Rows before the window were dropped to bound memory; reaching the start reads them again.
            LaunchedEffect(state.rows.firstOrNull()?.id) { onAction(AgentsAction.More(forward = false)) }
            KitSkeletonRow(0)
        }
    }
    if (state.rows.isNotEmpty()) {
        item("agents-list", contentType = "agent") {
            val theme = LocalRFTheme.current
            KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
                state.rows.forEachIndexed { index, row ->
                    val displayName = row.name.ifBlank { stringResource(R.string.agents_unnamed) }
                    KitRow(
                        displayName,
                        { onAction(AgentsAction.Select(row.id)) },
                        value = agentRowValue(row).render(),
                        leading = { KitAvatar("", AVATAR, KitAvatarKind.Agent, icon = row.icon) },
                        trailing = KitRowTrailing.None,
                        divider = index < state.rows.lastIndex,
                        peer = row.name.isNotBlank(),
                        testTag = "agent:" + row.id
                    )
                }
            }
        }
    }
    if (state.hasMore) {
        item("more", contentType = "more") {
            LaunchedEffect(state.rows.lastOrNull()?.id) { onAction(AgentsAction.More()) }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                KitButton(
                    stringResource(R.string.agents_load_more),
                    { onAction(AgentsAction.More()) },
                    kind = KitButtonKind.Text,
                    size = KitButtonSize.Compact,
                    enabled = !state.loadingMore,
                    loading = state.loadingMore,
                    tag = "agents-more",
                    tagTarget = true
                )
            }
        }
    }
    if (state.loaded) item("desktop", contentType = "notice") { Notice(stringResource(R.string.agents_create_on_desktop)) }
}

/** MOB-D03: identity, the read-only access policy, and the actions this phone can take. */
private fun LazyListScope.profile(profile: AgentProfile, state: AgentsState, onAction: (AgentsAction) -> Unit) {
    item("identity", contentType = "identity") {
        val theme = LocalRFTheme.current
        KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
            Row(Modifier.fillMaxWidth().padding(theme.gap.dp), verticalAlignment = Alignment.CenterVertically) {
                KitAvatar("", PROFILE_AVATAR, KitAvatarKind.Agent, icon = profile.row.icon)
                Column(Modifier.padding(start = theme.gap.dp).weight(1f)) {
                    if (profile.row.name.isNotBlank()) {
                        UntrustedText(
                            profile.row.name,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.testTag("agent-name")
                        )
                    } else {
                        Text(
                            stringResource(R.string.agents_unnamed),
                            style = MaterialTheme.typography.titleLarge,
                            color = theme.text,
                            modifier = Modifier.testTag("agent-name")
                        )
                    }
                    Text(profile.row.status.render(), color = theme.secondary, modifier = Modifier.testTag("agent-status"))
                }
            }
        }
    }
    if (profile.row.responsibility.isNotBlank()) {
        item("responsibility", contentType = "body") {
            val theme = LocalRFTheme.current
            KitSectionCard(Modifier.padding(horizontal = theme.gap.dp), title = stringResource(R.string.agents_responsibility)) {
                Column(Modifier.padding(theme.gap.dp)) {
                    UntrustedText(profile.row.responsibility, kind = UntrustedKind.Excerpt)
                }
            }
        }
    }
    item("access", contentType = "rows") {
        val theme = LocalRFTheme.current
        Column(verticalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)) {
            KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
                KitRow(
                    stringResource(R.string.agents_role),
                    {},
                    value = profile.role.render(),
                    trailing = KitRowTrailing.None,
                    locked = true
                )
                KitRow(
                    stringResource(R.string.agents_access_dm),
                    {},
                    value = profile.directMessages.render(),
                    trailing = KitRowTrailing.None,
                    locked = true
                )
                KitRow(
                    stringResource(R.string.agents_access_groups),
                    {},
                    value = profile.groupInvitations.render(),
                    trailing = KitRowTrailing.None,
                    locked = true,
                    divider = false
                )
            }
            Notice(stringResource(R.string.agents_access_read_only))
        }
    }
    if (profile.row.active) {
        item("actions", contentType = "body") {
            val theme = LocalRFTheme.current
            Column(Modifier.padding(horizontal = theme.gap.dp), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            stringResource(R.string.agents_message),
                            { onAction(AgentsAction.Message) },
                            Modifier.fillMaxWidth(),
                            enabled = !state.busy,
                            tag = "agent-message"
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            stringResource(R.string.agents_edit),
                            { onAction(AgentsAction.Edit) },
                            Modifier.fillMaxWidth(),
                            KitButtonKind.Secondary,
                            enabled = !state.busy && !state.selectedSyncing,
                            tag = "agent-edit"
                        )
                    }
                }
                KitButton(
                    stringResource(R.string.agents_delete),
                    { onAction(AgentsAction.Delete) },
                    Modifier.fillMaxWidth(),
                    KitButtonKind.Destructive,
                    enabled = !state.busy,
                    tag = "agent-delete"
                )
                Notice(stringResource(R.string.agents_desktop_only_controls))
            }
        }
    }
}

/** MOB-D10: name and responsibility; the avatar is kept as stored. */
private fun LazyListScope.edit(state: AgentsState, onAction: (AgentsAction) -> Unit) {
    item("edit", contentType = "body") {
        val theme = LocalRFTheme.current
        Column(Modifier.padding(horizontal = theme.gap.dp), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitSectionCard {
                Column(Modifier.padding(theme.gap.dp), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    KitTextField(
                        state.name,
                        { onAction(AgentsAction.Name(it)) },
                        stringResource(R.string.agents_name),
                        error = state.nameIssue?.render(),
                        enabled = !state.busy,
                        tag = "agent-edit-name"
                    )
                    KitTextField(
                        state.responsibility,
                        { onAction(AgentsAction.Responsibility(it)) },
                        stringResource(R.string.agents_responsibility),
                        error = state.responsibilityIssue?.render(),
                        enabled = !state.busy,
                        tag = "agent-edit-responsibility"
                    )
                }
            }
            Notice(stringResource(R.string.agents_edit_sync))
            KitButton(
                stringResource(R.string.agents_save),
                { onAction(AgentsAction.Save) },
                Modifier.fillMaxWidth(),
                enabled = !state.busy && state.name.isNotBlank() && state.responsibility.isNotBlank(),
                loading = state.busy,
                tag = "agent-save"
            )
        }
    }
}

@Composable
private fun Review(review: AgentReview, state: AgentsState, onAction: (AgentsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_dialog)
    val accountDisplay = review.account.takeIf { it.isNotBlank() } ?: stringResource(R.string.agents_account_fallback)
    HostConfirmationDialog(onDismissRequest = { onAction(AgentsAction.Deny) }) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(theme.overlay)
                .border(DIALOG_STROKE.dp, theme.overlay_border, shape)
                .padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitSheetTitle(stringResource(R.string.agents_review))
            KitSheetBody(review.operation.render(), tone = theme.text)
            if (review.target.isNotBlank()) {
                UntrustedText(review.target, kind = UntrustedKind.Name)
            } else {
                KitSheetBody(stringResource(R.string.agents_unnamed), tone = theme.text)
            }
            KitSheetBody(review.explanation.render())
            KitSheetBody(stringResource(R.string.agents_review_account, accountDisplay))
            HostConfirmationActions(
                review,
                stringResource(R.string.agents_deny),
                stringResource(R.string.agents_confirm),
                stringResource(R.string.agents_confirm_accessibility, review.operation.render()),
                enabled = !state.busy,
                onDeny = { onAction(AgentsAction.Deny) },
                onConfirm = { onAction(AgentsAction.Confirm) }
            )
        }
    }
}

private fun agentRowValue(row: AgentRow): UiText = if (row.responsibility.isBlank()) {
    row.status
} else {
    uiText(R.string.agents_row_value, UiText.Untrusted(row.responsibility), row.status)
}

private fun pendingScopeLines(pending: PendingRow): List<UiText> = buildList {
    add(uiText(if (pending.canDecide) R.string.agents_pending_detail else R.string.agents_pending_blocked))
    pending.responsibility?.takeIf { it.isNotBlank() }?.let {
        add(uiText(R.string.agents_pending_detail_responsibility, UiText.Untrusted(it, UntrustedKind.Excerpt)))
    }
    pending.model?.takeIf { it.isNotBlank() }?.let {
        add(uiText(R.string.agents_pending_detail_model, UiText.Untrusted(it)))
    }
    pending.desktopDeviceId?.takeIf { it.isNotBlank() }?.let {
        add(uiText(R.string.agents_pending_detail_desktop, UiText.Code(it)))
    }
}

private const val SKELETON_ROWS = 4
private const val EMPTY_ABOVE = 3f
private const val EMPTY_BELOW = 7f
private const val DIALOG_STROKE = 1f
private const val LINE_BREAK = '\n'

/** MOB-D01 agent avatar (44 dp). */
private const val AVATAR = 44f
private const val PROFILE_AVATAR = 56f
