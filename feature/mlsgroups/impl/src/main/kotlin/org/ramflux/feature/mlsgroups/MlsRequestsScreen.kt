// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsRequestPhase
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.feature.mlsgroups.impl.R

private const val PREFETCH = 20
private const val AVATAR_ROW = 36f
private const val SKELETON_ROWS = 4

/**
 * The join requests of an approval group, oldest first: virtualized cards with requester avatars,
 * AI markers, timestamps, Approve and Decline confirmations, skeleton loading, and Kit empty states.
 */
@Composable
fun MlsRequestsScreen(state: MlsRequestsUi, onAction: (MlsRequestsAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - PREFETCH
        }
    }
    LaunchedEffect(nearEnd, state.rows.size, state.loadingMore) {
        // A failed page loads again only on the explicit "Try again" tap.
        if (nearEnd && state.hasMore && !state.loadingMore && !state.loading && state.pageFailure == null && state.rows.isNotEmpty()) {
            onAction(MlsRequestsAction.LoadMore)
        }
    }
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_requests_title),
                onBack = { onAction(MlsRequestsAction.Back) },
                tag = "mls-requests-header"
            )
            if (state.goneNotice) {
                KitTipBar(
                    stringResource(R.string.group_error_request_not_found),
                    "circle-alert",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    action = stringResource(R.string.group_join_close),
                    onAction = { onAction(MlsRequestsAction.DismissNotice) },
                    tag = "mls-requests-gone"
                )
            }
            if (state.busy) {
                KitMeta(
                    stringResource(R.string.group_member_action_busy),
                    Modifier.padding(horizontal = theme.gap.dp),
                    tag = "mls-requests-busy"
                )
            }
            // The pace holds Approve on every row. The row whose approval was refused says why in that row; the page line says it for
            // every other row whose Approve is greyed for the same reason.
            if (state.paced && state.rows.any { !it.expired && it.phase == MlsRequestPhase.IDLE && it.failure?.code != "paced" }) {
                KitMeta(
                    failureText(MlsFailure("paced", state.pacedUntil)),
                    Modifier.padding(horizontal = theme.gap.dp),
                    tone = theme.danger,
                    tag = "mls-requests-paced"
                )
            }
            when {
                state.approvalOff -> KitEmpty(
                    "shield-check",
                    stringResource(R.string.group_requests_approval_off),
                    "",
                    Modifier.testTag("mls-requests-approval-off")
                )
                // "Try again" cannot help a version that has no groups: that refusal offers no action.
                state.loadFailure != null && state.rows.isEmpty() -> ErrorBar(
                    if (state.loadFailure.unavailable) {
                        failureText(state.loadFailure)
                    } else {
                        stringResource(R.string.group_requests_load_error)
                    },
                    if (state.loadFailure.unavailable) null else ({ onAction(MlsRequestsAction.Retry) })
                )
                !state.loaded && state.rows.isEmpty() -> Column(
                    Modifier.fillMaxWidth().padding(theme.gap.dp).testTag("mls-requests-loading")
                ) {
                    KitSectionCard {
                        repeat(SKELETON_ROWS) { KitSkeletonRow(it) }
                    }
                }
                state.loaded && state.rows.isEmpty() -> KitEmpty(
                    "user-plus",
                    stringResource(R.string.group_requests_empty),
                    "",
                    Modifier.testTag("mls-requests-empty")
                )
                else -> LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().testTag("mls-requests-list"),
                    state = listState,
                    contentPadding = PaddingValues(theme.gap.dp),
                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                ) {
                    itemsIndexed(state.rows, key = { _, row -> row.requestId }) { index, row ->
                        RequestRow(index, row, state, onAction)
                    }
                    if (state.pageFailure != null) {
                        item(key = "page-error") {
                            ErrorBar(stringResource(R.string.group_requests_page_error), { onAction(MlsRequestsAction.Retry) })
                        }
                    }
                }
            }
        }
        state.confirm?.let { ask ->
            val spec = when (ask.kind) {
                MlsRequestConfirmKind.APPROVE -> approveSpec(ask.display, ask.ai, state.groupName)
                MlsRequestConfirmKind.DECLINE -> declineSpec(
                    ask.display,
                    ask.ai,
                    state.groupName,
                    ask.expiresAt?.let { timeText(it) } ?: ""
                )
            }
            MlsAdminConfirm(spec, "mls-requests-confirm", { onAction(MlsRequestsAction.Confirm) }, { onAction(MlsRequestsAction.Cancel) })
        }
    }
}

@Composable
private fun RequestRow(index: Int, row: MlsRequestRowUi, state: MlsRequestsUi, onAction: (MlsRequestsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val name = row.display ?: stringResource(R.string.group_member_unnamed)
    val asked = row.requestedAt?.let { stringResource(R.string.group_requests_requested, timeText(it)) }
    val expires = when {
        row.expired -> stringResource(R.string.group_requests_expired)
        row.expiresAt != null -> stringResource(R.string.group_requests_expires, timeText(row.expiresAt))
        else -> null
    }
    KitSectionCard {
        KitRow(
            label = name,
            onClick = {},
            leading = {
                KitAvatar(name.take(1), AVATAR_ROW, if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person)
            },
            value = dotted(listOfNotNull(asked, expires)).ifEmpty { null },
            trailing = KitRowTrailing.None,
            peer = row.display != null,
            ai = row.ai,
            divider = false,
            testTag = "mls-request-row-$index"
        )
        val phaseText = when (row.phase) {
            MlsRequestPhase.APPROVING -> stringResource(R.string.group_requests_approving)
            MlsRequestPhase.ADDING -> stringResource(R.string.group_requests_adding)
            MlsRequestPhase.DECLINING -> stringResource(R.string.group_requests_declining)
            MlsRequestPhase.IDLE -> null
        }
        // The refusal of this request sits between its name line and its buttons, so it cannot be read as the next row's.
        row.failure?.let {
            KitMeta(
                failureText(it, adminAction = true),
                Modifier.padding(horizontal = theme.gap.dp),
                tone = theme.danger,
                tag = "mls-request-error-$index"
            )
        }
        if (phaseText != null) {
            KitMeta(
                phaseText,
                Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                tag = "mls-request-phase-$index"
            )
        } else {
            Row(
                Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, bottom = theme.gap.dp),
                horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                KitButton(
                    stringResource(R.string.group_requests_approve),
                    { onAction(MlsRequestsAction.AskApprove(row.requestId)) },
                    Modifier.weight(1f),
                    kind = KitButtonKind.Primary,
                    size = KitButtonSize.Compact,
                    enabled = !row.expired && !state.busy && !state.paced,
                    tag = "mls-request-approve-$index"
                )
                KitButton(
                    stringResource(R.string.group_requests_decline),
                    { onAction(MlsRequestsAction.AskDecline(row.requestId)) },
                    Modifier.weight(1f),
                    kind = KitButtonKind.Secondary,
                    size = KitButtonSize.Compact,
                    enabled = !row.expired,
                    tag = "mls-request-decline-$index"
                )
            }
        }
    }
}

@Composable
private fun ErrorBar(text: String, onRetry: (() -> Unit)?) {
    val theme = LocalRFTheme.current
    Column(Modifier.fillMaxWidth().padding(theme.gap.dp)) {
        KitTipBar(
            text,
            "circle-alert",
            action = if (onRetry != null) stringResource(R.string.group_requests_retry) else null,
            onAction = onRetry,
            tag = "mls-requests-retry"
        )
    }
}

private const val HALF = .5f
