// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationUsage
import org.ramflux.data.MediaStorage

@OptIn(ExperimentalCoroutinesApi::class)
class MediaStorageViewModelTest {
    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private class StorageMedia : org.ramflux.data.MediaRepository by FakeChatMedia() {
        var stored = MediaStorage(30, 10, listOf(ConversationUsage("c1", 15), ConversationUsage("c2", 5)))
        val cleared = mutableListOf<String>()
        var evictions = 0
        override suspend fun storage(account: String) = stored
        override suspend fun evict(account: String, nowMs: Long): Long {
            evictions++
            return 0
        }
        override suspend fun purgeConversation(account: String, conversation: String) {
            cleared += conversation
            stored = stored.copy(conversations = stored.conversations.filter { it.conversation != conversation })
        }
    }

    @Test fun usageByConversationResolvesTitlesAndClearsOnlyAfterConfirmation() = runTest(timeout = 5.seconds) {
        val media = StorageMedia()
        val history = object : org.ramflux.data.MessageHistoryRepository by FakeChatHistory() {
            override suspend fun conversationTitles(account: String, conversations: Set<String>) = ClientResult.Ready(mapOf("c1" to "Dana"))
        }
        val session = FakeChatSession()
        val vm = MediaStorageViewModel(media, history, FakeChatAccounts(), session)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(MediaStorageAction.Load("a"))
        runCurrent()
        val state = vm.state.value
        assertEquals(1, media.evictions)
        assertEquals(30L, state.total)
        assertEquals(listOf("Dana", ""), state.rows.map { it.title })
        vm.onAction(MediaStorageAction.AskClear("c1"))
        runCurrent()
        assertEquals("c1", vm.state.value.confirm)
        assertTrue(media.cleared.isEmpty())
        vm.onAction(MediaStorageAction.ConfirmClear)
        runCurrent()
        assertEquals(listOf("c1"), media.cleared)
        assertEquals(listOf("c2"), vm.state.value.rows.map { it.conversation })
        assertNull(vm.state.value.confirm)
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 2)
        runCurrent()
        assertTrue(vm.state.value.closed)
    }

    @Test fun cachedFirstLoadShowsKnownRowsImmediatelyBeforeEvictAndStorageFinish() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        val cachedSnapshot = MediaStorage(512, 64, listOf(ConversationUsage("c1", 448)))
        val media = object : org.ramflux.data.MediaRepository by FakeChatMedia() {
            override fun cachedStorage(account: String): MediaStorage = cachedSnapshot
            override suspend fun evict(account: String, nowMs: Long): Long {
                gate.await()
                return 0L
            }
            override suspend fun storage(account: String): MediaStorage = MediaStorage(
                1024,
                64,
                listOf(ConversationUsage("c1", 960))
            )
        }
        val history = object : org.ramflux.data.MessageHistoryRepository by FakeChatHistory() {
            override fun cachedHeader(account: String, conversation: String) = org.ramflux.data.ConversationHeader(title = "Cached Dana")
        }
        val vm = MediaStorageViewModel(media, history, FakeChatAccounts(), FakeChatSession())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(MediaStorageAction.Load("a"))
        runCurrent()

        // Frame 0 BEFORE suspended evict()/storage() return: cached rows and total are immediately visible!
        assertEquals(false, vm.state.value.loading)
        assertEquals(512L, vm.state.value.total)
        assertEquals(listOf("Cached Dana"), vm.state.value.rows.map { it.title })

        gate.complete(Unit)
        runCurrent()
        assertEquals(1024L, vm.state.value.total)
        assertEquals(960L, vm.state.value.rows.single().bytes)
    }
}
