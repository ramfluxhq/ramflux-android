// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.MlsGroupRole
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.feature.mlsgroups.impl.R

private const val PREFETCH = 20

private data class RoleSection(val role: MlsGroupRole, val members: List<MlsMemberUi>)

private fun sections(rows: List<MlsMemberUi>): List<RoleSection> {
    val owners = rows.filter { it.role == MlsGroupRole.OWNER }
    val admins = rows.filter { it.role == MlsGroupRole.ADMIN }
    val members = rows.filter { it.role != MlsGroupRole.OWNER && it.role != MlsGroupRole.ADMIN }
    return buildList {
        if (owners.isNotEmpty()) add(RoleSection(MlsGroupRole.OWNER, owners))
        if (admins.isNotEmpty()) add(RoleSection(MlsGroupRole.ADMIN, admins))
        if (members.isNotEmpty()) add(RoleSection(MlsGroupRole.MEMBER, members))
    }
}

/**
 * The member list: virtualized, role headers over the loaded rows, the AI marker from the SDK flag, "You", "Unnamed person"
 * for a missing name (never the anchor), the device count, search over the loaded rows and the error row with "Try again". An
 * account that is out of the group sees only that notice: no rows, no search, no further page.
 */
@Composable
fun MlsMembersScreen(state: MlsMembersUi, onAction: (MlsMembersAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val grouped = remember(state.rows) { sections(state.rows) }
    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - PREFETCH
        }
    }
    LaunchedEffect(nearEnd, state.rows.size, state.loading) {
        // A failed page loads again only on the explicit "Try again" tap.
        if (nearEnd && state.hasMore && !state.loading && state.failure == null && state.rows.isNotEmpty()) {
            onAction(
                MlsMembersAction.LoadMore
            )
        }
    }
    val indexOf = remember(state.rows) { state.rows.mapIndexed { index, row -> row.anchor to index }.toMap() }
    androidx.compose.foundation.layout.Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_members_title),
                onBack = { onAction(MlsMembersAction.Back) },
                tag = "mls-members-header"
            )
            state.removal?.let { MlsRemovalNotice(it, Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp)) }
            state.pendingExpired?.let { sent ->
                // The one action re-reads the list once; the notice goes with that tap, or when the person's row changes.
                KitTipBar(
                    sentText(sent),
                    "info",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    action = stringResource(R.string.group_member_sent_refresh),
                    onAction = { onAction(MlsMembersAction.RefreshSent) },
                    tag = "mls-member-sent-not-shown"
                )
            }
            state.done?.let { done ->
                KitTipBar(
                    doneText(done),
                    "circle-check",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    action = stringResource(R.string.group_join_close),
                    onAction = { onAction(MlsMembersAction.DismissDone) },
                    tag = "mls-member-done"
                )
            }
            if (state.removal == null) MembersBody(state, grouped, listState, indexOf, onAction)
        }
        state.menuAnchor?.let { anchor ->
            state.rows.firstOrNull { it.anchor == anchor }?.let { MlsMemberMenu(it, state, onAction) }
        }
        state.confirm?.let { MlsMemberConfirm(it, state.groupName, onAction) }
        state.resetAgent?.let { target ->
            val name = target.display?.let { Bidi.isolate(it.take(NAME_DISPLAY), UntrustedKind.Name) }
                ?: stringResource(R.string.group_member_unnamed)
            KitConfirmDialog(
                stringResource(R.string.group_agent_reset_title, name),
                stringResource(R.string.group_agent_reset_body, name),
                stringResource(R.string.group_agent_reset_confirm),
                stringResource(R.string.group_invite_cancel),
                onConfirm = { onAction(MlsMembersAction.ConfirmResetAgent) },
                onDismiss = { onAction(MlsMembersAction.CancelResetAgent) },
                tag = "mls-agent-reset-confirm",
                destructive = true
            )
        }
    }
}

