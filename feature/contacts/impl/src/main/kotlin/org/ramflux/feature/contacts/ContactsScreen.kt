// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import org.ramflux.data.ContactOperation
import org.ramflux.data.IdentityReviewError
import org.ramflux.data.IdentityState
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.*
import org.ramflux.feature.contacts.impl.R

@Composable
fun ContactsScreen(state: ContactsState, onAction: (ContactsAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val subtitle = state.accountLabel?.takeIf { it.isNotEmpty() && state.page == ContactsPage.LIST }
    Scaffold(modifier = modifier, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(Modifier.fillMaxSize()) {
                KitPageHeader(
                    stringResource(
                        when (state.page) {
                            ContactsPage.LIST -> R.string.contacts_title
                            ContactsPage.DETAIL -> R.string.contacts_profile
                            ContactsPage.ADD -> R.string.contacts_add
                            ContactsPage.DECLINE -> R.string.contacts_decline
                            ContactsPage.BATCH -> R.string.contacts_batch
                        }
                    ),
                    subtitle = subtitle,
                    onBack = { onAction(ContactsAction.Back) }
                )
                if (state.page == ContactsPage.LIST) Tabs(state, onAction)
                KitPullRefresh(
                    enabled = state.page == ContactsPage.LIST,
                    refreshing = state.loading,
                    onRefresh = { onAction(ContactsAction.Refresh) },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = theme.gap.dp)) {
                        notices(state, onAction)
                        when (state.page) {
                            ContactsPage.LIST -> list(state, onAction)
                            ContactsPage.DETAIL -> state.selected?.let {
                                profile(it, state.identity, state.avatarPaths[it.principal], onAction)
                            }
                            ContactsPage.DECLINE -> state.selected?.let { row ->
                                identity(row, state.avatarPaths[row.principal])
                                item("decline", contentType = "body") {
                                    KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
                                        Column(
                                            Modifier.padding(theme.gap.dp),
                                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                        ) {
                                            Text(stringResource(R.string.contacts_decline_explanation), color = theme.secondary)
                                            KitButton(
                                                stringResource(R.string.contacts_decline),
                                                {
                                                    onAction(ContactsAction.Operate(ContactOperation.DECLINE))
                                                },
                                                Modifier.fillMaxWidth(),
                                                KitButtonKind.Secondary,
                                                enabled = !state.loading,
                                                tag = "contacts-decline"
                                            )
                                            KitButton(
                                                stringResource(R.string.contacts_block),
                                                {
                                                    onAction(ContactsAction.Operate(ContactOperation.BLOCK))
                                                },
                                                Modifier.fillMaxWidth(),
                                                KitButtonKind.Destructive,
                                                enabled = !state.loading,
                                                tag = "contacts-block"
                                            )
                                        }
                                    }
                                }
                            }
                            ContactsPage.ADD -> item("add", contentType = "body") {
                                Column(
                                    Modifier.padding(horizontal = theme.gap.dp),
                                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                ) {
                                    KitSectionCard {
                                        Column(
                                            Modifier.padding(theme.gap.dp),
                                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                        ) {
                                            KitTextField(
                                                value = state.address,
                                                onValue = { onAction(ContactsAction.Address(it)) },
                                                label = stringResource(R.string.contacts_address),
                                                enabled = !state.submitting,
                                                singleLine = false,
                                                minLines = 1,
                                                imeAction = ImeAction.Search,
                                                onImeAction = {
                                                    if (!state.loading && state.address.isNotBlank()) {
                                                        onAction(ContactsAction.Operate(ContactOperation.ADD))
                                                    }
                                                },
                                                tag = "contacts-address-input"
                                            )
                                            Text(stringResource(R.string.contacts_add_explanation), color = theme.secondary)
                                        }
                                    }
                                    // An @name is looked up first; its card then sends the request (the approval sheet still confirms it).
                                    state.visibleUsername()?.let {
                                        UsernameLookupCard(
                                            it,
                                            openMessage = state.openMessage,
                                            enabled = !state.loading,
                                            onAction = onAction
                                        )
                                    }
                                    if (state.visibleUsername() !is UsernameLookup.Found) {
                                        KitButton(
                                            stringResource(
                                                if (state.usernameNeedsLookup()) {
                                                    R.string.contacts_find_username
                                                } else {
                                                    R.string.contacts_send_request
                                                }
                                            ),
                                            {
                                                onAction(ContactsAction.Operate(ContactOperation.ADD))
                                            },
                                            Modifier.fillMaxWidth(),
                                            enabled = !state.loading && state.address.isNotBlank(),
                                            tag = "contacts-send"
                                        )
                                    }
                                }
                            }
                            ContactsPage.BATCH -> {
                                item("batch-instructions", contentType = "body") {
                                    Text(stringResource(R.string.contacts_batch_explanation), Modifier.padding(horizontal = theme.gap.dp))
                                }
                                items(state.rows, key = { "select:" + it.id }, contentType = { "select" }) { row ->
                                    val selected = row.id in state.selectedIds
                                    KitRow(
                                        label = row.label,
                                        onClick = { onAction(ContactsAction.Toggle(row.id)) },
                                        modifier = Modifier.semantics {
                                            this[SemanticsProperties.ToggleableState] = ToggleableState(selected)
                                        },
                                        leading = {
                                            KitAvatar(
                                                row.label.take(1),
                                                AVATAR,
                                                KitAvatarKind.Person,
                                                imagePath = state.avatarPaths[row.principal]
                                            )
                                        },
                                        trailing = KitRowTrailing.None,
                                        trailingContent = {
                                            KitCheckbox(
                                                checked = selected,
                                                onChecked = { onAction(ContactsAction.Toggle(row.id)) },
                                                label = row.label
                                            )
                                        },
                                        peer = true,
                                        testTag = "contacts-batch-" + row.id
                                    )
                                }
                                item("batch-action", contentType = "body") {
                                    KitButton(
                                        stringResource(R.string.contacts_decline_selected),
                                        { onAction(ContactsAction.Operate(ContactOperation.BATCH_DECLINE)) },
                                        Modifier.fillMaxWidth().padding(theme.gap.dp),
                                        KitButtonKind.Secondary,
                                        enabled = !state.loading && state.selectedIds.isNotEmpty()
                                    )
                                }
                            }
                        }
                    }
                }
                Footer(state, onAction)
            }
        }
    }
    state.approval?.let { approval -> Confirmation(approval, onAction) }
    state.review?.let { sheet ->
        KitIdentityChangeSheet(
            name = state.selected?.takeIf { it.root == sheet.contact }?.label ?: sheet.username.orEmpty(),
            username = sheet.username,
            ai = sheet.aiFlag,
            accepting = sheet.accepting,
            waiting = sheet.newAnchor == null,
            notice = when (sheet.error) {
                IdentityReviewError.ALREADY_HANDLED -> KitIdentityNotice.AlreadyHandled
                IdentityReviewError.CHANGED_AGAIN -> KitIdentityNotice.ChangedAgain
                IdentityReviewError.FAILED -> KitIdentityNotice.Failed
                null -> null
            },
            onAccept = { onAction(ContactsAction.AcceptIdentity) },
            onLater = { onAction(ContactsAction.LaterIdentity) }
        )
    }
}

