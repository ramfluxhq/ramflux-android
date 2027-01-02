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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitCheckbox
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitQrCode
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSegmented
import org.ramflux.designsystem.kit.KitSheetBody
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.feature.mlsgroups.impl.R

private const val HALF = .5f
private const val CONTACT_AVATAR = 36f
private const val PICKER_LIST_GAPS = 20f

/**
 * The invite panel (derived design D-M2-1): the secret note, the link (monospace, middle-truncated, always left to right),
 * Copy and Share (each on its own tap), the QR code, the duration and uses presets, "New link" and the list.
 * Contact sharing and host notices present via [KitModalSheet] (`CoverAwareModalBottomSheet`) with bounded list scrolling.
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
    var copied by remember(state.link) { mutableStateOf(false) }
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
                    KitSectionCard {
                        Column(
                            Modifier.fillMaxWidth().padding(theme.gap.dp),
                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                        ) {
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
                    }
                }
                if (state.canInvite) {
                    KitSectionCard {
                        Column(
                            Modifier.fillMaxWidth().padding(theme.gap.dp),
                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                        ) {
                            Presets(state, onAction)
                            state.failure?.let { KitTipBar(failureText(it), "circle-alert", tag = "mls-invite-error") }
                            KitButton(
                                if (state.creating) {
                                    stringResource(R.string.group_invite_creating)
                                } else {
                                    stringResource(R.string.group_invite_new)
                                },
                                { onAction(MlsInviteAction.New) },
                                Modifier.fillMaxWidth(),
                                enabled = !state.creating,
                                loading = state.creating,
                                tag = "mls-invite-new"
                            )
                        }
                    }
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
                if (state.rows.isNotEmpty()) {
                    KitSectionCard {
                        Column(Modifier.fillMaxWidth()) {
                            state.rows.forEachIndexed { index, row ->
                                InviteRow(row, state.canInvite, divider = index < state.rows.lastIndex, onAction = onAction)
                            }
                        }
                    }
                }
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
            KitModalSheet(
                onDismissRequest = { if (!state.sendingContacts) onAction(MlsInviteAction.CloseContacts) },
                tag = "mls-invite-contacts-sheet",
                title = stringResource(R.string.group_invite_contacts)
            ) {
                if (state.contacts.isEmpty()) {
                    KitMeta(stringResource(R.string.group_invite_contacts_empty))
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = (theme.gap * PICKER_LIST_GAPS).dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        state.contacts.forEachIndexed { index, contact ->
                            KitRow(
                                label = contact.name,
                                onClick = {
                                    if (!state.sendingContacts) onAction(MlsInviteAction.ToggleContact(contact.id))
                                },
                                leading = {
                                    KitAvatar(
                                        if (contact.ai) "" else contact.name.take(1),
                                        CONTACT_AVATAR,
                                        if (contact.ai) KitAvatarKind.Agent else KitAvatarKind.Person
                                    )
                                },
                                ai = contact.ai,
                                trailing = KitRowTrailing.None,
                                trailingContent = {
                                    KitCheckbox(
                                        checked = contact.selected,
                                        onChecked = { onAction(MlsInviteAction.ToggleContact(contact.id)) },
                                        enabled = !state.sendingContacts,
                                        label = contact.name
                                    )
                                },
                                peer = true,
                                divider = index < state.contacts.lastIndex,
                                testTag = "mls-invite-contact-" + contact.id
                            )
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
            KitModalSheet(
                onDismissRequest = { onAction(MlsInviteAction.NoticeSeen) },
                tag = "mls-host-notice",
                title = stringResource(R.string.group_notice_host_ip_title)
            ) {
                KitSheetBody(stringResource(R.string.group_notice_host_ip_body, shown))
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
private fun InviteRow(row: MlsInviteRowUi, canInvite: Boolean, divider: Boolean, onAction: (MlsInviteAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(theme.gap.dp)
                .testTag("mls-invite-row-" + row.id),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF * HALF).dp)
        ) {
            row.maxUses?.let { KitMeta(pluralStringResource(R.plurals.group_invite_max_uses, it.toInt(), it.toInt())) }
            row.usesLeft?.let { left ->
                KitMeta(stringResource(R.string.group_invite_uses_left, left.toInt(), (row.maxUses ?: left).toInt()))
            }
            row.expiresAt?.let { KitMeta(stringResource(R.string.group_invite_expires, timeText(it))) }
            when {
                row.revoked -> KitMeta(
                    stringResource(R.string.group_invite_revoked),
                    tone = theme.danger,
                    tag = "mls-invite-badge-" + row.id
                )
                row.expired -> KitMeta(
                    stringResource(R.string.group_invite_expired),
                    tone = theme.danger,
                    tag = "mls-invite-badge-" + row.id
                )
                canInvite -> KitButton(
                    if (row.revoking) stringResource(R.string.group_invite_revoking) else stringResource(R.string.group_invite_revoke),
                    { onAction(MlsInviteAction.AskRevoke(row.id)) },
                    kind = KitButtonKind.Destructive,
                    size = KitButtonSize.Compact,
                    enabled = !row.revoking,
                    loading = row.revoking,
                    tag = "mls-invite-revoke-" + row.id
                )
            }
        }
        if (divider) HorizontalDivider(thickness = Dp.Hairline, color = theme.line)
    }
}
