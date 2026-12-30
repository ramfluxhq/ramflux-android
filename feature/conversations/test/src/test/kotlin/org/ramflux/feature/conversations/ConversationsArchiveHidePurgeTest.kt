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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.ramflux.data.ChatDraftRepository
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MediaRepository
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationsArchiveHidePurgeTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun conversationsScreenEnglishZeroUnreadFilterChipRowBadgesAndMobB01ZeroArchivedGuard() {
        val activeRows = persistentListOf(
            ConversationItem(
                id = "dm-1",
                title = "Alice",
                summary = UiText.Data("Hello there"),
                unread = "2",
                hasUnread = true,
                timestamp = UiText.Data("10:30")
            )
        )
        val archivedRows = persistentListOf(
            ConversationItem(
                id = "dm-arch",
                title = "Old Project",
                summary = UiText.Data("Archived note"),
                unread = "9",
                hasUnread = true,
                timestamp = UiText.Data("09:00"),
                archived = true
            )
        )
        val emitted = mutableListOf<ConversationsAction>()
        var state by mutableStateOf(
            ConversationsState(
                accountId = "a",
                accountLabel = "Work",
                rows = activeRows,
                archivedRows = persistentListOf(),
                archivedCount = 0,
                loaded = true
            )
        )
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(state, emitted::add, rooted = true)
            }
        }

        // Feature 3 (en) + MOB-B01 zero-archived guard: zero "Unread" filter chip AND zero "Archived" row when archivedCount == 0,
        // while row unread badge "2" renders normally.
        compose.onNodeWithText("Unread").assertDoesNotExist()
        compose.onNodeWithText("Archived").assertDoesNotExist()
        compose.onNodeWithTag("conversations-archived-entry").assertDoesNotExist()
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()

        // Feature 4 (en): when archivedCount > 0, Archived row appears with count "1" and ZERO unread badge inflation.
        compose.runOnIdle {
            state = state.copy(archivedRows = archivedRows, archivedCount = 1)
        }
        compose.onNodeWithTag("conversations-archived-entry").assertExists()
        compose.onNodeWithText("Archived").assertExists()
        compose.onNodeWithTag("conversation-conversations-archived-entry-unread", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("conversation-conversations-archived-entry-unread-dot", useUnmergedTree = true).assertDoesNotExist()

        compose.onNodeWithTag("conversation-dm-1").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(ConversationsAction.OpenRowMenu("dm-1"), emitted.last())
            state = state.copy(menuTarget = activeRows.single())
        }
        compose.onNodeWithTag("conversation-actions-sheet").assertExists()
        compose.onNodeWithText("Archive").assertExists()
        compose.onNodeWithText("Hide conversation").assertExists()
        compose.onNodeWithText("Delete conversation").assertExists()
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun conversationsScreenChineseZeroUnreadFilterChipAndCanonicalArchiveHideDeleteCopy() {
        val activeRows = persistentListOf(
            ConversationItem(
                id = "dm-1",
                title = "Alice",
                summary = UiText.Data("Hello there"),
                unread = "2",
                hasUnread = true,
                timestamp = UiText.Data("10:30")
            )
        )
        val archivedRows = persistentListOf(
            ConversationItem(
                id = "dm-arch",
                title = "Old Project",
                summary = UiText.Data("Archived note"),
                unread = "9",
                hasUnread = true,
                timestamp = UiText.Data("09:00"),
                archived = true
            )
        )
        val emitted = mutableListOf<ConversationsAction>()
        var state by mutableStateOf(
            ConversationsState(
                accountId = "a",
                accountLabel = "Work",
                rows = activeRows,
                archivedRows = archivedRows,
                archivedCount = 1,
                loaded = true
            )
        )
        compose.setContent {
            RamfluxTheme {
                ConversationsScreen(state, emitted::add, rooted = true)
            }
        }

        compose.onNodeWithText("未读").assertDoesNotExist()
        compose.onNodeWithText("已归档").assertExists()

        compose.onNodeWithTag("conversation-dm-1").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(ConversationsAction.OpenRowMenu("dm-1"), emitted.last())
            state = state.copy(menuTarget = activeRows.single())
        }
        compose.onNodeWithTag("conversation-actions-sheet").assertExists()
        compose.onNodeWithText("归档").assertExists()
        compose.onNodeWithText("隐藏会话").assertExists()
        compose.onNodeWithText("删除会话").assertExists()
        compose.onNodeWithTag("conversation-action-delete").performClick()
        compose.runOnIdle {
            assertEquals(ConversationsAction.AskDeleteConversation("dm-1"), emitted.last())
            state = state.copy(menuTarget = null, confirmDeleteTarget = activeRows.single())
        }
        compose.onNodeWithText("删除此会话？").assertExists()

        // Archived view in zh-CN offers "取消归档" + back navigation to main list.
        compose.runOnIdle {
            state = state.copy(viewingArchived = true, menuTarget = archivedRows.single(), confirmDeleteTarget = null)
        }
        compose.onNodeWithText("取消归档").assertExists()
        compose.onNodeWithTag("conversation-action-unarchive").performClick()
        compose.runOnIdle {
            assertEquals(ConversationsAction.ToggleArchive("dm-arch"), emitted.last())
            state = state.copy(menuTarget = null)
        }
        compose.onNodeWithTag("conversations-archived-header-back").performClick()
        compose.runOnIdle {
            assertEquals(ConversationsAction.CloseArchived, emitted.last())
        }
    }

    @Test
    fun viewModelArchivesWithoutAutoUnarchiveOnInboundMessagesAndSeparatesHideFromPurge() = runTest(timeout = 5.seconds) {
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
        val changes = MutableSharedFlow<ClientResult<ConversationChange>>(extraBufferCapacity = 8)
        val activeStore = mutableListOf(
            ConversationSummary("dm-1", "Alice", 0uL, archived = false, isUnread = false, lastActivity = 100L),
            ConversationSummary("dm-2", "Bob", 0uL, archived = false, isUnread = false, lastActivity = 90L),
            ConversationSummary("dm-3", "Carol", 0uL, archived = false, isUnread = false, lastActivity = 80L)
        )
        val archivedStore = mutableListOf<ConversationSummary>()
        val hiddenIds = mutableSetOf<String>()
        val purgedIds = mutableListOf<String>()
        val directory = object : ConversationDirectoryRepository {
            override suspend fun page(account: String, cursor: String?): ClientResult<ConversationPage> =
                ClientResult.Ready(ConversationPage(activeStore.filter { it.id !in hiddenIds }, null))

            override suspend fun archivedPage(account: String, cursor: String?): ClientResult<ConversationPage> =
                ClientResult.Ready(ConversationPage(archivedStore.filter { it.id !in hiddenIds }, null))

            override suspend fun setArchived(
                account: String,
                conversation: String,
                archived: Boolean,
                groupId: String?
            ): ClientResult<Unit> {
                if (archived) {
                    val found = activeStore.firstOrNull { it.id == conversation }
                    if (found != null) {
                        activeStore.removeAll { it.id == conversation }
                        archivedStore.add(found.copy(archived = true))
                    }
                } else {
                    val found = archivedStore.firstOrNull { it.id == conversation }
                    if (found != null) {
                        archivedStore.removeAll { it.id == conversation }
                        activeStore.add(found.copy(archived = false))
                    }
                }
                return ClientResult.Ready(Unit)
            }

            override suspend fun setHidden(account: String, conversation: String, hidden: Boolean, groupId: String?): ClientResult<Unit> {
                if (hidden) hiddenIds += conversation else hiddenIds -= conversation
                return ClientResult.Ready(Unit)
            }

            override suspend fun purge(account: String, conversation: String, groupId: String?): ClientResult<Unit> {
                purgedIds += conversation
                activeStore.removeAll { it.id == conversation }
                archivedStore.removeAll { it.id == conversation }
                return ClientResult.Ready(Unit)
            }

            override suspend fun searchAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun changes(account: String): Flow<ClientResult<ConversationChange>> = changes
        }
        val mediaPurgedConversations = mutableListOf<String>()
        val media: MediaRepository = object : MediaRepository by UnavailableMediaRepository() {
            override suspend fun purgeConversation(account: String, conversation: String) {
                mediaPurgedConversations += conversation
            }
        }
        val draftsClearedConversations = mutableListOf<String>()
        val drafts = object : ChatDraftRepository {
            override suspend fun load(account: String, conversation: String): String? = null
            override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun clear(account: String, conversation: String) {
                draftsClearedConversations += conversation
            }
            override suspend fun clearAccount(account: String) = Unit
        }

        val vm = ConversationsViewModel(
            directory = directory,
            accounts = accounts,
            session = session,
            media = media,
            drafts = drafts
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ConversationsAction.Visible(true))
        runCurrent()

        assertEquals(listOf("dm-1", "dm-2", "dm-3"), vm.state.value.rows.map { it.id })
        assertEquals(0, vm.state.value.archivedCount)

        // 1. ToggleArchive on active dm-1 -> moves to archivedRows, archivedCount == 1.
        vm.onAction(ConversationsAction.ToggleArchive("dm-1"))
        runCurrent()
        assertEquals(listOf("dm-2", "dm-3"), vm.state.value.rows.map { it.id })
        assertEquals(listOf("dm-1"), vm.state.value.archivedRows.map { it.id })
        assertEquals(1, vm.state.value.archivedCount)

        // 2. Inbound message Upsert on archived dm-1 updates archivedRows and NEVER auto-unarchives dm-1!
        val updatedArchived = ConversationSummary(
            id = "dm-1",
            title = "Alice",
            unread = 3uL,
            archived = true,
            isUnread = true,
            lastActivity = 999L
        )
        archivedStore[0] = updatedArchived
        changes.emit(ClientResult.Ready(ConversationChange.Upsert(updatedArchived, titled = true)))
        runCurrent()
        assertFalse("inbound message on archived thread must never auto-unarchive", vm.state.value.rows.any { it.id == "dm-1" })
        assertEquals("3", vm.state.value.archivedRows.single { it.id == "dm-1" }.unread)

        // 3. Hide dm-2 -> removed from visible list, zero purge calls (history preserved!).
        vm.onAction(ConversationsAction.HideConversation("dm-2"))
        runCurrent()
        assertEquals(listOf("dm-3"), vm.state.value.rows.map { it.id })
        assertTrue(hiddenIds.contains("dm-2"))
        assertTrue("Hide conversation must not purge history or media", purgedIds.isEmpty() && mediaPurgedConversations.isEmpty())

        // 4. Delete conversation dm-3 -> requires explicit ConfirmDeleteConversation, then calls purge + media.purgeConversation + drafts.clear.
        vm.onAction(ConversationsAction.AskDeleteConversation("dm-3"))
        runCurrent()
        assertEquals("dm-3", vm.state.value.confirmDeleteTarget?.id)
        assertTrue("negative control: AskDeleteConversation alone must not purge", purgedIds.isEmpty())

        vm.onAction(ConversationsAction.DismissDeleteConversation)
        runCurrent()
        assertNull(vm.state.value.confirmDeleteTarget)
        assertTrue(purgedIds.isEmpty())

        vm.onAction(ConversationsAction.AskDeleteConversation("dm-3"))
        vm.onAction(ConversationsAction.ConfirmDeleteConversation)
        runCurrent()
        assertEquals(listOf("dm-3"), purgedIds)
        assertEquals(listOf("dm-3"), mediaPurgedConversations)
        assertEquals(listOf("dm-3"), draftsClearedConversations)
        assertTrue(vm.state.value.rows.isEmpty())
    }
}
