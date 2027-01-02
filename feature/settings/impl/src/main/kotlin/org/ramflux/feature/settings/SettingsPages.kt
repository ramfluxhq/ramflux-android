// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.fragment.app.FragmentActivity
import java.util.Locale
import kotlinx.coroutines.delay
import org.ramflux.data.AccountCode
import org.ramflux.data.AccountDeleteMode
import org.ramflux.data.AppLanguage
import org.ramflux.data.BiometricAvailability
import org.ramflux.data.BiometricPromptCopy
import org.ramflux.data.ContactRequestPolicy
import org.ramflux.data.PairingWireResult
import org.ramflux.data.shortAccountId
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.*
import org.ramflux.feature.settings.impl.R

/** A titled group of rows on one card, delegating to the shared [KitSectionCard]. */
@Composable
internal fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    KitSectionCard(title = title, content = content)
}

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.generalPage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    if (state.accountLabel != null) {
        item("profile-avatar") {
            val theme = LocalRFTheme.current
            val cardShape = RoundedCornerShape(theme.radius_card.dp)
            val displayName = state.accountLabel.ifEmpty { stringResource(R.string.settings_account_name_fallback) }
            val handle = state.usernameName?.trim()?.takeIf { it.isNotEmpty() }?.let { USERNAME_AT_CHAR.toString() + it }
            val shortId = state.accountShortId?.trim()?.takeIf { it.isNotEmpty() }
            val changeAvatarLabel = stringResource(R.string.settings_avatar_change)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(theme.surface_white)
                    .border(PROFILE_HAIRLINE.dp, theme.line_soft, cardShape)
                    .padding(horizontal = theme.gap.dp, vertical = PROFILE_CARD_PAD_V.dp)
                    .testTag("settings-profile-header"),
                verticalArrangement = Arrangement.spacedBy(PROFILE_SECTION_GAP.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PROFILE_ROW_GAP.dp)
                ) {
                    Box(
                        Modifier
                            .size(PROFILE_AVATAR_SIZE.dp)
                            .clickable(
                                enabled = !state.avatar.working,
                                role = Role.Button,
                                onClickLabel = changeAvatarLabel
                            ) { onAction(SettingsAction.PickAvatar) }
                    ) {
                        KitAccountAvatar(
                            name = state.accountLabel,
                            accountId = state.accountId,
                            size = PROFILE_AVATAR_SIZE,
                            tag = "settings-own-avatar",
                            imagePath = state.avatar.localPath
                        )
                    }
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(PROFILE_ACTION_GAP.dp)
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(theme.radius_sm.dp))
                                .clickable(role = Role.Button) { onAction(SettingsAction.Page(SettingsPage.ACCOUNT)) }
                                .testTag("settings-profile-card"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(PROFILE_ACTION_GAP.dp)
                        ) {
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(PROFILE_META_GAP.dp)
                            ) {
                                KitText(
                                    displayName,
                                    style = kitStyle(theme.size_subheading, FontWeight.SemiBold, theme.text, PROFILE_LINE_TITLE),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                when {
                                    handle != null -> KitText(
                                        handle,
                                        style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, PROFILE_LINE_TITLE),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    shortId != null -> KitText(
                                        shortId,
                                        style = kitMonoStyle(theme.size_meta, theme.secondary, line = PROFILE_LINE_TITLE),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (state.avatar.working) {
                                    KitMeta(stringResource(R.string.settings_avatar_updating), tag = "settings-avatar-working")
                                }
                            }
                            KitIcon("chevron-right", CHEVRON_SIZE, theme.control)
                        }
                        if (!state.avatar.confirmRemove) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(PROFILE_ACTION_GAP.dp),
                                verticalArrangement = Arrangement.spacedBy(PROFILE_PILL_GAP.dp)
                            ) {
                                ProfileActionPill(
                                    label = changeAvatarLabel,
                                    icon = "camera",
                                    fill = theme.surface,
                                    border = theme.line_soft,
                                    ink = theme.text,
                                    enabled = !state.avatar.working,
                                    loading = state.avatar.working,
                                    tag = "settings-avatar-change",
                                    onClick = { onAction(SettingsAction.PickAvatar) }
                                )
                                if (state.avatar.hasAvatar) {
                                    ProfileActionPill(
                                        label = stringResource(R.string.settings_avatar_remove),
                                        icon = null,
                                        fill = theme.danger_bg,
                                        border = Color.Transparent,
                                        ink = theme.danger,
                                        enabled = !state.avatar.working,
                                        loading = false,
                                        tag = "settings-avatar-remove",
                                        onClick = { onAction(SettingsAction.RequestRemoveAvatar) }
                                    )
                                }
                            }
                        }
                    }
                }
                state.avatar.problem?.let { problem ->
                    KitTipBar(problem.render(), "circle-alert", Modifier.testTag("settings-avatar-problem"))
                }
                if (state.avatar.confirmRemove) {
                    KitSecurityWarning(
                        stringResource(R.string.settings_avatar_remove_confirm_title),
                        stringResource(R.string.settings_avatar_remove_confirm_body),
                        KitWarningTone.Warning
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(PROFILE_ACTION_GAP.dp)) {
                        KitButton(
                            stringResource(R.string.settings_cancel),
                            { onAction(SettingsAction.CancelRemoveAvatar) },
                            Modifier.weight(1f),
                            kind = KitButtonKind.Secondary,
                            size = KitButtonSize.Card,
                            tag = "settings-avatar-remove-cancel",
                            tagTarget = true
                        )
                        KitButton(
                            stringResource(R.string.settings_avatar_remove),
                            { onAction(SettingsAction.ConfirmRemoveAvatar) },
                            Modifier.weight(1f),
                            kind = KitButtonKind.Destructive,
                            size = KitButtonSize.Card,
                            enabled = !state.avatar.working,
                            tag = "settings-avatar-remove-confirm",
                            tagTarget = true
                        )
                    }
                }
            }
        }
    }
    item("group-account") {
        SettingsGroup(stringResource(R.string.settings_group_account)) {
            KitRow(
                stringResource(R.string.settings_account_security),
                {
                    if (state.accountLabel != null) {
                        onAction(SettingsAction.Page(SettingsPage.ACCOUNT))
                    } else if (state.accountRequired) {
                        onAction(SettingsAction.OpenAccount)
                    }
                },
                icon = "user-round",
                // The open account's name, or the neutral "Account" when it has none, with its short id line.
                value = state.accountLabel?.let { it.ifEmpty { stringResource(R.string.settings_account_name_fallback) } }
                    ?: stringResource(R.string.settings_account_needed_short),
                detail = state.accountShortId.takeIf { state.accountLabel != null },
                detailMono = true,
                enabled = state.accountLabel != null || state.accountRequired,
                testTag = "account-security"
            )
            // Glossary rule 3: a restored account whose networking is pending and whose device is not authorized.
            if (state.networkingRecovery) {
                KitRow(
                    stringResource(R.string.settings_recover_networking),
                    { onAction(SettingsAction.RecoverNetworking) },
                    icon = "network",
                    value = stringResource(R.string.settings_networking_pending),
                    enabled = !state.confirmNetworkingRecovery,
                    testTag = "recover-networking"
                )
            }
            KitRow(
                stringResource(R.string.settings_devices_sync),
                { onAction(SettingsAction.Page(SettingsPage.DEVICES)) },
                icon = "smartphone",
                value = stringResource(R.string.settings_devices_sync_help),
                divider = false,
                testTag = "devices"
            )
        }
    }
    if (state.networkingRecovery && state.confirmNetworkingRecovery) {
        item("recover-networking-confirm") {
            Column(
                Modifier.testTag("recover-networking-confirm"),
                verticalArrangement = Arrangement.spacedBy(LocalRFTheme.current.gap.dp)
            ) {
                KitSecurityWarning(
                    stringResource(R.string.settings_recover_networking_confirm_title),
                    stringResource(R.string.settings_recover_networking_confirm_body),
                    KitWarningTone.Warning
                )
                KitButton(
                    stringResource(R.string.settings_recover_networking_continue),
                    { onAction(SettingsAction.ConfirmRecoverNetworking) },
                    tag = "recover-networking-continue"
                )
                KitButton(
                    stringResource(R.string.settings_cancel),
                    { onAction(SettingsAction.DismissRecoverNetworking) },
                    kind = KitButtonKind.Secondary,
                    tag = "recover-networking-dismiss"
                )
            }
        }
    }
    item("group-data") {
        SettingsGroup(stringResource(R.string.settings_group_data)) {
            KitRow(
                stringResource(R.string.settings_nodes),
                { onAction(SettingsAction.Connections) },
                icon = "network",
                value = stringResource(R.string.settings_manage_connections),
                testTag = "connections"
            )
            KitRow(
                stringResource(R.string.settings_backup_restore),
                { onAction(SettingsAction.Backup) },
                icon = "database-backup",
                value = stringResource(R.string.settings_backup_restore_help),
                testTag = "backup"
            )
            KitRow(
                stringResource(R.string.settings_storage),
                { onAction(SettingsAction.Storage) },
                icon = "hard-drive",
                value = stringResource(R.string.settings_storage_help),
                enabled = state.accountLabel != null,
                divider = false,
                testTag = "storage"
            )
        }
    }
    item("group-app") {
        SettingsGroup(stringResource(R.string.settings_group_app)) {
            KitRow(
                stringResource(R.string.settings_appearance_language),
                { onAction(SettingsAction.Page(SettingsPage.APPEARANCE)) },
                icon = "palette",
                value = stringResource(R.string.settings_appearance_language_help),
                testTag = "appearance"
            )
            KitRow(
                stringResource(R.string.settings_diagnostics_about),
                { onAction(SettingsAction.Page(SettingsPage.DIAGNOSTICS)) },
                icon = "activity",
                value = stringResource(R.string.settings_diagnostics_about_help),
                testTag = "diagnostics"
            )
            KitRow(
                stringResource(R.string.settings_permissions),
                { onAction(SettingsAction.Permissions) },
                icon = "sliders-horizontal",
                testTag = "permissions"
            )
            KitRow(
                stringResource(R.string.settings_delivery),
                { onAction(SettingsAction.Delivery) },
                icon = "bell",
                value = stringResource(R.string.settings_delivery_help),
                divider = false,
                testTag = "delivery"
            )
        }
    }
}

