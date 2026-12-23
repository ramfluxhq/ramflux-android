// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.Effect
import org.ramflux.sdk.SdkStatus
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretBytes
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SubscriptionFilter

@OptIn(ExperimentalCoroutinesApi::class)
class ThrottledRepositoryTransportTest {

    private fun secretReply(raw: String = "{}"): SecretReply {
        val ctor = SecretReply::class.java.getDeclaredConstructor(SecretBytes::class.java).apply { isAccessible = true }
        return ctor.newInstance(SecretBytes.take(raw.toByteArray()))
    }

    private fun readBody(body: SecretBody): String {
        val field = SecretBody::class.java.getDeclaredField("storage").apply { isAccessible = true }
        val bytes = (field.get(body) as SecretBytes).useOnce { it.copyOf() }
        return bytes.decodeToString()
    }

    private fun backpressureError(
        code: Int = SdkStatus.RATE_LIMITED.code,
        effect: Effect = Effect.NONE,
        statusName: String? = ThrottledRepositoryTransport.ACCOUNT_COMMAND_BACKPRESSURE,
        reasonCode: String? = ThrottledRepositoryTransport.ACCOUNT_COMMAND_BACKPRESSURE
    ): CoreError = CoreError.Native(code, effect, statusName = statusName, reasonCode = reasonCode)

    @Test fun perAccountConcurrencyCappedAtThreeWhileDistinctAccountRunsInParallel() = runBlocking {
        val inFlight = ConcurrentHashMap<String, AtomicInteger>()
        val peak = ConcurrentHashMap<String, AtomicInteger>()
        val accountAThreeActive = CompletableDeferred<Unit>()
        val releaseAccountA = CompletableDeferred<Unit>()
        val accountBStartedWhileABlocked = CompletableDeferred<Unit>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                val acct = request.accountId ?: "daemon"
                val cur = inFlight.computeIfAbsent(acct) { AtomicInteger(0) }.incrementAndGet()
                peak.computeIfAbsent(acct) { AtomicInteger(0) }.accumulateAndGet(cur, ::maxOf)
                try {
                    if (acct == "acct-a") {
                        if (cur == 3) accountAThreeActive.complete(Unit)
                        releaseAccountA.await()
                    } else if (acct == "acct-b") {
                        accountBStartedWhileABlocked.complete(Unit)
                    }
                    return CoreResult.Success(JsonObject(emptyMap()))
                } finally {
                    inFlight[acct]!!.decrementAndGet()
                }
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                val acct = request.accountId ?: "daemon"
                val cur = inFlight.computeIfAbsent(acct) { AtomicInteger(0) }.incrementAndGet()
                peak.computeIfAbsent(acct) { AtomicInteger(0) }.accumulateAndGet(cur, ::maxOf)
                return try {
                    readBody(request.body)
                    if (acct == "acct-a") {
                        if (cur == 3) accountAThreeActive.complete(Unit)
                        releaseAccountA.await()
                    }
                    CoreResult.Success(secretReply())
                } finally {
                    request.body.close()
                    inFlight[acct]!!.decrementAndGet()
                }
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val jobsA = List(10) { idx ->
            async(Dispatchers.Default) {
                if (idx % 2 == 0) {
                    transport.executeSecret(
                        SecretRequest(
                            "group.history",
                            "group",
                            "acct-a",
                            null,
                            SecretBody.publicJson("group.history", buildJsonObject { put("group_id", "g1") })
                        )
                    )
                } else {
                    transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
                }
            }
        }

        withTimeout(3_000L) { accountAThreeActive.await() }
        // Distinct account B must proceed independently even while Account A's 3 permits are completely saturated.
        val jobB = async(Dispatchers.Default) {
            transport.execute(CoreRequest("agent.list", "agent", "acct-b", null, JsonObject(emptyMap())))
        }
        withTimeout(3_000L) { accountBStartedWhileABlocked.await() }
        assertTrue(jobB.await() is CoreResult.Success)
        assertEquals(3, inFlight["acct-a"]?.get())

        releaseAccountA.complete(Unit)
        val results = jobsA.awaitAll()
        assertEquals(10, results.size)
        assertTrue(results.all { it is CoreResult.Success })
        assertEquals(3, peak["acct-a"]?.get())
    }