@Composable
private fun Tabs(state: ContactsState, onAction: (ContactsAction) -> Unit) {
    val theme = LocalRFTheme.current
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp), horizontalArrangement = Arrangement.spacedBy(theme.gap.dp / 2)) {
        for (tab in ContactsTab.entries) {
            FilterChip(
                selected = state.tab == tab,
                onClick = { onAction(ContactsAction.Tab(tab)) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = theme.surface,
                    labelColor = theme.text,
                    selectedContainerColor = theme.primary,
                    selectedLabelColor = theme.on_primary
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = state.tab == tab,
                    borderColor = theme.line,
                    selectedBorderColor = theme.primary
                ),
                label = {
                    Text(
                        stringResource(
                            when (tab) {
                                ContactsTab.CONTACTS -> R.string.contacts_tab_contacts
                                ContactsTab.STRANGERS -> R.string.contacts_tab_strangers
                                ContactsTab.SENT -> R.string.contacts_tab_sent
                                ContactsTab.BLOCKED -> R.string.contacts_tab_blocked
                            }
                        )
                    )
                },
                modifier = Modifier.testTag("tab:" + tab.name)
            )
        }
    }
}

private fun LazyListScope.notices(state: ContactsState, onAction: (ContactsAction) -> Unit) {
    state.operationNotice?.let { notice -> item("operation-notice", contentType = "notice") { Notice(notice.render()) } }
    items(state.uncertain.size, key = { "uncertain:$it" }, contentType = { "notice" }) { index -> Notice(state.uncertain[index].render()) }
    state.unavailable?.let { message ->
        item("unavailable", contentType = "notice") {
            KitEmpty("users", stringResource(R.string.contacts_unavailable), message.render(), tag = "contacts-unavailable")
        }
    }
    if (state.accountRequired) {
        item("account", contentType = "notice") {
            KitEmpty(
                "users",
                stringResource(R.string.contacts_account_required),
                stringResource(R.string.contacts_account_explanation),
                action = stringResource(R.string.contacts_account_action),
                onAction = { onAction(ContactsAction.SetupAccount) }
            )
        }
    }
    // A failed first read is a centred failure with retry, never an empty list; later failures keep the rows.
    state.problem?.let { message ->
        item("error", contentType = "notice") {
            if (state.page == ContactsPage.LIST && !state.loaded) {
                KitEmpty(
                    "circle-alert",
                    stringResource(
                        R.string.contacts_error
                    ),
                    message.render(),
                    action = stringResource(R.string.contacts_retry),
                    onAction = {
                        onAction(ContactsAction.Refresh)
                    },
                    tag = "contacts-error"
                )
            } else {
                Notice(message.render())
            }
        }
    }
}