internal fun LazyListScope.accountPage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    item("account-rows") {
        SettingsGroup(stringResource(R.string.settings_security)) {
            KitRow(
                stringResource(R.string.settings_change_code),
                { onAction(SettingsAction.OpenCodeChange) },
                icon = "lock-keyhole",
                value = stringResource(R.string.settings_change_code_help),
                enabled = state.accountLabel != null && !state.codeChange.working,
                testTag = "change-code"
            )
            KitRow(
                stringResource(R.string.settings_my_card),
                { onAction(SettingsAction.MyCard) },
                icon = "qr-code",
                value = stringResource(R.string.settings_my_card_help),
                enabled = state.accountLabel != null,
                testTag = "my-card"
            )
            KitRow(
                stringResource(R.string.settings_privacy),
                { onAction(SettingsAction.Page(SettingsPage.PRIVACY)) },
                icon = "shield",
                value = stringResource(R.string.settings_privacy_help),
                divider = false,
                testTag = "privacy"
            )
        }
    }
    if (state.codeChange.done) {
        item("code-changed") {
            KitTipBar(stringResource(R.string.settings_code_changed), "circle-check", tag = "code-changed")
        }
    }
    if (state.codeChange.open || state.codeChange.working) item("code-form") { CodeChangeForm(state.codeChange, onAction) }
    item("account-exit") {
        val theme = LocalRFTheme.current
        val showUnlink = state.accountDelete.capabilityLoaded && !state.accountDelete.localDeviceIsPrimary
        SettingsGroup(stringResource(R.string.settings_account_exit)) {
            KitRow(
                stringResource(R.string.settings_sign_out),
                { onAction(SettingsAction.AccountExit(SettingsAccountExit.SIGN_OUT)) },
                icon = "user-minus",
                value = stringResource(R.string.settings_sign_out_help),
                enabled = state.accountLabel != null,
                testTag = "sign-out"
            )
            KitRow(
                stringResource(R.string.settings_remove_account),
                { onAction(SettingsAction.AccountExit(SettingsAccountExit.REMOVE)) },
                icon = "trash-2",
                value = stringResource(R.string.settings_remove_account_help),
                enabled = state.accountLabel != null,
                testTag = "remove-account"
            )
            if (showUnlink) {
                KitRow(
                    stringResource(R.string.settings_unlink_device),
                    { onAction(SettingsAction.AccountExit(SettingsAccountExit.UNLINK_SELF)) },
                    icon = "unlink",
                    value = stringResource(R.string.settings_unlink_device_help),
                    enabled = state.accountLabel != null,
                    testTag = "unlink-device"
                )
            }
            KitRow(
                stringResource(R.string.settings_delete_account),
                { onAction(SettingsAction.OpenDeleteAccount) },
                icon = "trash-2",
                value = stringResource(R.string.settings_delete_account_help),
                enabled = state.accountLabel != null,
                labelTone = theme.danger,
                divider = false,
                testTag = "delete-account"
            )
        }
    }
}

internal fun LazyListScope.deleteAccountPage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    val delete = state.accountDelete
    item("delete-warning") {
        KitSecurityWarning(
            stringResource(R.string.settings_delete_account_title),
            stringResource(R.string.settings_delete_account_facts),
            KitWarningTone.Danger
        )
    }
    delete.problem?.let { problem ->
        item("delete-problem") {
            KitTipBar(problem.render(), "circle-alert", Modifier.testTag("delete-account-problem"))
        }
    }
    when (delete.mode) {
        AccountDeleteMode.PRIMARY_REAUTH -> {
            when (delete.step) {
                SettingsDeleteAuthStep.OVERVIEW -> item("delete-primary-overview") {
                    DeletePrimaryOverview(state, delete, onAction)
                }
                SettingsDeleteAuthStep.CODE_KEYPAD -> item("delete-primary-code") {
                    DeleteCodeKeypad(delete, onAction)
                }
                SettingsDeleteAuthStep.RECOVERY_PHRASE -> item("delete-primary-phrase") {
                    DeleteRecoveryPhraseForm(delete, onAction)
                }
            }
        }
        AccountDeleteMode.RECOVERY_PHRASE_ONLY -> {
            item("delete-secondary-explain") {
                KitTipBar(
                    stringResource(R.string.settings_delete_secondary_explain),
                    "info",
                    Modifier.testTag("delete-secondary-explain")
                )
            }
            item("delete-secondary-phrase") {
                DeleteRecoveryPhraseForm(delete, onAction)
            }
            item("delete-secondary-unlink") {
                SettingsGroup(stringResource(R.string.settings_unlink_device)) {
                    KitRow(
                        stringResource(R.string.settings_unlink_device),
                        { onAction(SettingsAction.AccountExit(SettingsAccountExit.UNLINK_SELF)) },
                        icon = "unlink",
                        value = stringResource(R.string.settings_unlink_device_help),
                        enabled = !delete.working && state.accountLabel != null,
                        divider = false,
                        testTag = "delete-page-unlink-device"
                    )
                }
            }
        }
        AccountDeleteMode.UNAVAILABLE -> {
            item("delete-unavailable") {
                KitTipBar(
                    stringResource(R.string.settings_delete_unavailable),
                    "info",
                    Modifier.testTag("delete-account-unavailable")
                )
            }
            if (delete.capabilityLoaded && !delete.localDeviceIsPrimary) {
                item("delete-unavailable-unlink") {
                    SettingsGroup(stringResource(R.string.settings_unlink_device)) {
                        KitRow(
                            stringResource(R.string.settings_unlink_device),
                            { onAction(SettingsAction.AccountExit(SettingsAccountExit.UNLINK_SELF)) },
                            icon = "unlink",
                            value = stringResource(R.string.settings_unlink_device_help),
                            enabled = !delete.working && state.accountLabel != null,
                            divider = false,
                            testTag = "delete-page-unlink-device"
                        )
                    }
                }
            }
            item("delete-unavailable-cancel") {
                KitButton(
                    stringResource(R.string.settings_cancel),
                    { onAction(SettingsAction.Back) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    tag = "delete-account-cancel"
                )
            }
        }
    }
}

