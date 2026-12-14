// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.feature.mlsgroups.impl.R

/** Banned members screen (`group.bans.list`) with explicit unban confirmation (`group.member.unban`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MlsBansScreen(state: MlsBansUi, onAction: (MlsBansAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_bans_title),
                onBack = { onAction(MlsBansAction.Back) },
                tag = "mls-bans-header"
            )
            state.failure?.let {
                KitTipBar(
                    failureText(it),
                    "circle-alert",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    tag = "mls-bans-error"
                )
            }
            PullToRefreshBox(
                isRefreshing = state.loading && state.loaded,
                onRefresh = { onAction(MlsBansAction.Refresh) },
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                when {
                    state.loading && !state.loaded -> Column(Modifier.fillMaxSize().padding(theme.gap.dp)) {
                        KitSectionCard {
                            repeat(SKELETON_ROWS) { KitSkeletonRow(it) }
                        }
                    }
                    state.rows.isEmpty() -> LazyColumn(Modifier.fillMaxSize()) {
                        item(key = "empty") {
                            KitEmpty(
                                "shield-check",
                                stringResource(R.string.group_bans_empty),
                                "",
                                Modifier.testTag("mls-bans-empty")
                            )
                        }
                    }
                    else -> LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(theme.gap.dp),
                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                    ) {
                        item(key = "bans-card") {
                            KitSectionCard {
                                state.rows.forEachIndexed { index, row ->
                                    val label = row.display ?: stringResource(R.string.group_member_unnamed)
                                    val bannedSubtitle = row.bannedAt?.takeIf { it > 0L }?.let { timeText(it) }
                                    KitRow(
                                        label = label,
                                        onClick = {},
                                        leading = {
                                            KitAvatar(
                                                label.take(1),
                                                AVATAR_ROW,
                                                if (row.aiFlag) KitAvatarKind.Agent else KitAvatarKind.Person
                                            )
                                        },
                                        value = bannedSubtitle,
                                        trailing = KitRowTrailing.None,
                                        trailingContent = {
                                            KitButton(
                                                stringResource(R.string.group_bans_unban),
                                                { onAction(MlsBansAction.AskUnban(row)) },
                                                enabled = !row.unbanning,
                                                loading = row.unbanning,
                                                kind = KitButtonKind.Secondary,
                                                size = KitButtonSize.Compact,
                                                tag = "mls-unban-" + row.anchor
                                            )
                                        },
                                        peer = row.display != null,
                                        ai = row.aiFlag,
                                        locked = true,
                                        divider = index < state.rows.lastIndex
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        state.confirmUnban?.let { target ->
            val name = target.display ?: stringResource(R.string.group_member_unnamed)
            KitConfirmDialog(
                stringResource(R.string.group_bans_unban_title, name),
                stringResource(R.string.group_bans_unban_body),
                stringResource(R.string.group_bans_unban),
                stringResource(R.string.group_invite_cancel),
                onConfirm = { onAction(MlsBansAction.ConfirmUnban) },
                onDismiss = { onAction(MlsBansAction.CancelUnban) },
                tag = "mls-unban-confirm"
            )
        }
    }
}

private const val HALF = .5f
private const val AVATAR_ROW = 36f
private const val SKELETON_ROWS = 4