    @Test fun criticalPriorityCallsBypassSaturatedBackgroundReadsImmediately() = runBlocking {
        val activeReads = AtomicInteger(0)
        val threeReadsHeld = CompletableDeferred<Unit>()
        val releaseReads = CompletableDeferred<Unit>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                if (request.method == "agent.list") {
                    if (activeReads.incrementAndGet() == 3) threeReadsHeld.complete(Unit)
                    try {
                        releaseReads.await()
                    } finally {
                        activeReads.decrementAndGet()
                    }
                }
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                readBody(request.body)
                CoreResult.Success(secretReply())
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val slowReads = List(3) {
            async(Dispatchers.Default) {
                transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
            }
        }
        withTimeout(3_000L) { threeReadsHeld.await() }

        // While all 3 background read permits on acct-a are held, priority methods and daemon calls complete immediately.
        val appLock = withTimeout(2_000L) {
            transport.execute(CoreRequest("account.app_lock.read", "account", "acct-a", null, JsonObject(emptyMap())))
        }
        val appLockState = withTimeout(2_000L) {
            transport.execute(CoreRequest("account.app_lock.state", "account", "acct-a", null, JsonObject(emptyMap())))
        }
        val daemonCall = withTimeout(2_000L) {
            transport.execute(CoreRequest("node.list", "node", null, null, JsonObject(emptyMap())))
        }
        val groupSend = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest("group.send", "group", "acct-a", "op-1", SecretBody.fields { publicText("text", "hi") })
            )
        }
        val callAnswer = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest("call.answer", "call", "acct-a", "op-2", SecretBody.fields { publicText("call_id", "c1") })
            )
        }
        assertTrue(appLock is CoreResult.Success)
        assertTrue(appLockState is CoreResult.Success)
        assertTrue(daemonCall is CoreResult.Success)
        assertTrue(groupSend is CoreResult.Success)
        assertTrue(callAnswer is CoreResult.Success)

        releaseReads.complete(Unit)
        assertTrue(slowReads.awaitAll().all { it is CoreResult.Success })
    }

    @Test fun idempotentReadsRetryOnBackpressureForBothExecuteAndPublicSecretBodies() = runTest(timeout = 5.seconds) {
        val agentAttempts = AtomicInteger(0)
        val groupAttempts = AtomicInteger(0)
        val groupBodiesSeen = mutableListOf<String>()
        val recordedDelays = mutableListOf<Long>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                val n = agentAttempts.incrementAndGet()
                return if (n < 3) {
                    CoreResult.Failure(backpressureError(), request.operationId)
                } else {
                    CoreResult.Success(JsonObject(emptyMap()))
                }
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                // Reading the body proves every retry supplies a fresh, unconsumed SecretBody.
                groupBodiesSeen += readBody(request.body)
                val n = groupAttempts.incrementAndGet()
                if (n < 3) {
                    CoreResult.Failure(backpressureError(), request.operationId)
                } else {
                    CoreResult.Success(secretReply("""{"posts":[]}"""))
                }
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(
            inner,
            delayFn = { recordedDelays += it }
        )

        val agentRes = transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
        assertTrue(agentRes is CoreResult.Success)
        assertEquals(3, agentAttempts.get())
        assertEquals(listOf(150L, 400L), recordedDelays)

        recordedDelays.clear()
        val groupRes = transport.executeSecret(
            SecretRequest(
                "group.history",
                "group",
                "acct-a",
                null,
                SecretBody.publicJson("group.history", buildJsonObject { put("group_id", "g42") })
            )
        )
        assertTrue(groupRes is CoreResult.Success)
        (groupRes as CoreResult.Success).value.close()
        assertEquals(3, groupAttempts.get())
        assertEquals(listOf(150L, 400L), recordedDelays)
        assertEquals(3, groupBodiesSeen.size)
        assertTrue(groupBodiesSeen.all { it.contains("g42") })
    }

    @Test fun negativeControlMutationsNeverRetryOnBackpressure() = runTest(timeout = 5.seconds) {
        val attempts = ConcurrentHashMap<String, AtomicInteger>()
        val delays = mutableListOf<Long>()
        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                attempts.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                return CoreResult.Failure(backpressureError(), request.operationId)
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                attempts.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                readBody(request.body)
                CoreResult.Failure(backpressureError(), request.operationId)
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, delayFn = { delays += it })
        val secretMutations = listOf(
            "group.send",
            "conversation.send",
            "task.accept",
            "task.decline",
            "task.cancel",
            "grant.approve",
            "grant.deny",
            "card.session.submit"
        )
        for (method in secretMutations) {
            val res = transport.executeSecret(
                SecretRequest(method, "api", "acct-a", "op-$method", SecretBody.fields { publicText("k", "v") })
            )
            assertTrue("$method must fail without retrying", res is CoreResult.Failure)
            assertEquals("$method must execute exactly once", 1, attempts[method]?.get())
        }
        val decideRes = transport.execute(
            CoreRequest("agent.creation.decide", "agent", "acct-a", null, JsonObject(emptyMap()))
        )
        assertTrue(decideRes is CoreResult.Failure)
        assertEquals(1, attempts["agent.creation.decide"]?.get())
        assertTrue("mutations must never sleep for retry backoff", delays.isEmpty())
    }

    @Test fun negativeControlUnknownEffectNonBackpressureErrorsAndSingleUseSecretBodyNeverRetry() = runTest(timeout = 5.seconds) {
        var nextError: CoreError = backpressureError(effect = Effect.UNKNOWN)
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                attempts.incrementAndGet()
                return CoreResult.Failure(nextError, request.operationId)
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                attempts.incrementAndGet()
                readBody(request.body)
                CoreResult.Failure(nextError, request.operationId)
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, delayFn = { delays += it }, clock = { 10_000L })

        // 1. Effect.UNKNOWN on backpressure -> NEVER retry.
        attempts.set(0)
        nextError = backpressureError(effect = Effect.UNKNOWN)
        assertTrue(transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap()))) is CoreResult.Failure)
        assertEquals(1, attempts.get())

        // 2. invalid_argument -> NEVER retry.
        attempts.set(0)
        nextError = CoreError.InvalidArgument(Effect.NONE, statusName = "invalid_argument")
        assertTrue(transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap()))) is CoreResult.Failure)
        assertEquals(1, attempts.get())

        // 3. app_locked -> NEVER retry.
        attempts.set(0)
        nextError = CoreError.PermissionDenied(Effect.NONE, statusName = "app_locked", reasonCode = "app_locked")
        assertTrue(transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap()))) is CoreResult.Failure)
        assertEquals(1, attempts.get())

        // 4. Non-backpressure RateLimited (e.g. lookup_rate_limited) -> NEVER retry.
        attempts.set(0)
        nextError = CoreError.Native(SdkStatus.RATE_LIMITED.code, Effect.NONE, statusName = "lookup_rate_limited")
        assertTrue(transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap()))) is CoreResult.Failure)
        assertEquals(1, attempts.get())

        // 5. Expired deadline on backpressure -> NEVER retry.
        attempts.set(0)
        nextError = backpressureError(effect = Effect.NONE)
        assertTrue(
            transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap()), deadlineUnixMs = 10_050L))
                is CoreResult.Failure
        )
        assertEquals(1, attempts.get())

        // 6. Single-use SecretBody.takeJson on an idempotent read -> fails closed with 1 attempt (never reuses consumed body).
        attempts.set(0)
        nextError = backpressureError(effect = Effect.NONE)
        val rawBody = SecretBody.takeJson("""{"group_id":"g1"}""".toByteArray())
        assertTrue(
            transport.executeSecret(SecretRequest("group.history", "group", "acct-a", null, rawBody)) is CoreResult.Failure
        )
        assertEquals(1, attempts.get())
        assertTrue(delays.isEmpty())
    }
}
