// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.ramflux.data.MlsDescriptionError
import org.ramflux.data.MlsGroupDescription
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupWarning
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitHeaderAction
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSecurityWarning
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.KitWarningTone
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.feature.mlsgroups.impl.R

/**
 * The group info page: grouped cards for Hero (avatar + name + admin avatar actions), Details, Notifications,
 * Administration, and Danger zone, with skeleton loading when the group has not been read yet.
 */
@Composable
fun MlsInfoScreen(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val refreshLabel = stringResource(R.string.group_info_refresh)
    Box(modifier.fillMaxSize().background(theme.bg)) {
        Column(Modifier.fillMaxSize()) {
            KitPageHeader(
                stringResource(R.string.group_info_title),
                onBack = { onAction(MlsInfoAction.Back) },
                actions = if (state.removal == null) {
                    listOf(
                        KitHeaderAction("refresh-cw", refreshLabel, tag = "mls-info-refresh-header") {
                            if (!state.loading) onAction(MlsInfoAction.Refresh)
                        }
                    )
                } else {
                    emptyList()
                },
                tag = "mls-info-header"
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = theme.gap.dp, vertical = theme.gap.dp),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                when {
                    state.name != null -> HeroSection(state, onAction)
                    state.loading -> KitSectionCard {
                        repeat(SKELETON_ROWS) { KitSkeletonRow(it) }
                    }
                    state.syncing -> KitTipBar(
                        stringResource(R.string.group_state_syncing),
                        "refresh-cw",
                        tag = "mls-info-syncing"
                    )
                }
                if (state.name != null && state.syncing && state.removal == null) {
                    KitTipBar(
                        stringResource(R.string.group_state_syncing),
                        "refresh-cw",
                        tag = "mls-info-syncing"
                    )
                }
                state.removal?.let { MlsRemovalNotice(it, Modifier.fillMaxWidth()) }
                // Until the group is read nothing about it is shown: never "Approval is off" for a group with approval on.
                if (state.known && state.removal == null) {
                    DetailsSection(state, onAction)
                } else if (state.removal == null && (!state.readOnly && state.canInvite)) {
                    MembersAndInvitesCard(state, onAction)
                }
                state.admin.push?.let { MlsPushPicker(it, { push -> onAction(MlsInfoAction.Push(push)) }) }
                WarningRows(state, onAction)
                AdminSection(state, onAction)
                state.failure?.let {
                    KitTipBar(failureText(it), "circle-alert", tag = "mls-info-error")
                }
                // A member who was removed or banned is offered neither Refresh nor Leave: there is nothing left to leave.
                if (state.removal == null) {
                    DangerSection(state, onAction)
                }
                Spacer(Modifier.height(theme.gap.dp))
            }
        }
        if (state.confirmLeave) {
            ConfirmPanel(
                stringResource(R.string.group_leave_title),
                stringResource(R.string.group_leave_body),
                stringResource(R.string.group_leave_confirm),
                stringResource(R.string.group_invite_cancel),
                { onAction(MlsInfoAction.ConfirmLeave) },
                { onAction(MlsInfoAction.CancelLeave) },
                "mls-info-leave-confirm"
            )
        }
        if (state.ownerLeaveSheet) {
            MlsOwnerLeaveDialog(
                onTransfer = { onAction(MlsInfoAction.Transfer) },
                onDissolve = { onAction(MlsInfoAction.AskDissolve) },
                onDismiss = { onAction(MlsInfoAction.DismissOwnerLeave) }
            )
        }
        if (state.dissolveDialog) {
            MlsDissolveDialog(
                groupName = state.name.orEmpty(),
                dissolving = state.dissolving,
                failure = state.dissolveFailure,
                onConfirm = { onAction(MlsInfoAction.ConfirmDissolve) },
                onDismiss = { onAction(MlsInfoAction.CancelDissolve) }
            )
        }
    }
}