/** The search, the action refusal and the list of a member of the group. */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.MembersBody(
    state: MlsMembersUi,
    grouped: List<RoleSection>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    indexOf: Map<String, Int>,
    onAction: (MlsMembersAction) -> Unit
) {
    val theme = LocalRFTheme.current
    KitSearchField(
        state.query,
        { onAction(MlsMembersAction.Search(it)) },
        stringResource(R.string.group_members_search),
        Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
        tag = "mls-members-search"
    )
    state.actionFailure?.let {
        KitMeta(
            failureText(it, adminAction = true),
            Modifier.padding(horizontal = theme.gap.dp),
            tone = theme.danger,
            tag = "mls-member-action-error"
        )
    }
    state.searchProgress?.let { (loaded, total) ->
        KitMeta(
            stringResource(R.string.group_members_loading_all, loaded, total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
            Modifier.padding(horizontal = theme.gap.dp),
            tag = "mls-members-progress"
        )
    }
    when {
        !state.loaded && state.loading -> Column(Modifier.fillMaxWidth().padding(theme.gap.dp)) {
            KitSectionCard {
                repeat(SKELETON_ROWS) { KitSkeletonRow(it) }
            }
        }
        !state.loaded && state.failure != null -> ErrorRow(state, onAction)
        state.loaded && state.rows.isEmpty() && state.query.isNotBlank() -> KitEmpty(
            "search-x",
            stringResource(R.string.group_members_no_results),
            "",
            Modifier.testTag("mls-members-empty")
        )
        else -> LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag("mls-members-list"),
            state = listState,
            contentPadding = PaddingValues(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            items(grouped, key = { "section:" + it.role.name }, contentType = { "section" }) { section ->
                val title = when (section.role) {
                    MlsGroupRole.OWNER -> stringResource(R.string.group_members_section_owner)
                    MlsGroupRole.ADMIN -> stringResource(R.string.group_members_section_admins)
                    else -> stringResource(R.string.group_members_section_members)
                }
                KitSectionCard(title = title) {
                    section.members.forEachIndexed { idx, member ->
                        MemberRow(
                            member,
                            indexOf[member.anchor] ?: 0,
                            divider = idx < section.members.lastIndex,
                            onAction = onAction
                        )
                    }
                }
            }
            if (state.failure != null) item(key = "error") { ErrorRow(state, onAction) }
            state.details?.let { details -> item(key = "details") { TechnicalDetails(details) } }
        }
    }
}

@Composable
private fun MemberRow(row: MlsMemberUi, index: Int, divider: Boolean, onAction: (MlsMembersAction) -> Unit) {
    val devices = row.devices.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val deviceText = if (devices > 0) pluralStringResource(R.plurals.group_members_devices, devices, devices) else null
    val updating = if (row.updating) stringResource(R.string.group_member_action_updating) else null
    val value = dotted(
        listOfNotNull(if (row.me) stringResource(R.string.group_members_you) else null, updating ?: deviceText)
    ).ifEmpty { null }
    val label = row.display ?: stringResource(R.string.group_member_unnamed)
    val canAct = row.actions.isNotEmpty() && !row.updating
    KitRow(
        label = label,
        onClick = { if (canAct) onAction(MlsMembersAction.OpenMenu(row.anchor)) },
        leading = {
            KitAvatar(label.take(1), AVATAR_ROW, if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person)
        },
        value = value,
        trailing = if (canAct) KitRowTrailing.Chevron else KitRowTrailing.None,
        trailingContent = if (row.canResetAgent) {
            {
                KitButton(
                    stringResource(R.string.group_agent_reset_button),
                    { onAction(MlsMembersAction.AskResetAgent(row.anchor, row.display)) },
                    kind = KitButtonKind.Secondary,
                    size = KitButtonSize.Compact,
                    tag = "mls-agent-reset-" + row.anchor
                )
            }
        } else {
            null
        },
        chevronWithTrailing = row.canResetAgent && canAct,
        peer = row.display != null,
        ai = row.ai,
        divider = divider,
        testTag = if (canAct) "mls-member-menu-$index" else "mls-member-row"
    )
}

/** The group evidence, collapsed at the bottom of the list: host node, size tier and the latest position, nothing else. */
@Composable
private fun TechnicalDetails(details: MlsDetailsUi) {
    val theme = LocalRFTheme.current
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = theme.gap.dp).testTag("mls-members-details")) {
        KitRow(
            stringResource(R.string.group_members_details),
            { open = !open },
            trailing = KitRowTrailing.None,
            value = null,
            divider = false,
            testTag = "mls-members-details-toggle"
        )
        if (open) {
            details.hostNode?.takeIf { it.isNotBlank() }?.let {
                DetailRow(stringResource(R.string.group_members_details_host), it.take(NODE_DISPLAY), "mls-members-details-host")
            }
            if (details.tier > 0) {
                DetailRow(stringResource(R.string.group_members_details_tier), details.tier.toString(), "mls-members-details-tier")
            }
            DetailRow(
                stringResource(R.string.group_members_details_position),
                details.latestPosition.toString(),
                "mls-members-details-position"
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, tag: String) {
    KitRow(label, {}, value = value, trailing = KitRowTrailing.None, divider = false, testTag = tag)
}

@Composable
private fun ErrorRow(state: MlsMembersUi, onAction: (MlsMembersAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(Modifier.fillMaxWidth().padding(theme.gap.dp).testTag("mls-members-error")) {
        KitTipBar(
            state.failure?.let { failureText(it) } ?: stringResource(R.string.group_members_page_error),
            "circle-alert",
            // "Try again" cannot help a version that has no groups.
            action = if (state.failure?.unavailable == true) null else stringResource(R.string.group_members_retry),
            onAction = { onAction(MlsMembersAction.Retry) },
            tag = "mls-members-retry"
        )
    }
}

/** The sent notice of an expired wait, naming the person the change was for (peer data, isolated) when it had one. */
@Composable
private fun sentText(sent: MlsMemberSentUi): String {
    if (sent.target == null) return stringResource(R.string.group_member_sent_not_shown)
    val name = sent.display?.let { Bidi.isolate(it.take(NAME_DISPLAY), UntrustedKind.Name) }
        ?: stringResource(R.string.group_member_unnamed)
    return stringResource(R.string.group_member_sent_not_shown_for, name)
}

/** The line that confirms a completed member action, with the person's name (peer data, isolated). */
@Composable
private fun doneText(done: MlsMemberDoneUi): String {
    val name = done.display?.let { Bidi.isolate(it.take(NAME_DISPLAY), UntrustedKind.Name) }
        ?: stringResource(R.string.group_member_unnamed)
    return when (done.kind) {
        MlsMemberActionKind.REMOVE -> stringResource(R.string.group_member_done_removed, name)
        MlsMemberActionKind.BAN -> stringResource(R.string.group_member_done_banned, name)
        MlsMemberActionKind.MAKE_ADMIN -> stringResource(R.string.group_member_done_admin, name)
        MlsMemberActionKind.MAKE_MEMBER -> stringResource(R.string.group_member_done_member, name)
        MlsMemberActionKind.BLOCK_LOCAL -> stringResource(R.string.group_member_done_blocked, name)
    }
}

private const val HALF = .5f
private const val AVATAR_ROW = 36f
private const val SKELETON_ROWS = 4
private const val NODE_DISPLAY = 128
private const val NAME_DISPLAY = 64
