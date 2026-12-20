// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagMetadataTest {
    @Test fun diagMethodsRequireSecretExecutionAndRefusePublicExecuteAndPublicJson() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content.orEmpty()
                val body = when (method) {
                    "diag.snapshot" -> buildJsonObject {
                        put("process", "android")
                        put("level", "debug")
                        put("files", 1)
                    }
                    "diag.export" -> buildJsonObject {
                        put("files", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("diag/client.ndjson")) })
                        put("errors", buildJsonArray {})
                    }
                    else -> JsonObject(emptyMap())
                }
                buildJsonObject {
                    put("code", 0)
                    put("response", buildJsonObject { put("ok", true); put("method", method); put("body", body) })
                }
            }
        }
        val client = (
            CoreClient.open(abi, "/test/diag-policy", "a".repeat(64), StandardTestDispatcher(testScheduler))
                as CoreResult.Success
            ).value
        try {
            // Negative control: policy marks diag.* secretInput=true, so public execute and publicJson must refuse.
            val refused = client.execute(CoreRequest("diag.snapshot", "diag", null, null, JsonObject(emptyMap())))
            assertTrue(refused is CoreResult.Failure && refused.error is CoreError.InvalidArgument)
            assertTrue(runCatching { SecretBody.publicJson("diag.export", JsonObject(emptyMap())) }.isFailure)

            // Positive path: SecretBody.fields {} through executeSecret succeeds and decodes via DiagMetadataReader.
            val snapReply = client.executeSecret(SecretRequest("diag.snapshot", "diag", null, null, SecretBody.fields {}))
            val snap = (DiagMetadataReader.diagJson((snapReply as CoreResult.Success).value) as CoreResult.Success).value
            assertEquals("android", snap["process"]?.jsonPrimitive?.content)

            val expReply = client.executeSecret(SecretRequest("diag.export", "diag", null, null, SecretBody.fields {}))
            val exp = (DiagMetadataReader.diagJson((expReply as CoreResult.Success).value) as CoreResult.Success).value
            assertEquals(1, (exp["files"] as kotlinx.serialization.json.JsonArray).size)
        } finally {
            client.close()
        }
    }

    @Test fun accountNetworkingSummaryExtractsOnlyAllowlistAndStripsAllSensitiveFields() {
        val rawStatus = buildJsonObject {
            put("account_id", "CANARY_ACCOUNT_ID")
            put("local_account_id", "CANARY_LOCAL_ACCOUNT_ID")
            put("principal_id", "CANARY_PRINCIPAL_ID")
            put("principal_commitment", "CANARY_PRINCIPAL_COMMITMENT")
            put("custodian_account_id", "CANARY_CUSTODIAN_ID")
            put("display_name", "CANARY_DISPLAY_NAME")
            put("username", "CANARY_USERNAME")
            put("target_delivery_id", "CANARY_TARGET_DELIVERY_ID")
            put("device_id", "CANARY_DEVICE_ID")
            put("session_id", "CANARY_SESSION_ID")
            put("contacts", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("CANARY_CONTACT")) })
            put("messages", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("CANARY_MESSAGE")) })
            put("keys", "CANARY_PRIVATE_KEY")
            put("networking", "live")
            put("active_transport_kind", "quic")
            put("session_delivery_mode", "push")
            put(
                "networking_snapshot",
                buildJsonObject {
                    put("state", "live")
                    put("phase", "live")
                    put("generation", 7)
                    put("attempt", 2)
                    put("last_reason", "timeout")
                    put("session_id", "CANARY_NESTED_SESSION_ID")
                    put(
                        "cause",
                        buildJsonObject {
                            put("kind", "node_busy")
                            put("retry_after_ms", 1500)
                            put("code", "busy")
                            put("account_id", "CANARY_CAUSE_ACCOUNT_ID")
                            put(
                                "capacity",
                                buildJsonObject {
                                    put("scope", "node_capacity")
                                    put("resets_at_unix", 1766220000)
                                    put("secret", "CANARY_CAPACITY_SECRET")
                                }
                            )
                        }
                    )
                    put("retry_after_ms", 1500)
                    put("gateway_writer_busy", false)
                    put(
                        "receive",
                        buildJsonObject {
                            put("mode", "push")
                            put("committed_cursor", 42)
                            put("live_sessions", 3)
                            put("catch_up_passes", 4)
                            put("catch_ups_total", 5)
                            put("resume_requests", 6)
                            put("deliver_frames", 12)
                            put("inbox_gaps_total", 1)
                            put("inbox_resets_total", 0)
                            put("held_entries", 2)
                            put("held_evicted_total", 0)
                            put("ack_intents_pending", 1)
                            put("legacy_unverified_total", 0)
                            put("paused_reason", JsonNull)
                            put("incarnation", "CANARY_RAW_INCARNATION")
                            put("incarnation_unverified", 1)
                            put("fallback_clock_unverified", true)
                            put("last_acked_seq", 99)
                        }
                    )
                }
            )
        }.toString().toByteArray(Charsets.UTF_8)

        val reply = SecretReply(SecretBytes.take(rawStatus))
        val result = DiagMetadataReader.accountNetworkingSummary(reply)
        assertTrue(result is CoreResult.Success)
        val summary = (result as CoreResult.Success).value
        val serialized = summary.toString()

        // Negative controls: ZERO sensitive values or keys survive sanitization.
        assertFalse(serialized.contains("CANARY_"))
        for (forbiddenKey in listOf(
            "\"account_id\"",
            "\"local_account_id\"",
            "\"principal_id\"",
            "\"principal_commitment\"",
            "\"custodian_account_id\"",
            "\"display_name\"",
            "\"username\"",
            "\"target_delivery_id\"",
            "\"device_id\"",
            "\"session_id\"",
            "\"incarnation\":",
            "\"contacts\"",
            "\"messages\"",
            "\"keys\"",
            "\"secret\"",
            "\"last_acked_seq\""
        )) {
            assertFalse("forbidden key leaked: $forbiddenKey", serialized.contains(forbiddenKey))
        }

        // Positive controls: EVERY allowlisted field is preserved accurately.
        assertEquals("live", summary["networking"]?.jsonPrimitive?.content)
        assertEquals("quic", summary["active_transport_kind"]?.jsonPrimitive?.content)
        assertEquals("push", summary["session_delivery_mode"]?.jsonPrimitive?.content)

        val snapshot = summary["networking_snapshot"]!!.jsonObject
        assertEquals("live", snapshot["state"]?.jsonPrimitive?.content)
        assertEquals("live", snapshot["phase"]?.jsonPrimitive?.content)
        assertEquals(7L, snapshot["generation"]?.jsonPrimitive?.long)
        assertEquals(2L, snapshot["attempt"]?.jsonPrimitive?.long)
        assertEquals("timeout", snapshot["last_reason"]?.jsonPrimitive?.content)
        assertEquals(1500L, snapshot["retry_after_ms"]?.jsonPrimitive?.long)
        assertFalse(snapshot["gateway_writer_busy"]!!.jsonPrimitive.boolean)
        val cause = snapshot["cause"]!!.jsonObject
        assertEquals("node_busy", cause["kind"]?.jsonPrimitive?.content)
        assertEquals(1500L, cause["retry_after_ms"]?.jsonPrimitive?.long)
        assertEquals("busy", cause["code"]?.jsonPrimitive?.content)
        assertEquals("node_capacity", cause["capacity"]!!.jsonObject["scope"]?.jsonPrimitive?.content)
        assertEquals(1766220000L, cause["capacity"]!!.jsonObject["resets_at_unix"]?.jsonPrimitive?.long)

        val receive = snapshot["receive"]!!.jsonObject
        assertEquals("push", receive["mode"]?.jsonPrimitive?.content)
        assertEquals(42L, receive["committed_cursor"]?.jsonPrimitive?.long)
        assertEquals(3L, receive["live_sessions"]?.jsonPrimitive?.long)
        assertEquals(4L, receive["catch_up_passes"]?.jsonPrimitive?.long)
        assertEquals(5L, receive["catch_ups_total"]?.jsonPrimitive?.long)
        assertEquals(6L, receive["resume_requests"]?.jsonPrimitive?.long)
        assertEquals(12L, receive["deliver_frames"]?.jsonPrimitive?.long)
        assertEquals(1L, receive["inbox_gaps_total"]?.jsonPrimitive?.long)
        assertEquals(0L, receive["inbox_resets_total"]?.jsonPrimitive?.long)
        assertEquals(2L, receive["held_entries"]?.jsonPrimitive?.long)
        assertEquals(0L, receive["held_evicted_total"]?.jsonPrimitive?.long)
        assertEquals(1L, receive["ack_intents_pending"]?.jsonPrimitive?.long)
        assertEquals(0L, receive["legacy_unverified_total"]?.jsonPrimitive?.long)
        assertEquals(JsonNull, receive["paused_reason"])
        assertEquals(1L, receive["incarnation_unverified"]?.jsonPrimitive?.long)
        assertTrue(receive["fallback_clock_unverified"]!!.jsonPrimitive.boolean)
        assertNull(receive["incarnation"])
        // Ensure valid JSON round-trip.
        assertEquals(summary, Json.parseToJsonElement(serialized).jsonObject)
    }
}
