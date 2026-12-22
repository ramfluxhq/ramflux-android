// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupReaction
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.CardStamp
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfacePage
import org.ramflux.data.cards.CardTree
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.feature.chat.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xhdpi")
class MlsGroupCardSurfaceTest {
    @get:Rule val compose = createComposeRule()

    private class FakeMlsCardRepo(
        private val nowMs: Long,
        private val initialPosts: List<MlsGroupPost>
    ) : MlsGroupRepository by UnavailableMlsGroups {
        val signals = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)

        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
            MlsGroup(
                groupId = groupId,
                name = "Ops Room",
                members = 3L,
                agents = 1L,
                approval = false,
                myRole = MlsGroupRole.MEMBER,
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
                lastLogSeq = initialPosts.maxOfOrNull { it.logSeq ?: 0L } ?: 0L,
                lastActivityAt = nowMs,
                unread = 0L,
                unreadMentions = 0L,
                readLogSeq = 0L,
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
                posts = initialPosts,
                floorLogSeq = 1L,
                lastLogSeq = initialPosts.maxOfOrNull { it.logSeq ?: 0L } ?: 0L,
                more = false
            )
        )

        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> =
            ClientResult.Ready(MlsGroupPage(emptyList(), null))

        override fun events(account: String): Flow<MlsGroupSignal> = signals
    }

    private class FakeGroupCards(
        private val factories: Map<String, () -> CardState>
    ) : CardSessionRepository {
        private val states = LinkedHashMap<String, CardState>()
        private val rev = MutableStateFlow(0L)
        val shownRefs = ArrayList<String>()
        val completedRefs = ArrayList<String>()
        val interacted = ArrayList<Triple<String, String, CardEvent>>()
        val submittedRefs = ArrayList<String>()
        var showGate: CompletableDeferred<Unit>? = null
        var cancelledShows = 0
        var submitResult: (String) -> ClientResult<CardReply> = {
            ClientResult.Ready(
                CardReply(
                    result = "refused",
                    session = 1L,
                    renderAllowed = true,
                    fallback = "Incident Form",
                    reason = "card_session_refused",
                    batch = null,
                    hostRequest = null,
                    draftConflict = false
                )
            )
        }

        override val revision: StateFlow<Long> = rev.asStateFlow()

        override suspend fun availability(): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun page(account: String, conversation: String, cursor: String?): ClientResult<CardSurfacePage> =
            ClientResult.Ready(CardSurfacePage(emptyList(), null))

        override fun state(account: String, ref: String): CardState? = states[ref]

        override suspend fun show(account: String, ref: String, locale: String, dark: Boolean): ClientResult<Unit> {
            shownRefs += ref
            try {
                showGate?.await()
            } catch (cancelled: CancellationException) {
                cancelledShows++
                throw cancelled
            }
            val built = factories[ref]?.invoke() ?: return ClientResult.Ready(Unit)
            states[ref] = built
            completedRefs += ref
            rev.value = rev.value + 1
            return ClientResult.Ready(Unit)
        }

        override suspend fun event(account: String, ref: String, key: String, event: CardEvent, seen: CardStamp): ClientResult<CardReply> {
            interacted += Triple(ref, key, event)
            val result = when (event) {
                is CardEvent.Input -> "edited"
                CardEvent.Activate -> "pending_submit"
                else -> "edited"
            }
            return ClientResult.Ready(
                CardReply(
                    result = result,
                    session = seen.session,
                    renderAllowed = true,
                    fallback = states[ref]?.fallback.orEmpty(),
                    reason = null,
                    batch = null,
                    hostRequest = null,
                    draftConflict = false
                )
            )
        }

        override suspend fun slot(
            account: String,
            ref: String,
            slotId: String,
            requestId: String,
            token: JsonObject,
            outcome: CardSlotOutcome
        ): ClientResult<CardReply> = ClientResult.Ready(
            CardReply("opened", 1L, true, "", null, null, null, false)
        )

        override suspend fun submit(account: String, ref: String): ClientResult<CardReply> {
            submittedRefs += ref
            states[ref]?.let { cur ->
                states[ref] = cur.copy(lifecycle = CardLifecycle.SUBMITTING)
                rev.value = rev.value + 1
            }
            val reply = submitResult(ref)
            states[ref]?.let { cur ->
                states[ref] = cur.copy(lifecycle = CardLifecycle.READY)
                rev.value = rev.value + 1
            }
            return reply
        }

        override suspend fun present(account: String, locale: String, dark: Boolean): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun dispose(account: String, ref: String) {
            states.remove(ref)
            rev.value = rev.value + 1
        }
    }

    @Test
    fun mlsGroupRendersInteractiveFormAndBarChartCardsNativelyAndFailsClosedWithoutSurfaceRef() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val alice = MlsGroupAuthor("anchor-alice", "Alice", aiFlag = false, isMe = false)
        val bob = MlsGroupAuthor("anchor-bob", "Bob", aiFlag = false, isMe = false)
        val intro = textPost(29L, "p-intro", alice, nowMs - 10_000L, "Please fill the incident form")
        val formPost = cardPost(
            logSeq = 30L,
            postId = "p-form",
            author = bot,
            appendedAt = nowMs,
            surfaceRef = "ref-form-30",
            surfaceId = "qa_form_30",
            replyTo = "p-intro",
            reactions = listOf(MlsGroupReaction("👍", 2L, false, listOf("a1", "a2")))
        )
        val chartPost = cardPost(
            logSeq = 31L,
            postId = "p-chart",
            author = bob,
            appendedAt = nowMs + 1_000L,
            surfaceRef = "ref-chart-31",
            surfaceId = "qa_chart_31"
        )
        val brokenPost = cardPost(
            logSeq = 32L,
            postId = "p-broken",
            author = bot,
            appendedAt = nowMs + 2_000L,
            surfaceRef = null,
            surfaceId = null
        )

        val cards = FakeGroupCards(
            mapOf(
                "ref-form-30" to { formCardState("ref-form-30") },
                "ref-chart-31" to { barChartCardState("ref-chart-31") }
            )
        )

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FakeMlsCardRepo(nowMs, listOf(intro, formPost, chartPost, brokenPost))
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs }, cards = cards)
            vm.onAction(ChatAction.Load("acct-1", "g-ops", groupId = "g-ops", title = "Ops Room"))

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { state ->
                        val items = state.rows.filterIsInstance<MessageItem>()
                        items.any { it.id == "l30" && it.card != null } &&
                            items.any { it.id == "l31" && it.card != null }
                    }
                }
            }

            // Positive control: only non-null surfaceRefs were opened in chronological order.
            assertEquals(listOf("ref-form-30", "ref-chart-31"), cards.shownRefs)

            val formRow = loaded.rows.filterIsInstance<MessageItem>().first { it.id == "l30" }
            assertNotNull(formRow.card)
            assertEquals("OpsBot", formRow.sender)
            assertTrue(formRow.senderAi)
            assertNotNull(formRow.replyPreview)
            assertEquals(1, formRow.reactions.size)

            val chartRow = loaded.rows.filterIsInstance<MessageItem>().first { it.id == "l31" }
            assertNotNull(chartRow.card)
            assertEquals("Bob", chartRow.sender)
            assertTrue(!chartRow.senderAi)

            // Negative control: card post with surfaceRef == null fails closed to GroupLine.Unsupported.
            val brokenRow = loaded.rows.filterIsInstance<MessageItem>().first { it.id == "l32" }
            assertNull(brokenRow.card)
            assertEquals(GroupLine.Unsupported, brokenRow.line)
            assertTrue(brokenRow.service)

            compose.setContent {
                RamfluxTheme {
                    ChatScreen(state = loaded, onAction = {})
                }
            }

            compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("service-l32"))
            compose.onNodeWithTag("service-l32").assertIsDisplayed()
            assertEquals(
                1,
                compose.onAllNodesWithText("This message can't be shown yet").fetchSemanticsNodes().size
            )
            compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("card-ref-chart-31"))
            compose.onNodeWithTag("card-ref-chart-31").assertIsDisplayed()
            compose.onNodeWithText("Latency by Node").assertIsDisplayed()
            compose.onNodeWithText("Bob").assertIsDisplayed()
            compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("card-ref-form-30"))
            compose.onNodeWithTag("card-ref-form-30").assertIsDisplayed()
            compose.onNodeWithText("Incident Report").assertIsDisplayed()
            compose.onNodeWithText("Submit").assertIsDisplayed()
            compose.onNodeWithText("OpsBot").assertIsDisplayed()
            compose.onNodeWithText("👍 2").assertIsDisplayed()
            // Exactly one AI badge (for OpsBot's card; Bob's human card must NOT show AI).
            assertEquals(1, compose.onAllNodesWithText("AI").fetchSemanticsNodes().size)
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mlsGroupFormSubmitRefusalReturnsToReadyWithoutCrashingOrWedging() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val formPost = cardPost(30L, "p-form", bot, nowMs, "ref-form-30", "qa_form_30")
        val cards = FakeGroupCards(mapOf("ref-form-30" to { formCardState("ref-form-30") }))

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FakeMlsCardRepo(nowMs, listOf(formPost))
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs }, cards = cards)
            vm.onAction(ChatAction.Load("acct-1", "g-ops", groupId = "g-ops", title = "Ops Room"))

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s -> s.rows.filterIsInstance<MessageItem>().any { it.card?.ref == "ref-form-30" } }
                }
            }

            compose.setContent {
                RamfluxTheme {
                    ChatScreen(state = loaded, onAction = vm::onAction)
                }
            }

            compose.onNodeWithText("Initial summary").performTextInput(" updated")
            compose.onNodeWithText("Submit").performClick()

            val afterRefusal = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s ->
                        cards.submittedRefs.contains("ref-form-30") &&
                            s.deliveryNotice == UiText.Resource(R.string.chat_card_input_not_applied)
                    }
                }
            }

            assertTrue(cards.interacted.any { it.first == "ref-form-30" && it.third is CardEvent.Input })
            assertTrue(cards.interacted.any { it.first == "ref-form-30" && it.third == CardEvent.Activate })
            assertEquals(listOf("ref-form-30"), cards.submittedRefs)
            val cardAfter = afterRefusal.rows.filterIsInstance<MessageItem>().first { it.id == "l30" }.card
            assertEquals(CardLifecycle.READY, cardAfter?.state?.lifecycle)
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mlsGroupLiveCardEventRendersAndDeleteTombstonesCleanly() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val cards = FakeGroupCards(mapOf("ref-live-40" to { formCardState("ref-live-40", title = "Live Status Card") }))

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FakeMlsCardRepo(nowMs, emptyList())
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs }, cards = cards)
            vm.onAction(ChatAction.Load("acct-1", "g-ops", groupId = "g-ops", title = "Ops Room"))
            runBlocking { withTimeout(3_000) { vm.state.first { it.loaded } } }

            // Emit a live group.event card post with surface_ref.
            val liveCard = cardPost(40L, "p-live-40", bot, nowMs, "ref-live-40", "qa_live_40")
            assertTrue(repo.signals.tryEmit(MlsGroupSignal.Post("g-ops", liveCard)))

            val withCard = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s -> s.rows.filterIsInstance<MessageItem>().any { it.id == "l40" && it.card != null } }
                }
            }
            assertEquals("ref-live-40", withCard.rows.filterIsInstance<MessageItem>().first { it.id == "l40" }.card?.ref)

            // Now delete the card post: must turn into a deleted tombstone and drop the card bubble.
            assertTrue(repo.signals.tryEmit(MlsGroupSignal.PostDeleted("g-ops", "p-live-40", 40L, 41L)))

            val afterDelete = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s -> s.rows.filterIsInstance<MessageItem>().any { it.id == "l40" && it.deleted } }
                }
            }
            val tomb = afterDelete.rows.filterIsInstance<MessageItem>().first { it.id == "l40" }
            assertTrue(tomb.deleted)
            assertNull(tomb.card)
            assertNull(tomb.line)
            assertEquals(UiText.Resource(R.string.group_timeline_deleted), tomb.content)
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mlsGroupReplyToCardAndUnopenedCardFailClosedCleanly() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val alice = MlsGroupAuthor("anchor-alice", "Alice", aiFlag = false, isMe = false)
        val validCard = cardPost(1L, "p1", bot, nowMs, "ref-1", "card-1")
        val replyToCard = textPost(2L, "p2", alice, nowMs + 1_000L, "Acknowledged", replyTo = "p1")
        val blankRef = cardPost(3L, "p3", bot, nowMs + 2_000L, "   ", "card-3")
        val unopenedRef = cardPost(4L, "p4", bot, nowMs + 3_000L, "ref-missing", "card-4")
        val deletedCard = cardPost(5L, "p5", bot, nowMs + 4_000L, null, null, state = MlsGroupPostState.Deleted)
        val cards = FakeGroupCards(mapOf("ref-1" to { formCardState("ref-1") }))

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FakeMlsCardRepo(nowMs, listOf(validCard, replyToCard, blankRef, unopenedRef, deletedCard))
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs }, cards = cards)
            vm.onAction(ChatAction.Load("acct-1", "g-ops", groupId = "g-ops", title = "Ops Room"))

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s -> s.rows.filterIsInstance<MessageItem>().any { it.id == "l1" && it.card != null } }
                }
            }
            val rows = loaded.rows.filterIsInstance<MessageItem>().filterNot { it.line == GroupLine.Floor }
            assertEquals(5, rows.size)
            assertNotNull(rows[0].card)
            assertEquals(UiText.Untrusted("QA Incident Form", org.ramflux.designsystem.UntrustedKind.Excerpt), rows[1].replyPreview)
            assertEquals(GroupLine.Unsupported, rows[2].line)
            assertNull(rows[2].card)
            assertEquals(GroupLine.Unsupported, rows[3].line)
            assertNull(rows[3].card)
            assertTrue(rows[4].deleted)
            assertNull(rows[4].card)
            assertNull(rows[4].line)
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mlsGroupLoadWithAlreadyPopulatedTimelineOpensCardsWithoutCancellingCardSyncJob() {
        val nowMs = 1_735_000_000_000L
        val bot = MlsGroupAuthor("anchor-bot", "OpsBot", aiFlag = true, isMe = false)
        val bob = MlsGroupAuthor("anchor-bob", "Bob", aiFlag = false, isMe = false)
        val formPost = cardPost(30L, "p-form", bot, nowMs, "ref-form-30", "qa_form_30")
        val chartPost = cardPost(31L, "p-chart", bob, nowMs + 1_000L, "ref-chart-31", "qa_chart_31")
        val gate = CompletableDeferred<Unit>()
        val cards = FakeGroupCards(
            mapOf(
                "ref-form-30" to { formCardState("ref-form-30") },
                "ref-chart-31" to { barChartCardState("ref-chart-31") }
            )
        ).apply { showGate = gate }

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FakeMlsCardRepo(nowMs, listOf(formPost, chartPost))
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            // Pre-populate session.timeline before ChatAction.Load (reopening a cached group).
            session.openGroup("acct-1", "g-ops")
            runBlocking {
                withTimeout(3_000) {
                    session.timeline("acct-1", "g-ops").first { it.loaded && it.window.posts.size == 2 }
                }
            }

            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs }, cards = cards)
            vm.onAction(ChatAction.Load("acct-1", "g-ops", groupId = "g-ops", title = "Ops Room"))

            // Under immediate Main dispatch, remote.collect starts cardSyncJob synchronously inside Load;
            // state resets must have run BEFORE ids.value = next so cardSyncJob is never cancelled.
            assertEquals(listOf("ref-form-30"), cards.shownRefs)
            assertEquals(0, cards.cancelledShows)

            gate.complete(Unit)

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { s ->
                        val items = s.rows.filterIsInstance<MessageItem>()
                        items.any { it.id == "l30" && it.card?.ref == "ref-form-30" } &&
                            items.any { it.id == "l31" && it.card?.ref == "ref-chart-31" }
                    }
                }
            }

            assertEquals(0, cards.cancelledShows)
            assertEquals(listOf("ref-form-30", "ref-chart-31"), cards.shownRefs)
            assertEquals(listOf("ref-form-30", "ref-chart-31"), cards.completedRefs)
            assertNotNull(loaded.rows.filterIsInstance<MessageItem>().first { it.id == "l30" }.card)
            assertNotNull(loaded.rows.filterIsInstance<MessageItem>().first { it.id == "l31" }.card)
        } finally {
            gate.complete(Unit)
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    private companion object {
        fun textPost(logSeq: Long, postId: String, author: MlsGroupAuthor, appendedAt: Long, text: String, replyTo: String? = null) =
            MlsGroupPost(
                logSeq = logSeq,
                postId = postId,
                author = author,
                appendedAt = appendedAt,
                kind = MlsGroupPostKind.TEXT,
                text = text,
                replyTo = replyTo,
                mentions = emptyList(),
                state = MlsGroupPostState.Sent(logSeq),
                changes = emptyList(),
                settingsName = null,
                settingsApproval = null,
                by = null
            )

        fun cardPost(
            logSeq: Long,
            postId: String,
            author: MlsGroupAuthor,
            appendedAt: Long,
            surfaceRef: String?,
            surfaceId: String?,
            replyTo: String? = null,
            reactions: List<MlsGroupReaction> = emptyList(),
            state: MlsGroupPostState = MlsGroupPostState.Sent(logSeq)
        ) = MlsGroupPost(
            logSeq = logSeq,
            postId = postId,
            author = author,
            appendedAt = appendedAt,
            kind = MlsGroupPostKind.CARD,
            text = null,
            replyTo = replyTo,
            mentions = emptyList(),
            state = state,
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            reactions = reactions,
            surfaceRef = surfaceRef,
            surfaceId = surfaceId
        )

        fun formCardState(ref: String, title: String = "Incident Report"): CardState {
            val batch = buildJsonObject {
                put("schema", CardTree.SCHEMA)
                put("session", 1)
                put("previous_version", 0)
                put("version", 1)
                put("signed_version", 1)
                put("signed_hash", "hash-form")
                put("edit_seq", 0)
                put(
                    "mutations",
                    buildJsonArray {
                        add(upsertNode(null, 0, "root", "root", "Column", null, JsonObject(emptyMap())))
                        add(
                            upsertNode(
                                "root",
                                0,
                                "title",
                                "title",
                                "Text",
                                "root",
                                buildJsonObject { put("text", title) }
                            )
                        )
                        add(
                            upsertNode(
                                "root",
                                1,
                                "notes",
                                "notes",
                                "TextField",
                                "root",
                                buildJsonObject {
                                    put("label", "Notes")
                                    put("variant", "shortText")
                                    put("value", "Initial summary")
                                    put("input_pointer", "/notes")
                                }
                            )
                        )
                        add(
                            upsertNode(
                                "root",
                                2,
                                "submit",
                                "submit",
                                "Button",
                                "root",
                                buildJsonObject { put("variant", "primary") }
                            )
                        )
                        add(
                            upsertNode(
                                "submit",
                                0,
                                "submit_label",
                                "submit_label",
                                "Text",
                                "submit",
                                buildJsonObject { put("text", "Submit") }
                            )
                        )
                    }
                )
                put("host_slots", JsonArray(emptyList()))
                put("locale", "en")
                put("format_locale", "en-US")
                put("direction", "ltr")
            }
            val tree = checkNotNull(CardTree.EMPTY.apply(batch))
            return CardState(
                ref = ref,
                lifecycle = CardLifecycle.READY,
                fallback = "QA Incident Form",
                renderAllowed = true,
                tree = tree,
                resumed = true,
                hostRequest = null,
                awaitingDecision = false,
                draftConflict = false
            )
        }

        fun barChartCardState(ref: String): CardState {
            val batch = buildJsonObject {
                put("schema", CardTree.SCHEMA)
                put("session", 2)
                put("previous_version", 0)
                put("version", 1)
                put("signed_version", 1)
                put("signed_hash", "hash-chart")
                put("edit_seq", 0)
                put(
                    "mutations",
                    buildJsonArray {
                        add(upsertNode(null, 0, "root", "root", "Column", null, JsonObject(emptyMap())))
                        add(
                            upsertNode(
                                "root",
                                0,
                                "chart",
                                "chart",
                                "Chart",
                                "root",
                                buildJsonObject {
                                    put("kind", "bar")
                                    put("title", "Latency by Node")
                                    put("scale", 1)
                                    put("unit", "ms")
                                    put(
                                        "series",
                                        buildJsonArray {
                                            add(
                                                buildJsonObject {
                                                    put("id", "p50")
                                                    put("label", "P50")
                                                    put(
                                                        "points",
                                                        buildJsonArray {
                                                            add(
                                                                buildJsonObject {
                                                                    put("label", "N1")
                                                                    put("value", 24)
                                                                }
                                                            )
                                                            add(
                                                                buildJsonObject {
                                                                    put("label", "N2")
                                                                    put("value", 42)
                                                                }
                                                            )
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    )
                                }
                            )
                        )
                    }
                )
                put("host_slots", JsonArray(emptyList()))
                put("locale", "en")
                put("format_locale", "en-US")
                put("direction", "ltr")
            }
            val tree = checkNotNull(CardTree.EMPTY.apply(batch))
            return CardState(
                ref = ref,
                lifecycle = CardLifecycle.READY,
                fallback = "Latency by Node",
                renderAllowed = true,
                tree = tree,
                resumed = true,
                hostRequest = null,
                awaitingDecision = false,
                draftConflict = false
            )
        }

        fun upsertNode(
            parent: String?,
            index: Int,
            key: String,
            componentId: String,
            kind: String,
            parentKey: String?,
            attrs: JsonObject
        ): JsonObject = buildJsonObject {
            put("op", "upsert")
            if (parent == null) put("parent", JsonNull) else put("parent", JsonPrimitive(parent))
            put("index", index)
            put(
                "node",
                buildJsonObject {
                    put("key", key)
                    put("component_id", componentId)
                    put("kind", kind)
                    put("scope", "card")
                    if (parentKey == null) put("parent_key", JsonNull) else put("parent_key", JsonPrimitive(parentKey))
                    put("source_instance", JsonArray(emptyList()))
                    put("attrs", attrs)
                }
            )
        }
    }
}
