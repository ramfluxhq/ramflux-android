// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.ChatSignal
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.PeerTyping

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSignalFilterAndWatchTest {
    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private fun TestScope.observe(vm: ChatViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    @Test fun typingAndOtherConversationSignalsDoNotTriggerFullRead() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        vm.onAction(ChatAction.Load("a", "conv-a"))
        runCurrent()
        assertEquals(1, history.reads)

        // 1. Typing signal on conv-a updates typing state without reloading full history.
        history.signal(
            ChatSignal(
                refresh = false,
                peerTyping = PeerTyping("conv-a", true, System.currentTimeMillis() + 5_000L),
                conversationId = "conv-a"
            )
        )
        runCurrent()
        assertEquals(1, history.reads)
        assertTrue(vm.state.value.peerTyping)

        // 2. Refresh signal for conv-b does NOT reload conv-a.
        history.signal(ChatSignal(refresh = true, conversationId = "conv-b"))
        runCurrent()
        assertEquals(1, history.reads)

        // 3. Refresh signal for conv-a DOES reload conv-a.
        history.signal(ChatSignal(refresh = true, conversationId = "conv-a"))
        runCurrent()
        assertEquals(2, history.reads)
    }

    @Test fun resumeSkipsRedundantReadWhileWatcherIsLiveAndReloadsAfterSuspension() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val session = FakeChatSession()
        val vm = ChatViewModel(history, FakeChatAccounts(), session)
        observe(vm)
        vm.onAction(ChatAction.Load("a", "conv-a"))
        runCurrent()
        assertEquals(1, history.reads)

        // ON_RESUME while already loaded and synced skips redundant reload.
        vm.onAction(ChatAction.Resume)
        runCurrent()
        assertEquals(1, history.reads)

        // Returning from background suspension DOES reload.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        runCurrent()
        // Firing ON_RESUME while still suspended must not hit Core early.
        vm.onAction(ChatAction.Resume)
        runCurrent()
        assertEquals(1, history.reads)

        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        vm.onAction(ChatAction.Resume)
        runCurrent()
        assertEquals(2, history.reads)
    }

    @Test fun ensureWatchRetriesWithBackoffInsteadOfDyingOnTransientError() = runTest(timeout = 5.seconds) {
        var subscribeCount = 0
        val secondStream = MutableSharedFlow<ClientResult<ChatSignal>>(extraBufferCapacity = 4)
        val base = FakeChatHistory()
        val history = object : MessageHistoryRepository by base {
            override fun updates(account: String): Flow<ClientResult<ChatSignal>> {
                subscribeCount++
                return if (subscribeCount == 1) {
                    flow { throw IllegalStateException("transient stream error") }
                } else {
                    secondStream
                }
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        vm.onAction(ChatAction.Load("a", "conv-a"))
        runCurrent()
        assertEquals(1, subscribeCount)
        assertEquals(1, base.reads)

        // Advance past initial backoff: watcher resubscribes and delivers events on the recovered stream.
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(2, subscribeCount)
        secondStream.tryEmit(ClientResult.Ready(ChatSignal(refresh = true, conversationId = "conv-a")))
        runCurrent()
        assertEquals(2, base.reads)
    }
}
