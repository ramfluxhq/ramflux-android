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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.cards.CardCall
import org.ramflux.data.cards.CardSessionClient
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.Effect
import org.ramflux.sdk.SdkMethodPolicy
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
        val jobsA = List(12) { idx ->
            async(Dispatchers.Default) {
                when (idx % 4) {
                    0 -> transport.executeSecret(
                        SecretRequest(
                            "group.avatar.get",
                            "group",
                            "acct-a",
                            null,
                            SecretBody.publicJson("group.avatar.get", buildJsonObject { put("group_id", "g1") })
                        )
                    )
                    1 -> transport.executeSecret(
                        SecretRequest(
                            "group.refresh",
                            "group",
                            "acct-a",
                            null,
                            SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                        )
                    )
                    2 -> transport.executeSecret(
                        SecretRequest(
                            "card.session.open",
                            "card",
                            "acct-a",
                            null,
                            SecretBody.publicJson("card.session.open", buildJsonObject { put("surface_ref", "s1") })
                        )
                    )
                    else -> transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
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
        assertEquals(12, results.size)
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
            "card.session.submit",
            "attachment.enable",
            "attachment.import.begin",
            "attachment.prepare.begin"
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

    @Test fun readerSupervisorAndAttachmentCallsNeverStarveBehindSaturatedBackgroundActors() = runBlocking {
        val activeActors = AtomicInteger(0)
        val allThreeActorsHeld = CompletableDeferred<Unit>()
        val releaseActors = CompletableDeferred<Unit>()
        val saturatedMethods = setOf("group.refresh", "card.session.open", "agent.list")

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                if (request.method in saturatedMethods) {
                    if (activeActors.incrementAndGet() == 3) allThreeActorsHeld.complete(Unit)
                    try {
                        releaseActors.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                readBody(request.body)
                if (request.method in saturatedMethods) {
                    if (activeActors.incrementAndGet() == 3) allThreeActorsHeld.complete(Unit)
                    try {
                        releaseActors.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                CoreResult.Success(secretReply())
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val slowActors = listOf(
            async(Dispatchers.Default) {
                transport.executeSecret(
                    SecretRequest(
                        "group.refresh",
                        "group",
                        "acct-a",
                        null,
                        SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                    )
                )
            },
            async(Dispatchers.Default) {
                transport.executeSecret(
                    SecretRequest(
                        "card.session.open",
                        "card",
                        "acct-a",
                        null,
                        SecretBody.publicJson("card.session.open", buildJsonObject { put("surface_ref", "s1") })
                    )
                )
            },
            async(Dispatchers.Default) {
                transport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
            }
        )
        withTimeout(3_000L) { allThreeActorsHeld.await() }
        assertEquals(3, activeActors.get())

        // While ALL 3 semaphore permits on acct-a are saturated by slow Actors, Core Reader, Supervisor,
        // and user attachment calls on acct-a must complete immediately with zero head-of-line blocking.
        val unblockedSecretCalls = listOf(
            "group.history",
            "group.members",
            "group.info",
            "conversation.directory",
            "attachment.import.status",
            "attachment.import.read",
            "attachment.import.begin",
            "attachment.import.finish",
            "attachment.enable",
            "attachment.prepare.begin",
            "search.query",
            "diag.snapshot"
        )
        for (method in unblockedSecretCalls) {
            val res = withTimeout(2_000L) {
                transport.executeSecret(
                    SecretRequest(method, "api", "acct-a", null, SecretBody.fields { publicText("k", "v") })
                )
            }
            assertTrue("$method must bypass saturated Actor permits immediately", res is CoreResult.Success)
            (res as CoreResult.Success).value.close()
        }
        val pauseRes = withTimeout(2_000L) {
            transport.execute(CoreRequest("attachment.transfer.pause", "account", "acct-a", null, JsonObject(emptyMap())))
        }
        assertTrue("Supervisor attachment.transfer.pause must bypass immediately", pauseRes is CoreResult.Success)
        assertEquals(3, activeActors.get())

        releaseActors.complete(Unit)
        val actorResults = slowActors.awaitAll()
        assertTrue(actorResults.all { it is CoreResult.Success })
    }

    @Test fun cardSessionOpenAndResumeRetryOnBackpressureViaPublicJsonBodies() = runTest(timeout = 5.seconds) {
        assertEquals(false, SdkMethodPolicy.methods["card.session.open"]?.secretInput)
        assertEquals(false, SdkMethodPolicy.methods["card.session.resume"]?.secretInput)

        val attempts = ConcurrentHashMap<String, AtomicInteger>()
        val bodiesSeen = ConcurrentHashMap<String, MutableList<String>>()
        val recordedDelays = mutableListOf<Long>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Success(JsonObject(emptyMap()))

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                val raw = readBody(request.body)
                bodiesSeen.computeIfAbsent(request.method) { mutableListOf() }.add(raw)
                val n = attempts.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                if (n < 3) {
                    CoreResult.Failure(backpressureError(), request.operationId)
                } else {
                    val resultName = if (request.method == "card.session.open") "opened" else "resumed"
                    CoreResult.Success(
                        secretReply("""{"result":"$resultName","session":7,"render_allowed":true,"fallback_text":""}""")
                    )
                }
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, delayFn = { recordedDelays += it })
        val client = CardSessionClient(transport)

        val opened = client.open("acct-a", "surface-ref-9", "en", dark = false)
        assertTrue("card.session.open must succeed on attempt 3, got $opened", opened is CardCall.Replied)
        assertEquals("opened", (opened as CardCall.Replied).reply.result)
        assertEquals(3, attempts["card.session.open"]?.get())
        assertEquals(listOf(150L, 400L), recordedDelays)
        assertEquals(3, bodiesSeen["card.session.open"]?.size)
        assertTrue(bodiesSeen["card.session.open"]!!.all { it.contains("surface-ref-9") })

        recordedDelays.clear()
        val resumed = client.resume("acct-a", 7L)
        assertTrue("card.session.resume must succeed on attempt 3, got $resumed", resumed is CardCall.Replied)
        assertEquals("resumed", (resumed as CardCall.Replied).reply.result)
        assertEquals(3, attempts["card.session.resume"]?.get())
        assertEquals(listOf(150L, 400L), recordedDelays)
        assertEquals(3, bodiesSeen["card.session.resume"]?.size)
    }

    @Test fun suspendFenceAbortsRetryDelaysAndQueuedActorsAllowsAppLockAndRestoresOnEndSuspend() = runBlocking {
        // Part 1: beginSuspend() immediately aborts hung in-flight backpressure retry delays (both execute & executeSecret).
        val retryCalls = AtomicInteger(0)
        val enteredDelay = AtomicInteger(0)
        val bothInDelay = CompletableDeferred<Unit>()
        val neverFinishes = CompletableDeferred<Unit>()

        val retryInner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                retryCalls.incrementAndGet()
                return CoreResult.Failure(backpressureError(), request.operationId)
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                retryCalls.incrementAndGet()
                readBody(request.body)
                CoreResult.Failure(backpressureError(), request.operationId)
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val retryTransport = ThrottledRepositoryTransport(
            retryInner,
            delayFn = {
                if (enteredDelay.incrementAndGet() == 2) bothInDelay.complete(Unit)
                neverFinishes.await()
            }
        )
        val retryingPlain = async(Dispatchers.Default) {
            retryTransport.execute(CoreRequest("agent.list", "agent", "acct-a", "op-p", JsonObject(emptyMap())))
        }
        val retryingSecret = async(Dispatchers.Default) {
            retryTransport.executeSecret(
                SecretRequest(
                    "card.session.open",
                    "card",
                    "acct-a",
                    "op-s",
                    SecretBody.publicJson("card.session.open", buildJsonObject { put("surface_ref", "s-9") })
                )
            )
        }
        withTimeout(3_000L) { bothInDelay.await() }
        assertEquals(2, retryCalls.get())

        retryTransport.beginSuspend()
        val plainAborted = withTimeout(2_000L) { retryingPlain.await() }
        val secretAborted = withTimeout(2_000L) { retryingSecret.await() }
        assertTrue(plainAborted is CoreResult.Failure && plainAborted.error is CoreError.Closed)
        assertTrue(secretAborted is CoreResult.Failure && secretAborted.error is CoreError.Closed)
        assertEquals("zero additional inner invocations after beginSuspend()", 2, retryCalls.get())

        // Part 2: queued semaphore waiter + new non-priority calls abort/refuse with zero inner calls,
        // while account.app_lock.lifecycle still passes through, and endSuspend() restores all 3 permits cleanly.
        val activeActors = AtomicInteger(0)
        val threeHeld = CompletableDeferred<Unit>()
        val releaseHeld = CompletableDeferred<Unit>()
        val invokedMethods = ConcurrentHashMap<String, AtomicInteger>()

        val fenceInner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                invokedMethods.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                if (request.method == "group.refresh") {
                    if (activeActors.incrementAndGet() == 3) threeHeld.complete(Unit)
                    try {
                        releaseHeld.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                invokedMethods.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                readBody(request.body)
                if (request.method == "group.refresh") {
                    if (activeActors.incrementAndGet() == 3) threeHeld.complete(Unit)
                    try {
                        releaseHeld.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                CoreResult.Success(secretReply())
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val fenceTransport = ThrottledRepositoryTransport(fenceInner, maxConcurrentPerAccount = 3, delayFn = {})
        val held = List(3) {
            async(Dispatchers.Default) {
                fenceTransport.executeSecret(
                    SecretRequest(
                        "group.refresh",
                        "group",
                        "acct-a",
                        null,
                        SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                    )
                )
            }
        }
        withTimeout(3_000L) { threeHeld.await() }

        // Queue a 4th Actor call waiting on the saturated semaphore.
        val queuedActor = async(Dispatchers.Default) {
            fenceTransport.execute(CoreRequest("agent.list", "agent", "acct-a", "op-q", JsonObject(emptyMap())))
        }
        delay(50L)
        assertFalse("queued actor must still be waiting on semaphore before suspend", queuedActor.isCompleted)

        fenceTransport.beginSuspend()

        // Queued Actor aborts immediately even before the 3 in-flight calls complete, with zero inner calls.
        val queuedResult = withTimeout(2_000L) { queuedActor.await() }
        assertTrue(queuedResult is CoreResult.Failure && queuedResult.error is CoreError.Closed)
        assertEquals(null, invokedMethods["agent.list"])

        // New throttled Actor and non-priority Reader/Attachment calls are refused immediately with zero inner calls.
        val newActor = fenceTransport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
        val newReader = fenceTransport.executeSecret(
            SecretRequest("group.members", "group", "acct-a", null, SecretBody.fields { publicText("group_id", "g1") })
        )
        assertTrue(newActor is CoreResult.Failure && newActor.error is CoreError.Closed)
        assertTrue(newReader is CoreResult.Failure && newReader.error is CoreError.Closed)
        assertEquals(null, invokedMethods["agent.list"])
        assertEquals(null, invokedMethods["group.members"])

        // Priority app-lock lifecycle call still passes through while suspending == true.
        val appLockLifecycle = fenceTransport.execute(
            CoreRequest("account.app_lock.lifecycle", "account", "acct-a", null, buildJsonObject { put("state", "background") })
        )
        assertTrue(appLockLifecycle is CoreResult.Success)
        assertEquals(1, invokedMethods["account.app_lock.lifecycle"]?.get())

        // Release in-flight calls and call endSuspend() -> full 3-permit pool is restored with zero permit leaks.
        releaseHeld.complete(Unit)
        assertTrue(held.awaitAll().all { it is CoreResult.Success })

        fenceTransport.endSuspend()
        val resumedActive = AtomicInteger(0)
        val allThreeResumed = CompletableDeferred<Unit>()
        val releaseResumed = CompletableDeferred<Unit>()
        val probeInner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                if (resumedActive.incrementAndGet() == 3) allThreeResumed.complete(Unit)
                releaseResumed.await()
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> =
                CoreResult.Success(secretReply())

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }
        // Verify fenceTransport itself accepts normal calls again and permits are intact (3/3 available).
        val postResume = List(3) {
            async(Dispatchers.Default) {
                fenceTransport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
            }
        }
        assertTrue(postResume.awaitAll().all { it is CoreResult.Success })
        assertEquals(3, invokedMethods["agent.list"]?.get())

        // Also double-check permit count on a clean beginSuspend -> endSuspend cycle does not drop below 3.
        val cycleTransport = ThrottledRepositoryTransport(probeInner, maxConcurrentPerAccount = 3, delayFn = {})
        cycleTransport.beginSuspend()
        cycleTransport.endSuspend()
        val threeConcurrent = List(3) {
            async(Dispatchers.Default) {
                cycleTransport.execute(CoreRequest("agent.list", "agent", "acct-a", null, JsonObject(emptyMap())))
            }
        }
        withTimeout(2_000L) { allThreeResumed.await() }
        releaseResumed.complete(Unit)
        assertTrue(threeConcurrent.awaitAll().all { it is CoreResult.Success })
    }

    @Test fun cardSessionSuspendBypassesSuspendFenceWithoutRetryingWhileDisposeAndReadsStayFenced() = runBlocking {
        val activeActors = AtomicInteger(0)
        val threeHeld = CompletableDeferred<Unit>()
        val releaseHeld = CompletableDeferred<Unit>()
        val invokedMethods = ConcurrentHashMap<String, AtomicInteger>()
        val retryDelays = mutableListOf<Long>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                invokedMethods.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                invokedMethods.computeIfAbsent(request.method) { AtomicInteger(0) }.incrementAndGet()
                readBody(request.body)
                when (request.method) {
                    "group.refresh" -> {
                        if (activeActors.incrementAndGet() == 3) threeHeld.complete(Unit)
                        try {
                            releaseHeld.await()
                        } finally {
                            activeActors.decrementAndGet()
                        }
                        CoreResult.Success(secretReply())
                    }
                    "card.session.suspend" -> CoreResult.Failure(backpressureError(), request.operationId)
                    else -> CoreResult.Success(secretReply())
                }
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = { retryDelays += it })
        val held = List(3) {
            async(Dispatchers.Default) {
                transport.executeSecret(
                    SecretRequest(
                        "group.refresh",
                        "group",
                        "acct-a",
                        null,
                        SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                    )
                )
            }
        }
        withTimeout(3_000L) { threeHeld.await() }

        // Arm suspend fence while all 3 Actor permits are held.
        transport.beginSuspend()

        // Positive control: card.session.suspend bypasses both the fence and the saturated semaphore,
        // and executes exactly once with ZERO backpressure retries.
        val suspendRes = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest(
                    "card.session.suspend",
                    "card",
                    "acct-a",
                    null,
                    SecretBody.publicJson("card.session.suspend", buildJsonObject { put("session", 7L) })
                )
            )
        }
        assertTrue(suspendRes is CoreResult.Failure)
        assertEquals(1, invokedMethods["card.session.suspend"]?.get())
        assertTrue("card.session.suspend must never retry on backpressure", retryDelays.isEmpty())

        // Negative control: card.session.dispose and group.history remain fenced with ZERO inner calls.
        val disposeRes = transport.executeSecret(
            SecretRequest(
                "card.session.dispose",
                "card",
                "acct-a",
                null,
                SecretBody.publicJson("card.session.dispose", buildJsonObject { put("session", 7L) })
            )
        )
        val historyRes = transport.executeSecret(
            SecretRequest(
                "group.history",
                "group",
                "acct-a",
                null,
                SecretBody.publicJson("group.history", buildJsonObject { put("group_id", "g1") })
            )
        )
        assertTrue(disposeRes is CoreResult.Failure && disposeRes.error is CoreError.Closed)
        assertTrue(historyRes is CoreResult.Failure && historyRes.error is CoreError.Closed)
        assertEquals(null, invokedMethods["card.session.dispose"])
        assertEquals(null, invokedMethods["group.history"])

        releaseHeld.complete(Unit)
        assertTrue(held.awaitAll().all { it is CoreResult.Success })
    }

    @Test fun groupHistoryBypassesActorSemaphoreWhileGroupRefreshRemainsThrottled() = runBlocking {
        val activeActors = AtomicInteger(0)
        val threeHeld = CompletableDeferred<Unit>()
        val releaseHeld = CompletableDeferred<Unit>()
        val fourthRefreshEntered = CompletableDeferred<Unit>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Success(JsonObject(emptyMap()))

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                readBody(request.body)
                if (request.method == "group.refresh") {
                    val current = activeActors.incrementAndGet()
                    if (current == 3) threeHeld.complete(Unit)
                    if (request.operationId == "refresh-4") fourthRefreshEntered.complete(Unit)
                    try {
                        releaseHeld.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                CoreResult.Success(secretReply())
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val held = List(3) { idx ->
            async(Dispatchers.Default) {
                transport.executeSecret(
                    SecretRequest(
                        "group.refresh",
                        "group",
                        "acct-a",
                        "refresh-$idx",
                        SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                    )
                )
            }
        }
        withTimeout(3_000L) { threeHeld.await() }

        // Positive control: group.history (Core MethodRoute::Reader) bypasses Semaphore(3) immediately.
        val historyRes = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest(
                    "group.history",
                    "group",
                    "acct-a",
                    "history-1",
                    SecretBody.publicJson("group.history", buildJsonObject { put("group_id", "g1") })
                )
            )
        }
        assertTrue("group.history must bypass Actor Semaphore(3)", historyRes is CoreResult.Success)
        (historyRes as CoreResult.Success).value.close()

        // Negative control: a 4th group.refresh (Core MethodRoute::Actor) still waits on Semaphore(3).
        val fourthRefresh = async(Dispatchers.Default) {
            transport.executeSecret(
                SecretRequest(
                    "group.refresh",
                    "group",
                    "acct-a",
                    "refresh-4",
                    SecretBody.publicJson("group.refresh", buildJsonObject { put("group_id", "g1") })
                )
            )
        }
        delay(80L)
        assertFalse("group.refresh must stay queued behind saturated Actor permits", fourthRefreshEntered.isCompleted)
        assertFalse(fourthRefresh.isCompleted)

        releaseHeld.complete(Unit)
        assertTrue(held.awaitAll().all { it is CoreResult.Success })
        assertTrue(withTimeout(2_000L) { fourthRefresh.await() } is CoreResult.Success)
        assertTrue(fourthRefreshEntered.isCompleted)
    }

    @Test fun readReceiptAndGroupMarkReadBypassActorSemaphoreWhileAvatarGetRemainsThrottled() = runBlocking {
        val activeActors = AtomicInteger(0)
        val threeHeld = CompletableDeferred<Unit>()
        val releaseHeld = CompletableDeferred<Unit>()
        val fourthAvatarEntered = CompletableDeferred<Unit>()

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Success(JsonObject(emptyMap()))

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
                readBody(request.body)
                if (request.method == "group.avatar.get") {
                    val current = activeActors.incrementAndGet()
                    if (current == 3) threeHeld.complete(Unit)
                    if (request.operationId == "avatar-4") fourthAvatarEntered.complete(Unit)
                    try {
                        releaseHeld.await()
                    } finally {
                        activeActors.decrementAndGet()
                    }
                }
                CoreResult.Success(secretReply())
            } finally {
                request.body.close()
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val held = List(3) { idx ->
            async(Dispatchers.Default) {
                transport.executeSecret(
                    SecretRequest(
                        "group.avatar.get",
                        "group",
                        "acct-a",
                        "avatar-$idx",
                        SecretBody.publicJson("group.avatar.get", buildJsonObject { put("group_id", "g1") })
                    )
                )
            }
        }
        withTimeout(3_000L) { threeHeld.await() }

        // Positive controls: message.receipt.read and group.mark_read bypass saturated Semaphore(3) immediately.
        val dmRead = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest(
                    "message.receipt.read",
                    "conversation",
                    "acct-a",
                    "dm-read-1",
                    SecretBody.fields {
                        publicText("conversation_id", "dm:bot")
                        publicText("message_id", "m-tail")
                        publicText("reader_id", "dev-1")
                    }
                )
            )
        }
        assertTrue("message.receipt.read must bypass Actor Semaphore(3)", dmRead is CoreResult.Success)
        (dmRead as CoreResult.Success).value.close()

        val groupRead = withTimeout(2_000L) {
            transport.executeSecret(
                SecretRequest(
                    "group.mark_read",
                    "group",
                    "acct-a",
                    "grp-read-1",
                    SecretBody.fields {
                        publicText("group_id", "g1")
                        publicUnsigned("log_seq", 272uL)
                    }
                )
            )
        }
        assertTrue("group.mark_read must bypass Actor Semaphore(3)", groupRead is CoreResult.Success)
        (groupRead as CoreResult.Success).value.close()

        // Negative control: a 4th group.avatar.get still waits on Semaphore(3).
        val fourthAvatar = async(Dispatchers.Default) {
            transport.executeSecret(
                SecretRequest(
                    "group.avatar.get",
                    "group",
                    "acct-a",
                    "avatar-4",
                    SecretBody.publicJson("group.avatar.get", buildJsonObject { put("group_id", "g1") })
                )
            )
        }
        delay(80L)
        assertFalse("group.avatar.get must stay queued behind saturated Actor permits", fourthAvatarEntered.isCompleted)

        releaseHeld.complete(Unit)
        assertTrue(held.awaitAll().all { it is CoreResult.Success })
        assertTrue(withTimeout(2_000L) { fourthAvatar.await() } is CoreResult.Success)
        assertTrue(fourthAvatarEntered.isCompleted)
    }

    @Test fun round21UserMutationsAndCallMediaBypassSaturatedAccountPermitsWhileNonBypassQueues() = runBlocking {
        val threeHeld = CompletableDeferred<Unit>()
        val releaseHeld = CompletableDeferred<Unit>()
        val queuedFourthEntered = CompletableDeferred<Unit>()
        val heldCount = AtomicInteger(0)

        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
                if (request.method == "group.avatar.get") {
                    val n = heldCount.incrementAndGet()
                    if (n == 3) threeHeld.complete(Unit)
                    if (n == 4) queuedFourthEntered.complete(Unit)
                    releaseHeld.await()
                }
                return CoreResult.Success(JsonObject(emptyMap()))
            }

            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                return try {
                    readBody(request.body)
                    if (request.method == "group.avatar.get") {
                        val n = heldCount.incrementAndGet()
                        if (n == 3) threeHeld.complete(Unit)
                        if (n == 4) queuedFourthEntered.complete(Unit)
                        releaseHeld.await()
                    }
                    CoreResult.Success(secretReply())
                } finally {
                    request.body.close()
                }
            }

            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()
        }

        val transport = ThrottledRepositoryTransport(inner, maxConcurrentPerAccount = 3, delayFn = {})
        val saturating = List(3) { idx ->
            async(Dispatchers.Default) {
                transport.execute(
                    CoreRequest("group.avatar.get", "group", "acct-r21", "hold-$idx", buildJsonObject { put("group_id", "g1") })
                )
            }
        }
        withTimeout(3_000L) { threeHeld.await() }

        val r21BypassMethods = listOf(
            "conversation.archive",
            "conversation.hide",
            "conversation.pin",
            "conversation.purge",
            "conversation.save_to_notepad",
            "conversation.transcribe_voice",
            "group.archive",
            "group.hide",
            "group.pin",
            "group.purge",
            "group.avatar.set",
            "group.avatar.clear",
            "group.settings.set",
            "agent.approval.decide",
            "call.invite",
            "call.answer",
            "call.reject",
            "call.hangup",
            "call.media.open",
            "call.media.set_muted",
            "call.media.set_video",
            "call.media.audio_route",
            "call.media.audio_active",
            "call.media.close"
        )
        for (method in r21BypassMethods) {
            assertTrue("$method must be registered in PRIORITY_BYPASS_METHODS", method in ThrottledRepositoryTransport.PRIORITY_BYPASS_METHODS)
            val res = withTimeout(1_500L) {
                transport.execute(
                    CoreRequest(method, "conversation", "acct-r21", "bypass-$method", JsonObject(emptyMap()))
                )
            }
            assertTrue("$method must bypass saturated Semaphore(3)", res is CoreResult.Success)
        }

        // Negative control: non-bypass Actor method remains queued behind saturated Semaphore(3).
        val queuedFourth = async(Dispatchers.Default) {
            transport.execute(
                CoreRequest("group.avatar.get", "group", "acct-r21", "hold-4", buildJsonObject { put("group_id", "g1") })
            )
        }
        delay(80L)
        assertFalse("non-bypass method must remain queued behind saturated Semaphore(3)", queuedFourthEntered.isCompleted)

        releaseHeld.complete(Unit)
        assertTrue(saturating.awaitAll().all { it is CoreResult.Success })
        assertTrue(withTimeout(2_000L) { queuedFourth.await() } is CoreResult.Success)
        assertTrue(queuedFourthEntered.isCompleted)
    }
}
