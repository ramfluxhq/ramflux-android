// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.NativeReply
import org.ramflux.sdk.SecretBytes
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SubscriptionFilter

@OptIn(ExperimentalCoroutinesApi::class)
class Wave2ResilienceAndCachingTest {
    @After fun clearCallGuard() {
        ActiveCallGuard.setActive(false)
    }

    @Test fun defaultClientSessionDefersDeviceLockedDuringActiveCallUntilCallEnds() = runTest(timeout = 5.seconds) {
        val lifecycleEvents = mutableListOf<String>()
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = true, account = "acct-1")
            override suspend fun appLockLifecycle(state: String): AppLockState {
                lifecycleEvents += state
                return AppLockState.UNLOCKED
            }
        }
        val repo = DefaultClientSessionRepository(driver, io = StandardTestDispatcher(testScheduler))
        repo.foreground()
        runCurrent()
        lifecycleEvents.clear()

        ActiveCallGuard.setActive(true)
        try {
            repo.deviceLocked()
            runCurrent()
            assertTrue("device_locked must not be sent while a call is active", lifecycleEvents.isEmpty())
        } finally {
            ActiveCallGuard.setActive(false)
        }
        runCurrent()
        assertEquals(listOf(APP_LOCK_DEVICE_LOCKED), lifecycleEvents)
    }

    @Test fun chatSignalSuppressesRefreshOnTypingAndScopesConversationId() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val subscribed = CompletableDeferred<Long>()
        abi.onSubscription = { core, _ -> subscribed.complete(core) }
        val client = (CoreClient.open(abi, "/test/chat-signal", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client }).apply { clock = { 1_000L } }
            val signals = mutableListOf<ChatSignal>()
            val allReceived = CompletableDeferred<Unit>()
            val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
                repo.updates("acct-1").collect { result ->
                    if (result is ClientResult.Ready) {
                        signals += result.value
                        if (signals.size >= 3) allReceived.complete(Unit)
                    }
                }
            }
            try {
                val core = subscribed.await()
                val gen = client.subscriptionGeneration.value
                abi.enqueue(
                    core,
                    """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f1","kind":"event","request_id":"","account_id":"acct-1","method":"message.transient","sdk_api":"stream","seq":1,"at":1,"subscription_generation":"$gen","body":{"identity":{"conversationId":"conv-a"},"content":{"typing":{"active":true,"expiresAt":9999999999}}}}""".toByteArray()
                )
                abi.enqueue(
                    core,
                    """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f2","kind":"event","request_id":"","account_id":"acct-1","method":"message.received","sdk_api":"stream","seq":2,"at":2,"subscription_generation":"$gen","body":{"message":{"id":"m1","conversation_id":"conv-b"},"conversation":{"id":"conv-b"}}}""".toByteArray()
                )
                abi.enqueue(
                    core,
                    """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f3","kind":"event","request_id":"","account_id":"acct-1","method":"message.updated","sdk_api":"stream","seq":3,"at":3,"subscription_generation":"$gen","body":{"message_id":"m2","conversation_id":"conv-a"}}""".toByteArray()
                )
                allReceived.await()
                assertEquals(3, signals.size)
                // Typing indicator must NEVER trigger a full page reload.
                assertFalse(signals[0].refresh)
                assertEquals("conv-a", signals[0].conversationId)
                assertTrue(signals[0].peerTyping?.active == true)

                // Message received in conv-b carries conv-b so conv-a can filter it out.
                assertTrue(signals[1].refresh)
                assertEquals("conv-b", signals[1].conversationId)

                // Message updated in conv-a carries conv-a.
                assertTrue(signals[2].refresh)
                assertEquals("conv-a", signals[2].conversationId)
            } finally {
                collector.cancel()
            }
        } finally {
            client.close()
        }
    }

    @Test fun mlsGroupSessionWatcherCleansUpAndResubscribesAfterStreamEnds() = runTest(timeout = 5.seconds) {
        var subscriptions = 0
        val secondStream = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 4)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> =
                ClientResult.Ready(emptyList())
            override fun events(account: String): Flow<MlsGroupSignal> {
                subscriptions++
                return if (subscriptions == 1) {
                    flow { throw IllegalStateException("transient stream drop") }
                } else {
                    secondStream
                }
            }
        }
        val session = MlsGroupSession(repo, backgroundScope)
        session.watch("acct-1")
        runCurrent()
        assertEquals(1, subscriptions)
        // Advance past initial retry backoff: watcher automatically resubscribes instead of staying dead.
        advanceTimeBy(MlsGroupSession.WATCH_RETRY_INITIAL_MS + 50L)
        runCurrent()
        assertEquals(2, subscriptions)
    }

    @Test fun networkCallbackDrivesOutboxFlushAcrossAllConversations() = runTest(timeout = 5.seconds) {
        val backing = object : ChatOutboxRepository {
            val map = linkedMapOf<Pair<String, String>, List<QueuedSend>>()
            override suspend fun load(account: String, conversation: String): List<QueuedSend> = map[account to conversation].orEmpty()
            override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
                if (sends.isEmpty()) map.remove(account to conversation) else map[account to conversation] = sends
                return ClientResult.Ready(Unit)
            }
            override suspend fun clearAccount(account: String) {
                map.keys.removeAll { it.first == account }
            }
            override suspend fun pendingConversations(account: String): Set<String> =
                map.keys.filter { it.first == account }.mapTo(linkedSetOf()) { it.second }
        }
        val coordinator = ChatOutboxCoordinator(backing, backgroundScope)
        coordinator.save("acct-1", "conv-1", listOf(QueuedSend("l1", "op-1", "hello 1", 10L)))
        coordinator.save("acct-1", "conv-2", listOf(QueuedSend("l2", "op-2", "hello 2", 11L)))
        coordinator.save("acct-1", "conv-3", listOf(QueuedSend("l3", "op-3", "blocked", 12L, blocked = true)))

        val sentOps = mutableListOf<Pair<String, String>>()
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> = ClientResult.Ready(emptyList())
            override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> = ClientResult.Ready(ConversationHeader(null))
            override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                sentOps += conversation to operationId
                return ClientResult.Ready(SendReceipt("msg-$operationId"))
            }
        }
        val onlineFlow = MutableStateFlow(false)
        val changeFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val connectivity = object : NetworkConnectivity {
            override fun isOnline(): Boolean = onlineFlow.value
            override val online: StateFlow<Boolean> = onlineFlow
            override val networkChanges: SharedFlow<Unit> = changeFlow
        }
        val session = object : ClientSessionRepository {
            override val status = MutableStateFlow(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = false, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
        }

        coordinator.startNetworkFlush(connectivity, session, history)
        runCurrent()
        assertTrue(sentOps.isEmpty())

        // Device regains connectivity: NetworkCallback emits networkChanges -> flushes conv-1 & conv-2, skips blocked conv-3.
        onlineFlow.value = true
        changeFlow.tryEmit(Unit)
        runCurrent()
        assertEquals(setOf("conv-1" to "op-1", "conv-2" to "op-2"), sentOps.toSet())
        assertTrue(coordinator.load("acct-1", "conv-1").isEmpty())
        assertTrue(coordinator.load("acct-1", "conv-2").isEmpty())
        assertEquals(1, coordinator.load("acct-1", "conv-3").size)
    }

    @Test fun defaultAvatarRepositoryHitsCacheBeforeIssuingJni() = runTest(timeout = 5.seconds) {
        val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val sampleB64 = AvatarImageCodec.encodeCanonicalBase64(samplePng)
        val abi = FakeAbi()
        var contactCalls = 0
        val oracle = object : NativeCore by abi {
            override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                if (frame.getValue("method").jsonPrimitive.content == "contact.avatar.get") {
                    contactCalls++
                    abi.completionBody = Json.parseToJsonElement(
                        """{"avatar":{"revision":{"writer_epoch":"1","seq":"7"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"bytes_base64":"$sampleB64"}"""
                    ).jsonObject
                }
                return abi.submit(core, request, ownership)
            }
        }
        val cacheDir = Files.createTempDirectory("rf-avatar-cache-test").toFile()
        val client = (CoreClient.open(oracle, "/test/avatar-cache", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            var now = 10_000L
            val repo = DefaultAvatarRepository(SdkRepositoryTransport { client }, cacheDir, clock = { now })

            val first = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(1, contactCalls)
            assertTrue(first.hasAvatar)

            // Within TTL: returns cached state without issuing another JNI call.
            val second = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(1, contactCalls)
            assertEquals(first.localPath, second.localPath)

            // After TTL expires: refreshes via JNI.
            now += 61_000L
            repo.getContact("acct-1", "peer-1", includeBytes = true)
            assertEquals(2, contactCalls)

            // Eviction also forces a fresh fetch.
            repo.evictContact("acct-1", "peer-1")
            repo.getContact("acct-1", "peer-1", includeBytes = true)
            assertEquals(3, contactCalls)
        } finally {
            client.close()
            cacheDir.deleteRecursively()
        }
    }

    @Test fun defaultCallDirectoryUpdatesDoesNotRunUnconditionalBackgroundPoll() = runTest(timeout = 5.seconds) {
        val updates = MutableSharedFlow<CoreUpdate>()
        val transport = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Failure(CoreError.Closed())
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = CoreResult.Failure(CoreError.Closed())
            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = updates
        }
        val repo = DefaultCallDirectoryRepository(transport)
        val emitted = mutableListOf<ClientResult<Unit>>()
        val job = backgroundScope.launch {
            repo.updates("acct-1").collect { emitted += it }
        }
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue("updates() must not emit synthetic 2s poll ticks without events", emitted.isEmpty())
        job.cancel()
    }
}