@Composable
private fun DeletePrimaryOverview(state: SettingsState, delete: SettingsAccountDelete, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    val fragmentActivity = remember(context) { context.findSettingsFragmentActivity() }
    val bioTitle = stringResource(R.string.settings_delete_biometric_title)
    val bioSubtitle = stringResource(R.string.settings_delete_biometric_subtitle)
    val bioNegative = stringResource(R.string.settings_delete_biometric_use_code)
    Column(Modifier.testTag("delete-primary-overview"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        // Cancel is placed first/equal alongside a single-tap destructive Delete Account button (zero hold/countdown).
        Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                stringResource(R.string.settings_cancel),
                { onAction(SettingsAction.Back) },
                Modifier.weight(1f),
                kind = KitButtonKind.Secondary,
                enabled = !delete.working,
                tag = "delete-account-cancel"
            )
            KitButton(
                stringResource(R.string.settings_delete_account_confirm),
                {
                    if (delete.biometricAvailable && fragmentActivity != null) {
                        onAction(
                            SettingsAction.DeleteAccountWithBiometrics(
                                fragmentActivity,
                                BiometricPromptCopy(bioTitle, bioSubtitle, bioNegative)
                            )
                        )
                    } else {
                        onAction(SettingsAction.DeleteAccountUseCode)
                    }
                },
                Modifier.weight(1f),
                kind = KitButtonKind.Destructive,
                enabled = !delete.working && state.accountLabel != null,
                loading = delete.working,
                tag = "delete-account-confirm"
            )
        }
        KitButton(
            stringResource(R.string.settings_delete_use_phrase_instead),
            { onAction(SettingsAction.DeleteAccountUsePhrase) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Text,
            enabled = !delete.working,
            tag = "delete-account-use-phrase"
        )
    }
}

