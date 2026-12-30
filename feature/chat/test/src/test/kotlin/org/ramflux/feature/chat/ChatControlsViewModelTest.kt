// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ChatDraftRepository
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationHeader
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaAttachment
import org.ramflux.data.MediaKind
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageDeleteScope
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageReaction
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupReact
import org.ramflux.data.MlsGroupReaction
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.NoMediaStager
import org.ramflux.data.QueuedSend
import org.ramflux.data.SendReceipt
import org.ramflux.data.TimelinePage
import org.ramflux.data.TimelineSummary
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardImageSource
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.CardStamp
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfacePage
import org.ramflux.data.cards.CardSurfaceRef
import org.ramflux.data.cards.UnavailableCardSessionRepository

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControlsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
    }

    companion object {
        @JvmStatic
        @AfterClass
        fun resetMainAfterClass() = Dispatchers.resetMain()
    }

    private class RecordingMedia : MediaRepository by UnavailableMediaRepository() {
        val revoked = mutableListOf<String>()
        val purged = mutableListOf<String>()

        override suspend fun revoke(account: String, message: String): ClientResult<Unit> {
            revoked += message
            return ClientResult.Ready(Unit)
        }

        override suspend fun purge(account: String, message: String) {
            purged += message
        }

        override suspend fun locate(account: String, attachments: List<MediaAttachment>): List<File?> = attachments.map { null }
    }

    private class NoOpDrafts : ChatDraftRepository {
        override suspend fun load(account: String, conversation: String): String? = null
        override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun clear(account: String, conversation: String) = Unit
        override suspend fun clearAccount(account: String) = Unit
    }

    private class InMemoryOutbox : ChatOutboxRepository {
        override fun readable(account: String): Boolean = true
        override suspend fun load(account: String, conversation: String): List<QueuedSend> = emptyList()
        override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> =
            ClientResult.Ready(Unit)
        override suspend fun clearAccount(account: String) = Unit
    }

    private class FakeCardRepo(
        private val refs: List<CardSurfaceRef>
    ) : CardSessionRepository {
        private val states = LinkedHashMap<String, CardState>()
        val disposed = mutableListOf<String>()
        override val revision = MutableStateFlow(0L)

        override suspend fun availability(): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun page(account: String, conversation: String, cursor: String?): ClientResult<CardSurfacePage> =
            ClientResult.Ready(CardSurfacePage(refs, null))

        override suspend fun show(account: String, ref: String, locale: String, dark: Boolean): ClientResult<Unit> {
            states[ref] = CardState(
                ref = ref,
                lifecycle = CardLifecycle.UNAVAILABLE,
                fallback = "Agent report card",
                renderAllowed = true,
                tree = null,
                resumed = true,
                hostRequest = null,
                awaitingDecision = false,
                draftConflict = false
            )
            revision.value += 1L
            return ClientResult.Ready(Unit)
        }

        override fun state(account: String, ref: String): CardState? = states[ref]

        override fun images(account: String): CardImageSource = CardImageSource.None

        override suspend fun event(account: String, ref: String, key: String, event: CardEvent, seen: CardStamp): ClientResult<CardReply> =
            ClientResult.Ready(
                CardReply("applied", 1L, true, "", null, null, null, false)
            )

        override suspend fun submit(account: String, ref: String): ClientResult<CardReply> =
            ClientResult.Ready(CardReply("submitted", 1L, true, "", null, null, null, false))

        override suspend fun slot(
            account: String,
            ref: String,
            slotId: String,
            requestId: String,
            token: JsonObject,
            outcome: CardSlotOutcome
        ): ClientResult<CardReply> = ClientResult.Ready(
            CardReply("applied", 1L, true, "", null, null, null, false)
        )

        override suspend fun present(account: String, locale: String, dark: Boolean): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun dispose(account: String, ref: String) {
            disposed += ref
            states.remove(ref)
            revision.value += 1L
        }
    }

    private fun TestScope.makeDmVm(
        history: MessageHistoryRepository,
        media: RecordingMedia = RecordingMedia(),
        cards: CardSessionRepository = UnavailableCardSessionRepository()
    ): ChatViewModel {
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
        val transfers = MediaTransfers(media, session, backgroundScope)
        val outbox = ChatOutboxCoordinator(InMemoryOutbox(), backgroundScope)
        val vm = ChatViewModel(
            history = history,
            accounts = accounts,
            session = session,
            drafts = NoOpDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = transfers,
            cards = cards,
            store = outbox
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        return vm
    }

    @Test
    fun directChatBidirectionalDeleteSupportsOldPeerMessagesAndDirectCardsWhileBlockingUnconfirmedRows() = runTest(timeout = 5.seconds) {
        val deletedCalls = mutableListOf<Pair<String, MessageDeleteScope>>()
        val reactCalls = mutableListOf<Triple<String, String, Boolean>>()
        val unhideCalls = mutableListOf<String>()
        val oldPeerAttachment = MediaAttachment(
            messageId = "peer-old-msg",
            index = 0,
            kind = MediaKind.IMAGE,
            declaredMime = "image/jpeg",
            fileName = "old.jpg",
            size = 1024L
        )
        val ownAttachment = MediaAttachment(
            messageId = "own-media-msg",
            index = 0,
            kind = MediaKind.IMAGE,
            declaredMime = "image/jpeg",
            fileName = "mine.jpg",
            size = 2048L
        )
        val thirtyDaysAgoSec = 1_600_000_000L
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> =
                ClientResult.Ready(emptyList())

            override suspend fun page(account: String, conversation: String, before: String?): ClientResult<TimelinePage> =
                ClientResult.Ready(
                    TimelinePage(
                        rows = listOf(
                            MessageSummary(
                                id = "peer-old-msg",
                                sender = "peer-dev",
                                own = false,
                                deleted = false,
                                text = "30 days old peer message",
                                createdAt = thirtyDaysAgoSec,
                                senderName = "Peer",
                                senderAi = true,
                                attachments = listOf(oldPeerAttachment)
                            ),
                            MessageSummary(
                                id = "own-media-msg",
                                sender = "my-dev",
                                own = true,
                                deleted = false,
                                text = "My photo",
                                createdAt = thirtyDaysAgoSec + 60L,
                                attachments = listOf(ownAttachment)
                            ),
                            MessageSummary(
                                id = "already-deleted",
                                sender = "peer-dev",
                                own = false,
                                deleted = true,
                                text = null,
                                createdAt = thirtyDaysAgoSec + 120L
                            ),
                            MessageSummary(
                                id = "service-row",
                                sender = null,
                                own = false,
                                deleted = false,
                                text = null,
                                createdAt = thirtyDaysAgoSec + 180L,
                                service = true
                            )
                        ),
                        older = null,
                        surfaceReactions = mapOf(
                            "wire-card-1" to listOf(MessageReaction("❤️", 1, mine = false, actors = listOf("peer")))
                        ),
                        surfaceOwn = mapOf("wire-card-1" to false)
                    )
                )

            override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> =
                ClientResult.Ready(ConversationHeader("Agent Peer", ai = true, hidden = true))

            override suspend fun ensureUnhidden(account: String, conversation: String): ClientResult<Unit> {
                unhideCalls += conversation
                return ClientResult.Ready(Unit)
            }

            override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> =
                ClientResult.Ready(SendReceipt("sent-1"))

            override suspend fun delete(
                account: String,
                conversation: String,
                message: String,
                scope: MessageDeleteScope,
                operationId: String
            ): ClientResult<Unit> {
                deletedCalls += message to scope
                return ClientResult.Ready(Unit)
            }

            private val liveUpdates = MutableSharedFlow<ClientResult<org.ramflux.data.ChatSignal>>()

            override fun updates(account: String): Flow<ClientResult<org.ramflux.data.ChatSignal>> = liveUpdates

            override suspend fun react(
                account: String,
                conversation: String,
                message: String,
                token: String,
                remove: Boolean,
                operationId: String
            ): ClientResult<Unit> {
                reactCalls += Triple(message, token, remove)
                return ClientResult.Ready(Unit)
            }
        }
        val media = RecordingMedia()
        val cards = FakeCardRepo(
            refs = listOf(
                CardSurfaceRef(
                    ref = "surf-1",
                    version = 1L,
                    hash = "h1",
                    closed = false,
                    outOfSync = false,
                    createdAt = thirtyDaysAgoSec + 240L,
                    messageId = "wire-card-1",
                    own = false
                ),
                CardSurfaceRef(
                    ref = "surf-unbound",
                    version = 1L,
                    hash = "h2",
                    closed = false,
                    outOfSync = false,
                    createdAt = thirtyDaysAgoSec + 300L,
                    messageId = null,
                    own = false
                )
            )
        )
        val vm = makeDmVm(history, media, cards)
        vm.onAction(ChatAction.Load("a", "conv-1"))
        runCurrent()

        // Opening a hidden direct chat triggers ensureUnhidden while keeping 100% historical messages intact.
        assertEquals(listOf("conv-1"), unhideCalls)

        // 1. Positive control: 30-day-old peer/agent message can be deleted for everyone (zero recall time window).
        vm.onAction(ChatAction.Select("peer-old-msg"))
        vm.onAction(ChatAction.DeleteForEveryone)
        runCurrent()
        assertEquals(DeleteConfirm("peer-old-msg", MessageDeleteScope.EVERYONE), vm.state.value.confirmDelete)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("peer-old-msg" to MessageDeleteScope.EVERYONE), deletedCalls)
        assertEquals("peer delete purges local cache without sender-only relay revoke", emptyList<String>(), media.revoked)
        assertEquals(listOf("peer-old-msg"), media.purged)

        // 2. Positive control: own media message delete for everyone still revokes relay grants AND purges cache.
        vm.onAction(ChatAction.Select("own-media-msg"))
        vm.onAction(ChatAction.DeleteForEveryone)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("own-media-msg"), media.revoked)
        assertTrue(media.purged.contains("own-media-msg"))

        // 3. Positive control: direct 1:1 CardItem supports direct pill reaction toggle AND DeleteForEveryone.
        vm.onAction(ChatAction.React("👍", "card:surf-1"))
        runCurrent()
        assertEquals(Triple("wire-card-1", "👍", false), reactCalls.last())
        // Second tap on same token toggles remove = true via optimistic mine state.
        vm.onAction(ChatAction.React("👍", "card:surf-1"))
        runCurrent()
        assertEquals(Triple("wire-card-1", "👍", true), reactCalls.last())

        vm.onAction(ChatAction.Select("card:surf-1"))
        vm.onAction(ChatAction.DeleteForEveryone)
        runCurrent()
        assertEquals(DeleteConfirm("wire-card-1", MessageDeleteScope.EVERYONE), vm.state.value.confirmDelete)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals("wire-card-1" to MessageDeleteScope.EVERYONE, deletedCalls.last())
        assertTrue("deleted direct card session must be disposed", cards.disposed.contains("surf-1"))
        assertFalse(vm.state.value.rows.any { it.id == "card:surf-1" })

        // 4. Negative controls: deleted tombstone, service row, and unbound CardItem(messageId == null) cannot delete for everyone.
        val countBeforeNegatives = deletedCalls.size
        for (invalidId in listOf("already-deleted", "service-row", "card:surf-unbound")) {
            vm.onAction(ChatAction.Select(invalidId))
            vm.onAction(ChatAction.DeleteForEveryone)
            runCurrent()
            assertNull("invalid row $invalidId must not open confirmDelete", vm.state.value.confirmDelete)
        }
        assertEquals(countBeforeNegatives, deletedCalls.size)
    }

    @Test
    fun mlsGroupPillTapTogglesOwnReactionByRowId() = runTest(timeout = 5.seconds) {
        val reactCalls = mutableListOf<Triple<String, String, Boolean>>()
        var currentReactions = listOf(
            MlsGroupReaction("👍", 1L, mine = false, by = listOf("peer-a"))
        )
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "Team",
                    members = 3L,
                    agents = 0L,
                    approval = false,
                    myRole = MlsGroupRole.ADMIN,
                    hostNode = null,
                    hostIpVisible = false,
                    push = MlsGroupPush.ALL,
                    catchUp = MlsGroupCatchUp.IDLE,
                    catchUpDone = 0L,
                    catchUpTotal = 0L,
                    privacyDelayArmed = false,
                    privacySendAfter = null,
                    quotaPost = null,
                    quotaCommit = null,
                    lastLogSeq = 5L,
                    lastActivityAt = 1_797_940_000_000L,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 5L,
                    lastPost = null
                )
            )

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                MlsGroupHistory(
                    posts = listOf(
                        MlsGroupPost(
                            logSeq = 5L,
                            postId = "post-5",
                            author = MlsGroupAuthor("peer-a", "Peer A", aiFlag = false, isMe = false),
                            appendedAt = 1_797_940_000_000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Group announcement",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(5L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null,
                            reactions = currentReactions
                        )
                    ),
                    floorLogSeq = 1L,
                    lastLogSeq = 5L,
                    more = false
                )
            )

            override suspend fun reactPost(
                account: String,
                groupId: String,
                postId: String,
                token: String,
                remove: Boolean
            ): ClientResult<MlsGroupReact> {
                reactCalls += Triple(postId, token, remove)
                currentReactions = if (remove) {
                    listOf(MlsGroupReaction("👍", 1L, mine = false, by = listOf("peer-a")))
                } else {
                    listOf(MlsGroupReaction("👍", 2L, mine = true, by = listOf("peer-a", "me")))
                }
                return ClientResult.Ready(MlsGroupReact(postId, token, remove, true, currentReactions, 6L))
            }

            private val liveSignals = MutableSharedFlow<MlsGroupSignal>()

            override fun events(account: String): Flow<MlsGroupSignal> = liveSignals
        }
        val mlsSession = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "mls:g1", "g1"))
        runCurrent()

        val row = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "l5" }
        assertTrue("group admin must see deletable=true on peer post", row.deletable)
        assertEquals(persistentListOf("peer-a"), row.reactions.single().actors)

        // Direct pill tap without prior Select toggles reaction add -> remove.
        vm.onAction(ChatAction.React("👍", "l5"))
        runCurrent()
        assertEquals(Triple("post-5", "👍", false), reactCalls.last())
        vm.onAction(ChatAction.React("👍", "l5"))
        runCurrent()
        assertEquals(Triple("post-5", "👍", true), reactCalls.last())
    }
}
