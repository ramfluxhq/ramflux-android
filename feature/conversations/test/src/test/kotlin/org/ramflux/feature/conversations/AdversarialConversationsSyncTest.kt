// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.ClientResult
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationPreview
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRead
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.NoOpAvatarRepository
import org.ramflux.data.UnavailableContactIdentity
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.UiText

@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialConversationsSyncTest {

    @get:Rule
    val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mlsMultiTabSwitchNeverBouncesUnreadBadgeBackOnLaggingListSnapshotAndShowsGenuinelyNewPosts() {
        runTest(timeout = 5.seconds) {
            val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)
            val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
                override fun events(account: String) = events
                override suspend fun info(account: String, groupId: String) = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "MLS Group",
                        members = 12L,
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
                        lastLogSeq = 15L,
                        lastActivityAt = 1_766_000_000_000L,
                        unread = 5L,
                        unreadMentions = 2L,
                        readLogSeq = 10L,
                        lastPost = null
                    )
                )

                override suspend fun markRead(account: String, groupId: String, logSeq: Long) =
                    ClientResult.Ready(MlsGroupRead(readLogSeq = logSeq, unread = 0L, unreadMentions = 0L))
            }
            val mlsSession = MlsGroupSession(mlsRepo, backgroundScope)
            mlsSession.loadInfo("a", "g-1")
            runCurrent()
            // User reads up to logSeq = 15 in chat tab BEFORE returning to Conversations tab!
            mlsSession.markRead("a", "g-1", 15L)
            runCurrent()

            var directoryLastSeq = 15L
            var directoryUnread = 5uL
            val directory = FakeConversationDirectory().apply {
                response = {
                    ClientResult.Ready(
                        ConversationPage(
                            listOf(
                                ConversationSummary(
                                    id = "g-1",
                                    title = "MLS Group",
                                    unread = directoryUnread,
                                    archived = false,
                                    isUnread = directoryUnread > 0uL,
                                    lastActivity = 1_766_000_000L,
                                    group = true,
                                    groupId = "g-1",
                                    unreadMentions = 2L,
                                    readLogSeq = 10L,
                                    lastLogSeq = directoryLastSeq
                                ),
                                ConversationSummary(
                                    id = "dm:zero",
                                    title = "Zero Epoch Peer",
                                    unread = 0uL,
                                    archived = false,
                                    isUnread = false,
                                    lastActivity = 0L
                                )
                            ),
                            null
                        )
                    )
                }
            }

            val vm = ConversationsViewModel(
                directory = directory,
                accounts = FakeConversationAccounts(),
                session = FakeConversationSession(),
                identity = UnavailableContactIdentity,
                avatars = NoOpAvatarRepository,
                mlsGroups = mlsSession
            ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }

            // Even though directory.page() returned lagging unread = 5 / readLogSeq = 10 at the same baseRev,
            // live MlsGroupSession readLogSeq = 15 >= lastLogSeq = 15 prevents unread badge bounce-back!
            runCurrent()
            val rowAfterSwitch = vm.state.value.rows.first { it.id == "g-1" }
            assertEquals("0", rowAfterSwitch.unread)
            assertFalse("unread badge must NEVER bounce back from lagging group.list snapshot", rowAfterSwitch.hasUnread)
            assertEquals(0L, rowAfterSwitch.unreadMentions)
            val zeroRow = vm.state.value.rows.first { it.id == "dm:zero" }
            assertEquals("0L lastActivity must render UiText.Empty, never 1970", UiText.Empty, zeroRow.timestamp)

            // Sensitivity / negative control: when a genuinely newer post (lastLogSeq = 16 > readLogSeq = 15) arrives, unread = 1 IS shown!
            directoryLastSeq = 16L
            directoryUnread = 1uL
            vm.onAction(ConversationsAction.Refresh)
            runCurrent()
            val rowWithNewPost = vm.state.value.rows.first { it.id == "g-1" }
            assertEquals("1", rowWithNewPost.unread)
            assertTrue(rowWithNewPost.hasUnread)
        }
    }

    @Test
    fun midReadUpsertQueuesTrailingReloadSoStartConversationNeverDropsNewThread() = runTest(timeout = 5.seconds) {
        var pageGate: CompletableDeferred<Unit>? = null
        val rowsInBackend = mutableListOf(
            ConversationSummary("dm:existing", "Existing", 0uL, archived = false, isUnread = false, lastActivity = 1_766_000_000L)
        )
        val directory = FakeConversationDirectory().apply {
            response = {
                val snapshot = rowsInBackend.toList()
                pageGate?.let { gate ->
                    pageGate = null
                    gate.await()
                }
                ClientResult.Ready(ConversationPage(snapshot, null))
            }
        }
        val vm = ConversationsViewModel(
            directory,
            FakeConversationAccounts(),
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ConversationsAction.Visible(true))
        runCurrent()
        assertEquals(listOf("dm:existing"), vm.state.value.rows.map { it.id })

        // Start a refresh and emit an Upsert for a newly started conversation while directory.page() is mid-flight!
        val holdRefresh = CompletableDeferred<Unit>()
        pageGate = holdRefresh
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()

        val startedDm = ConversationSummary(
            id = "dm:started",
            title = "New Peer",
            unread = 0uL,
            archived = false,
            isUnread = false,
            lastActivity = 1_766_000_050L,
            preview = ConversationPreview.Text("First message")
        )
        rowsInBackend.add(0, startedDm)
        val emitJob = launch { directory.live.emit(ClientResult.Ready(ConversationChange.Upsert(startedDm, titled = true))) }
        runCurrent()
        emitJob.join()

        holdRefresh.complete(Unit)
        runCurrent()
        assertEquals(listOf("dm:started", "dm:existing"), vm.state.value.rows.map { it.id })
    }

    @Test
    fun round15BridgeStatusPreviewLocalizesEvenWhenSecondaryDeviceAiFlagIsFalse() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply {
            response = {
                ClientResult.Ready(
                    ConversationPage(
                        listOf(
                            ConversationSummary(
                                id = "dm:bot",
                                title = "QA-Bot-R4",
                                unread = 0uL,
                                archived = false,
                                isUnread = false,
                                lastActivity = 1_766_000_050L,
                                ai = false,
                                preview = ConversationPreview.Text("bridge connection lost")
                            ),
                            ConversationSummary(
                                id = "dm:human",
                                title = "Alice",
                                unread = 0uL,
                                archived = false,
                                isUnread = false,
                                lastActivity = 1_766_000_040L,
                                ai = false,
                                preview = ConversationPreview.Text("normal human message")
                            )
                        ),
                        null
                    )
                )
            }
        }
        val vm = ConversationsViewModel(
            directory,
            FakeConversationAccounts(),
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ConversationsAction.Visible(true))
        runCurrent()

        val botRow = vm.state.value.rows.first { it.id == "dm:bot" }
        assertTrue(
            "dedicated PRX bridge status token must localize to UiText.Resource even when ai=false",
            botRow.summary is UiText.Resource
        )
        // Negative control: normal human messages stay verbatim UiText.Untrusted (never mistaken for bridge status).
        val humanRow = vm.state.value.rows.first { it.id == "dm:human" }
        assertEquals(UiText.Untrusted("normal human message", org.ramflux.designsystem.UntrustedKind.Excerpt), humanRow.summary)
    }
}