@Composable
private fun DeleteCodeKeypad(delete: SettingsAccountDelete, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(Modifier.testTag("delete-code-keypad"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitCodeField(
            stringResource(R.string.settings_delete_code_label),
            delete.codeDigits,
            focused = true,
            helper = stringResource(R.string.settings_delete_code_help),
            tag = "delete-code-field"
        )
        for (row in KEYPAD) {
            Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                for (key in row) {
                    Box(Modifier.weight(1f)) {
                        when (key) {
                            KEY_NONE -> Unit
                            KEY_DELETE -> KitButton(
                                stringResource(R.string.settings_code_delete),
                                { onAction(SettingsAction.DeleteCodeDigit(null)) },
                                kind = KitButtonKind.Secondary,
                                enabled = !delete.working,
                                tag = "delete-code-delete"
                            )
                            else -> KitButton(
                                key.toString(),
                                { onAction(SettingsAction.DeleteCodeDigit('0' + key)) },
                                kind = KitButtonKind.Secondary,
                                enabled = !delete.working,
                                tag = "delete-code-key-$key"
                            )
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                stringResource(R.string.settings_cancel),
                { onAction(SettingsAction.CancelDeleteAuth) },
                Modifier.weight(1f),
                kind = KitButtonKind.Secondary,
                enabled = !delete.working,
                tag = "delete-code-cancel"
            )
            KitButton(
                stringResource(R.string.settings_delete_account_confirm),
                { onAction(SettingsAction.SubmitDeleteWithCode) },
                Modifier.weight(1f),
                kind = KitButtonKind.Destructive,
                enabled = !delete.working && delete.codeDigits == AccountCode.DIGITS,
                loading = delete.working,
                tag = "delete-account-code-submit"
            )
        }
        KitButton(
            stringResource(R.string.settings_delete_use_phrase_instead),
            { onAction(SettingsAction.DeleteAccountUsePhrase) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Text,
            enabled = !delete.working,
            tag = "delete-account-use-phrase"
        )
    }
}

@Composable
private fun DeleteRecoveryPhraseForm(delete: SettingsAccountDelete, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    var phrase by remember { mutableStateOf("") }
    Column(Modifier.testTag("delete-phrase-form"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitTextField(
            phrase,
            { phrase = it },
            label = stringResource(R.string.settings_delete_phrase_label),
            helper = stringResource(R.string.settings_delete_phrase_help),
            enabled = !delete.working,
            tag = "delete-phrase-input",
            secure = true
        )
        Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                stringResource(R.string.settings_cancel),
                {
                    phrase = ""
                    if (delete.mode == AccountDeleteMode.PRIMARY_REAUTH) {
                        onAction(SettingsAction.CancelDeleteAuth)
                    } else {
                        onAction(SettingsAction.Back)
                    }
                },
                Modifier.weight(1f),
                kind = KitButtonKind.Secondary,
                enabled = !delete.working,
                tag = "delete-phrase-cancel"
            )
            KitButton(
                stringResource(R.string.settings_delete_account_confirm),
                {
                    val chars = phrase.toCharArray()
                    phrase = ""
                    onAction(SettingsAction.SubmitDeleteWithPhrase(chars))
                },
                Modifier.weight(1f),
                kind = KitButtonKind.Destructive,
                enabled = !delete.working && phrase.isNotBlank(),
                loading = delete.working,
                tag = "delete-account-phrase-submit"
            )
        }
    }
}

private tailrec fun Context.findSettingsFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findSettingsFragmentActivity()
    else -> null
}

@Composable
private fun CodeChangeForm(form: SettingsCodeChange, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    // The keypad types into the first unfinished field: current, then new, then the repeat.
    val target = when {
        form.currentDigits < 6 -> 0
        form.nextDigits < 6 -> 1
        else -> 2
    }
    Column(Modifier.testTag("code-form"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitCodeField(stringResource(R.string.settings_code_current), form.currentDigits, focused = target == 0, tag = "code-current")
        KitCodeField(
            stringResource(R.string.settings_code_new),
            form.nextDigits,
            focused = target == 1,
            error = form.problem?.render(),
            helper = stringResource(R.string.settings_code_new_help),
            tag = "code-new"
        )
        KitCodeField(
            stringResource(R.string.settings_code_repeat),
            form.repeatDigits,
            focused = target == 2,
            error = if (form.mismatch) stringResource(R.string.settings_code_mismatch) else null,
            tag = "code-repeat"
        )
        // Digits go straight to the view model's erasable arrays: no text editor, IME or undo history holds them.
        for (row in KEYPAD) {
            Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                for (key in row) {
                    Box(Modifier.weight(1f)) {
                        when (key) {
                            KEY_NONE -> Unit
                            KEY_DELETE -> KitButton(
                                stringResource(R.string.settings_code_delete),
                                { onAction(codeKey(target, form, null)) },
                                kind = KitButtonKind.Secondary,
                                enabled = !form.working,
                                tag = "code-delete"
                            )
                            else -> KitButton(
                                key.toString(),
                                { onAction(codeKey(target, form, '0' + key)) },
                                kind = KitButtonKind.Secondary,
                                enabled = !form.working,
                                tag = "code-key-$key"
                            )
                        }
                    }
                }
            }
        }
        KitButton(
            stringResource(R.string.settings_code_submit),
            { onAction(SettingsAction.SubmitCodeChange) },
            enabled = !form.working && form.currentDigits == 6 && form.nextDigits == 6 && form.repeatDigits == 6 && !form.mismatch,
            tag = "code-submit"
        )
        KitButton(stringResource(R.string.settings_cancel), {
            onAction(SettingsAction.CloseCodeChange)
        }, kind = KitButtonKind.Secondary, enabled = !form.working, tag = "code-cancel")
    }
}

/** The action for a keypad key: a digit goes to the target field; delete steps back to the new code from an empty repeat. */
private fun codeKey(target: Int, form: SettingsCodeChange, digit: Char?): SettingsAction = when {
    target == 2 && (digit != null || form.repeatDigits > 0) -> SettingsAction.RepeatDigit(digit)
    target == 2 -> SettingsAction.CodeDigit(true, null)
    else -> SettingsAction.CodeDigit(target == 1, digit)
}

internal fun LazyListScope.privacyPage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    val privacy = state.privacy
    item("privacy-policy") {
        val theme = LocalRFTheme.current
        val auto = privacy.policy == ContactRequestPolicy.AUTO_ACCEPT
        SettingsGroup(stringResource(R.string.settings_contact_requests)) {
            // One switch (D-15): off means every request is reviewed.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_requests_auto_switch))
                    Text(
                        stringResource(if (auto) R.string.settings_requests_auto_help else R.string.settings_requests_manual_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.secondary
                    )
                }
                KitSwitch(
                    checked = auto,
                    onChecked = {
                        onAction(
                            SettingsAction.RequestPolicy(if (it) ContactRequestPolicy.AUTO_ACCEPT else ContactRequestPolicy.MANUAL)
                        )
                    },
                    enabled = !privacy.loading && privacy.policy != null,
                    label = stringResource(R.string.settings_requests_auto_switch),
                    tag = "policy:auto",
                    stateKnown = privacy.policy != null
                )
            }
        }
    }
    privacy.problem?.let { problem ->
        item("privacy-error") { KitTipBar(problem.render(), "circle-alert") }
    }
    item("app-lock-entry") {
        SettingsGroup(stringResource(R.string.settings_app_lock)) {
            KitRow(
                stringResource(R.string.settings_app_lock),
                { onAction(SettingsAction.Page(SettingsPage.APP_LOCK)) },
                value = if (state.appLock.loaded) {
                    stringResource(if (state.appLock.enabled) R.string.settings_app_lock_on else R.string.settings_app_lock_off)
                } else {
                    null
                },
                divider = false,
                testTag = "app-lock"
            )
        }
    }
    item("open-account") {
        val theme = LocalRFTheme.current
        val reachOpen = privacy.reach?.mode == org.ramflux.data.AccountReachMode.OPEN
        SettingsGroup(stringResource(R.string.settings_open_account_mode)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_open_reach_switch))
                    Text(
                        stringResource(
                            if (reachOpen) {
                                R.string.settings_open_reach_on_help
                            } else {
                                R.string.settings_open_reach_off_help
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.secondary
                    )
                }
                KitSwitch(
                    checked = reachOpen,
                    onChecked = { onAction(SettingsAction.AccountReach(it)) },
                    enabled = !privacy.reachLoading && privacy.reach != null,
                    label = stringResource(R.string.settings_open_reach_switch),
                    tag = "open-account",
                    stateKnown = privacy.reach != null
                )
            }
            privacy.reachProblem?.let { problem ->
                KitTipBar(
                    problem.render(),
                    "circle-alert",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp)
                )
            }
            // The directory's answer for this account (`username.status`), or its typed refusal; the page claims or changes it.
            KitRow(
                stringResource(R.string.settings_username),
                { onAction(SettingsAction.Page(SettingsPage.USERNAME)) },
                value = state.username?.render(),
                enabled = state.accountLabel != null,
                divider = false,
                testTag = "username"
            )
        }
    }
    item("call-privacy") {
        val theme = LocalRFTheme.current
        val alwaysRelay = privacy.callAlwaysRelay == true
        SettingsGroup(stringResource(R.string.settings_calls_privacy)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_call_always_relay_switch))
                    Text(
                        stringResource(R.string.settings_call_always_relay_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.secondary
                    )
                }
                KitSwitch(
                    checked = alwaysRelay,
                    onChecked = { onAction(SettingsAction.CallAlwaysRelay(it)) },
                    enabled = !privacy.callAlwaysRelayLoading && privacy.callAlwaysRelay != null,
                    label = stringResource(R.string.settings_call_always_relay_switch),
                    tag = "call-always-relay",
                    stateKnown = privacy.callAlwaysRelay != null
                )
            }
            privacy.callAlwaysRelayProblem?.let { problem ->
                KitTipBar(
                    problem.render(),
                    "circle-alert",
                    Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp)
                )
            }
        }
    }
}

/**
 * The username page: the state the directory reports for this account, then the claim or change form. The recovery phrase
 * is typed into a masked field and handed to the view model as characters; it is never kept in state.
 */
internal fun LazyListScope.usernamePage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    val form = state.usernameClaim
    val isPending = state.usernameState == USERNAME_STATE_PENDING
    val committed = state.usernameState == USERNAME_STATE_COMMITTED ||
        (state.usernameState == null && (state.username as? UiText.Resource)?.id == R.string.settings_username_value)
    item("username-state") {
        val rendered = state.username?.render()
        var copied by remember(rendered) { mutableStateOf(false) }
        val context = LocalContext.current
        LaunchedEffect(copied) {
            if (copied) {
                delay(COPIED_RESET_MS)
                copied = false
            }
        }
        SettingsGroup(stringResource(R.string.settings_username_title)) {
            KitRow(
                stringResource(R.string.settings_username),
                {},
                value = if (copied) stringResource(R.string.settings_copied) else rendered,
                locked = true,
                trailing = KitRowTrailing.None,
                trailingContent = if (committed && rendered != null) {
                    {
                        KitIconButton(
                            icon = if (copied) "check" else "copy",
                            label = stringResource(if (copied) R.string.settings_copied else R.string.settings_copy),
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("", rendered))
                                copied = true
                            },
                            tag = "username-copy"
                        )
                    }
                } else {
                    null
                },
                divider = false,
                testTag = "username-state"
            )
        }
    }
    item("username-actions", contentType = "body") {
        val theme = LocalRFTheme.current
        Column(Modifier.padding(horizontal = theme.gap.dp), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            form.outcome?.let { KitTipBar(it.render(), "info") }
            if (isPending && form.step == SettingsUsernameStep.CLOSED) {
                KitButton(
                    stringResource(R.string.settings_username_refresh),
                    { onAction(SettingsAction.Refresh) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    enabled = !state.loading && !form.working,
                    tag = "username-refresh"
                )
            }
            if (form.step == SettingsUsernameStep.CLOSED) {
                KitButton(
                    stringResource(R.string.settings_username_claim),
                    { onAction(SettingsAction.OpenUsernameClaim) },
                    Modifier.fillMaxWidth(),
                    enabled = state.accountLabel != null && !form.working,
                    tag = "username-claim"
                )
            }
        }
    }
    if (form.step == SettingsUsernameStep.NAME) {
        item("username-name", contentType = "body") {
            val theme = LocalRFTheme.current
            Column(Modifier.padding(horizontal = theme.gap.dp), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                KitTextField(
                    form.name,
                    { onAction(SettingsAction.UsernameName(it)) },
                    label = stringResource(R.string.settings_username_name_label),
                    placeholder = stringResource(R.string.settings_username_name_placeholder),
                    error = form.problem?.render(),
                    helper = stringResource(R.string.settings_username_name_help),
                    enabled = !form.working,
                    tag = "username-name",
                    imeAction = ImeAction.Done,
                    onImeAction = { if (!form.working) onAction(SettingsAction.UsernameNext) }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    Box(Modifier.weight(1f)) {
                        KitButton(stringResource(R.string.settings_username_next), {
                            onAction(SettingsAction.UsernameNext)
                        }, Modifier.fillMaxWidth(), tag = "username-next")
                    }
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            stringResource(R.string.settings_username_cancel),
                            { onAction(SettingsAction.CancelUsername) },
                            Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            tag = "username-cancel"
                        )
                    }
                }
            }
        }
    }
    if (form.step == SettingsUsernameStep.PHRASE) item("username-phrase", contentType = "body") { UsernamePhraseForm(form, onAction) }
}

