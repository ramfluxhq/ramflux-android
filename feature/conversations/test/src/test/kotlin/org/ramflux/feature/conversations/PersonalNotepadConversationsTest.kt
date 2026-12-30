// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import kotlin.time.Duration.Companion.seconds
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationPreview
import org.ramflux.data.ConversationSummary
import org.ramflux.data.LocalSearchQuery
import org.ramflux.data.LocalSearchRepository
import org.ramflux.data.NotepadSpec
import org.ramflux.data.SearchHit
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.conversations.impl.R
import org.ramflux.sdk.CoreResult
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalNotepadConversationsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    @Test
    fun notepadRowRendersAuthoredBadgePinIndicatorComposeEntryAndClearNotepadSheetInEnglish() {
        val notepadItem = ConversationItem(
            id = notepadId,
            title = NotepadSpec.DEFAULT_TITLE,
            summary = uiText(R.string.notepad_subtitle),
            unread = "0",
            hasUnread = false,
            timestamp = UiText.Data("10:30"),
            pinned = true,
            pinOrder = 1L,
            isNotepad = true
        )
        val emitted = mutableListOf<ConversationsAction>()
        var state by mutableStateOf(
            ConversationsState(
                accountId = "a",
                accountLabel = "Work",
                rows = persistentListOf(notepadItem),
                loaded = true
            )
        )
        var showCompose by mutableStateOf(false)
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(state, emitted::add, rooted = true)
                if (showCompose) {
                    ConversationsComposeSheet(
                        onNotepad = { emitted += ConversationsAction.OpenNotepad },
                        onNewMessage = {},
                        onDismiss = { showCompose = false }
                    )
                }
            }
        }

        // Authored vector icon badge + localized title + pin indicator + zero unread badge.
        compose.onNodeWithText("Notepad").assertExists()
        compose.onNodeWithTag("notepad-avatar", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation-$notepadId-pinned", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation-$notepadId-badge", useUnmergedTree = true).assertDoesNotExist()

        // + / New Chat sheet exposes dedicated Notepad entry.
        compose.runOnIdle { showCompose = true }
        compose.onNodeWithTag("conversations-compose-notepad").assertExists()
        compose.onNodeWithTag("conversations-compose-notepad").performClick()
        compose.runOnIdle {
            assertEquals(ConversationsAction.OpenNotepad, emitted.last())
            showCompose = false
        }

        // Long-press on Notepad row shows Unpin, Hide conversation, and Clear Notepad (omits Archive & Delete conversation).
        compose.onNodeWithTag("conversation-$notepadId").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(ConversationsAction.OpenRowMenu(notepadId), emitted.last())
            state = state.copy(menuTarget = notepadItem)
        }
        compose.onNodeWithText("Unpin").assertExists()
        compose.onNodeWithText("Hide conversation").assertExists()
        compose.onNodeWithText("Clear Notepad").assertExists()
        compose.onNodeWithText("Archive").assertDoesNotExist()
        compose.onNodeWithText("Delete conversation").assertDoesNotExist()

        // Destructive Clear Notepad confirmation dialog uses exact contract copy.
        compose.runOnIdle {
            state = state.copy(menuTarget = null, confirmDeleteTarget = notepadItem)
        }
        compose.onNodeWithText("Clear Notepad?").assertExists()
        compose.onNodeWithText(
            "All notes and attachments in your Notepad will be permanently erased across your devices."
        ).assertExists()
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun notepadRowAndClearConfirmationRenderChineseCopy() {
        val notepadItem = ConversationItem(
            id = notepadId,
            title = NotepadSpec.DEFAULT_TITLE,
            summary = uiText(R.string.notepad_subtitle),
            unread = "0",
            hasUnread = false,
            timestamp = UiText.Data("10:30"),
            pinned = false,
            isNotepad = true
        )
        var state by mutableStateOf(
            ConversationsState(
                accountId = "a",
                accountLabel = "Work",
                rows = persistentListOf(notepadItem),
                loaded = true
            )
        )
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(state, {}, rooted = true)
            }
        }

        compose.onNodeWithText("记事本").assertExists()
        compose.runOnIdle {
            state = state.copy(menuTarget = notepadItem)
        }
        compose.onNodeWithText("置顶").assertExists()
        compose.onNodeWithText("清空记事本").assertExists()
        compose.onNodeWithText("删除会话").assertDoesNotExist()

        compose.runOnIdle {
            state = state.copy(menuTarget = null, confirmDeleteTarget = notepadItem)
        }
        compose.onNodeWithText("清空记事本？").assertExists()
    }

    @Test
    fun viewModelOpensHiddenNotepadFindsAcrossLocaleQueriesAndKeepsNotepadRowAfterClear() = runTest(timeout = 5.seconds) {
        val session = object : ClientSessionRepository {
            override val status: StateFlow<ClientSnapshot> =
                MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN))
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        val accounts = object : AccountAccessRepository {
            override val revisions: Flow<Int> = MutableSharedFlow()
            override suspend fun list(): ClientResult<AccountCatalog> =
                ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
            override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        var notepadHidden = false
        var notepadPinned = false
        var dm1Pinned = false
        var notepadPreview: ConversationPreview = ConversationPreview.Text("Draft architecture notes")
        val pinCalls = mutableListOf<Pair<String, Boolean>>()
        val purgeCalls = mutableListOf<String>()
        val directory = object : ConversationDirectoryRepository {
            private fun currentNotepad() = ConversationSummary(
                id = notepadId,
                title = "",
                unread = 0uL,
                archived = false,
                isUnread = false,
                lastActivity = 100L,
                preview = notepadPreview,
                hidden = notepadHidden,
                isNotepad = true,
                pinned = notepadPinned,
                pinOrder = if (notepadPinned) 1L else null,
                notificationSuppressed = true
            )

            override suspend fun page(account: String, cursor: String?): ClientResult<ConversationPage> {
                val rows = buildList {
                    add(
                        ConversationSummary(
                            "dm-1",
                            "Alice",
                            0uL,
                            archived = false,
                            isUnread = false,
                            lastActivity = 500L,
                            pinned = dm1Pinned,
                            pinOrder = if (dm1Pinned) 0L else null
                        )
                    )
                    if (!notepadHidden) add(currentNotepad())
                }.sortedWith(
                    compareByDescending<ConversationSummary> { it.pinned }
                        .thenByDescending { it.isNotepad }
                        .thenByDescending { it.lastActivity ?: 0L }
                )
                return ClientResult.Ready(ConversationPage(rows, null))
            }

            override suspend fun setPinned(account: String, conversation: String, pinned: Boolean, groupId: String?): ClientResult<Unit> {
                pinCalls += conversation to pinned
                if (conversation == notepadId) notepadPinned = pinned
                if (conversation == "dm-1") dm1Pinned = pinned
                return ClientResult.Ready(Unit)
            }

            override suspend fun setHidden(account: String, conversation: String, hidden: Boolean, groupId: String?): ClientResult<Unit> {
                if (conversation == notepadId) notepadHidden = hidden
                return ClientResult.Ready(Unit)
            }

            override suspend fun purge(account: String, conversation: String, groupId: String?): ClientResult<Unit> {
                purgeCalls += conversation
                if (conversation == notepadId) notepadPreview = ConversationPreview.None
                return ClientResult.Ready(Unit)
            }

            override suspend fun getNotepad(account: String): ClientResult<ConversationSummary> = ClientResult.Ready(currentNotepad())

            override suspend fun searchAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun changes(account: String): Flow<ClientResult<ConversationChange>> = MutableSharedFlow()
        }
        val localSearch = object : LocalSearchRepository {
            override suspend fun search(query: LocalSearchQuery): CoreResult<List<SearchHit>> =
                if (query.text.contains("itinerary", ignoreCase = true)) {
                    CoreResult.Success(
                        listOf(
                            SearchHit(
                                conversationId = notepadId,
                                messageId = "note-7",
                                excerpt = "Flight itinerary PDF",
                                timestamp = 1_798_000_000L,
                                isNotepad = true
                            )
                        )
                    )
                } else {
                    CoreResult.Success(emptyList())
                }
        }
        val drafts = object : org.ramflux.data.ChatDraftRepository {
            override suspend fun load(account: String, conversation: String): String? = null
            override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun clear(account: String, conversation: String) = Unit
            override suspend fun clearAccount(account: String) = Unit
        }
        val vm = ConversationsViewModel(
            directory = directory,
            accounts = accounts,
            session = session,
            media = org.ramflux.data.UnavailableMediaRepository(),
            drafts = drafts,
            localSearch = localSearch
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        val events = mutableListOf<ConversationsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect(events::add) }
        vm.onAction(ConversationsAction.Visible(true))
        runCurrent()

        // 1. Screen-1 discoverability: unpinned Notepad sits at index 0 above unpinned dm-1 (500L), while pinning dm-1 moves dm-1 above unpinned Notepad, and pinning Notepad puts both in the pinned tier!
        assertEquals(listOf(notepadId, "dm-1"), vm.state.value.rows.map { it.id })
        vm.onAction(ConversationsAction.TogglePin("dm-1"))
        runCurrent()
        assertEquals(listOf("dm-1", notepadId), vm.state.value.rows.map { it.id })
        vm.onAction(ConversationsAction.TogglePin("dm-1"))
        runCurrent()
        vm.onAction(ConversationsAction.TogglePin(notepadId))
        runCurrent()
        assertTrue(pinCalls.contains(notepadId to true))
        assertEquals(listOf(notepadId, "dm-1"), vm.state.value.rows.map { it.id })

        // 2. Clear Notepad calls conversation.purge AND keeps the Notepad row visible and immediately usable!
        vm.onAction(ConversationsAction.AskDeleteConversation(notepadId))
        vm.onAction(ConversationsAction.ConfirmDeleteConversation)
        runCurrent()
        assertEquals(listOf(notepadId), purgeCalls)
        assertTrue("Notepad row must remain visible after Clear Notepad", vm.state.value.rows.any { it.id == notepadId })

        // 3. Hide Notepad -> removed from main list, yet Search finds it across all 6 locale titles + note body hits,
        // and OpenNotepad opens it immediately via conversation.notepad.get!
        vm.onAction(ConversationsAction.HideConversation(notepadId))
        runCurrent()
        assertFalse(vm.state.value.rows.any { it.id == notepadId })

        for (localeTitle in listOf("Notepad", "记事本", "記事本", "メモ帳", "메모장", "Bloc de notas", "itinerary")) {
            vm.onAction(ConversationsAction.SearchQueryChanged(localeTitle))
            runCurrent()
            assertTrue(
                "Search query '$localeTitle' must find hidden Notepad",
                vm.state.value.searchResults.any { it.id == notepadId && it.isNotepad }
            )
        }

        events.clear()
        vm.onAction(ConversationsAction.OpenNotepad)
        runCurrent()
        assertEquals(
            ConversationsEvent.OpenChat("a", notepadId, NotepadSpec.DEFAULT_TITLE, null),
            events.single()
        )
    }
}