@Composable
private fun HeroSection(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    val theme = LocalRFTheme.current
    val name = state.name ?: return
    val canEditGroup = state.admin.settingsEntry && !state.readOnly
    KitSectionCard {
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(theme.gap.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val avatarMod = if (canEditGroup && !state.avatarSaving) {
                    Modifier.clickable(role = Role.Button) { onAction(MlsInfoAction.PickAvatar) }
                } else {
                    Modifier
                }
                MlsGroupAvatarImage(
                    state.avatarPath,
                    name,
                    AVATAR_HEADER,
                    modifier = avatarMod,
                    tag = "mls-info-avatar",
                    avatarId = state.avatarId
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)) {
                    UntrustedText(name.take(NAME_DISPLAY), Modifier.testTag("mls-info-name"))
                    if (state.known && state.removal == null) {
                        val membersText = pluralStringResource(
                            R.plurals.group_info_members,
                            state.members.toCount(),
                            state.members.toCount()
                        )
                        KitMeta(membersText, tag = "mls-info-members")
                        if (state.agents > 0) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                            ) {
                                KitAiMarker()
                                KitMeta(
                                    pluralStringResource(R.plurals.group_info_agents, state.agents.toCount(), state.agents.toCount()),
                                    tag = "mls-info-agents"
                                )
                            }
                        }
                    }
                }
            }
            if (state.known && state.removal == null) {
                HeroDescriptionBlock(state, canEditGroup, onAction)
            }
            if (canEditGroup) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
                ) {
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            if (state.avatarSaving) {
                                stringResource(R.string.group_avatar_saving)
                            } else {
                                stringResource(R.string.group_avatar_change)
                            },
                            { onAction(MlsInfoAction.PickAvatar) },
                            Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            enabled = !state.avatarSaving,
                            loading = state.avatarSaving,
                            tag = "mls-info-avatar-change"
                        )
                    }
                    if (state.avatarPath != null) {
                        Box(Modifier.weight(1f)) {
                            KitButton(
                                stringResource(R.string.group_avatar_clear),
                                { onAction(MlsInfoAction.ClearAvatar) },
                                Modifier.fillMaxWidth(),
                                kind = KitButtonKind.Secondary,
                                enabled = !state.avatarSaving,
                                tag = "mls-info-avatar-clear"
                            )
                        }
                    }
                }
                val avatarErrorText = when {
                    state.avatarInvalid -> stringResource(R.string.group_avatar_invalid)
                    state.avatarFailure != null -> failureText(state.avatarFailure, adminAction = true)
                    else -> null
                }
                if (avatarErrorText != null) {
                    KitTipBar(avatarErrorText, "circle-alert", tag = "mls-info-avatar-error")
                }
            }
        }
    }
}

@Composable
private fun HeroDescriptionBlock(state: MlsInfoUi, canEditGroup: Boolean, onAction: (MlsInfoAction) -> Unit) {
    val theme = LocalRFTheme.current
    if (state.editingDescription && canEditGroup) {
        val count = MlsGroupDescription.codePoints(MlsGroupDescription.trimPreservingNewlines(state.descriptionDraft))
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            KitTextField(
                value = state.descriptionDraft,
                onValue = { onAction(MlsInfoAction.DescriptionDraft(it)) },
                label = stringResource(R.string.group_create_description),
                placeholder = stringResource(R.string.group_create_description_placeholder),
                helper = stringResource(R.string.group_description_counter, count, MlsGroupDescription.MAX_CHARS),
                error = when (state.descriptionError) {
                    MlsDescriptionError.TOO_LONG -> stringResource(
                        R.string.group_description_too_long,
                        count,
                        MlsGroupDescription.MAX_CHARS
                    )
                    MlsDescriptionError.INVALID -> stringResource(R.string.group_description_invalid)
                    null -> null
                },
                enabled = !state.descriptionSaving,
                singleLine = false,
                minLines = DESCRIPTION_MIN_LINES,
                tag = "mls-info-description-input"
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
            ) {
                Box(Modifier.weight(1f)) {
                    KitButton(
                        stringResource(R.string.group_invite_cancel),
                        { onAction(MlsInfoAction.CancelEditDescription) },
                        Modifier.fillMaxWidth(),
                        kind = KitButtonKind.Secondary,
                        enabled = !state.descriptionSaving,
                        tag = "mls-info-description-cancel"
                    )
                }
                Box(Modifier.weight(1f)) {
                    KitButton(
                        if (state.descriptionSaving) {
                            stringResource(R.string.group_settings_saving)
                        } else {
                            stringResource(R.string.group_settings_save)
                        },
                        { onAction(MlsInfoAction.SaveDescription) },
                        Modifier.fillMaxWidth(),
                        enabled = !state.descriptionSaving && state.descriptionError == null,
                        loading = state.descriptionSaving,
                        tag = "mls-info-description-save"
                    )
                }
            }
            state.descriptionFailure?.let {
                KitTipBar(failureText(it, adminAction = true), "circle-alert", tag = "mls-info-description-error")
            }
        }
    } else if (state.description.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)
        ) {
            UntrustedText(
                state.description,
                Modifier.fillMaxWidth().testTag("mls-info-description"),
                kind = UntrustedKind.Excerpt,
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text)
            )
            if (canEditGroup) {
                KitButton(
                    stringResource(R.string.group_info_description_edit),
                    { onAction(MlsInfoAction.EditDescription) },
                    kind = KitButtonKind.Text,
                    size = KitButtonSize.Compact,
                    tag = "mls-edit-description",
                    tagTarget = true
                )
            }
        }
    } else if (canEditGroup) {
        KitButton(
            stringResource(R.string.group_info_description_add),
            { onAction(MlsInfoAction.EditDescription) },
            kind = KitButtonKind.Text,
            size = KitButtonSize.Compact,
            tag = "mls-edit-description",
            tagTarget = true
        )
    }
}

