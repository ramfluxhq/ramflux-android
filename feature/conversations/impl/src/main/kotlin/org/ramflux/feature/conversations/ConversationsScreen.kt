// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.Normalizer
import java.util.Locale
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toPersistentList
import org.ramflux.data.NotepadSpec
import org.ramflux.designsystem.ExactConversationRow
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitConversationRow
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitHeaderAction
import org.ramflux.designsystem.kit.KitIconAvatar
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitNotepadAvatar
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.LocalKitFloatingBarClearance
import org.ramflux.designsystem.render
import org.ramflux.feature.conversations.impl.R

/**
 * Screen contract: fills the pane it is given ([modifier]); the shell owns window insets and the
 * width cap. [rooted] means the screen is a tab root or list pane and shows no back affordance.
 */
@Composable
fun ConversationsScreen(
    state: ConversationsState,
    onAction: (ConversationsAction) -> Unit,
    modifier: Modifier = Modifier,
    permissionBanner: @Composable () -> Unit = {},
    rooted: Boolean = false
) {
    val theme = LocalRFTheme.current
    val appLockCovered = LocalAppLockCovered.current
    LaunchedEffect(appLockCovered) {
        if (appLockCovered) {
            if (state.menuTarget != null) onAction(ConversationsAction.DismissRowMenu)
            if (state.confirmDeleteTarget != null) onAction(ConversationsAction.DismissDeleteConversation)
        }
    }
    if (state.viewingArchived) {
        BackHandler { onAction(ConversationsAction.CloseArchived) }
    }
    val activeRows = if (state.viewingArchived) state.archivedRows else state.rows
    val firstLoad = state.loading && !state.loaded && activeRows.isEmpty()
    val failedFirst = !state.loaded && !state.loading && state.problem != null
    val localizedNotepadTitle = stringResource(R.string.notepad_title)
    val localizedNotepadSubtitle = stringResource(R.string.notepad_subtitle)
    var query by rememberSaveable(state.viewingArchived) { mutableStateOf("") }
    val rows = remember(activeRows, query, state.searchResults, localizedNotepadTitle) {
        val localMatches = activeRows.matching(query, localizedNotepadTitle)
        if (query.isBlank() || state.viewingArchived || state.searchResults.isEmpty()) {
            localMatches
        } else {
            val seen = localMatches.mapTo(HashSet()) { it.id }
            (localMatches + state.searchResults.filter { it.id !in seen }).toPersistentList()
        }
    }
    val hasPrimaryEntries = state.rows.isNotEmpty() || state.archivedCount > 0 || (state.requests ?: 0) > 0
    Surface(modifier.fillMaxSize(), color = theme.bg) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.fillMaxSize()) {
                ConversationsHeader(state, onAction, rooted)
                // Pull-to-refresh re-reads the same directory the screen already shows; there is no refresh button.
                PullToRefreshBox(
                    isRefreshing = state.refreshing,
                    onRefresh = { onAction(ConversationsAction.Refresh) },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    LazyColumn(
                        Modifier.fillMaxSize().testTag("conversations-list"),
                        contentPadding = PaddingValues(bottom = LocalKitFloatingBarClearance.current)
                    ) {
                        if (!state.viewingArchived) {
                            item("permission-banner", contentType = "banner") { permissionBanner() }
                        }
                        val showSearch = !state.accountRequired && if (state.viewingArchived) {
                            state.archivedRows.isNotEmpty()
                        } else {
                            !(state.loaded && !hasPrimaryEntries)
                        }
                        if (showSearch) {
                            item("search", contentType = "search") {
                                // MOB-B01: 16 dp gutters, 20 dp below the header, 12 dp above the first row.
                                KitSearchField(
                                    query,
                                    {
                                        query = it
                                        if (!state.viewingArchived) {
                                            onAction(ConversationsAction.SearchQueryChanged(it))
                                        }
                                    },
                                    stringResource(R.string.ui_search_conversations),
                                    Modifier.padding(
                                        start = theme.gap.dp,
                                        end = theme.gap.dp,
                                        top = (theme.gap * SEARCH_TOP).dp,
                                        bottom = (theme.gap * SEARCH_BOTTOM).dp
                                    ),
                                    tag = "conversation-search"
                                )
                            }
                        }
                        if (firstLoad) {
                            items(SKELETON_ROWS, key = { "skeleton:$it" }, contentType = { "skeleton" }) { index ->
                                KitSkeletonRow(index, tag = if (index == 0) "conversations-loading" else null)
                            }
                        }
                        state.problem?.let { problem ->
                            item("error", contentType = "notice") {
                                if (failedFirst) {
                                    KitEmpty(
                                        "wifi-off",
                                        stringResource(R.string.ui_cannot_connect_right_now),
                                        problem.render(),
                                        action = stringResource(R.string.ui_retry),
                                        onAction = { onAction(ConversationsAction.Refresh) },
                                        tag = "conversations-error"
                                    )
                                } else {
                                    Text(problem.render(), Modifier.padding(theme.gap.dp), color = theme.secondary)
                                }
                            }
                        }
                        state.unavailable?.let { message ->
                            item(
                                "unavailable",
                                contentType = "notice"
                            ) { Text(message.render(), Modifier.padding(theme.gap.dp), color = theme.secondary) }
                        }
                        if (state.accountRequired) {
                            item("account-required", contentType = "notice") { ConversationsAccount(onAction, rooted) }
                        }
                        if (!state.viewingArchived) {
                            state.requests?.takeIf { it > 0 && query.isBlank() }?.let { count ->
                                item("requests", contentType = "requests") {
                                    KitConversationRow(
                                        stringResource(R.string.ui_message_requests),
                                        stringResource(R.string.ui_messages_from_non_contacts),
                                        "",
                                        { KitIconAvatar("user-round-search", AVATAR) },
                                        { onAction(ConversationsAction.OpenRequests) },
                                        badge = count.toString(),
                                        tag = "conversations-requests"
                                    )
                                }
                            }
                            if (state.archivedCount > 0 && query.isBlank()) {
                                item("archived-entry", contentType = "archived-entry") {
                                    val archivedPreview = remember(state.archivedRows) {
                                        state.archivedRows.joinToString { it.shownTitle }
                                    }
                                    // MOB-B01 guard: rendered ONLY when archivedCount > 0, with zero unread badge inflation.
                                    // The folder count is a quiet capsule in the badge slot, not a stray number in the time slot (A13).
                                    KitConversationRow(
                                        stringResource(R.string.conversations_archived_folder),
                                        archivedPreview,
                                        "",
                                        { KitIconAvatar("archive", AVATAR) },
                                        { onAction(ConversationsAction.OpenArchived) },
                                        badge = null,
                                        unreadDot = false,
                                        tag = "conversations-archived-entry",
                                        count = state.archivedCount.toString()
                                    )
                                }
                            }
                        }
                        if (state.viewingArchived && state.loaded && state.archivedRows.isEmpty()) {
                            item("archived-empty", contentType = "notice") {
                                Box(Modifier.fillParentMaxHeight(EMPTY_HEIGHT), contentAlignment = Alignment.Center) {
                                    KitEmpty(
                                        "archive",
                                        stringResource(R.string.conversations_archived_empty),
                                        "",
                                        tag = "conversations-archived-empty"
                                    )
                                }
                            }
                        } else if (!state.viewingArchived && state.loaded && !hasPrimaryEntries) {
                            item("empty", contentType = "notice") {
                                // MOB-B12 centres the empty state in the pane.
                                Box(Modifier.fillParentMaxHeight(EMPTY_HEIGHT), contentAlignment = Alignment.Center) {
                                    ConversationsEmpty(onAction, rooted)
                                }
                            }
                        } else if (query.isNotBlank() && rows.isEmpty()) {
                            item("empty-search", contentType = "notice") {
                                Box(Modifier.fillParentMaxHeight(EMPTY_HEIGHT), contentAlignment = Alignment.Center) {
                                    KitEmpty(
                                        "search",
                                        stringResource(R.string.conversations_search_empty_title),
                                        stringResource(R.string.conversations_search_empty_body),
                                        action = stringResource(R.string.conversations_search_clear),
                                        onAction = {
                                            query = ""
                                            if (!state.viewingArchived) {
                                                onAction(ConversationsAction.SearchQueryChanged(""))
                                            }
                                        },
                                        tag = "conversations-search-empty"
                                    )
                                }
                            }
                        }
                        items(rows, key = { "conversation:" + it.id }, contentType = { "conversation" }) { row ->
                            val rowTitle = if (row.isNotepad) localizedNotepadTitle else row.shownTitle
                            val renderedSummary = if (row.isNotepad && row.summary == UiText.Empty) {
                                localizedNotepadSubtitle
                            } else {
                                row.summary.render()
                            }
                            if (rooted || state.viewingArchived) {
                                val showUnread = !row.isNotepad && !row.archived && !state.viewingArchived
                                val hasUnreadCount = showUnread && row.hasUnread && row.unread.isNotEmpty() && row.unread != "0"
                                KitConversationRow(
                                    rowTitle,
                                    renderedSummary,
                                    row.timestamp.render(),
                                    {
                                        if (row.isNotepad) {
                                            KitNotepadAvatar(AVATAR, tag = "notepad-avatar")
                                        } else if (row.group) {
                                            val groupAvatar = row.groupId?.let { state.groupAvatarPaths[it] }
                                            if (groupAvatar != null) {
                                                KitAvatar(
                                                    row.title.take(1),
                                                    AVATAR,
                                                    KitAvatarKind.Channel,
                                                    imagePath = groupAvatar,
                                                    imageCacheKey = row.groupId?.let { state.groupAvatarIds[it] }
                                                )
                                            } else {
                                                KitIconAvatar("users", AVATAR)
                                            }
                                        } else {
                                            KitAvatar(
                                                row.title.take(1),
                                                AVATAR,
                                                if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person,
                                                imagePath = row.peer?.let { state.avatarPaths[it] }
                                            )
                                        }
                                    },
                                    { onAction(ConversationsAction.Open(row.id)) },
                                    sender = if (row.isNotepad) null else row.sender?.takeIf { it.isNotEmpty() },
                                    muted = !row.isNotepad && row.muted,
                                    pinned = row.pinned,
                                    read = row.read,
                                    badge = if (hasUnreadCount) row.unread else null,
                                    unreadDot = showUnread && row.hasUnread && !hasUnreadCount,
                                    unreadDotLabel = stringResource(org.ramflux.core.designsystem.R.string.marked_unread),
                                    tag = "conversation-" + row.id,
                                    ai = !row.isNotepad && row.ai,
                                    warning = if (!row.isNotepad && row.peer != null && row.peer in state.changedPeers) {
                                        stringResource(
                                            R.string.identity_state_changed
                                        )
                                    } else {
                                        null
                                    },
                                    onLongClick = { onAction(ConversationsAction.OpenRowMenu(row.id)) }
                                )
                            } else {
                                ExactConversationRow(
                                    row.id,
                                    rowTitle,
                                    renderedSummary,
                                    row.timestamp.render(),
                                    if (row.isNotepad) "0" else row.unread,
                                    !row.isNotepad && row.hasUnread,
                                    onSelect = { onAction(ConversationsAction.Open(it)) },
                                    ai = !row.isNotepad && row.ai,
                                    warning = if (!row.isNotepad && row.peer != null && row.peer in state.changedPeers) {
                                        stringResource(
                                            R.string.identity_state_changed
                                        )
                                    } else {
                                        null
                                    },
                                    onLongSelect = { onAction(ConversationsAction.OpenRowMenu(it)) },
                                    isNotepad = row.isNotepad,
                                    pinned = row.pinned
                                )
                            }
                        }
                        if (!state.viewingArchived && state.hasMore) {
                            item("more", contentType = "more") {
                                if (state.autoLoad) {
                                    // Reaching the end of the window loads the next SDK page.
                                    LaunchedEffect(state.rows.size) { onAction(ConversationsAction.LoadMore) }
                                }
                                Column(Modifier.fillMaxWidth().padding(theme.gap.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(stringResource(R.string.ui_sorted_within_loaded), color = theme.secondary)
                                    KitButton(
                                        stringResource(R.string.ui_load_more),
                                        { onAction(ConversationsAction.LoadMore) },
                                        kind = KitButtonKind.Text,
                                        size = KitButtonSize.Compact,
                                        enabled = !state.loadingMore && !state.loading,
                                        loading = state.loadingMore,
                                        tag = "conversations-more",
                                        tagTarget = true
                                    )
                                }
                            }
                        }
                    }
                }
            }
            state.menuTarget?.let { target ->
                ConversationRowActionSheet(target, onAction)
            }
            state.confirmDeleteTarget?.let { target ->
                val isNotepadTarget = target.isNotepad || NotepadSpec.isNotepadId(target.id)
                KitConfirmDialog(
                    title = stringResource(
                        if (isNotepadTarget) R.string.notepad_clear_confirm_title else R.string.conversations_delete_confirm_title
                    ),
                    body = stringResource(
                        if (isNotepadTarget) R.string.notepad_clear_confirm_body else R.string.conversations_delete_confirm_body
                    ),
                    confirm = stringResource(
                        if (isNotepadTarget) R.string.notepad_clear_action else R.string.conversations_action_delete
                    ),
                    dismiss = stringResource(R.string.conversations_action_cancel),
                    onConfirm = { onAction(ConversationsAction.ConfirmDeleteConversation) },
                    onDismiss = { onAction(ConversationsAction.DismissDeleteConversation) },
                    tag = "conversation-delete-confirm",
                    destructive = true,
                    busy = state.mutatingConversation
                )
            }
        }
    }
}