/** The recovery-phrase step of the claim. The typed text lives only in this composable until it is handed over as characters. */
@Composable
private fun UsernamePhraseForm(form: SettingsUsernameClaim, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    var phrase by remember { mutableStateOf("") }
    Column(
        Modifier.padding(horizontal = theme.gap.dp).testTag("username-phrase-form"),
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        Text(stringResource(R.string.settings_username_phrase_title))
        KitTextField(
            phrase,
            { phrase = it },
            label = stringResource(R.string.settings_username_phrase_label),
            error = form.problem?.render(),
            helper = stringResource(R.string.settings_username_phrase_help),
            enabled = !form.working,
            tag = "username-phrase",
            secure = true
        )
        if (form.working) Text(stringResource(R.string.settings_username_publishing), color = theme.secondary)
        Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            Box(Modifier.weight(1f)) {
                KitButton(
                    stringResource(R.string.settings_username_confirm),
                    {
                        val chars = phrase.toCharArray()
                        phrase = ""
                        onAction(SettingsAction.ClaimUsername(chars))
                    },
                    Modifier.fillMaxWidth(),
                    enabled = phrase.isNotBlank() && !form.working,
                    tag = "username-confirm"
                )
            }
            Box(Modifier.weight(1f)) {
                KitButton(
                    stringResource(R.string.settings_username_cancel),
                    {
                        phrase = ""
                        onAction(SettingsAction.CancelUsername)
                    },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    enabled = !form.working,
                    tag = "username-cancel-phrase"
                )
            }
        }
    }
}

/**
 * The app lock page. The switch and the timeouts wait for the first read and stay off while the SDK reports the lock
 * unavailable on this device; the biometric row is shown disabled until the core offers presence unlock.
 */
internal fun LazyListScope.appLockPage(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    val lock = state.appLock
    val usable = lock.loaded && !lock.loading && lock.unavailable == null && !lock.reauthOpen
    // Turning the lock on needs no code; turning it off is a weakening, so it waits out a throttle.
    val switchUsable = usable && (!lock.enabled || lock.waitSecs == 0L)
    item("app-lock-switch") {
        val theme = LocalRFTheme.current
        SettingsGroup(stringResource(R.string.settings_app_lock_title)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.settings_app_lock_switch), Modifier.weight(1f))
                KitSwitch(
                    checked = lock.enabled,
                    onChecked = { onAction(SettingsAction.SetAppLock(it)) },
                    enabled = switchUsable,
                    label = stringResource(R.string.settings_app_lock_switch),
                    tag = "app-lock-switch",
                    stateKnown = lock.loaded
                )
            }
        }
    }
    if (lock.loaded && lock.enabled) {
        item("app-lock-timeouts") {
            SettingsGroup(stringResource(R.string.settings_app_lock_timeout)) {
                APP_LOCK_TIMEOUTS.forEachIndexed { index, timeout ->
                    KitRow(
                        stringResource(appLockTimeoutLabel(timeout)),
                        { onAction(SettingsAction.AppLockTimeout(timeout)) },
                        trailing = if (lock.timeoutMs == timeout) KitRowTrailing.Check else KitRowTrailing.None,
                        // A longer timeout weakens the lock: it waits out a throttle. A shorter one needs no code.
                        enabled = usable && lock.enabled && (timeout <= lock.timeoutMs || lock.waitSecs == 0L),
                        divider = index != APP_LOCK_TIMEOUTS.lastIndex,
                        testTag = "app-lock-timeout:$timeout"
                    )
                }
            }
        }
    }
    item("app-lock-now") {
        SettingsGroup(stringResource(R.string.settings_lock_now)) {
            KitRow(
                stringResource(R.string.settings_lock_now),
                { onAction(SettingsAction.Lock) },
                icon = "lock",
                value = stringResource(R.string.settings_lock_account_help),
                // The one lock entry: it needs the app lock on, so the two lock concepts are not shown side by side.
                enabled = usable && lock.enabled && state.accountLabel != null,
                divider = false,
                testTag = "lock-account"
            )
        }
    }
    item("app-lock-biometric") {
        val bioStatusRes = when (lock.biometricAvailability) {
            BiometricAvailability.AVAILABLE -> if (lock.biometricEnrolled) {
                R.string.settings_app_lock_biometric_enabled
            } else {
                R.string.settings_app_lock_biometric_available
            }
            BiometricAvailability.NOT_ENROLLED -> R.string.settings_app_lock_biometric_not_enrolled
            BiometricAvailability.UNAVAILABLE -> R.string.settings_app_lock_biometric_unavailable
        }
        SettingsGroup(stringResource(R.string.settings_app_lock_biometric_group)) {
            KitRow(
                stringResource(R.string.settings_app_lock_biometric),
                {},
                icon = "scan-face",
                value = stringResource(bioStatusRes),
                locked = true,
                trailing = KitRowTrailing.None,
                divider = false,
                testTag = "app-lock-biometric"
            )
        }
    }
    item("app-lock-explain") {
        KitMeta(stringResource(R.string.settings_app_lock_explain))
    }
    lock.unavailable?.let { message ->
        item("app-lock-unavailable") { KitTipBar(message.render(), "info") }
    }
    lock.problem?.let { message ->
        item("app-lock-error") { KitTipBar(message.render(), "circle-alert") }
    }
    if (lock.wrongCode) {
        item("app-lock-wrong-code") {
            KitTipBar(stringResource(R.string.settings_app_lock_wrong_code), "circle-alert", tag = "app-lock-wrong-code")
        }
    }
    if (lock.notChanged) {
        item("app-lock-not-changed") {
            KitTipBar(stringResource(R.string.settings_app_lock_not_changed), "info", tag = "app-lock-not-changed")
        }
    }
    if (lock.waitSecs > 0L) {
        item("app-lock-wait") {
            val wait = stringResource(
                R.string.settings_app_lock_countdown,
                (lock.waitSecs / 60).toString().padStart(2, '0'),
                (lock.waitSecs % 60).toString().padStart(2, '0')
            )
            KitTipBar(stringResource(R.string.settings_app_lock_wait, wait), "clock-3", tag = "app-lock-wait")
        }
    }
    if (lock.exhausted) {
        item("app-lock-exhausted") {
            Column(verticalArrangement = Arrangement.spacedBy(LocalRFTheme.current.gap.dp)) {
                KitTipBar(stringResource(R.string.settings_app_lock_exhausted), "shield-alert", tag = "app-lock-exhausted")
                KitButton(
                    stringResource(R.string.settings_app_lock_restore),
                    { onAction(SettingsAction.RecoverAccount) },
                    Modifier.fillMaxWidth(),
                    tag = "app-lock-restore"
                )
            }
        }
    }
}

