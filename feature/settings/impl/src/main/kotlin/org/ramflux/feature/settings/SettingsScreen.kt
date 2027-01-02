// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.ramflux.data.AppLanguage
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.*
import org.ramflux.feature.settings.impl.R

@Composable
fun SettingsScreen(
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    modifier: Modifier = Modifier,
    drawInvitation: (Int, (CharArray) -> Unit) -> Unit = { _, _ -> },
    drawInvitationQr: (((Int, Int) -> Boolean) -> Unit) -> Unit = {}
) {
    val theme = LocalRFTheme.current
    // The root page (MOB-G02) shows the account in its first row; sub-pages name it under the title.
    val subtitle = state.accountLabel?.takeIf { it.isNotEmpty() && state.page != SettingsPage.GENERAL }
    val title = stringResource(
        when (state.page) {
            SettingsPage.GENERAL -> R.string.settings_settings
            SettingsPage.ACCOUNT -> R.string.settings_account_security
            SettingsPage.DELETE_ACCOUNT -> R.string.settings_delete_account_title
            SettingsPage.PRIVACY -> R.string.settings_privacy
            SettingsPage.APP_LOCK -> R.string.settings_app_lock_title
            SettingsPage.PAIRING -> R.string.settings_pairing_title
            SettingsPage.DIAGNOSTICS -> R.string.settings_diagnostics_about
            SettingsPage.APPEARANCE -> R.string.settings_appearance_language
            SettingsPage.LANGUAGE -> R.string.settings_language
            SettingsPage.DEVICES -> R.string.settings_devices
            SettingsPage.USERNAME -> R.string.settings_username_title
        }
    )
    Scaffold(modifier = modifier, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            // Sign-out, removal, and app-lock reauth confirm in dialog windows, composed here so they do not depend on scroll.
            AccountExitDialog(state, onAction)
            if (state.page == SettingsPage.APP_LOCK && state.appLock.reauthOpen) {
                AppLockReauthSheet(state.appLock, onAction)
            }
            Column(Modifier.fillMaxSize()) {
                KitPageHeader(
                    title,
                    subtitle = subtitle,
                    onBack = { onAction(SettingsAction.Back) },
                    tag = "settings-header"
                )
                KitPullRefresh(
                    enabled = state.page == SettingsPage.DEVICES,
                    refreshing = state.page == SettingsPage.DEVICES && state.loading,
                    onRefresh = { onAction(SettingsAction.Refresh) },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val listState = rememberLazyListState()
                        val initialLoading = state.loading &&
                            state.page != SettingsPage.DIAGNOSTICS &&
                            state.page != SettingsPage.APPEARANCE &&
                            state.page != SettingsPage.LANGUAGE &&
                            state.accountLabel == null &&
                            state.problem == null &&
                            state.unavailable == null &&
                            !state.accountRequired
                        val hasAccount = state.accountLabel != null
                        LaunchedEffect(state.page, initialLoading, hasAccount) {
                            listState.scrollToItem(0)
                        }
                        LaunchedEffect(state.page, state.pairing.step, state.pairing.problem) {
                            if (state.page == SettingsPage.PAIRING && state.pairing.problem != null) {
                                listState.scrollToItem(0)
                            }
                        }
                        LazyColumn(
                            Modifier
                                .widthIn(max = theme.column_max.dp)
                                .fillMaxSize()
                                .padding(horizontal = theme.gap.dp),
                            state = listState,
                            contentPadding = PaddingValues(
                                top = theme.gap.dp,
                                bottom = theme.gap.dp + LocalKitFloatingBarClearance.current
                            ),
                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                        ) {
                            if (initialLoading) {
                                item("loading") {
                                    KitEmpty("loader-circle", stringResource(R.string.settings_loading), "")
                                }
                            }
                            state.problem?.let { message ->
                                item("error") {
                                    KitEmpty("circle-alert", stringResource(R.string.settings_error), message.render())
                                }
                            }
                            state.unavailable?.let { message ->
                                item("unavailable") {
                                    KitEmpty("settings", stringResource(R.string.settings_unavailable), message.render())
                                }
                            }
                            val accountPages = setOf(
                                SettingsPage.GENERAL,
                                SettingsPage.ACCOUNT,
                                SettingsPage.DEVICES,
                                SettingsPage.DIAGNOSTICS
                            )
                            if (state.accountRequired && state.page in accountPages) {
                                item("account-required") {
                                    KitEmpty(
                                        "user-round",
                                        stringResource(R.string.settings_account),
                                        stringResource(R.string.settings_account_needed),
                                        action = stringResource(R.string.settings_open_account),
                                        onAction = { onAction(SettingsAction.OpenAccount) }
                                    )
                                }
                            }
                            when (state.page) {
                                SettingsPage.GENERAL -> generalPage(state, onAction)
                                SettingsPage.ACCOUNT -> accountPage(state, onAction)
                                SettingsPage.DELETE_ACCOUNT -> deleteAccountPage(state, onAction)
                                SettingsPage.PRIVACY -> privacyPage(state, onAction)
                                SettingsPage.APP_LOCK -> appLockPage(state, onAction)
                                SettingsPage.USERNAME -> usernamePage(state, onAction)
                                SettingsPage.PAIRING -> pairingPage(state, onAction, drawInvitation, drawInvitationQr)
                                SettingsPage.DIAGNOSTICS -> diagnosticsPage(
                                    state,
                                    onAction,
                                    { AboutSection() }
                                ) { label, value, divider -> StatusRow(label, value, divider) }
                                SettingsPage.LANGUAGE -> languagePage(state, onAction) { id, label, selected, enabled, divider, select ->
                                    ThemeChoiceRow(id, label, selected, enabled, divider = divider, onSelect = select)
                                }
                                SettingsPage.APPEARANCE -> {
                                    item("language") {
                                        KitSectionCard {
                                            KitRow(
                                                stringResource(R.string.settings_language),
                                                { onAction(SettingsAction.Page(SettingsPage.LANGUAGE)) },
                                                icon = "languages",
                                                value = if (state.savedLanguage == AppLanguage.SYSTEM) {
                                                    stringResource(
                                                        R.string.settings_system
                                                    )
                                                } else {
                                                    languageName(state.savedLanguage.tag)
                                                },
                                                divider = false,
                                                testTag = "language"
                                            )
                                        }
                                    }
                                    item("appearance-help") { KitMeta(stringResource(R.string.settings_appearance_help)) }
                                    item("themes") {
                                        KitSectionCard {
                                            ThemeChoiceRow(
                                                "theme:system",
                                                stringResource(R.string.settings_system),
                                                state.selectedTheme == null,
                                                !state.savingTheme,
                                                divider = state.themes.isNotEmpty()
                                            ) { onAction(SettingsAction.Theme(null)) }
                                            state.themes.forEachIndexed { index, choice ->
                                                ThemeChoiceRow(
                                                    "theme:" + choice.id,
                                                    choice.label.render(),
                                                    state.selectedTheme == choice.id,
                                                    !state.savingTheme,
                                                    divider = index < state.themes.lastIndex
                                                ) { onAction(SettingsAction.Theme(choice.id)) }
                                            }
                                        }
                                    }
                                }
                                SettingsPage.DEVICES -> {
                                    item("link-device") {
                                        val canLink = state.canLinkNewDevice
                                        KitSectionCard {
                                            KitRow(
                                                stringResource(R.string.settings_pairing_title),
                                                { if (canLink) onAction(SettingsAction.Page(SettingsPage.PAIRING)) },
                                                icon = "link",
                                                value = stringResource(
                                                    if (state.isLocalDeviceSecondary) {
                                                        R.string.settings_pairing_primary_required
                                                    } else {
                                                        R.string.settings_pairing_row_help
                                                    }
                                                ),
                                                enabled = canLink,
                                                divider = false,
                                                testTag = "link-device"
                                            )
                                        }
                                    }
                                    state.deviceProblem?.let { problem ->
                                        item("device-error") { KitTipBar(problem.render(), "circle-alert") }
                                    }
                                    if (state.devicesLoaded && state.devices.isEmpty()) {
                                        item("no-devices") { KitMeta(stringResource(R.string.settings_empty_devices)) }
                                    }
                                    val localIsPrimary = state.devices.any { it.local && it.isPrimary }
                                    if (localIsPrimary) {
                                        state.confirmRevoke?.let { deviceId ->
                                            item("confirm-revoke") {
                                                val target = state.devices.firstOrNull { it.id == deviceId }
                                                val targetLabel = target?.label?.trim()?.takeIf { it.isNotEmpty() }
                                                    ?.let { Bidi.isolate(it, UntrustedKind.Name) }
                                                    ?: target?.let { deviceRoleLabel(it) }
                                                    ?: stringResource(R.string.settings_other_device)
                                                KitSectionCard {
                                                    Column(
                                                        Modifier.padding(theme.gap.dp),
                                                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                                    ) {
                                                        KitSecurityWarning(
                                                            stringResource(R.string.settings_revoke_confirm_title),
                                                            stringResource(R.string.settings_revoke_confirm_body),
                                                            KitWarningTone.Danger
                                                        )
                                                        KitMeta(targetLabel, tag = "revoke-device-label", tone = theme.text)
                                                        KitButton(
                                                            stringResource(R.string.settings_revoke_confirm),
                                                            { onAction(SettingsAction.ConfirmRevoke) },
                                                            Modifier.fillMaxWidth(),
                                                            kind = KitButtonKind.Destructive,
                                                            tag = "confirm-revoke"
                                                        )
                                                        KitButton(
                                                            stringResource(R.string.settings_cancel),
                                                            { onAction(SettingsAction.CancelRevoke) },
                                                            Modifier.fillMaxWidth(),
                                                            kind = KitButtonKind.Secondary,
                                                            tag = "cancel-revoke"
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (state.devices.isNotEmpty()) {
                                        item("devices-list") {
                                            KitSectionCard {
                                                state.devices.forEachIndexed { index, device ->
                                                    val roleLabel = deviceRoleLabel(device)
                                                    val customLabel = device.label?.trim()?.takeIf { it.isNotEmpty() }
                                                    // A label another device of the account wrote is isolated like any user-supplied name.
                                                    val title = customLabel?.let { Bidi.isolate(it, UntrustedKind.Name) } ?: roleLabel
                                                    val subtitle = if (customLabel != null) roleLabel else null
                                                    val avatarInitial = (customLabel ?: roleLabel).take(1)
                                                    KitRow(
                                                        title,
                                                        {},
                                                        value = subtitle,
                                                        leading = {
                                                            KitAvatar(avatarInitial, 36f, KitAvatarKind.Person)
                                                        },
                                                        trailing = KitRowTrailing.None,
                                                        trailingContent = {
                                                            if (localIsPrimary && !device.local && !device.isPrimary) {
                                                                KitButton(
                                                                    stringResource(R.string.settings_revoke),
                                                                    { onAction(SettingsAction.Revoke(device.id)) },
                                                                    kind = KitButtonKind.QuietDestructive,
                                                                    size = KitButtonSize.Compact,
                                                                    tag = "revoke-" + device.id,
                                                                    tagTarget = true
                                                                )
                                                            }
                                                        },
                                                        divider = index < state.devices.lastIndex,
                                                        testTag = device.id
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun deviceRoleLabel(device: SettingsDevice): String = stringResource(
    when {
        device.local && device.isPrimary -> R.string.settings_current_primary_device
        device.local -> R.string.settings_current_device
        device.isPrimary -> R.string.settings_primary_device
        else -> R.string.settings_other_device
    }
)

@Composable
private fun AboutSection() {
    val context = LocalContext.current
    val info = remember(context) { runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull() }
    val versionName = info?.versionName
    KitSectionCard(
        modifier = Modifier.testTag("about-version"),
        title = stringResource(R.string.settings_about)
    ) {
        if (versionName != null) {
            KitRow(
                label = stringResource(R.string.settings_version, versionName, info.longVersionCode),
                onClick = {},
                icon = "info",
                locked = true,
                trailing = KitRowTrailing.None,
                divider = true
            )
        }
        KitRow(
            label = stringResource(R.string.settings_privacy_policy),
            onClick = { openExternalUrl(context, PRIVACY_POLICY_URL) },
            icon = "shield",
            trailing = KitRowTrailing.Chevron,
            divider = true,
            testTag = "about-privacy-policy"
        )
        KitRow(
            label = stringResource(R.string.settings_terms_of_use),
            onClick = { openExternalUrl(context, TERMS_OF_USE_URL) },
            icon = "file-text",
            trailing = KitRowTrailing.Chevron,
            divider = true,
            testTag = "about-terms-of-use"
        )
        KitRow(
            label = stringResource(R.string.settings_support),
            onClick = { openExternalUrl(context, SUPPORT_URL) },
            icon = "life-buoy",
            trailing = KitRowTrailing.Chevron,
            divider = false,
            testTag = "about-support"
        )
    }
}

private const val PRIVACY_POLICY_URL = "https://ramflux.org/privacy"
private const val TERMS_OF_USE_URL = "https://ramflux.org/terms"
private const val SUPPORT_URL = "https://ramflux.org/support"

private fun openExternalUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No browser or handler installed to open the link.
    }
}

@Composable
private fun StatusRow(label: String, value: UiText, divider: Boolean) {
    KitRow(
        label = label,
        onClick = {},
        value = value.render(),
        locked = true,
        trailing = KitRowTrailing.None,
        divider = divider
    )
}

@Composable
private fun ThemeChoiceRow(id: String, label: String, selected: Boolean, enabled: Boolean, divider: Boolean = true, onSelect: () -> Unit) {
    KitRow(
        label = label,
        onClick = onSelect,
        modifier = Modifier.semantics { this.selected = selected },
        trailing = if (selected) KitRowTrailing.Check else KitRowTrailing.None,
        enabled = enabled,
        divider = divider,
        testTag = id
    )
}
