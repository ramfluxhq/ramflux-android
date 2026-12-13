// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitSheetBody
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.feature.mlsgroups.impl.R

/** 2-step ownership transfer screen (`group.owner.transfer`). */
@Composable
fun MlsTransferScreen(state: MlsTransferUi, onAction: (MlsTransferAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_transfer_title),
                onBack = { onAction(MlsTransferAction.Back) },
                tag = "mls-transfer-header"
            )
            state.failure?.let {
                KitMeta(
                    failureText(it),
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * HALF).dp),
                    tone = theme.danger,
                    tag = "mls-transfer-error"
                )
            }
            when {
                state.loading && state.candidates.isEmpty() -> KitEmpty("loader-circle", stringResource(R.string.group_info_loading), "")
                state.candidates.isEmpty() -> KitEmpty(
                    "users",
                    stringResource(R.string.group_transfer_empty),
                    "",
                    Modifier.testTag("mls-transfer-empty")
                )
                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(state.candidates, key = { it.anchor }) { candidate ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = !state.transferring) { onAction(MlsTransferAction.Pick(candidate)) }
                                .padding(horizontal = theme.gap.dp, vertical = (theme.gap * .75f).dp)
                                .testTag("mls-transfer-" + candidate.anchor),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                        ) {
                            UntrustedText(candidate.display ?: stringResource(R.string.group_member_unnamed))
                            if (candidate.aiFlag) KitAiMarker()
                        }
                    }
                }
            }
        }
        state.selected?.let { chosen ->
            val name = chosen.display ?: stringResource(R.string.group_member_unnamed)
            KitConfirmDialog(
                stringResource(R.string.group_transfer_confirm_title, name),
                stringResource(R.string.group_transfer_confirm_body, name),
                stringResource(R.string.group_transfer_confirm),
                stringResource(R.string.group_invite_cancel),
                onConfirm = { onAction(MlsTransferAction.Confirm) },
                onDismiss = { onAction(MlsTransferAction.CancelConfirm) },
                tag = "mls-transfer-confirm",
                destructive = true
            )
        }
    }
}

/** Owner Leave choice modal sheet: "Transfer ownership first" or "Dissolve group". */
@Composable
fun MlsOwnerLeaveDialog(onTransfer: () -> Unit, onDissolve: () -> Unit, onDismiss: () -> Unit) {
    KitModalSheet(
        onDismissRequest = onDismiss,
        tag = "mls-owner-leave-sheet",
        title = stringResource(R.string.group_owner_leave_title),
        titleTag = "mls-owner-leave-title"
    ) {
        KitSheetBody(stringResource(R.string.group_owner_leave_body))
        KitButton(
            stringResource(R.string.group_owner_leave_transfer),
            onTransfer,
            Modifier.fillMaxWidth(),
            tag = "mls-owner-leave-transfer"
        )
        KitButton(
            stringResource(R.string.group_owner_leave_dissolve),
            onDissolve,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Destructive,
            tag = "mls-owner-leave-dissolve"
        )
        KitButton(
            stringResource(R.string.group_invite_cancel),
            onDismiss,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Secondary,
            tag = "mls-owner-leave-cancel"
        )
    }
}

/** 2-step dissolve confirmation sheet with IME padding + scroll so the keyboard never covers the input. */
@Composable
fun MlsDissolveDialog(groupName: String, dissolving: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    var typed by remember(groupName) { mutableStateOf("") }
    val matches = typed.trim() == groupName.trim() && groupName.isNotBlank()
    KitModalSheet(
        onDismissRequest = onDismiss,
        tag = "mls-dissolve-sheet",
        title = stringResource(R.string.group_dissolve_title),
        titleTag = "mls-dissolve-title"
    ) {
        KitSheetBody(stringResource(R.string.group_dissolve_body))
        KitTextField(
            value = typed,
            onValue = { typed = it },
            label = stringResource(R.string.group_dissolve_field),
            modifier = Modifier.fillMaxWidth(),
            tag = "mls-dissolve-input"
        )
        KitButton(
            stringResource(R.string.group_dissolve_confirm),
            onConfirm,
            Modifier.fillMaxWidth(),
            enabled = matches && !dissolving,
            loading = dissolving,
            kind = KitButtonKind.Destructive,
            tag = "mls-dissolve-confirm"
        )
        KitButton(
            stringResource(R.string.group_invite_cancel),
            onDismiss,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Secondary,
            tag = "mls-dissolve-cancel"
        )
    }
}

private const val HALF = .5f