@Composable
private fun Notice(text: String) {
    val theme = LocalRFTheme.current
    Text(text, Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = theme.gap.dp / 2), color = theme.secondary)
}

private fun LazyListScope.list(state: ContactsState, onAction: (ContactsAction) -> Unit) {
    item("search", contentType = "search") {
        Box(Modifier.padding(horizontal = LocalRFTheme.current.gap.dp)) {
            KitSearchField(
                state.query,
                { onAction(ContactsAction.Query(it)) },
                stringResource(R.string.contacts_search),
                tag = "contacts-search"
            )
        }
    }
    if (state.loading && !state.loaded) {
        items(SKELETON_ROWS, key = { "skeleton:$it" }, contentType = { "skeleton" }) { KitSkeletonRow(it, tag = "contacts-skeleton") }
        return
    }
    if (state.loaded && state.rows.isEmpty() && state.problem == null) {
        item("empty", contentType = "notice") {
            KitEmpty(
                "users",
                stringResource(
                    when {
                        state.query.isNotBlank() -> R.string.contacts_no_matches
                        state.tab == ContactsTab.CONTACTS -> R.string.contacts_empty
                        state.tab == ContactsTab.BLOCKED -> R.string.contacts_blocked_empty
                        else -> R.string.contacts_requests_empty
                    }
                ),
                stringResource(
                    if (state.tab == ContactsTab.CONTACTS) {
                        R.string.contacts_empty_explanation
                    } else {
                        R.string.contacts_requests_empty_explanation
                    }
                ),
                action = if (state.tab == ContactsTab.CONTACTS && state.query.isBlank()) stringResource(R.string.contacts_add) else null,
                onAction = { onAction(ContactsAction.Page(ContactsPage.ADD)) },
                tag = "contacts-empty"
            )
        }
    }
    if (state.hasBefore) {
        item("before", contentType = "more") {
            // Rows before the window were dropped to bound memory; reaching the start reads them again.
            LaunchedEffect(state.rows.firstOrNull()?.id) { onAction(ContactsAction.LoadPrevious) }
            KitSkeletonRow(0, tag = "contacts-before")
        }
    }
    items(state.rows, key = { "person:" + it.id }, contentType = { if (it.request) "request" else "contact" }) { row ->
        KitRow(
            row.label,
            { onAction(ContactsAction.Select(row.id)) },
            value = row.status.render(),
            leading = { KitAvatar(row.label.take(1), AVATAR, KitAvatarKind.Person, imagePath = state.avatarPaths[row.principal]) },
            peer = true,
            testTag = row.id,
            ai = row.ai
        )
    }
    if (state.hasMore) {
        item("more", contentType = "more") {
            LaunchedEffect(state.rows.lastOrNull()?.id) { onAction(ContactsAction.LoadMore) }
            Box(Modifier.fillMaxWidth().padding(LocalRFTheme.current.gap.dp), contentAlignment = Alignment.Center) {
                KitButton(
                    stringResource(R.string.contacts_load_more),
                    { onAction(ContactsAction.LoadMore) },
                    kind = KitButtonKind.Text,
                    size = KitButtonSize.Compact,
                    enabled = !state.loadingMore,
                    loading = state.loadingMore,
                    tag = "contacts-more",
                    tagTarget = true
                )
            }
        }
    }
}

private fun LazyListScope.identity(row: PersonItem, avatarPath: String? = null) {
    item("identity", contentType = "identity") {
        val theme = LocalRFTheme.current
        KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitAvatar(row.label.take(1), PROFILE_AVATAR, KitAvatarKind.Person, imagePath = avatarPath)
                Column(Modifier.padding(start = theme.gap.dp).weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp / 2)) {
                        UntrustedText(row.label, kind = UntrustedKind.Name, modifier = Modifier.testTag(row.id))
                        if (row.ai) KitAiMarker()
                    }
                    Text(row.status.render(), color = theme.secondary)
                }
            }
        }
    }
}