/**
 * Whether the account-code sheet is marked secure. The app provides `false` only in the realrun build (test-only,
 * never shipped) because UI automation cannot read a secure window; every other build keeps it secure.
 */
val LocalAppLockReauthSecure = staticCompositionLocalOf { true }

/**
 * The account-code sheet for a change that weakens the lock. It is its own window, so screenshots and recordings of it
 * are refused; the digits go straight to the view model, and cancelling or dismissing it refuses the request.
 */
@Composable
internal fun AppLockReauthSheet(lock: SettingsAppLock, onAction: (SettingsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val secure = LocalAppLockReauthSecure.current
    val shape = shapeOf(theme.radius_dialog)
    // Under the app-lock cover the sheet is removed and the request refused (CancelReauth), as a dismissal does.
    CoverAwareDialog(
        onDismissRequest = { onAction(SettingsAction.CancelReauth) },
        properties = DialogProperties(
            usePlatformDefaultWidth = true,
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff
        )
    ) {
        Column(
            // A Dialog is its own window: test tags reach the accessibility tree as ids only when set here too.
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(theme.overlay)
                .border(DIALOG_STROKE.dp, theme.overlay_border, shape)
                .semantics { testTagsAsResourceId = true }
                .testTag("app-lock-reauth")
                .padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitSheetTitle(stringResource(R.string.settings_app_lock_reauth_title))
            KitSheetBody(
                stringResource(
                    if (lock.reauthTurnOff) R.string.settings_app_lock_reauth_off else R.string.settings_app_lock_reauth_longer
                )
            )
            KitCodeField(
                stringResource(R.string.settings_app_lock_code_label),
                lock.reauthDigits,
                focused = true,
                tag = "app-lock-code"
            )
            for (row in KEYPAD) {
                Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    for (key in row) {
                        Box(Modifier.weight(1f)) {
                            when (key) {
                                KEY_NONE -> Unit
                                KEY_DELETE -> KitButton(
                                    stringResource(R.string.settings_code_delete),
                                    { onAction(SettingsAction.ReauthDigit(null)) },
                                    kind = KitButtonKind.Secondary,
                                    tag = "app-lock-code-delete"
                                )
                                else -> KitButton(
                                    key.toString(),
                                    { onAction(SettingsAction.ReauthDigit('0' + key)) },
                                    kind = KitButtonKind.Secondary,
                                    tag = "app-lock-code-key-$key"
                                )
                            }
                        }
                    }
                }
            }
            KitButton(
                stringResource(R.string.settings_app_lock_confirm),
                { onAction(SettingsAction.SubmitReauth) },
                enabled = lock.reauthDigits == AccountCode.DIGITS,
                tag = "app-lock-confirm"
            )
            KitButton(
                stringResource(R.string.settings_cancel),
                { onAction(SettingsAction.CancelReauth) },
                kind = KitButtonKind.Secondary,
                tag = "app-lock-cancel"
            )
        }
    }
}

private fun appLockTimeoutLabel(timeoutMs: Long): Int = when (timeoutMs) {
    0L -> R.string.settings_app_lock_immediately
    60_000L -> R.string.settings_app_lock_1min
    300_000L -> R.string.settings_app_lock_5min
    900_000L -> R.string.settings_app_lock_15min
    else -> R.string.settings_app_lock_1h
}

internal fun LazyListScope.pairingPage(
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    drawInvitation: (Int, (CharArray) -> Unit) -> Unit,
    drawInvitationQr: (((Int, Int) -> Boolean) -> Unit) -> Unit
) {
    val pairing = state.pairing
    if (pairing.step == PairingStep.IDLE) {
        item("pairing-scan-header") {
            val theme = LocalRFTheme.current
            Column(verticalArrangement = Arrangement.spacedBy((theme.gap * .35f).dp)) {
                Text(
                    stringResource(R.string.settings_pairing_scan_prompt),
                    style = MaterialTheme.typography.titleMedium,
                    color = theme.text,
                    modifier = Modifier.testTag("pairing-scan-prompt")
                )
                KitMeta(stringResource(R.string.settings_pairing_scan_help))
            }
        }
    }
    pairing.problem?.let { problem ->
        item("pairing-error") { KitTipBar(problem.render(), "circle-alert", tag = "pairing-error") }
    }
    when (pairing.step) {
        PairingStep.IDLE -> {
            item("pairing-scanner") {
                PairingQrScannerCard(
                    enabled = state.canLinkNewDevice,
                    scanAttempt = pairing.scanAttempt,
                    onValidQr = { onAction(SettingsAction.ScanPairingQr(it)) },
                    onInvalidQr = { onAction(SettingsAction.InvalidPairingQr) }
                )
            }
            item("pairing-start") {
                KitButton(
                    stringResource(R.string.settings_pairing_show_qr_instead),
                    { onAction(SettingsAction.StartPairing) },
                    kind = KitButtonKind.Secondary,
                    enabled = state.canLinkNewDevice,
                    tag = "pairing-start"
                )
            }
        }
        PairingStep.ENDED -> {
            pairing.ended?.let { end -> item("pairing-ended") { PairingEnded(end, pairing.result) } }
            item("pairing-scan-again") {
                KitButton(
                    stringResource(R.string.settings_pairing_scan_again),
                    { onAction(SettingsAction.RestartPairingScan) },
                    enabled = state.canLinkNewDevice,
                    tag = "pairing-scan-again"
                )
            }
            item("pairing-start") {
                KitButton(
                    stringResource(R.string.settings_pairing_show_qr_instead),
                    { onAction(SettingsAction.StartPairing) },
                    kind = KitButtonKind.Secondary,
                    enabled = state.canLinkNewDevice,
                    tag = "pairing-start"
                )
            }
        }
        PairingStep.STARTING, PairingStep.WORKING -> item("pairing-working") {
            KitEmpty(
                "loader-circle",
                stringResource(
                    if (pairing.fromQrScan) R.string.settings_pairing_scan_connecting else R.string.settings_pairing_working
                ),
                ""
            )
        }
        PairingStep.INVITED -> {
            item("pairing-help") {
                KitSecurityWarning(
                    stringResource(R.string.settings_pairing_title),
                    stringResource(R.string.settings_pairing_help),
                    KitWarningTone.Warning
                )
            }
            item("pairing-invitation") { Invitation(pairing, onAction, drawInvitation, drawInvitationQr) }
        }
        PairingStep.COMPARE -> item("pairing-compare") {
            Column(verticalArrangement = Arrangement.spacedBy(LocalRFTheme.current.gap.dp)) {
                Text(stringResource(R.string.settings_pairing_compare))
                KitSasSymbols(
                    pairing.emoji,
                    modifier = Modifier.fillMaxWidth(),
                    tag = "pairing-emoji",
                    prefix = "pairing-sas"
                )
                KitButton(
                    stringResource(R.string.settings_pairing_match),
                    { onAction(SettingsAction.ComparePairing(true)) },
                    tag = "pairing-match"
                )
                KitButton(stringResource(R.string.settings_pairing_mismatch), {
                    onAction(SettingsAction.ComparePairing(false))
                }, kind = KitButtonKind.Destructive, tag = "pairing-mismatch")
            }
        }
        PairingStep.REVIEW -> item("pairing-review") {
            Column(verticalArrangement = Arrangement.spacedBy(LocalRFTheme.current.gap.dp)) {
                KitApprovalCard(
                    requester = pairing.peerName ?: stringResource(R.string.settings_pairing_unnamed),
                    status = stringResource(R.string.settings_pairing_waiting),
                    title = stringResource(R.string.settings_pairing_review),
                    scopeLabel = stringResource(R.string.settings_pairing_rights),
                    scopeDetail = pairing.capabilities.joinToString(stringResource(R.string.settings_list_separator)),
                    decline = stringResource(R.string.settings_pairing_decline),
                    approve = stringResource(R.string.settings_pairing_approve),
                    onDecline = { onAction(SettingsAction.DeclinePairing) },
                    onApprove = { onAction(SettingsAction.ApprovePairing) },
                    actions = !pairing.confirmApprove,
                    tag = "pairing-approval"
                )
                pairing.peerDevice?.let { LtrCode(it, tag = "pairing-peer-device") }
                pairing.leaseExpiresAt?.let { Text(UiText.DateTime(it).render()) }
                if (pairing.confirmApprove) {
                    KitSecurityWarning(
                        stringResource(R.string.settings_pairing_confirm_title),
                        stringResource(R.string.settings_pairing_confirm_body),
                        KitWarningTone.Danger
                    )
                    // Approving grants authority: initial and screen-reader focus start on Cancel, which reads first.
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
                    KitButton(stringResource(R.string.settings_pairing_decline), {
                        onAction(SettingsAction.DeclinePairing)
                    }, Modifier.focusRequester(cancelFocus), kind = KitButtonKind.Secondary, tag = "pairing-decline")
                    KitButton(stringResource(R.string.settings_pairing_approve), {
                        onAction(SettingsAction.ConfirmApprovePairing)
                    }, tag = "pairing-confirm-approve")
                }
            }
        }
    }
    if (pairing.canCancel && pairing.step !in setOf(PairingStep.IDLE, PairingStep.ENDED, PairingStep.STARTING)) {
        item("pairing-cancel") {
            KitButton(stringResource(R.string.settings_pairing_cancel), {
                onAction(SettingsAction.CancelPairing)
            }, kind = KitButtonKind.Secondary, tag = "pairing-cancel")
        }
    }
}

