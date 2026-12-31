// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitHeaderAction
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LocalKitFloatingBarClearance
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.untrustedDisplay
import org.ramflux.feature.mlsgroups.impl.R

private const val PREFETCH = 10
private const val AVATAR = 44f
private const val ROW_MIN_HEIGHT = 72f
private const val ROW_GAP = 12f
private const val LINE_TITLE = 1.3f
private const val LINE_META = 1.35f
private const val BADGE_HEIGHT = 20f
private const val BADGE_RADIUS = 10f
private const val BADGE_PAD_H = 8f
private const val PIN_ICON_SIZE = 14f

/**
 * The MLS groups list: loading, offline, error with retry, empty (New group, Join with a link), the pending-join rows and the
 * groups, with the next page read within 10 rows of the end. Names and previews are peer data and go through the Kit's
 * untrusted-text rules. Joining happens in the sheet over this screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MlsGroupsScreen(
    state: MlsGroupsState,
    onAction: (MlsGroupsAction) -> Unit,
    links: MlsLinkActions,
    modifier: Modifier = Modifier,
    rooted: Boolean = false
) {
    val theme = LocalRFTheme.current
    val appLockCovered = LocalAppLockCovered.current
    LaunchedEffect(appLockCovered) {
        if (appLockCovered) {
            if (state.menuGroup != null) onAction(MlsGroupsAction.DismissRowMenu)
            if (state.confirmDeleteGroup != null) onAction(MlsGroupsAction.DismissDeleteGroup)
        }
    }
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            val createLabel = stringResource(R.string.group_list_create)
            val joinLabel = stringResource(R.string.group_list_join)
            KitPageHeader(
                stringResource(R.string.group_list_title),
                large = rooted,
                onBack = if (rooted) null else ({ onAction(MlsGroupsAction.Back) }),
                actions = listOf(
                    KitHeaderAction("plus", createLabel, tag = "mls-group-create") { onAction(MlsGroupsAction.NewGroup) },
                    KitHeaderAction("link", joinLabel, tag = "mls-join-open") { onAction(MlsGroupsAction.OpenJoin) }
                ),
                tag = "mls-groups-header"
            )
            PullToRefreshBox(
                isRefreshing = state.loading && state.rows.isNotEmpty(),
                onRefresh = { onAction(MlsGroupsAction.Refresh) },
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                Body(state, onAction)
            }
        }
        state.join?.let { MlsJoinSheet(it, onAction, links) }
        if (state.confirmCancelRequestId != null) {
            ConfirmPanel(
                stringResource(R.string.group_join_cancel_title),
                stringResource(R.string.group_join_cancel_body),
                stringResource(R.string.group_join_cancel),
                stringResource(R.string.group_invite_cancel),
                { onAction(MlsGroupsAction.ConfirmCancelPending) },
                { onAction(MlsGroupsAction.DismissCancelPending) },
                "mls-join-cancel-confirm"
            )
        }
        state.menuGroup?.let { target ->
            MlsGroupRowActionSheet(target, onAction)
        }
        state.confirmDeleteGroup?.let {
            KitConfirmDialog(
                title = stringResource(R.string.group_conversation_delete_title),
                body = stringResource(R.string.group_conversation_delete_body),
                confirm = stringResource(R.string.group_conversation_delete),
                dismiss = stringResource(R.string.group_invite_cancel),
                onConfirm = { onAction(MlsGroupsAction.ConfirmDeleteGroup) },
                onDismiss = { onAction(MlsGroupsAction.DismissDeleteGroup) },
                tag = "mls-group-delete-confirm",
                destructive = true,
                busy = state.deletingGroup
            )
        }
    }
}

@Composable
private fun MlsGroupRowActionSheet(target: MlsGroupRowUi, onAction: (MlsGroupsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val pinLabel = stringResource(
        if (target.pinned) R.string.group_conversation_unpin else R.string.group_conversation_pin
    )
    val pinIcon = if (target.pinned) "pin-off" else "pin"
    val pinTag = if (target.pinned) "mls-group-action-unpin" else "mls-group-action-pin"
    KitModalSheet(
        onDismissRequest = { onAction(MlsGroupsAction.DismissRowMenu) },
        tag = "mls-group-actions-sheet",
        title = untrustedDisplay(target.name, UntrustedKind.Name)
    ) {
        KitRow(
            label = pinLabel,
            onClick = { onAction(MlsGroupsAction.PinGroup(target.id, !target.pinned)) },
            icon = pinIcon,
            trailing = KitRowTrailing.None,
            divider = true,
            testTag = pinTag
        )
        KitRow(
            label = stringResource(R.string.group_conversation_archive),
            onClick = { onAction(MlsGroupsAction.ArchiveGroup(target.id)) },
            icon = "archive",
            trailing = KitRowTrailing.None,
            divider = true,
            testTag = "mls-group-action-archive"
        )
        KitRow(
            label = stringResource(R.string.group_conversation_hide),
            onClick = { onAction(MlsGroupsAction.HideGroup(target.id)) },
            icon = "eye-off",
            trailing = KitRowTrailing.None,
            divider = true,
            testTag = "mls-group-action-hide"
        )
        KitRow(
            label = stringResource(R.string.group_conversation_delete),
            onClick = { onAction(MlsGroupsAction.AskDeleteGroup(target.id)) },
            icon = "trash-2",
            trailing = KitRowTrailing.None,
            divider = false,
            labelTone = theme.danger,
            testTag = "mls-group-action-delete"
        )
        KitButton(
            stringResource(R.string.group_invite_cancel),
            { onAction(MlsGroupsAction.DismissRowMenu) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Secondary,
            tag = "mls-group-action-cancel"
        )
    }
}

@Composable
private fun Body(state: MlsGroupsState, onAction: (MlsGroupsAction) -> Unit) {
    val failure = state.failure
    when {
        state.rows.isEmpty() && state.pending.isEmpty() && !state.loaded && failure == null ->
            KitEmpty("loader-circle", stringResource(R.string.group_list_loading), "", Modifier.testTag("mls-group-loading"))
        state.rows.isEmpty() && failure != null && failure.isSyncingRefusal ->
            KitEmpty("loader-circle", stringResource(R.string.group_state_syncing), "", Modifier.testTag("mls-group-syncing"))
        state.rows.isEmpty() && failure != null -> {
            val offline = failure.code == "host_unreachable"
            val busy = failure.isBackpressure
            val text = when {
                failure.unavailable -> stringResource(R.string.group_error_unavailable)
                offline -> stringResource(R.string.group_list_offline)
                busy -> stringResource(org.ramflux.core.designsystem.R.string.failure_sync_busy_title)
                else -> stringResource(R.string.group_list_error)
            }
            val body = if (busy) stringResource(org.ramflux.core.designsystem.R.string.failure_sync_busy) else ""
            KitEmpty(
                when {
                    offline -> "cloud-off"
                    busy -> "refresh-cw"
                    else -> "circle-alert"
                },
                text,
                body,
                Modifier.testTag("mls-group-error"),
                action = if (failure.unavailable) null else stringResource(R.string.group_list_retry),
                onAction = if (failure.unavailable) null else ({ onAction(MlsGroupsAction.Refresh) }),
                tag = "mls-group-retry"
            )
        }
        state.rows.isEmpty() && state.pending.isEmpty() && state.loaded -> {
            val theme = LocalRFTheme.current
            Column(
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
            ) {
                KitEmpty(
                    "users",
                    stringResource(R.string.group_list_empty),
                    "",
                    Modifier.testTag("mls-group-empty"),
                    action = stringResource(R.string.group_list_create),
                    onAction = { onAction(MlsGroupsAction.NewGroup) },
                    tag = "mls-group-empty-create"
                )
                KitButton(
                    stringResource(R.string.group_list_join),
                    { onAction(MlsGroupsAction.OpenJoin) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    tag = "mls-group-empty-join"
                )
            }
        }
        else -> GroupList(state, onAction)
    }
}

@Composable
private fun GroupList(state: MlsGroupsState, onAction: (MlsGroupsAction) -> Unit) {
    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - PREFETCH
        }
    }
    LaunchedEffect(nearEnd, state.rows.size, state.loadingMore) {
        if (nearEnd && state.rows.isNotEmpty() && !state.loadingMore && !state.loading) onAction(MlsGroupsAction.LoadMore)
    }
    val theme = LocalRFTheme.current
    LazyColumn(
        Modifier.fillMaxSize().testTag("mls-group-list"),
        state = listState,
        contentPadding = PaddingValues(bottom = LocalKitFloatingBarClearance.current)
    ) {
        items(state.pending, key = { "pending:" + it.requestId }) {
            androidx.compose.foundation.layout.Column {
                KitTipBar(
                    stringResource(R.string.group_join_pending_row),
                    "clock-3",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    tag = "mls-join-pending-row"
                )
                if (it.reason == org.ramflux.data.MlsGroupPendingReason.AWAITING_MEMBER_ONLINE) {
                    KitMeta(
                        stringResource(R.string.group_join_pending_online_note),
                        Modifier.padding(horizontal = theme.gap.dp),
                        tag = "mls-join-pending-online-note"
                    )
                }
                KitButton(
                    stringResource(R.string.group_join_cancel),
                    { onAction(MlsGroupsAction.AskCancelPending(it.requestId)) },
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * .25f).dp),
                    kind = KitButtonKind.Secondary,
                    tag = "mls-join-cancel-" + it.requestId
                )
            }
        }
        items(state.rows, key = { it.id }, contentType = { "group" }) { row ->
            MlsGroupListRow(row, onAction)
        }
        if (state.loadingMore) {
            item(key = "more") {
                KitMeta(stringResource(R.string.group_list_loading), Modifier.fillMaxWidth().padding(theme.gap.dp), centered = true)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MlsGroupListRow(row: MlsGroupRowUi, onAction: (MlsGroupsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val interaction = remember { MutableInteractionSource() }
    val hasUnread = row.unread > 0L
    val time = activityText(row.lastActivityAt)
    val membersText = pluralStringResource(R.plurals.group_list_members, row.members.toCount(), row.members.toCount())
    val agentsText = if (row.agents > 0L) {
        pluralStringResource(R.plurals.group_list_agents, row.agents.toCount(), row.agents.toCount())
    } else {
        null
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_MIN_HEIGHT.dp)
            .combinedClickable(
                interactionSource = interaction,
                indication = ripple(bounded = true, color = theme.primary),
                role = Role.Button,
                onClick = { onAction(MlsGroupsAction.OpenGroup(row.id, row.name)) },
                onLongClick = { onAction(MlsGroupsAction.OpenRowMenu(row.id)) }
            )
            .testTag("mls-group-row-" + row.id)
            .padding(start = theme.gap.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP.dp)
    ) {
        MlsGroupAvatarImage(row.avatarPath, row.name, AVATAR, tag = "mls-group-avatar-" + row.id, avatarId = row.avatarId)
        Column(Modifier.weight(1f)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(end = theme.gap.dp, top = (theme.gap * HALF).dp, bottom = (theme.gap * HALF).dp),
                verticalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                ) {
                    KitText(
                        untrustedDisplay(row.name, UntrustedKind.Excerpt),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            theme.size_mobile_body,
                            if (hasUnread) FontWeight.Bold else FontWeight.SemiBold,
                            theme.text,
                            LINE_TITLE
                        ).copy(textDirection = TextDirection.Content)
                    )
                    if (row.pinned) {
                        KitIcon("pin", PIN_ICON_SIZE, theme.secondary, Modifier.testTag("mls-row-pin-" + row.id))
                    }
                    if (time.isNotEmpty()) {
                        KitMeta(time)
                    }
                }
                if (row.syncing) {
                    KitMeta(stringResource(R.string.group_state_syncing), tag = "mls-row-syncing-" + row.id)
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                    ) {
                        KitMeta(membersText)
                        if (agentsText != null) {
                            KitAiMarker(Modifier.testTag("mls-row-ai-" + row.id))
                            KitMeta(agentsText)
                        }
                    }
                    val snippet = row.snippet?.takeIf { it.isNotBlank() }
                    val attachmentLabel = when {
                        snippet != null -> null
                        row.voiceNotePreview -> if (row.voiceNoteDuration != null) {
                            stringResource(R.string.group_list_voice_message_duration, row.voiceNoteDuration)
                        } else {
                            stringResource(R.string.group_list_voice_message)
                        }
                        row.attachmentPreview -> stringResource(R.string.group_list_attachment)
                        else -> null
                    }
                    if (snippet != null || attachmentLabel != null) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                        ) {
                            KitText(
                                snippet?.let { untrustedDisplay(it, UntrustedKind.Excerpt) } ?: attachmentLabel.orEmpty(),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = kitStyle(
                                    theme.size_secondary,
                                    if (hasUnread) FontWeight.Medium else FontWeight.Normal,
                                    if (hasUnread) theme.text else theme.secondary,
                                    LINE_META
                                ).copy(textDirection = TextDirection.Content)
                            )
                            if (hasUnread) UnreadBadge(row.unread.toString())
                        }
                    } else if (hasUnread) {
                        UnreadBadge(row.unread.toString())
                    }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = theme.line)
        }
    }
}

@Composable
private fun UnreadBadge(text: String) {
    val theme = LocalRFTheme.current
    Box(
        Modifier
            .heightIn(min = BADGE_HEIGHT.dp)
            .widthIn(min = BADGE_HEIGHT.dp)
            .clip(RoundedCornerShape(BADGE_RADIUS.dp))
            .background(theme.badge)
            .padding(horizontal = BADGE_PAD_H.dp),
        contentAlignment = Alignment.Center
    ) {
        KitText(
            text,
            style = kitStyle(theme.size_mobile_caption, FontWeight.SemiBold, theme.on_badge, LINE_TITLE)
        )
    }
}

private fun Long.toCount(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private const val HALF = .5f
private const val QUARTER = .25f
