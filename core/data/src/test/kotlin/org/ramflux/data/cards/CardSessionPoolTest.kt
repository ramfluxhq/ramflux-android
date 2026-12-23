// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data.cards

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.ClientResult
import org.ramflux.data.RepositoryTransport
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

class CardSessionPoolTest {
    /** A bus that answers the card calls the pool makes. [suspendFails] makes suspend fail as it does once the account closed. */
    private class FakeBus(
        var suspendFails: Boolean = false,
        var suspendError: CoreError? = null,
        var suspendGate: CompletableDeferred<Unit>? = null,
        var resumeFails: CoreError? = null,
        var presentFails: CoreError? = null,
        var secretReplyFor: ((String) -> String?)? = null,
    ) : RepositoryTransport {
        var opens = 0
        var presentCalls = 0
        val suspends = ArrayList<Long>()
        val disposes = ArrayList<Long>()
        var secretCalls = 0
        private var next = 1L

        override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
            if (SdkMethodPolicy.methods[request.method]?.confidential == true) {
                return CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), request.operationId)
            }
            return CoreResult.Failure(CoreError.Closed())
        }

        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
            val body = Json.parseToJsonElement(String(readBody(request.body))).jsonObject
            val session = (body["session"] as? JsonPrimitive)?.longOrNull ?: 0L
            when (request.method) {
                "card.session.open" -> {
                    opens++
                    CoreResult.Success(secret(reply("opened", next++)))
                }
                "card.session.resume" -> resumeFails?.let { CoreResult.Failure(it) } ?: CoreResult.Success(secret(reply("resumed", session)))
                "card.session.suspend" -> {
                    suspends += session
                    suspendGate?.await()
                    val configuredError = suspendError
                    when {
                        configuredError != null -> CoreResult.Failure(configuredError)
                        suspendFails -> CoreResult.Failure(CoreError.Closed())
                        else -> CoreResult.Success(
                            secret(JsonObject(mapOf("result" to JsonPrimitive("suspended"), "render_allowed" to JsonPrimitive(true))))
                        )
                    }
                }
                "card.session.dispose" -> {
                    disposes += session
                    CoreResult.Success(secret(JsonObject(mapOf("result" to JsonPrimitive("disposed")))))
                }
                "card.session.present" -> {
                    presentCalls++
                    presentFails?.let { CoreResult.Failure(it) } ?: CoreResult.Success(secret(reply("presented", session)))
                }
                "card.session.event", "card.session.slot", "card.session.submit" -> {
                    secretCalls++
                    val raw = secretReplyFor?.invoke(request.method) ?: return CoreResult.Failure(CoreError.Closed())
                    CoreResult.Success(secret(raw))
                }
                else -> CoreResult.Failure(CoreError.Closed())
            }
        } finally {
            request.body.close()
        }

        override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()

        private fun readBody(body: SecretBody): ByteArray {
            val field = SecretBody::class.java.getDeclaredField("storage").apply { isAccessible = true }
            return (field.get(body) as SecretBytes).useOnce { it.copyOf() }
        }

        private fun secret(row: JsonObject): SecretReply = secret(row.toString())

        private fun secret(raw: String): SecretReply {
            val constructor = SecretReply::class.java.getDeclaredConstructor(SecretBytes::class.java).apply { isAccessible = true }
            return constructor.newInstance(SecretBytes.take(raw.toByteArray()))
        }
    }

    @Test fun peekingACardDoesNotMakeItMostRecentlyUsed() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        pool.show(ACCOUNT, "b")
        // Showing a card is a use: a is now more recent than b.
        pool.show(ACCOUNT, "a")
        // Reading the held states, as the timeline does for every card, must not count as a use.
        repeat(3) { pool.state(ACCOUNT, "b") }
        pool.show(ACCOUNT, "c")
        assertEquals(listOf(2L), bus.suspends)
        assertEquals(false, pool.state(ACCOUNT, "b")?.resumed)
        assertEquals(true, pool.state(ACCOUNT, "a")?.resumed)
    }

    @Test fun aFailedSuspendKeepsTheHeldTreeAndReopensOnForeground() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        bus.suspendFails = true
        pool.background()
        val held = pool.state(ACCOUNT, "a")
        assertNotNull(held?.tree)
        assertEquals(false, held?.resumed)
        assertEquals(CardLifecycle.SUSPENDED, held?.lifecycle)
        bus.suspendFails = false
        pool.foreground()
        assertEquals(2, bus.opens)
        assertEquals(true, pool.state(ACCOUNT, "a")?.resumed)
    }

    @Test fun aTransientResumeFailureKeepsTheSessionAndTheDraft() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        pool.background()
        bus.resumeFails = CoreError.Closed()
        pool.foreground()
        assertEquals(1, bus.opens)
        assertNotNull(pool.state(ACCOUNT, "a")?.tree)
        bus.resumeFails = null
        pool.show(ACCOUNT, "a")
        assertEquals(1, bus.opens)
        assertEquals(true, pool.state(ACCOUNT, "a")?.resumed)
    }

    @Test fun reopeningAtTheMaximumDoesNotEvictAnUnrelatedCard() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        repeat(CardSessionPool.MAX_OPEN) { pool.show(ACCOUNT, "c$it") }
        // The last card loses its runtime handle on a failed suspend; showing it re-opens it in place at the maximum.
        bus.suspendFails = true
        pool.background()
        bus.suspendFails = false
        val last = "c${CardSessionPool.MAX_OPEN - 1}"
        pool.show(ACCOUNT, last)
        assertEquals(CardSessionPool.MAX_OPEN + 1, bus.opens)
        assertNotNull(pool.state(ACCOUNT, "c0"))
        assertEquals(true, pool.state(ACCOUNT, last)?.resumed)
    }

    @Test fun anEventFromAnOlderTreeIsDroppedBeforeItReachesTheRuntime() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        val held = pool.state(ACCOUNT, "a")?.tree
        assertNotNull(held)
        val stale = CardStamp(held!!.session, held.signedVersion, held.treeVersion + 1, held.editSeq)
        pool.event(ACCOUNT, "a", "root", CardEvent.Activate, stale)
        pool.event(ACCOUNT, "a", "root", CardEvent.Activate, CardStamp(held.session, held.signedVersion, held.treeVersion, held.editSeq + 1))
        assertEquals(0, bus.secretCalls)
        pool.event(ACCOUNT, "a", "root", CardEvent.Activate, held.stamp)
        assertEquals(1, bus.secretCalls)
    }

    // Core drops the sessions of a signed-out or removed account itself, so forgetting sends no dispose any more.
    @Test fun forgettingAnAccountDropsItsSlotsWithoutDisposingItsSessions() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        pool.show(ACCOUNT, "b")
        pool.show("other", "c")
        pool.forget(ACCOUNT)
        assertEquals(emptySet<Long>(), bus.disposes.toSet())
        assertEquals(null, pool.state(ACCOUNT, "a"))
        assertEquals(null, pool.state(ACCOUNT, "b"))
        assertNotNull(pool.state("other", "c"))
    }

    @Test fun aCardNodeNeverPrintsItsAttributes() {
        val node = CardNode("k", "c", "TextField", "card", null, emptyList(), null, buildJsonObject { put("value", "secret draft") }, emptyList())
        assertFalse(node.toString().contains("secret draft"))
    }

    @Test fun groupCardSubmitRefusalReturnsCardToReadyWithoutLosingTree() = runTest {
        val bus = FakeBus(
            secretReplyFor = { method ->
                if (method == "card.session.submit") {
                    """{"result":"refused","session":1,"render_allowed":true,"fallback_text":"fallback","reason":"card_session_refused"}"""
                } else {
                    null
                }
            },
        )
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "group-card")
        assertEquals(CardLifecycle.READY, pool.state(ACCOUNT, "group-card")?.lifecycle)

        val submitted = pool.submit(ACCOUNT, "group-card")
        assertTrue(submitted is ClientResult.Ready)
        val reply = (submitted as ClientResult.Ready).value
        assertEquals("refused", reply.result)
        assertEquals("card_session_refused", reply.reason)
        val after = pool.state(ACCOUNT, "group-card")
        assertEquals(CardLifecycle.READY, after?.lifecycle)
        assertNotNull(after?.tree)
        assertEquals(true, after?.resumed)
    }

    @Test fun presentSkipsUnchangedLookSendsWhenChangedAndPreservesStateOnFailure() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "card-1", locale = "en", dark = false)
        assertEquals(0, bus.presentCalls)

        // Calling present twice with the same locale/dark must issue ZERO redundant card.session.present RPCs.
        assertTrue(pool.present(ACCOUNT, "en", false) is ClientResult.Ready)
        assertTrue(pool.present(ACCOUNT, "en", false) is ClientResult.Ready)
        assertEquals(0, bus.presentCalls)

        // Sensitivity control: changing dark mode MUST issue card.session.present.
        assertTrue(pool.present(ACCOUNT, "en", true) is ClientResult.Ready)
        assertEquals(1, bus.presentCalls)
        // Repeating the newly applied look again skips the RPC.
        assertTrue(pool.present(ACCOUNT, "en", true) is ClientResult.Ready)
        assertEquals(1, bus.presentCalls)

        // State atomicity: a failed present must not advance cached locale/dark, so the retry still sends.
        bus.presentFails = CoreError.Native(15, Effect.NONE, statusName = "account_command_backpressure")
        assertTrue(pool.present(ACCOUNT, "zh-CN", true) is ClientResult.Failed)
        assertEquals(2, bus.presentCalls)
        bus.presentFails = null
        assertTrue(pool.present(ACCOUNT, "zh-CN", true) is ClientResult.Ready)
        assertEquals(3, bus.presentCalls)
        assertTrue(pool.present(ACCOUNT, "zh-CN", true) is ClientResult.Ready)
        assertEquals(3, bus.presentCalls)
    }

    @Test fun backgroundBackpressureSkipsDisposeStopsRemainingBusCallsAndReopensOnForeground() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        pool.show(ACCOUNT, "b")
        assertEquals(2, bus.opens)

        bus.suspendError = CoreError.Native(
            SdkStatus.RATE_LIMITED.code,
            Effect.NONE,
            statusName = "account_command_backpressure",
            reasonCode = "account_command_backpressure",
        )
        pool.background()

        // Must stop immediately after the first backpressure hit and never call blocking dispose.
        assertEquals(1, bus.suspends.size)
        assertTrue("background must never call synchronous dispose on backpressure", bus.disposes.isEmpty())
        for (ref in listOf("a", "b")) {
            val held = pool.state(ACCOUNT, ref)
            assertNotNull(held?.tree)
            assertEquals(false, held?.resumed)
            assertEquals(CardLifecycle.SUSPENDED, held?.lifecycle)
        }

        // Next foreground cleanly reopens BOTH cards because resumeOnForeground stayed armed.
        bus.suspendError = null
        pool.foreground()
        assertEquals(4, bus.opens)
        assertEquals(true, pool.state(ACCOUNT, "a")?.resumed)
        assertEquals(true, pool.state(ACCOUNT, "b")?.resumed)
    }

    @Test fun backgroundTimeoutBoundsHungSuspendSkipsDisposeAndPreservesTrees() = runTest {
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this, backgroundSuspendTimeoutMs = 100L)
        pool.show(ACCOUNT, "a")
        pool.show(ACCOUNT, "b")

        bus.suspendGate = CompletableDeferred()
        pool.background()

        // Only the first card entered suspend before the 100 ms budget fired; zero dispose calls.
        assertEquals(1, bus.suspends.size)
        assertTrue("background timeout must not call dispose", bus.disposes.isEmpty())
        for (ref in listOf("a", "b")) {
            val held = pool.state(ACCOUNT, ref)
            assertNotNull(held?.tree)
            assertEquals(false, held?.resumed)
            assertEquals(CardLifecycle.SUSPENDED, held?.lifecycle)
        }

        bus.suspendGate = null
        pool.foreground()
        assertEquals(4, bus.opens)
        assertEquals(true, pool.state(ACCOUNT, "a")?.resumed)
        assertEquals(true, pool.state(ACCOUNT, "b")?.resumed)
    }

    @Test fun backgroundTimeoutClosedAndSuspendedErrorsSkipDisposeAndStopRemainingCalls() = runTest {
        val errors = listOf(
            CoreError.Native(SdkStatus.TIMEOUT.code, Effect.UNKNOWN, statusName = "timeout"),
            CoreError.Native(SdkStatus.CLOSED.code, Effect.NONE, statusName = "closed"),
            CoreError.Native(SdkStatus.SUSPENDED.code, Effect.NONE, statusName = "suspended"),
        )
        for (error in errors) {
            val bus = FakeBus()
            val pool = CardSessionPool(bus, scope = this)
            pool.show(ACCOUNT, "a")
            pool.show(ACCOUNT, "b")
            bus.suspendError = error
            pool.background()
            assertEquals("must stop remaining suspend calls for $error", 1, bus.suspends.size)
            assertTrue("must never dispose on $error", bus.disposes.isEmpty())
            assertEquals(false, pool.state(ACCOUNT, "a")?.resumed)
            assertEquals(false, pool.state(ACCOUNT, "b")?.resumed)
        }
    }

    @Test fun negativeControlForegroundEvictionDisposesOnNonTransportErrorButNotOnBackpressure() = runTest {
        // 1. Non-backpressure/non-timeout/non-closed failure during foreground LRU eviction STILL disposes best effort.
        val bus = FakeBus()
        val pool = CardSessionPool(bus, scope = this)
        pool.show(ACCOUNT, "a")
        pool.show(ACCOUNT, "b")
        bus.suspendError = CoreError.Native(SdkStatus.INTERNAL.code, Effect.NONE, statusName = "internal")
        pool.show(ACCOUNT, "c")
        assertEquals(listOf(1L), bus.suspends)
        assertEquals(listOf(1L), bus.disposes)
        assertEquals(false, pool.state(ACCOUNT, "a")?.resumed)
        assertEquals(true, pool.state(ACCOUNT, "c")?.resumed)

        // 2. Backpressure during foreground LRU eviction skips blocking dispose and forgets handle cleanly.
        val bpBus = FakeBus()
        val bpPool = CardSessionPool(bpBus, scope = this)
        bpPool.show(ACCOUNT, "a")
        bpPool.show(ACCOUNT, "b")
        bpBus.suspendError = CoreError.Native(
            SdkStatus.RATE_LIMITED.code,
            Effect.NONE,
            statusName = "account_command_backpressure",
            reasonCode = "account_command_backpressure",
        )
        bpPool.show(ACCOUNT, "c")
        assertEquals(listOf(1L), bpBus.suspends)
        assertTrue("foreground eviction must not block on dispose under backpressure", bpBus.disposes.isEmpty())
        assertEquals(false, bpPool.state(ACCOUNT, "a")?.resumed)
        assertEquals(true, bpPool.state(ACCOUNT, "c")?.resumed)
    }

    private companion object {
        const val ACCOUNT = "acct"

        fun reply(result: String, session: Long) = buildJsonObject {
            put("result", result)
            put("session", session)
            put("render_allowed", true)
            put("fallback_text", "fallback")
            put("batch", batch(session))
        }

        /** A one-node tree: a root upsert at version 1, applied to the empty tree. */
        fun batch(session: Long) = buildJsonObject {
            put("schema", CardTree.SCHEMA)
            put("session", session)
            put("previous_version", 0)
            put("version", 1)
            put("signed_version", 1)
            put("signed_hash", "hash")
            put("edit_seq", 0)
            put("mutations", buildJsonArray {
                add(buildJsonObject {
                    put("op", "upsert")
                    put("parent", JsonNull)
                    put("index", 0)
                    put("node", buildJsonObject {
                        put("key", "root")
                        put("component_id", "card")
                        put("kind", "Column")
                        put("scope", "card")
                        put("parent_key", JsonNull)
                        put("source_instance", JsonArray(emptyList()))
                        put("attrs", JsonObject(emptyMap()))
                    })
                })
            })
            put("host_slots", JsonArray(emptyList()))
            put("locale", "en")
            put("format_locale", "en-US")
            put("direction", "ltr")
        }
    }
}
