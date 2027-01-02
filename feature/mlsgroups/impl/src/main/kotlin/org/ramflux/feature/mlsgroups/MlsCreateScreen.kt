// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.MlsDescriptionError
import org.ramflux.data.MlsGroupDescription
import org.ramflux.data.MlsNameError
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitCheckbox
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSwitch
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.feature.mlsgroups.impl.R

private const val CONTACT_AVATAR = 36f
private const val DESCRIPTION_MIN_LINES = 2

/** The create form: the name (1 to 64 characters), approval (on by default), contact picker with checkboxes, and Create. */
@Composable
fun MlsCreateScreen(state: MlsCreateUi, onAction: (MlsCreateAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    Column(modifier.fillMaxSize().background(theme.bg).imePadding()) {
        KitPageHeader(stringResource(R.string.group_create_title), onBack = { onAction(MlsCreateAction.Back) }, tag = "mls-create-header")
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitSectionCard {
                Column(
                    Modifier.fillMaxWidth().padding(theme.gap.dp),
                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                ) {
                    KitTextField(
                        value = state.name,
                        onValue = { onAction(MlsCreateAction.Name(it)) },
                        label = stringResource(R.string.group_create_name),
                        error = when (state.nameError) {
                            MlsNameError.REQUIRED -> stringResource(R.string.group_create_name_required)
                            MlsNameError.TOO_LONG -> stringResource(R.string.group_create_name_too_long)
                            null -> null
                        },
                        enabled = !state.creating,
                        tag = "mls-create-name"
                    )
                    val descCount = MlsGroupDescription.codePoints(MlsGroupDescription.trimPreservingNewlines(state.description))
                    KitTextField(
                        value = state.description,
                        onValue = { onAction(MlsCreateAction.Description(it)) },
                        label = stringResource(R.string.group_create_description),
                        placeholder = stringResource(R.string.group_create_description_placeholder),
                        helper = stringResource(
                            R.string.group_description_counter,
                            descCount,
                            MlsGroupDescription.MAX_CHARS
                        ),
                        error = when (state.descriptionError) {
                            MlsDescriptionError.TOO_LONG -> stringResource(
                                R.string.group_description_too_long,
                                descCount,
                                MlsGroupDescription.MAX_CHARS
                            )
                            MlsDescriptionError.INVALID -> stringResource(R.string.group_description_invalid)
                            null -> null
                        },
                        enabled = !state.creating,
                        singleLine = false,
                        minLines = DESCRIPTION_MIN_LINES,
                        tag = "mls-create-description"
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                        KitMeta(stringResource(R.string.group_create_approval), Modifier.weight(1f))
                        KitSwitch(
                            state.approval,
                            { onAction(MlsCreateAction.Approval(it)) },
                            enabled = !state.creating,
                            label = stringResource(R.string.group_create_approval),
                            tag = "mls-create-approval"
                        )
                    }
                    KitMeta(
                        if (state.approval) {
                            stringResource(R.string.group_create_approval_on_help)
                        } else {
                            stringResource(R.string.group_create_approval_off_help)
                        },
                        tag = "mls-create-help"
                    )
                    KitMeta(stringResource(R.string.group_create_size), tag = "mls-create-size")
                }
            }
            if (state.contacts.isNotEmpty()) {
                KitSectionCard(
                    modifier = Modifier.testTag("mls-create-contacts-title"),
                    title = stringResource(R.string.group_invite_contacts)
                ) {
                    state.contacts.forEachIndexed { index, contact ->
                        KitRow(
                            label = contact.name,
                            onClick = { if (!state.creating) onAction(MlsCreateAction.ToggleContact(contact.id)) },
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
                                    onChecked = { onAction(MlsCreateAction.ToggleContact(contact.id)) },
                                    enabled = !state.creating,
                                    label = contact.name
                                )
                            },
                            peer = true,
                            divider = index < state.contacts.lastIndex,
                            testTag = "mls-create-contact-" + contact.id
                        )
                    }
                }
            }
            state.failure?.let { KitTipBar(failureText(it), "circle-alert", tag = "mls-create-error") }
            KitButton(
                if (state.creating) stringResource(R.string.group_create_creating) else stringResource(R.string.group_create_submit),
                { onAction(MlsCreateAction.Submit) },
                Modifier.fillMaxWidth(),
                enabled = !state.creating &&
                    state.name.trim().isNotEmpty() &&
                    state.nameError == null &&
                    state.descriptionError == null,
                loading = state.creating,
                tag = "mls-create-submit"
            )
        }
    }
}
