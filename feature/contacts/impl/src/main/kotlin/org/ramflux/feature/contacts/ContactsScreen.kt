// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import org.ramflux.data.ContactOperation
import org.ramflux.data.IdentityReviewError
import org.ramflux.data.IdentityState
import org.ramflux.designsystem.HostConfirmationActions
import org.ramflux.designsystem.HostConfirmationDialog
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitCheckbox
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitHeaderAction
import org.ramflux.designsystem.kit.KitIdentityChangeSheet
import org.ramflux.designsystem.kit.KitIdentityNotice
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitMyContactCardContent
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitPullRefresh
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSecurityWarning
import org.ramflux.designsystem.kit.KitSheetBody
import org.ramflux.designsystem.kit.KitSheetTitle
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.KitWarningTone
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf
import org.ramflux.designsystem.render
import org.ramflux.designsystem.uiText
import org.ramflux.feature.contacts.impl.R

@Composable
fun ContactsScreen(
    state: ContactsState,
    onAction: (ContactsAction) -> Unit,
    modifier: Modifier = Modifier,
    rootStrangers: Boolean = false,
    initialScan: Boolean = false,
    onCall: ((accountId: String, conversationId: String) -> Unit)? = null,
    lendMyCardQr: (((Int, Int) -> Boolean) -> Unit) -> Unit = {}
) {
    val theme = LocalRFTheme.current
    var scannerOpen by rememberSaveable { mutableStateOf(initialScan) }
    var openedViaInitialScan by rememberSaveable { mutableStateOf(initialScan) }
    val inSubTab = state.page == ContactsPage.LIST && state.tab != ContactsTab.CONTACTS && !rootStrangers
    val subtitle = state.accountLabel?.takeIf {
        it.isNotEmpty() && state.page == ContactsPage.LIST && state.tab == ContactsTab.CONTACTS
    }
    val headerActions = if (state.page == ContactsPage.LIST && state.tab == ContactsTab.CONTACTS) {
        listOf(
            KitHeaderAction(
                icon = "qr-code",
                label = stringResource(R.string.contacts_my_card),
                tag = "contacts-my-card",
                onClick = { onAction(ContactsAction.Page(ContactsPage.MY_CARD)) }
            ),
            KitHeaderAction(
                icon = "scan-line",
                label = stringResource(R.string.contacts_scan_qr),
                tag = "contacts-scan",
                onClick = { scannerOpen = true }
            ),
            KitHeaderAction(
                icon = "user-plus",
                label = stringResource(R.string.contacts_add),
                tag = "contacts-add",
                onClick = { onAction(ContactsAction.Page(ContactsPage.ADD)) }
            )
        )
    } else {
        emptyList()
    }

    Scaffold(
        modifier = modifier,
        containerColor = theme.bg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(Modifier.fillMaxSize()) {
                KitPageHeader(
                    stringResource(
                        when (state.page) {
                            ContactsPage.LIST -> when (state.tab) {
                                ContactsTab.CONTACTS -> R.string.contacts_title
                                ContactsTab.STRANGERS -> R.string.contacts_tab_strangers
                                ContactsTab.SENT -> R.string.contacts_tab_sent
                                ContactsTab.BLOCKED -> R.string.contacts_tab_blocked
                            }
                            ContactsPage.DETAIL -> R.string.contacts_profile
                            ContactsPage.ADD -> R.string.contacts_add
                            ContactsPage.DECLINE -> R.string.contacts_decline
                            ContactsPage.BATCH -> R.string.contacts_batch
                            ContactsPage.MY_CARD -> R.string.contacts_my_card
                        }
                    ),
                    subtitle = subtitle,
                    onBack = {
                        if (inSubTab) {
                            onAction(ContactsAction.Tab(ContactsTab.CONTACTS))
                        } else {
                            onAction(ContactsAction.Back)
                        }
                    },
                    actions = headerActions
                )
                KitPullRefresh(
                    enabled = state.page == ContactsPage.LIST,
                    refreshing = state.loading,
                    onRefresh = { onAction(ContactsAction.Refresh) },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        LazyColumn(
                            Modifier.widthIn(max = theme.column_max.dp).fillMaxSize(),
                            contentPadding = PaddingValues(vertical = theme.gap.dp)
                        ) {
                            notices(state, onAction)
                            when (state.page) {
                                ContactsPage.LIST -> list(state, onAction)
                                ContactsPage.DETAIL -> state.selected?.let {
                                    profile(
                                        it,
                                        state.identity,
                                        state.avatarPaths[it.principal],
                                        canCall = onCall != null,
                                        onAction = onAction
                                    )
                                }
                                ContactsPage.DECLINE -> state.selected?.let { row ->
                                    identity(row, state.avatarPaths[row.principal])
                                    item("decline", contentType = "body") {
                                        KitSectionCard(
                                            Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp)
                                        ) {
                                            Column(
                                                Modifier.padding(theme.gap.dp),
                                                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                            ) {
                                                Text(stringResource(R.string.contacts_decline_explanation), color = theme.secondary)
                                                KitButton(
                                                    stringResource(R.string.contacts_decline),
                                                    { onAction(ContactsAction.Operate(ContactOperation.DECLINE)) },
                                                    Modifier.fillMaxWidth(),
                                                    KitButtonKind.Secondary,
                                                    enabled = !state.loading,
                                                    tag = "contacts-decline"
                                                )
                                                KitButton(
                                                    stringResource(R.string.contacts_block),
                                                    { onAction(ContactsAction.Operate(ContactOperation.BLOCK)) },
                                                    Modifier.fillMaxWidth(),
                                                    KitButtonKind.Destructive,
                                                    enabled = !state.loading,
                                                    tag = "contacts-block"
                                                )
                                            }
                                        }
                                    }
                                }
                                ContactsPage.ADD -> addContact(
                                    state = state,
                                    onAction = onAction,
                                    onOpenScanner = { scannerOpen = true }
                                )
                                ContactsPage.MY_CARD -> item("my-card", contentType = "body") {
                                    KitMyContactCardContent(
                                        model = state.myCard,
                                        lendQr = lendMyCardQr,
                                        onRetry = { onAction(ContactsAction.ReloadMyCard) },
                                        modifier = Modifier.padding(horizontal = theme.gap.dp).testTag("my-card-page"),
                                        onScan = { scannerOpen = true }
                                    )
                                }
                                ContactsPage.BATCH -> {
                                    item("batch-instructions", contentType = "body") {
                                        KitTipBar(
                                            stringResource(R.string.contacts_batch_explanation),
                                            "info",
                                            Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, bottom = theme.gap.dp)
                                        )
                                    }
                                    itemsIndexed(
                                        state.rows,
                                        key = { _, it -> "select:" + it.id },
                                        contentType = { _, _ -> "select" }
                                    ) { index, row ->
                                        val selected = row.id in state.selectedIds
                                        val shape = cardRowShape(index, state.rows.lastIndex, theme.radius_md)
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = theme.gap.dp)
                                                .clip(shape)
                                                .background(theme.surface_white)
                                        ) {
                                            KitRow(
                                                label = row.label,
                                                onClick = { onAction(ContactsAction.Toggle(row.id)) },
                                                modifier = Modifier.semantics {
                                                    this[SemanticsProperties.ToggleableState] = ToggleableState(selected)
                                                },
                                                leading = {
                                                    KitAvatar(
                                                        if (row.ai) "" else row.label.take(1),
                                                        AVATAR,
                                                        if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person,
                                                        imagePath = state.avatarPaths[row.principal]
                                                    )
                                                },
                                                trailing = KitRowTrailing.None,
                                                divider = index < state.rows.lastIndex,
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
                }
                Footer(state, onAction)
            }
        }
    }

    if (scannerOpen) {
        ContactQrScannerDialog(
            onScanned = { payload ->
                openedViaInitialScan = false
                scannerOpen = false
                if (state.page != ContactsPage.ADD) onAction(ContactsAction.Page(ContactsPage.ADD))
                onAction(ContactsAction.Address(payload))
                onAction(ContactsAction.Operate(ContactOperation.ADD))
            },
            onDismiss = {
                scannerOpen = false
                if (openedViaInitialScan) {
                    openedViaInitialScan = false
                    onAction(ContactsAction.Back)
                }
            }
        )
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

private fun LazyListScope.addContact(state: ContactsState, onAction: (ContactsAction) -> Unit, onOpenScanner: () -> Unit) {
    item("add-form", contentType = "body") {
        val theme = LocalRFTheme.current
        KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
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
                KitText(
                    stringResource(R.string.contacts_add_explanation),
                    style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
                )
                if (state.visibleUsername() !is UsernameLookup.Found) {
                    KitButton(
                        stringResource(
                            if (state.usernameNeedsLookup()) {
                                R.string.contacts_find_username
                            } else {
                                R.string.contacts_send_request
                            }
                        ),
                        { onAction(ContactsAction.Operate(ContactOperation.ADD)) },
                        Modifier.fillMaxWidth(),
                        enabled = !state.loading && state.address.isNotBlank(),
                        loading = state.loading,
                        tag = "contacts-send"
                    )
                }
            }
        }
    }
    // An @name is looked up first; its card then sends the request (the approval sheet still confirms it).
    state.visibleUsername()?.let { lookup ->
        item("add-username", contentType = "body") {
            val theme = LocalRFTheme.current
            Box(Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp)) {
                UsernameLookupCard(
                    lookup,
                    openMessage = state.openMessage,
                    enabled = !state.loading,
                    onAction = onAction
                )
            }
        }
    }
    item("add-scan", contentType = "body") {
        val theme = LocalRFTheme.current
        KitSectionCard(Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp)) {
            KitRow(
                label = stringResource(R.string.contacts_scan_qr),
                onClick = onOpenScanner,
                icon = "scan-line",
                value = stringResource(R.string.contacts_scan_qr_subtitle),
                divider = false,
                testTag = "contacts-add-scan"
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
                    stringResource(R.string.contacts_error),
                    message.render(),
                    action = stringResource(R.string.contacts_retry),
                    onAction = { onAction(ContactsAction.Refresh) },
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
    KitTipBar(
        text,
        "info",
        Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, bottom = theme.gap.dp)
    )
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
    if (state.tab == ContactsTab.CONTACTS) {
        item("categories", contentType = "categories") {
            val theme = LocalRFTheme.current
            KitSectionCard(
                Modifier.padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp)
            ) {
                KitRow(
                    label = stringResource(R.string.contacts_tab_strangers),
                    onClick = { onAction(ContactsAction.Tab(ContactsTab.STRANGERS)) },
                    icon = "user-round",
                    testTag = "tab:" + ContactsTab.STRANGERS.name
                )
                KitRow(
                    label = stringResource(R.string.contacts_tab_sent),
                    onClick = { onAction(ContactsAction.Tab(ContactsTab.SENT)) },
                    icon = "forward",
                    testTag = "tab:" + ContactsTab.SENT.name
                )
                KitRow(
                    label = stringResource(R.string.contacts_tab_blocked),
                    onClick = { onAction(ContactsAction.Tab(ContactsTab.BLOCKED)) },
                    icon = "ban",
                    divider = false,
                    testTag = "tab:" + ContactsTab.BLOCKED.name
                )
            }
        }
    }
    if (state.loading && !state.loaded) {
        items(SKELETON_ROWS, key = { "skeleton:$it" }, contentType = { "skeleton" }) { KitSkeletonRow(it, tag = "contacts-skeleton") }
        return
    }
    if (state.loaded && state.rows.isEmpty() && state.problem == null) {
        item("empty", contentType = "notice") {
            val theme = LocalRFTheme.current
            KitEmpty(
                when (state.tab) {
                    ContactsTab.CONTACTS -> "users"
                    ContactsTab.BLOCKED -> "ban"
                    else -> "mail"
                },
                stringResource(
                    when {
                        state.query.isNotBlank() -> R.string.contacts_no_matches
                        state.tab == ContactsTab.CONTACTS -> R.string.contacts_empty
                        state.tab == ContactsTab.BLOCKED -> R.string.contacts_blocked_empty
                        else -> R.string.contacts_requests_empty
                    }
                ),
                if (state.query.isNotBlank()) {
                    ""
                } else {
                    stringResource(
                        when (state.tab) {
                            ContactsTab.CONTACTS -> R.string.contacts_empty_explanation
                            ContactsTab.BLOCKED -> R.string.contacts_blocked_explanation
                            else -> R.string.contacts_requests_empty_explanation
                        }
                    )
                },
                modifier = Modifier.padding(top = theme.gap.dp),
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
    itemsIndexed(
        state.rows,
        key = { _, it -> "person:" + it.id },
        contentType = { _, it -> if (it.request) "request" else "contact" }
    ) { index, row ->
        val theme = LocalRFTheme.current
        val shape = cardRowShape(index, state.rows.lastIndex, theme.radius_md)
        Box(
            Modifier
                .fillMaxWidth()
                .padding(
                    start = theme.gap.dp,
                    end = theme.gap.dp,
                    top = if (index == 0) theme.gap.dp else ZERO_DP.dp
                )
                .clip(shape)
                .background(theme.surface_white)
        ) {
            KitRow(
                row.label,
                { onAction(ContactsAction.Select(row.id)) },
                value = row.status.render(),
                leading = {
                    KitAvatar(
                        if (row.ai) "" else row.label.take(1),
                        AVATAR,
                        if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person,
                        imagePath = state.avatarPaths[row.principal]
                    )
                },
                divider = index < state.rows.lastIndex,
                peer = true,
                testTag = row.id,
                ai = row.ai
            )
        }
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

private fun cardRowShape(index: Int, lastIndex: Int, radius: Float): RoundedCornerShape {
    val top = if (index == 0) radius.dp else ZERO_DP.dp
    val bottom = if (index == lastIndex) radius.dp else ZERO_DP.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

private fun LazyListScope.identity(row: PersonItem, avatarPath: String? = null) {
    item("identity", contentType = "identity") {
        val theme = LocalRFTheme.current
        KitSectionCard(Modifier.padding(horizontal = theme.gap.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitAvatar(
                    if (row.ai) "" else row.label.take(1),
                    PROFILE_AVATAR,
                    if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person,
                    imagePath = avatarPath
                )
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
    canCall: Boolean,
    onAction: (ContactsAction) -> Unit
) {
    identity(row, avatarPath)
    item("details", contentType = "body") {
        val theme = LocalRFTheme.current
        val canMessage = !row.request && !row.blocked && !row.requestPending && row.root != null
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
                        val showAudioCall = canCall && (!row.ai || row.voiceCallCapable)
                        KitRow(
                            stringResource(R.string.contacts_message),
                            { onAction(ContactsAction.Message) },
                            icon = "message-square",
                            divider = showAudioCall,
                            testTag = "contacts-message"
                        )
                        if (showAudioCall) {
                            KitRow(
                                stringResource(R.string.contacts_call),
                                { onAction(ContactsAction.Call) },
                                icon = "phone",
                                divider = false,
                                testTag = "contacts-call"
                            )
                        }
                    }
                }
            }
            when {
                row.inbound -> Notice(stringResource(R.string.contacts_stranger_explanation))
                row.request -> Notice(stringResource(R.string.contacts_sent_explanation))
                row.requestPending -> Notice(stringResource(R.string.contacts_outgoing_pending_explanation))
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
    val modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(theme.gap.dp)
    when {
        state.page == ContactsPage.LIST && state.tab == ContactsTab.STRANGERS && state.rows.isNotEmpty() -> {
            KitButton(
                stringResource(R.string.contacts_batch),
                { onAction(ContactsAction.Page(ContactsPage.BATCH)) },
                modifier,
                KitButtonKind.Secondary,
                tag = "contacts-batch"
            )
        }
        state.page != ContactsPage.DETAIL || row == null -> Unit
        row.inbound -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                stringResource(R.string.contacts_decline),
                { onAction(ContactsAction.Page(ContactsPage.DECLINE)) },
                Modifier.weight(1f),
                KitButtonKind.Secondary,
                enabled = !state.loading,
                tag = "contacts-open-decline"
            )
            KitButton(
                stringResource(R.string.contacts_accept),
                { onAction(ContactsAction.Operate(ContactOperation.ACCEPT)) },
                Modifier.weight(1f),
                enabled = !state.loading,
                tag = "contacts-accept"
            )
        }
        row.request -> Unit
        row.blocked -> KitButton(
            stringResource(R.string.contacts_unblock),
            { onAction(ContactsAction.Operate(ContactOperation.UNBLOCK)) },
            modifier,
            KitButtonKind.Secondary,
            enabled = !state.loading,
            tag = "contacts-unblock"
        )
        else -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
            KitButton(
                stringResource(R.string.contacts_remove),
                { onAction(ContactsAction.Operate(ContactOperation.REMOVE)) },
                Modifier.weight(1f),
                KitButtonKind.Secondary,
                enabled = !state.loading,
                tag = "contacts-remove"
            )
            KitButton(
                stringResource(R.string.contacts_block),
                { onAction(ContactsAction.Operate(ContactOperation.BLOCK_CONTACT)) },
                Modifier.weight(1f),
                KitButtonKind.Destructive,
                enabled = !state.loading,
                tag = "contacts-block-contact"
            )
        }
    }
}

@Composable
private fun Confirmation(approval: ContactApproval, onAction: (ContactsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_dialog)
    HostConfirmationDialog(onDismissRequest = { onAction(ContactsAction.Deny) }) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(theme.overlay)
                .border(DIALOG_STROKE.dp, theme.overlay_border, shape)
                .padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitSheetTitle(stringResource(R.string.contacts_confirm))
            KitSheetBody(approval.operation.render(), tone = theme.text)
            approval.explanation?.let { KitSheetBody(it.render()) }
            if (approval.account.isNotBlank()) {
                KitSheetBody(stringResource(R.string.contacts_confirm_account, approval.account))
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
private const val ZERO_DP = 0f
private const val DIALOG_STROKE = 1f
private const val LINE_SECONDARY = 1.4f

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
                        lookup.displayName?.let {
                            UntrustedText(
                                it,
                                kind = UntrustedKind.Name,
                                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
                            )
                        }
                    }
                }
                lookup.bio?.let {
                    UntrustedText(
                        it,
                        kind = UntrustedKind.Excerpt,
                        style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
                    )
                }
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
                        kind = KitButtonKind.Primary,
                        enabled = enabled && openMessage.isNotBlank(),
                        tag = "contacts-username-message"
                    )
                }
                KitButton(
                    stringResource(R.string.contacts_send_request),
                    { onAction(ContactsAction.Operate(ContactOperation.ADD)) },
                    Modifier.fillMaxWidth(),
                    kind = if (lookup.reachOpen) KitButtonKind.Secondary else KitButtonKind.Primary,
                    enabled = enabled,
                    tag = "contacts-username-send"
                )
            }
        }
        is UsernameLookup.Failed -> KitTipBar(
            lookup.message.render(),
            "circle-alert",
            tag = "contacts-username-failed"
        )
    }
}