@Composable
private fun DetailsSection(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    val theme = LocalRFTheme.current
    if (state.hostIpVisible) {
        KitSecurityWarning(
            stringResource(R.string.group_notice_host_ip_title),
            stringResource(
                R.string.group_warning_host_ip_visible,
                state.hostNode ?: stringResource(R.string.group_info_host_unknown)
            ),
            KitWarningTone.Warning
        )
    }
    KitSectionCard(title = stringResource(R.string.group_info_section_details)) {
        KitRow(
            stringResource(R.string.group_info_members_entry),
            { onAction(MlsInfoAction.Members) },
            icon = "users",
            testTag = "mls-info-members-entry"
        )
        // Admin/owner only (`1d5820e25`): ordinary members receive `not_admin` on `group.invite.create`.
        if (!state.readOnly && state.canInvite) {
            KitRow(
                stringResource(R.string.group_info_invites_entry),
                { onAction(MlsInfoAction.Invites) },
                icon = "link",
                testTag = "mls-info-invites-entry"
            )
        }
        // A read-only group has no picker (A16): the confirmed mode stays a plain row.
        if (state.admin.push == null && state.removal == null) {
            KitRow(
                stringResource(R.string.group_info_push),
                {},
                icon = "bell",
                value = pushText(state.push),
                trailing = KitRowTrailing.None,
                locked = true,
                testTag = "mls-info-push"
            )
        }
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            KitMeta(
                if (state.approval) {
                    stringResource(R.string.group_info_approval_on)
                } else {
                    stringResource(R.string.group_info_approval_off)
                },
                tag = "mls-info-approval"
            )
            if (state.admin.privacyDelay) {
                KitMeta(stringResource(R.string.group_privacy_delay_info), tag = "mls-info-privacy-delay")
            }
        }
    }
}

@Composable
private fun MembersAndInvitesCard(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    KitSectionCard(title = stringResource(R.string.group_info_section_details)) {
        KitRow(
            stringResource(R.string.group_info_members_entry),
            { onAction(MlsInfoAction.Members) },
            icon = "users",
            testTag = "mls-info-members-entry"
        )
        if (!state.readOnly && state.canInvite) {
            KitRow(
                stringResource(R.string.group_info_invites_entry),
                { onAction(MlsInfoAction.Invites) },
                icon = "link",
                divider = false,
                testTag = "mls-info-invites-entry"
            )
        }
    }
}

