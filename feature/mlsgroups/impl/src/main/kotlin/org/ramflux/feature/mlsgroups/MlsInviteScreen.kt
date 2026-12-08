// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitQrCode
import org.ramflux.designsystem.kit.KitSegmented
import org.ramflux.designsystem.kit.KitSheetHandle
import org.ramflux.designsystem.kit.KitSheetTitle
import org.ramflux.designsystem.kit.KitSwitch
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.feature.mlsgroups.impl.R

private const val HALF = .5f

/**
 * The invite panel (derived design D-M2-1): the secret note, the link (monospace, middle-truncated, always left to right),
 * Copy and Share (each on its own tap), the QR code, the duration and uses presets, "New link" and the list. A row shows
 * "Revoked" only after the reply to the revoke (S6). [drawQr] lends the QR modules to the drawing frame.
 */
@Composable
fun MlsInviteScreen(
    state: MlsInviteUi,
    onAction: (MlsInviteAction) -> Unit,
    links: MlsLinkActions,
    drawQr: (((Int, Int) -> Boolean) -> Unit) -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    var copied by remember { mutableStateOf(false) }
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_invite_title),
                onBack = { onAction(MlsInviteAction.Back) },
                tag = "mls-invite-header"
            )
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(theme.gap.dp),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                // The note follows the approval setting; there is none until the setting is known.
                state.approval?.let { approval ->
                    KitTipBar(
                        stringResource(if (approval) R.string.group_invite_secret_note else R.string.group_invite_secret_note_open),
                        "info",
                        tag = "mls-invite-note"
                    )
                }
                val link = state.link
                if (link != null) {
                    LtrCode(middleTruncated(link), Modifier.fillMaxWidth().testTag("mls-invite-link"))
                    LinkMeta(state)
                    Row(horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)) {
                        Box(Modifier.weight(1f)) {
                            KitButton(
                                stringResource(R.string.group_invite_copy),
                                {
                                    links.copy(link)
                                    copied = true
                                },
                                Modifier.fillMaxWidth(),
                                kind = KitButtonKind.Secondary,
                                tag = "mls-invite-copy"
                            )
                        }
                        Box(Modifier.weight(1f)) {
                            KitButton(
                                stringResource(R.string.group_invite_share),
                                { links.share(link) },
                                Modifier.fillMaxWidth(),
                                kind = KitButtonKind.Secondary,
                                tag = "mls-invite-share"
                            )
                        }
                    }
                    if (copied) KitMeta(stringResource(R.string.group_invite_copied), tag = "mls-invite-copied")
                    if (state.canInvite) {
                        KitButton(
                            stringResource(R.string.group_invite_contacts),
                            { onAction(MlsInviteAction.OpenContacts) },
                            Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            tag = "mls-invite-contacts"
                        )
                    }
                    state.sentContactCount?.let { count ->
                        KitTipBar(
                            pluralStringResource(R.plurals.group_invite_contacts_sent, count, count),
                            "check",
                            tag = "mls-invite-contacts-sent"
                        )
                    }
                    if (state.qrModules > 0) {
                        KitQrCode(state.qrModules, drawQr, stringResource(R.string.group_invite_qr), tag = "mls-invite-qr")
                    }
                }
                if (state.canInvite) {
                    Presets(state, onAction)
                    state.failure?.let { KitMeta(failureText(it), tone = theme.danger, tag = "mls-invite-error") }
                    KitButton(
                        if (state.creating) stringResource(R.string.group_invite_creating) else stringResource(R.string.group_invite_new),
                        { onAction(MlsInviteAction.New) },
                        Modifier.fillMaxWidth(),
                        enabled = !state.creating,
                        loading = state.creating,
                        tag = "mls-invite-new"
                    )
                } else {
                    KitMeta(stringResource(R.string.group_invite_admin_only), tag = "mls-invite-admin-only")
                }
                KitMeta(stringResource(R.string.group_invite_list), tag = "mls-invite-list-title")
                val listFailure = state.listFailure
                when {
                    // The list was never read: its failure and "Try again", never "No links".
                    listFailure != null && !state.loading -> KitTipBar(
                        failureText(listFailure),
                        "circle-alert",
                        // "Try again" cannot help a version that has no groups.
                        action = if (listFailure.unavailable) null else stringResource(R.string.group_members_retry),
                        onAction = { onAction(MlsInviteAction.Retry) },
                        tag = "mls-invite-retry"
                    )
                    state.rows.isEmpty() && !state.loading -> KitMeta(stringResource(R.string.group_invite_none), tag = "mls-invite-none")
                }
                state.rows.forEach { row -> InviteRow(row, state.canInvite, onAction) }
            }
        }
        val confirm = state.confirmRevoke
        if (confirm != null) {
            ConfirmPanel(
                stringResource(R.string.group_invite_revoke_confirm_title),
                stringResource(R.string.group_invite_revoke_confirm_body),
                stringResource(R.string.group_invite_revoke),
                stringResource(R.string.group_invite_cancel),
                { onAction(MlsInviteAction.ConfirmRevoke) },
                { onAction(MlsInviteAction.CancelRevoke) },
                "mls-invite-revoke-confirm"
            )
        }
        if (state.pickerOpen) {
            val sheetShape = RoundedCornerShape(topStart = theme.radius_sheet.dp, topEnd = theme.radius_sheet.dp)
            BackHandler(enabled = !state.sendingContacts) { onAction(MlsInviteAction.CloseContacts) }
            Box(
                Modifier
                    .matchParentSize()
                    .background(theme.scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !state.sendingContacts,
                        onClick = { onAction(MlsInviteAction.CloseContacts) }
                    )
                    .testTag("mls-invite-contacts-scrim")
            )
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(theme.overlay, sheetShape)
                    .navigationBarsPadding()
                    .padding(theme.gap.dp)
                    .testTag("mls-invite-contacts-sheet"),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                KitSheetHandle()
                KitSheetTitle(stringResource(R.string.group_invite_contacts))
                if (state.contacts.isEmpty()) {
                    KitMeta(stringResource(R.string.group_invite_contacts_empty))
                } else {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                    ) {
                        state.contacts.forEach { contact ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
                            ) {
                                KitMeta(contact.name, Modifier.weight(1f))
                                KitSwitch(
                                    contact.selected,
                                    { onAction(MlsInviteAction.ToggleContact(contact.id)) },
                                    enabled = !state.sendingContacts,
                                    label = contact.name,
                                    tag = "mls-invite-contact-" + contact.id
                                )
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)) {
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            stringResource(R.string.group_invite_cancel),
                            { onAction(MlsInviteAction.CloseContacts) },
                            Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            enabled = !state.sendingContacts,
                            tag = "mls-invite-contacts-cancel"
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            stringResource(R.string.group_invite_contacts_send),
                            { onAction(MlsInviteAction.SendContacts) },
                            Modifier.fillMaxWidth(),
                            enabled = !state.sendingContacts && state.contacts.any { it.selected },
                            loading = state.sendingContacts,
                            tag = "mls-invite-contacts-send"
                        )
                    }
                }
            }
        }
        state.hostNotice?.let { host ->
            val shown = host.ifEmpty { stringResource(R.string.group_info_host_unknown) }
            val sheetShape = RoundedCornerShape(topStart = theme.radius_sheet.dp, topEnd = theme.radius_sheet.dp)
            BackHandler { onAction(MlsInviteAction.NoticeSeen) }
            Box(
                Modifier
                    .matchParentSize()
                    .background(theme.scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onAction(MlsInviteAction.NoticeSeen) }
                    )
                    .testTag("mls-host-notice-scrim")
            )
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(theme.overlay, sheetShape)
                    .navigationBarsPadding()
                    .padding(theme.gap.dp)
                    .testTag("mls-host-notice"),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                KitSheetHandle()
                KitSheetTitle(stringResource(R.string.group_notice_host_ip_title))
                KitMeta(stringResource(R.string.group_notice_host_ip_body, shown))
                KitButton(
                    stringResource(R.string.group_notice_host_ip_ok),
                    { onAction(MlsInviteAction.NoticeSeen) },
                    Modifier.fillMaxWidth(),
                    tag = "mls-host-notice-ok"
                )
            }
        }
    }
}

