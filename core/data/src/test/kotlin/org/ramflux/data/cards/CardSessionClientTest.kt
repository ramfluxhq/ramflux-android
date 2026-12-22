// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data.cards

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.RepositoryTransport
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.Effect
import org.ramflux.sdk.SdkMethodPolicy
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretBytes
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SubscriptionFilter

/** Verifies every `card.session.*` call obeys `SdkMethodPolicy` and travels over `executeSecret`. */
class CardSessionClientTest {
    private class PolicyEnforcingTransport : RepositoryTransport {
        val plainCalls = ArrayList<String>()
        val secretCalls = ArrayList<String>()
        val requestBodies = LinkedHashMap<String, JsonObject>()
        val issuedReplies = ArrayList<SecretReply>()

        override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
            val policy = SdkMethodPolicy.methods[request.method]
            if (policy?.confidential == true) {
                return CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), request.operationId)
            }
            if (policy == null) {
                return CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE), request.operationId)
            }
            plainCalls += request.method
            return CoreResult.Success(JsonObject(emptyMap()))
        }

        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
            if (SdkMethodPolicy.methods[request.method] == null) {
                CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE), request.operationId)
            } else {
                val body = Json.parseToJsonElement(String(readBody(request.body))).jsonObject
                secretCalls += request.method
                requestBodies[request.method] = body
                val resultName = when (request.method) {
                    "card.session.open" -> "opened"
                    "card.session.update" -> "updated"
                    "card.session.present" -> "presented"
                    "card.session.suspend" -> "suspended"
                    "card.session.resume" -> "resumed"
                    "card.session.dispose" -> "disposed"
                    "card.session.event" -> "edited"
                    "card.session.slot" -> "opened"
                    "card.session.submit" -> "submitted"
                    else -> "ok"
                }
                val reply = secretReply(
                    buildJsonObject {
                        put("result", resultName)
                        put("session", 7L)
                        put("render_allowed", true)
                        put("fallback_text", "fallback")
                    }
                )
                issuedReplies += reply
                CoreResult.Success(reply)
            }
        } finally {
            request.body.close()
        }

        override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = emptyFlow()

        private fun readBody(body: SecretBody): ByteArray {
            val field = SecretBody::class.java.getDeclaredField("storage").apply { isAccessible = true }
            return (field.get(body) as SecretBytes).useOnce { it.copyOf() }
        }

        private fun secretReply(row: JsonObject): SecretReply {
            val constructor = SecretReply::class.java.getDeclaredConstructor(SecretBytes::class.java).apply { isAccessible = true }
            return constructor.newInstance(SecretBytes.take(row.toString().toByteArray(Charsets.UTF_8)))
        }
    }

    @Test
    fun allNineCardSessionMethodsSucceedThroughPolicyEnforcingTransportViaExecuteSecret() = runTest {
        val transport = PolicyEnforcingTransport()
        val client = CardSessionClient(transport)
        val token = buildJsonObject {
            put("session", 7L)
            put("signedVersion", 1L)
            put("editSeq", 0L)
            put("treeVersion", 1L)
            put("key", "btn")
        }

        val calls = listOf(
            "card.session.open" to client.open("acct-1", "surface-ref-1", "en", true),
            "card.session.update" to client.update("acct-1", 7L),
            "card.session.present" to client.present("acct-1", 7L, "ja", false),
            "card.session.suspend" to client.suspendSession("acct-1", 7L),
            "card.session.resume" to client.resume("acct-1", 7L),
            "card.session.dispose" to client.dispose("acct-1", 7L),
            "card.session.event" to client.event("acct-1", 7L, token, CardEvent.Activate),
            "card.session.slot" to client.slot("acct-1", 7L, token, "slot-1", "req-1", CardSlotOutcome.CONFIRM),
            "card.session.submit" to client.submit("acct-1", 7L)
        )

        val expectedMethods = calls.map { it.first }
        for ((method, call) in calls) {
            assertTrue("Policy must mark $method confidential", SdkMethodPolicy.methods[method]?.confidential == true)
            assertTrue("$method must succeed via executeSecret, got $call", call is CardCall.Replied)
        }
        assertEquals(emptyList<String>(), transport.plainCalls)
        assertEquals(expectedMethods, transport.secretCalls)

        // Spot-check key wire fields carried through SecretRequest.
        val openBody = transport.requestBodies.getValue("card.session.open")
        assertEquals("surface-ref-1", (openBody["surface_ref"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("en", (openBody["locale"] as? JsonPrimitive)?.contentOrNull)
        assertEquals(true, (openBody["dark"] as? JsonPrimitive)?.booleanOrNull)
        val presentBody = transport.requestBodies.getValue("card.session.present")
        assertEquals(7L, (presentBody["session"] as? JsonPrimitive)?.longOrNull)
        assertEquals("ja", (presentBody["locale"] as? JsonPrimitive)?.contentOrNull)
        assertEquals(false, (presentBody["dark"] as? JsonPrimitive)?.booleanOrNull)

        // Every SecretReply handed to CardSessionClient must be consumed and wiped.
        assertEquals(9, transport.issuedReplies.size)
        for (reply in transport.issuedReplies) {
            val consumed = runCatching { reply.useOnce { it.size } }.exceptionOrNull()
            assertTrue("SecretReply must be consumed once and wiped", consumed is IllegalStateException)
        }
    }

    @Test
    fun negativeControlDirectPlainExecuteOnCardSessionOpenReturnsInvalidArgument() = runTest {
        val transport = PolicyEnforcingTransport()
        val result = transport.execute(
            CoreRequest(
                method = "card.session.open",
                sdkApi = CardSessionClient.SDK_API,
                accountId = "acct-1",
                operationId = "op-neg",
                body = buildJsonObject {
                    put("surface_ref", "surface-ref-1")
                    put("locale", "en")
                    put("dark", false)
                },
                deadlineUnixMs = 0L
            )
        )
        assertTrue(result is CoreResult.Failure)
        val failure = result as CoreResult.Failure
        assertEquals(CoreError.InvalidArgument(Effect.NONE), failure.error)
        assertEquals("op-neg", failure.operationId)
        assertEquals(emptyList<String>(), transport.plainCalls)
    }

    @Test
    fun oversizedCardSessionBodyIsRefusedLocallyBeforeReachingTransport() = runTest {
        val transport = PolicyEnforcingTransport()
        val client = CardSessionClient(transport)
        val hugeRef = "x".repeat(CardSessionClient.MAX_BODY + 64)
        val result = client.open("acct-1", hugeRef, "en", false)
        assertTrue(result is CardCall.Failed)
        assertEquals(CardSessionClient.LIMIT_CODE, (result as CardCall.Failed).problem.code)
        assertEquals(emptyList<String>(), transport.secretCalls)
        assertEquals(emptyList<String>(), transport.plainCalls)
    }
}