/** MOB-F03 (profile half), F05/F06 (stranger), F13–F17 (stranger actions), sent and blocked variants. */
private fun LazyListScope.profile(
    row: PersonItem,
    identity: ContactIdentityItem?,
    avatarPath: String?,
    onAction: (ContactsAction) -> Unit
) {
    identity(row, avatarPath)
    item("details", contentType = "body") {
        val theme = LocalRFTheme.current
        val canMessage = !row.request && !row.blocked && row.root != null
        val hasMeta = row.note != null || row.count != null || row.expires != null
        Column(
            Modifier.padding(top = theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            if (canMessage || hasMeta) {
                KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
                    if (hasMeta) {
                        Column(
                            Modifier.fillMaxWidth().padding(theme.gap.dp),
                            verticalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)
                        ) {
                            row.note?.let { UntrustedText(it, kind = UntrustedKind.Excerpt) }
                            row.count?.let { KitMeta(it.render()) }
                            row.expires?.let { KitMeta(stringResource(R.string.contacts_expires, it.render())) }
                        }
                    }
                    if (canMessage) {
                        KitRow(
                            stringResource(R.string.contacts_message),
                            { onAction(ContactsAction.Message) },
                            icon = "message-square",
                            divider = false,
                            testTag = "contacts-message"
                        )
                    }
                }
            }
            when {
                row.inbound -> Notice(stringResource(R.string.contacts_stranger_explanation))
                row.request -> Notice(stringResource(R.string.contacts_sent_explanation))
                row.blocked -> Notice(stringResource(R.string.contacts_blocked_explanation))
            }
        }
    }
    if (!row.request && !row.blocked) encryption(row, identity, onAction)
}

/**
 * The encryption section of the profile (derived design D-M1-2): a check for a verified identity, a neutral line for a first
 * sighting, and a warning row with "Review" while the identity has changed. There is nothing to compare and nothing to mark.
 */
private fun LazyListScope.encryption(row: PersonItem, identity: ContactIdentityItem?, onAction: (ContactsAction) -> Unit) {
    item("encryption", contentType = "body") {
        val theme = LocalRFTheme.current
        KitSectionCard(
            Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp).testTag("security-section"),
            title = stringResource(R.string.security_section_title)
        ) {
            when (identity?.state) {
                IdentityState.VERIFIED -> KitRow(
                    stringResource(R.string.identity_state_verified),
                    {},
                    icon = "shield-check",
                    trailing = KitRowTrailing.None,
                    locked = true,
                    divider = false,
                    testTag = "contacts-identity-verified"
                )
                IdentityState.CHANGED -> Column(
                    Modifier.fillMaxWidth().padding(theme.gap.dp),
                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                ) {
                    KitSecurityWarning(
                        stringResource(R.string.identity_state_changed),
                        uiText(R.string.identity_changed_banner, UiText.Data(row.label)).render(),
                        KitWarningTone.Warning,
                        tag = "contacts-identity-changed"
                    )
                    KitButton(
                        stringResource(R.string.identity_changed_review),
                        { onAction(ContactsAction.ReviewIdentity) },
                        Modifier.fillMaxWidth(),
                        tag = "identity-review"
                    )
                }
                else -> Box(Modifier.fillMaxWidth().padding(theme.gap.dp)) {
                    KitMeta(stringResource(R.string.identity_state_tofu), Modifier.fillMaxWidth().testTag("contacts-identity-tofu"))
                }
            }
        }
    }
}

