// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.feature.mlsgroups.impl.R

/** Banned members screen (`group.bans.list`) with explicit unban confirmation (`group.member.unban`). */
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
                KitMeta(
                    failureText(it),
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    tone = theme.danger,
                    tag = "mls-bans-error"
                )
            }
            when {
                state.loading && !state.loaded -> KitEmpty("loader-circle", stringResource(R.string.group_info_loading), "")
                state.rows.isEmpty() -> KitEmpty(
                    "shield-check",
                    stringResource(R.string.group_bans_empty),
                    "",
                    Modifier.testTag("mls-bans-empty")
                )
                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(state.rows, key = { it.anchor }) { row ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                                ) {
                                    UntrustedText(row.display ?: stringResource(R.string.group_member_unnamed))
                                    if (row.aiFlag) KitAiMarker()
                                }
                            }
                            KitButton(
                                stringResource(R.string.group_bans_unban),
                                { onAction(MlsBansAction.AskUnban(row)) },
                                enabled = !row.unbanning,
                                loading = row.unbanning,
                                kind = KitButtonKind.Secondary,
                                tag = "mls-unban-" + row.anchor
                            )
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