/**
 * The show-once invitation as a QR code, or as numbered text chunks on request (or when it does not fit a
 * QR code); either is covered whenever the window loses focus (recents, overlays, other windows).
 */
@Composable
private fun Invitation(
    pairing: SettingsPairing,
    onAction: (SettingsAction) -> Unit,
    drawInvitation: (Int, (CharArray) -> Unit) -> Unit,
    drawInvitationQr: (((Int, Int) -> Boolean) -> Unit) -> Unit
) {
    val focused = LocalWindowInfo.current.isWindowFocused
    val asQr = pairing.invitationModules > 0 && !pairing.invitationAsText
    Column(verticalArrangement = Arrangement.spacedBy(LocalRFTheme.current.gap.dp)) {
        Text(stringResource(if (asQr) R.string.settings_pairing_invitation_qr else R.string.settings_pairing_invitation))
        when {
            !focused || pairing.invitationChunks == 0 ->
                KitEmpty("eye", stringResource(R.string.settings_pairing_covered), "", modifier = Modifier.testTag("pairing-covered"))
            asQr -> KitQrCode(
                pairing.invitationModules,
                drawInvitationQr,
                stringResource(R.string.settings_pairing_qr_description),
                tag = "invitation-qr"
            )
            else -> LtrSecretWords(
                pairing.invitationChunks,
                drawInvitation,
                Modifier.testTag("pairing-invitation"),
                tag = "invitation-chunk"
            )
        }
        if (pairing.invitationModules > 0 && pairing.invitationChunks > 0) {
            KitButton(
                stringResource(if (asQr) R.string.settings_pairing_show_text else R.string.settings_pairing_show_qr),
                { onAction(SettingsAction.InvitationAsText(asQr)) },
                kind = KitButtonKind.Secondary,
                tag = "pairing-invitation-format"
            )
        }
        pairing.expiresAt?.let { Text(stringResource(R.string.settings_pairing_expires, UiText.DateTime(it).render())) }
    }
}

@Composable
private fun PairingEnded(end: PairingEnd, result: String?) {
    val mapped = when (result) {
        PairingWireResult.SAS_MISMATCH -> R.string.settings_pairing_sas_mismatch
        PairingWireResult.PRIMARY_REQUIRED -> R.string.settings_pairing_primary_required
        PairingWireResult.BUSY -> R.string.settings_pairing_busy
        PairingWireResult.HEAD_CHANGED -> R.string.settings_pairing_head_changed
        PairingWireResult.WRONG_CONTEXT -> R.string.settings_pairing_wrong_context
        PairingWireResult.UPDATE_REQUIRED -> R.string.settings_pairing_update_required
        PairingWireResult.VAULT_UNAVAILABLE -> R.string.settings_pairing_vault_unavailable
        PairingWireResult.NODE_MISMATCH -> R.string.settings_pairing_node_mismatch
        PairingWireResult.REPLAY -> R.string.settings_pairing_scan_replay
        PairingWireResult.NOT_FOUND -> R.string.settings_pairing_not_offered
        else -> null
    }
    val text = stringResource(
        mapped ?: when (end) {
            PairingEnd.COMPLETED -> R.string.settings_pairing_completed
            PairingEnd.CANCELLED -> R.string.settings_pairing_cancelled
            PairingEnd.EXPIRED -> R.string.settings_pairing_expired
            PairingEnd.REJECTED -> R.string.settings_pairing_rejected
            PairingEnd.FAILED -> R.string.settings_pairing_failed
        }
    )
    KitTipBar(
        text,
        if (end == PairingEnd.COMPLETED) "circle-check" else "info",
        tag = "pairing-ended"
    )
}

internal fun LazyListScope.languagePage(
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    choice: @Composable (String, String, Boolean, Boolean, Boolean, () -> Unit) -> Unit
) {
    item("language-help") { KitMeta(stringResource(R.string.settings_language_help)) }
    val translated = state.languages.map { it.tag }.toSet()
    item("language-list") {
        KitSectionCard {
            choice(
                "language:",
                stringResource(R.string.settings_system),
                state.selectedLanguage == AppLanguage.SYSTEM,
                !state.savingLanguage,
                LAUNCH_LANGUAGES.isNotEmpty()
            ) {
                onAction(SettingsAction.Language(AppLanguage.SYSTEM))
            }
            LAUNCH_LANGUAGES.forEachIndexed { index, tag ->
                val divider = index < LAUNCH_LANGUAGES.lastIndex
                if (tag in translated) {
                    choice("language:$tag", languageName(tag), state.selectedLanguage.tag == tag, !state.savingLanguage, divider) {
                        onAction(SettingsAction.Language(AppLanguage(tag)))
                    }
                } else {
                    // Wired, not translated: listed with its status, never selectable with borrowed English text.
                    KitRow(
                        languageName(tag),
                        {},
                        value = stringResource(R.string.settings_language_untranslated),
                        locked = true,
                        trailing = KitRowTrailing.None,
                        divider = divider,
                        testTag = "language:$tag"
                    )
                }
            }
        }
    }
    item("apply-language") {
        KitButton(
            stringResource(R.string.settings_apply_language),
            { onAction(SettingsAction.ApplyLanguage) },
            kind = KitButtonKind.Secondary,
            enabled = !state.savingLanguage && state.selectedLanguage != state.savedLanguage,
            tag = "apply-language"
        )
    }
}