@Composable
private fun AdminSection(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    val hasRequests = state.admin.requestsEntry || state.admin.requestCount != null
    val hasSettings = state.admin.settingsEntry
    val hasTransfer = state.owner && !state.readOnly && state.ownerTransfer
    if (!hasRequests && !hasSettings && !hasTransfer) return
    KitSectionCard(title = stringResource(R.string.group_info_section_admin)) {
        if (hasRequests) {
            val count = state.admin.requestCount
            val label = when {
                count != null && state.admin.requestsMore -> stringResource(R.string.group_requests_entry_more, count)
                count != null -> pluralStringResource(R.plurals.group_requests_entry, count, count)
                else -> stringResource(R.string.group_requests_title)
            }
            KitRow(
                label,
                { onAction(MlsInfoAction.Requests) },
                icon = "user-plus",
                divider = hasSettings || hasTransfer,
                testTag = "mls-requests-entry"
            )
        }
        if (hasSettings) {
            KitRow(
                stringResource(R.string.group_settings_title),
                { onAction(MlsInfoAction.Settings) },
                icon = "settings",
                testTag = "mls-settings-entry"
            )
            KitRow(
                stringResource(R.string.group_bans_title),
                { onAction(MlsInfoAction.Bans) },
                icon = "ban",
                divider = hasTransfer,
                testTag = "mls-bans-entry"
            )
        }
        if (hasTransfer) {
            KitRow(
                stringResource(R.string.group_transfer_title),
                { onAction(MlsInfoAction.Transfer) },
                icon = "user-cog",
                divider = false,
                testTag = "mls-transfer-entry"
            )
        }
    }
}

@Composable
private fun DangerSection(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    val theme = LocalRFTheme.current
    val hasDissolve = state.owner && !state.readOnly && state.ownerTransfer
    KitSectionCard(title = stringResource(R.string.group_info_section_danger)) {
        if (hasDissolve) {
            KitRow(
                stringResource(R.string.group_owner_leave_dissolve),
                { onAction(MlsInfoAction.AskDissolve) },
                icon = "trash-2",
                labelTone = theme.danger,
                testTag = "mls-dissolve-entry"
            )
        }
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            when {
                state.left -> KitMeta(stringResource(R.string.group_leave_done), tag = "mls-info-left")
                else -> {
                    state.leaveFailure?.let {
                        // The next step exists only when the core offers ownership transfer.
                        val text = when {
                            it.code != "owner_protected" -> failureText(it)
                            state.ownerTransfer -> stringResource(R.string.group_leave_owner_transfer)
                            else -> stringResource(R.string.group_leave_owner)
                        }
                        KitMeta(text, tone = theme.danger, tag = "mls-info-leave-error")
                    }
                    KitButton(
                        if (state.leaving) {
                            stringResource(R.string.group_leaving)
                        } else {
                            stringResource(R.string.group_info_leave)
                        },
                        { onAction(MlsInfoAction.AskLeave) },
                        Modifier.fillMaxWidth(),
                        kind = KitButtonKind.Destructive,
                        enabled = !state.leaving,
                        loading = state.leaving,
                        tag = "mls-info-leave"
                    )
                }
            }
        }
    }
}

@Composable
private fun pushText(push: MlsGroupPush): String = when (push) {
    MlsGroupPush.MENTIONS_REPLIES, MlsGroupPush.UNKNOWN -> stringResource(R.string.group_push_mentions_replies)
    MlsGroupPush.ALL -> stringResource(R.string.group_push_all)
    MlsGroupPush.NONE -> stringResource(R.string.group_push_none)
}

/**
 * The warning rows (D-M3-3): each repeats the banner text; unknown codes appear here only, as the generic text.
 */
@Composable
private fun WarningRows(state: MlsInfoUi, onAction: (MlsInfoAction) -> Unit) {
    val theme = LocalRFTheme.current
    if (state.admin.warnings.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)) {
        state.admin.warnings.forEach { warning ->
            KitTipBar(warningText(warning), "circle-alert", tag = "mls-warning-" + warning.key.take(WARNING_TAG))
            if (warning === MlsGroupWarning.AdmissionNeedsOnline && state.admin.hintActions) {
                KitMeta(stringResource(R.string.group_hint_agent_mobile), tag = "mls-hint-agent")
                KitButton(
                    stringResource(R.string.group_hint_agent_invite),
                    { onAction(MlsInfoAction.Invites) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    tag = "mls-hint-invite"
                )
            }
        }
    }
}

private const val WARNING_TAG = 40
private const val SKELETON_ROWS = 3
private const val DESCRIPTION_MIN_LINES = 3

private fun Long.toCount(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private const val NAME_DISPLAY = 64
private const val AVATAR_HEADER = 64f
private const val HALF = .5f
private const val QUARTER = .25f