@Composable
fun ConversationsComposeSheet(onNotepad: () -> Unit, onNewMessage: () -> Unit, onDismiss: () -> Unit) {
    KitModalSheet(
        onDismissRequest = onDismiss,
        tag = "conversations-compose-sheet",
        title = stringResource(R.string.ui_new_message)
    ) {
        KitConversationRow(
            stringResource(R.string.notepad_title),
            stringResource(R.string.notepad_subtitle),
            "",
            { KitNotepadAvatar(AVATAR, tag = "compose-notepad-avatar") },
            onNotepad,
            tag = "conversations-compose-notepad"
        )
        KitConversationRow(
            stringResource(R.string.ui_new_message),
            stringResource(R.string.conversations_compose_contacts_subtitle),
            "",
            { KitIconAvatar("messages-square", AVATAR) },
            onNewMessage,
            tag = "conversations-compose-new-message"
        )
        KitButton(
            stringResource(R.string.conversations_action_cancel),
            onDismiss,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Tonal,
            size = KitButtonSize.Compact,
            tag = "conversations-compose-cancel",
            tagTarget = true
        )
    }
}

@Composable
private fun ConversationRowActionSheet(target: ConversationItem, onAction: (ConversationsAction) -> Unit) {
    val theme = LocalRFTheme.current
    val isNotepadTarget = target.isNotepad || NotepadSpec.isNotepadId(target.id)
    val sheetTitle = if (isNotepadTarget) stringResource(R.string.notepad_title) else target.shownTitle
    val pinLabel = stringResource(
        if (target.pinned) R.string.conversations_action_unpin else R.string.conversations_action_pin
    )
    val pinIcon = if (target.pinned) "pin-off" else "pin"
    val pinTag = if (target.pinned) "conversation-action-unpin" else "conversation-action-pin"
    KitModalSheet(
        onDismissRequest = { onAction(ConversationsAction.DismissRowMenu) },
        tag = "conversation-actions-sheet",
        title = sheetTitle
    ) {
        KitRow(
            label = pinLabel,
            onClick = { onAction(ConversationsAction.TogglePin(target.id)) },
            icon = pinIcon,
            trailing = KitRowTrailing.None,
            divider = true,
            testTag = pinTag
        )
        if (!isNotepadTarget) {
            val archiveLabel = stringResource(
                if (target.archived) R.string.conversations_action_unarchive else R.string.conversations_action_archive
            )
            val archiveIcon = if (target.archived) "archive-restore" else "archive"
            val archiveTag = if (target.archived) "conversation-action-unarchive" else "conversation-action-archive"
            KitRow(
                label = archiveLabel,
                onClick = { onAction(ConversationsAction.ToggleArchive(target.id)) },
                icon = archiveIcon,
                trailing = KitRowTrailing.None,
                divider = true,
                testTag = archiveTag
            )
        }
        KitRow(
            label = stringResource(R.string.conversations_action_hide),
            onClick = { onAction(ConversationsAction.HideConversation(target.id)) },
            icon = "eye-off",
            trailing = KitRowTrailing.None,
            divider = true,
            testTag = "conversation-action-hide"
        )
        KitRow(
            label = stringResource(
                if (isNotepadTarget) R.string.notepad_clear_action else R.string.conversations_action_delete
            ),
            onClick = { onAction(ConversationsAction.AskDeleteConversation(target.id)) },
            icon = "trash-2",
            trailing = KitRowTrailing.None,
            divider = false,
            labelTone = theme.danger,
            testTag = if (isNotepadTarget) "conversation-action-clear-notepad" else "conversation-action-delete"
        )
        KitButton(
            stringResource(R.string.conversations_action_cancel),
            { onAction(ConversationsAction.DismissRowMenu) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Tonal,
            size = KitButtonSize.Compact,
            tag = "conversation-action-cancel",
            tagTarget = true
        )
    }
}

/** The rows whose title contains [query]: NFKC-folded (width) and lower-cased; a blank query keeps every row. */
private fun List<ConversationItem>.matching(query: String, localizedNotepadTitle: String): ImmutableList<ConversationItem> {
    val needle = fold(query.trim())
    return if (needle.isEmpty()) {
        toPersistentList()
    } else {
        filter { row ->
            fold(row.title).contains(needle) ||
                (row.isNotepad && (fold(localizedNotepadTitle).contains(needle) || NotepadSpec.matchesTitleQuery(query)))
        }.toPersistentList()
    }
}

private fun fold(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

private const val SKELETON_ROWS = 5
private const val AVATAR = 44f
private const val EMPTY_HEIGHT = 0.9f
private const val SEARCH_TOP = 1.25f
private const val SEARCH_BOTTOM = 0.75f

@Composable
private fun ConversationsHeader(state: ConversationsState, onAction: (ConversationsAction) -> Unit, rooted: Boolean) {
    if (state.viewingArchived) {
        KitPageHeader(
            stringResource(R.string.conversations_archived_folder),
            onBack = { onAction(ConversationsAction.CloseArchived) },
            tag = "conversations-archived-header"
        )
    } else if (rooted) {
        val compose = stringResource(R.string.ui_new_message)
        KitPageHeader(
            stringResource(R.string.ui_messages),
            large = true,
            subtitle = state.accountLabel,
            actions = if (state.accountId != null) {
                listOf(
                    KitHeaderAction("ellipsis", compose, tag = "conversations-compose") {
                        onAction(ConversationsAction.Compose)
                    }
                )
            } else {
                emptyList()
            },
            tag = "conversations-header"
        )
    } else {
        val subtitle = state.accountLabel ?: stringResource(R.string.ui_account_state_unavailable)
        KitPageHeader(
            stringResource(R.string.ui_conversations),
            subtitle = subtitle.takeIf { it.isNotEmpty() },
            onBack = { onAction(ConversationsAction.Back) },
            tag = "conversations-header"
        )
    }
}

@Composable
private fun ConversationsAccount(onAction: (ConversationsAction) -> Unit, rooted: Boolean) {
    if (rooted) {
        KitEmpty(
            "user-round",
            stringResource(R.string.ui_open_an_account),
            stringResource(R.string.ui_an_unlocked_active_account_is_required),
            action = stringResource(R.string.ui_set_up_your_account),
            onAction = { onAction(ConversationsAction.SetupAccount) },
            tag = "conversations-account"
        )
    } else {
        KitEmpty(
            "user-round",
            stringResource(R.string.ui_open_an_account),
            stringResource(R.string.ui_an_unlocked_active_account_is_required),
            action = stringResource(R.string.ui_set_up_your_account),
            onAction = { onAction(ConversationsAction.SetupAccount) }
        )
    }
}

@Composable
private fun ConversationsEmpty(onAction: (ConversationsAction) -> Unit, rooted: Boolean) {
    KitEmpty(
        "messages-square",
        stringResource(R.string.ui_no_conversations_yet),
        stringResource(R.string.ui_add_a_contact_to_start_a_conversation),
        action = stringResource(R.string.ui_add_contact),
        onAction = { onAction(ConversationsAction.Compose) },
        tag = "conversations-empty"
    )
}