internal fun LazyListScope.diagnosticsPage(
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    about: @Composable () -> Unit,
    statusRow: @Composable (String, UiText, Boolean) -> Unit
) {
    state.statusProblem?.let { problem ->
        item("status-error") { KitTipBar(problem.render(), "circle-alert") }
    }
    state.status?.let { status ->
        item("diagnostics-status") {
            KitSectionCard(title = stringResource(R.string.settings_diagnostics_about)) {
                statusRow(stringResource(R.string.settings_sessions), status.sessions, true)
                statusRow(stringResource(R.string.settings_sync), status.sync, true)
                statusRow(stringResource(R.string.settings_node), status.node, true)
                statusRow(stringResource(R.string.settings_last_run), status.lastRun, false)
            }
        }
    }
    item("diagnostics-export") {
        val export = state.diagnosticsExport
        val theme = LocalRFTheme.current
        Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                label = stringResource(R.string.settings_diagnostics_export),
                onClick = { onAction(SettingsAction.ExportDiagnostics) },
                kind = KitButtonKind.Secondary,
                enabled = !export.working,
                loading = export.working,
                tag = "diagnostics-export"
            )
            KitMeta(stringResource(R.string.settings_diagnostics_export_help))
            if (export.saved) {
                KitTipBar(
                    stringResource(R.string.settings_diagnostics_export_saved),
                    "circle-check",
                    tag = "diagnostics-export-saved"
                )
            }
            export.problem?.let { problem ->
                KitTipBar(
                    problem.render(),
                    "circle-alert",
                    tag = "diagnostics-export-error"
                )
            }
        }
    }
    item("about") { about() }
}

/** A language's own name in that language (its endonym), as language pickers show it. */
internal fun languageName(tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    return locale.getDisplayName(locale).replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}

/** The fifteen launch languages (master plan, mobile item 4), in the plan's order. */
internal val LAUNCH_LANGUAGES = listOf("en", "zh-cn", "zh-tw", "ja", "ko", "es", "fr", "de", "pt-br", "ru", "ar", "hi", "id", "tr", "it")
    .map { Locale.forLanguageTag(it).toLanguageTag() }

/** Digit keypad rows; [KEY_NONE] leaves a gap, [KEY_DELETE] removes the last digit. */
private const val KEY_NONE = -1
private const val KEY_DELETE = -2
private val KEYPAD = listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9), listOf(KEY_NONE, 0, KEY_DELETE))

/** The glyph of SAS index [index]; delegates to the shared designsystem SAS table. */
internal fun sasGlyph(index: Int): String = org.ramflux.designsystem.kit.sasGlyph(index)

/**
 * The confirmation of "Sign out" and "Remove from this device", the lock page's dialog ([KitAccountDialog]): the title, the
 * account (avatar, name or "Account", short id), the consequence, and for the removal the "I understand" box that enables
 * Remove. Both erase this account's data on this phone (sign-out erases its drafts, queued messages and cached media before
 * it closes the account), so both confirm with the destructive style. Focus starts on Cancel. The account is the one fixed
 * when the confirmation opened, never the account of a later read.
 */
@Composable
internal fun AccountExitDialog(state: SettingsState, onAction: (SettingsAction) -> Unit) {
    val exit = state.confirmExit ?: return
    val theme = LocalRFTheme.current
    val signOut = exit == SettingsAccountExit.SIGN_OUT
    val remove = exit == SettingsAccountExit.REMOVE
    val known = state.exitAccountName?.takeIf { it.isNotBlank() }
    val titleRes = when (exit) {
        SettingsAccountExit.SIGN_OUT -> R.string.settings_sign_out_title
        SettingsAccountExit.REMOVE -> R.string.settings_remove_account_confirm_title
        SettingsAccountExit.UNLINK_SELF -> R.string.settings_unlink_device_title
    }
    val confirmRes = when (exit) {
        SettingsAccountExit.SIGN_OUT -> R.string.settings_sign_out
        SettingsAccountExit.REMOVE -> R.string.settings_remove_confirm
        SettingsAccountExit.UNLINK_SELF -> R.string.settings_unlink_device_confirm
    }
    val bodyRes = when (exit) {
        SettingsAccountExit.SIGN_OUT -> R.string.settings_sign_out_confirm_body
        SettingsAccountExit.REMOVE -> R.string.settings_remove_dialog_body
        SettingsAccountExit.UNLINK_SELF -> R.string.settings_unlink_device_body
    }
    KitAccountDialog(
        title = stringResource(titleRes),
        confirmLabel = stringResource(confirmRes),
        cancelLabel = stringResource(R.string.settings_cancel),
        onConfirm = { onAction(SettingsAction.ConfirmAccountExit) },
        onDismiss = { onAction(SettingsAction.CancelAccountExit) },
        confirmEnabled = !remove || state.exitUnderstood,
        tag = "exit-dialog",
        confirmTag = "confirm-exit",
        cancelTag = "cancel-exit"
    ) {
        KitAccountIdentity(
            known ?: stringResource(R.string.settings_account_name_fallback),
            known,
            state.exitAccountId,
            state.exitAccountId?.let(::shortAccountId),
            nameTag = when (exit) {
                SettingsAccountExit.SIGN_OUT -> "sign-out-dialog-name"
                SettingsAccountExit.REMOVE -> "remove-dialog-name"
                SettingsAccountExit.UNLINK_SELF -> "unlink-dialog-name"
            },
            large = false
        )
        Text(
            stringResource(bodyRes),
            style = MaterialTheme.typography.bodyMedium
        )
        if (remove) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = MIN_TOUCH.dp)
                    .toggleable(
                        value = state.exitUnderstood,
                        role = Role.Checkbox,
                        onValueChange = { onAction(SettingsAction.ExitUnderstood(it)) }
                    )
                    .testTag("remove-understand"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitCheckbox(
                    checked = state.exitUnderstood,
                    onChecked = { onAction(SettingsAction.ExitUnderstood(it)) },
                    label = stringResource(R.string.settings_remove_understand)
                )
                Text(
                    stringResource(R.string.settings_remove_understand),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = theme.gap.dp)
                )
            }
        }
    }
}

@Composable
private fun ProfileActionPill(
    label: String,
    icon: String?,
    fill: Color,
    border: Color,
    ink: Color,
    enabled: Boolean,
    loading: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_chip.dp)
    Row(
        Modifier
            .heightIn(min = PROFILE_PILL_HEIGHT.dp)
            .alpha(if (enabled) 1f else PROFILE_DISABLED_ALPHA)
            .clip(shape)
            .background(fill, shape)
            .then(if (border != Color.Transparent) Modifier.border(PROFILE_HAIRLINE.dp, border, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = PROFILE_PILL_PAD_H.dp, vertical = PROFILE_PILL_PAD_V.dp)
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(PROFILE_PILL_ICON_GAP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (loading) {
            KitSpinner(PROFILE_PILL_ICON, ink)
        } else if (icon != null) {
            KitIcon(icon, PROFILE_PILL_ICON, ink)
        }
        KitText(
            label,
            style = kitStyle(theme.size_secondary, FontWeight.Medium, ink, PROFILE_LINE_TITLE),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** The acknowledgement row's least height: a 48 dp touch target. */
private const val MIN_TOUCH = 48
private const val DIALOG_STROKE = 1f
private const val CHEVRON_SIZE = 14f
private const val COPIED_RESET_MS = 2_000L
private const val USERNAME_STATE_COMMITTED = "committed"
private const val USERNAME_STATE_PENDING = "pending"
private const val USERNAME_AT_CHAR = '@'
private const val PROFILE_AVATAR_SIZE = 56f
private const val PROFILE_CARD_PAD_V = 14f
private const val PROFILE_ROW_GAP = 12f
private const val PROFILE_SECTION_GAP = 10f
private const val PROFILE_ACTION_GAP = 8f
private const val PROFILE_PILL_GAP = 6f
private const val PROFILE_META_GAP = 2f
private const val PROFILE_HAIRLINE = 0.75f
private const val PROFILE_PILL_HEIGHT = 32f
private const val PROFILE_PILL_PAD_H = 12f
private const val PROFILE_PILL_PAD_V = 6f
private const val PROFILE_PILL_ICON = 14f
private const val PROFILE_PILL_ICON_GAP = 6f
private const val PROFILE_LINE_TITLE = 1.3f
private const val PROFILE_DISABLED_ALPHA = 0.45f