@Composable
private fun LinkMeta(state: MlsInviteUi) {
    val expires = state.linkExpiresAt?.let { stringResource(R.string.group_invite_expires, timeText(it)) }
    val left = state.linkUsesLeft?.let { stringResource(R.string.group_invite_uses_left, it.toInt(), (state.linkMaxUses ?: it).toInt()) }
    listOfNotNull(expires, left).forEach { KitMeta(it, tag = "mls-invite-meta") }
}

@Composable
private fun Presets(state: MlsInviteUi, onAction: (MlsInviteAction) -> Unit) {
    KitMeta(stringResource(R.string.group_invite_duration))
    KitSegmented(
        MlsInviteUi.DAYS.map { pluralStringResource(R.plurals.group_invite_duration_day, it, it) },
        MlsInviteUi.DAYS.indexOf(state.ttlDays).coerceAtLeast(0),
        { onAction(MlsInviteAction.Days(MlsInviteUi.DAYS[it])) },
        enabled = !state.creating,
        tag = "mls-invite-days"
    )
    KitMeta(stringResource(R.string.group_invite_uses))
    KitSegmented(
        MlsInviteUi.USES.map { pluralStringResource(R.plurals.group_invite_max_uses, it, it) },
        MlsInviteUi.USES.indexOf(state.maxUses).coerceAtLeast(0),
        { onAction(MlsInviteAction.Uses(MlsInviteUi.USES[it])) },
        enabled = !state.creating,
        tag = "mls-invite-uses"
    )
}

@Composable
private fun InviteRow(row: MlsInviteRowUi, canInvite: Boolean, onAction: (MlsInviteAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(
        Modifier.fillMaxWidth().testTag("mls-invite-row-" + row.id),
        verticalArrangement = Arrangement.spacedBy((theme.gap * HALF * HALF).dp)
    ) {
        row.expiresAt?.let { KitMeta(stringResource(R.string.group_invite_expires, timeText(it))) }
        row.maxUses?.let { KitMeta(pluralStringResource(R.plurals.group_invite_max_uses, it.toInt(), it.toInt())) }
        when {
            row.revoked -> KitMeta(stringResource(R.string.group_invite_revoked), tone = theme.danger, tag = "mls-invite-badge-" + row.id)
            row.expired -> KitMeta(stringResource(R.string.group_invite_expired), tone = theme.danger, tag = "mls-invite-badge-" + row.id)
            canInvite -> KitButton(
                if (row.revoking) stringResource(R.string.group_invite_revoking) else stringResource(R.string.group_invite_revoke),
                { onAction(MlsInviteAction.AskRevoke(row.id)) },
                kind = KitButtonKind.Secondary,
                enabled = !row.revoking,
                loading = row.revoking,
                tag = "mls-invite-revoke-" + row.id
            )
        }
    }
}