@Composable
private fun Footer(state: ContactsState, onAction: (ContactsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val row = state.selected
    val modifier = Modifier.fillMaxWidth().padding(theme.gap.dp)
    when {
        state.page == ContactsPage.LIST -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(stringResource(R.string.contacts_add), {
                onAction(ContactsAction.Page(ContactsPage.ADD))
            }, Modifier.weight(1f), KitButtonKind.Secondary, tag = "contacts-add")
            if (state.tab == ContactsTab.STRANGERS && state.rows.isNotEmpty()) {
                KitButton(stringResource(R.string.contacts_batch), {
                    onAction(ContactsAction.Page(ContactsPage.BATCH))
                }, Modifier.weight(1f), KitButtonKind.Secondary, tag = "contacts-batch")
            }
        }
        row == null -> Unit
        state.page != ContactsPage.DETAIL -> Unit
        row.inbound -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(stringResource(R.string.contacts_decline), {
                onAction(ContactsAction.Page(ContactsPage.DECLINE))
            }, Modifier.weight(1f), KitButtonKind.Secondary, enabled = !state.loading, tag = "contacts-open-decline")
            KitButton(stringResource(R.string.contacts_accept), {
                onAction(ContactsAction.Operate(ContactOperation.ACCEPT))
            }, Modifier.weight(1f), enabled = !state.loading, tag = "contacts-accept")
        }
        row.request -> Unit
        row.blocked -> KitButton(stringResource(R.string.contacts_unblock), {
            onAction(ContactsAction.Operate(ContactOperation.UNBLOCK))
        }, modifier, KitButtonKind.Secondary, enabled = !state.loading, tag = "contacts-unblock")
        else -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(stringResource(R.string.contacts_remove), {
                onAction(ContactsAction.Operate(ContactOperation.REMOVE))
            }, Modifier.weight(1f), KitButtonKind.Secondary, enabled = !state.loading, tag = "contacts-remove")
            KitButton(stringResource(R.string.contacts_block), {
                onAction(ContactsAction.Operate(ContactOperation.BLOCK_CONTACT))
            }, Modifier.weight(1f), KitButtonKind.Destructive, enabled = !state.loading, tag = "contacts-block-contact")
        }
    }
}

@Composable
private fun Confirmation(approval: ContactApproval, onAction: (ContactsAction) -> Unit) {
    val theme = LocalRFTheme.current
    HostConfirmationDialog(onDismissRequest = { onAction(ContactsAction.Deny) }) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            Text(stringResource(R.string.contacts_confirm), color = theme.text)
            Text(approval.operation.render())
            approval.explanation?.let { Text(it.render(), color = theme.secondary) }
            if (approval.account.isNotBlank()) {
                Text(stringResource(R.string.contacts_confirm_account, approval.account))
            }
            LazyColumn(Modifier.heightIn(max = (theme.gap * 20).dp)) {
                items(approval.targets.size, key = { it }) { index -> UntrustedText(approval.targets[index], kind = UntrustedKind.Name) }
            }
            HostConfirmationActions(
                approval,
                stringResource(R.string.contacts_deny),
                stringResource(R.string.contacts_confirm_action),
                stringResource(R.string.contacts_confirm_accessibility, approval.operation.render()),
                onDeny = { onAction(ContactsAction.Deny) },
                onConfirm = { onAction(ContactsAction.Confirm) }
            )
        }
    }
}

private const val SKELETON_ROWS = 5
private const val AVATAR = 40f
private const val PROFILE_AVATAR = 56f

/** The directory's answer for an `@name`: the name it found with its published details, or the typed refusal. */
@Composable
private fun UsernameLookupCard(lookup: UsernameLookup, openMessage: String, enabled: Boolean, onAction: (ContactsAction) -> Unit) {
    val theme = LocalRFTheme.current
    when (lookup) {
        is UsernameLookup.Found -> KitSectionCard(Modifier.fillMaxWidth().testTag("contacts-username-found")) {
            Column(
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    KitAvatar((lookup.displayName ?: lookup.name).take(1), AVATAR, KitAvatarKind.Person)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.contacts_username_found, lookup.name))
                        lookup.displayName?.let { Text(it, color = theme.secondary) }
                    }
                }
                lookup.bio?.let { Text(it, color = theme.secondary) }
                if (lookup.reachOpen) {
                    KitTextField(
                        value = openMessage,
                        onValue = { onAction(ContactsAction.OpenMessage(it)) },
                        label = stringResource(R.string.contacts_open_message_placeholder),
                        enabled = enabled,
                        singleLine = false,
                        minLines = 2,
                        tag = "contacts-open-message-input"
                    )
                    KitButton(
                        stringResource(R.string.contacts_send_message),
                        { onAction(ContactsAction.SendOpenMessage) },
                        Modifier.fillMaxWidth(),
                        enabled = enabled && openMessage.isNotBlank(),
                        tag = "contacts-username-message"
                    )
                }
                KitButton(stringResource(R.string.contacts_send_request), {
                    onAction(ContactsAction.Operate(ContactOperation.ADD))
                }, Modifier.fillMaxWidth(), enabled = enabled, tag = "contacts-username-send")
            }
        }
        is UsernameLookup.Failed -> KitTipBar(
            lookup.message.render(),
            "circle-alert",
            tag = "contacts-username-failed"
        )
    }
}
