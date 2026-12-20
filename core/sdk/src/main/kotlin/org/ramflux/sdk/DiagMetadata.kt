// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject

/**
 * Bounded, zero-PII readers for `diag.snapshot`, `diag.export`, and sanitized networking/receive
 * telemetry extracted from `account.status` via [ByteJson] without allocating immutable strings for
 * sensitive account fields.
 */
object DiagMetadataReader {
    /** Parses a non-secret `diag.snapshot` or `diag.export` reply body into a bounded [JsonObject]. */
    fun diagJson(reply: SecretReply): CoreResult<JsonObject> = try {
        reply.useOnce { raw ->
            val parsed = BoundedJson.parseObject(raw) ?: throw IllegalArgumentException("expected json object")
            CoreResult.Success(parsed)
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    /**
     * Extracts strictly allowlisted networking and receive counters from an `account.status` reply.
     *
     * Never decodes or emits `account_id`, `local_account_id`, `principal_id`, `principal_commitment`,
     * `custodian_account_id`, `display_name`, `username`, `target_delivery_id`, `device_id`,
     * `session_id`, raw `incarnation`, contacts, messages, or keys.
     */
    fun accountNetworkingSummary(reply: SecretReply): CoreResult<JsonObject> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val root = fields.root
            require(root.kind == 123)
            val summary = buildJsonObject {
                putOptionalText(fields, root, "networking")
                putOptionalText(fields, root, "active_transport_kind")
                putOptionalText(fields, root, "session_delivery_mode")
                fields.field(root, "networking_snapshot")?.let { snapshotNode ->
                    when (snapshotNode.kind) {
                        110 -> put("networking_snapshot", JsonNull)
                        123 -> put("networking_snapshot", extractNetworkingSnapshot(fields, snapshotNode))
                        else -> throw IllegalArgumentException("invalid networking_snapshot")
                    }
                }
            }
            CoreResult.Success(summary)
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    private fun extractNetworkingSnapshot(fields: DisplayFields, snapshot: ByteJson.Node): JsonObject = buildJsonObject {
        putOptionalText(fields, snapshot, "state")
        putOptionalText(fields, snapshot, "phase")
        putOptionalUnsigned(fields, snapshot, "generation")
        putOptionalUnsigned(fields, snapshot, "attempt")
        putOptionalText(fields, snapshot, "last_reason")
        fields.field(snapshot, "cause")?.let { causeNode ->
            put("cause", extractCause(fields, snapshot, causeNode))
        }
        putOptionalUnsigned(fields, snapshot, "retry_after_ms")
        putOptionalBoolean(fields, snapshot, "gateway_writer_busy")
        fields.field(snapshot, "receive")?.let { receiveNode ->
            when (receiveNode.kind) {
                110 -> put("receive", JsonNull)
                123 -> put("receive", extractReceive(fields, receiveNode))
                else -> throw IllegalArgumentException("invalid receive")
            }
        }
    }

    private fun extractCause(fields: DisplayFields, parent: ByteJson.Node, node: ByteJson.Node): JsonElement = when (node.kind) {
        110 -> JsonNull
        34 -> JsonPrimitive(requireNotNull(fields.text(parent, "cause", required = false)))
        123 -> buildJsonObject {
            putOptionalText(fields, node, "kind")
            putOptionalUnsigned(fields, node, "retry_after_ms")
            putOptionalText(fields, node, "code")
            fields.field(node, "capacity")?.let { capacityNode ->
                when (capacityNode.kind) {
                    110 -> put("capacity", JsonNull)
                    34 -> put("capacity", JsonPrimitive(requireNotNull(fields.text(node, "capacity", required = false))))
                    123 -> put(
                        "capacity",
                        buildJsonObject {
                            putOptionalText(fields, capacityNode, "scope")
                            putOptionalUnsigned(fields, capacityNode, "resets_at_unix")
                        }
                    )
                    else -> throw IllegalArgumentException("invalid cause.capacity")
                }
            }
        }
        else -> throw IllegalArgumentException("invalid cause")
    }

    private fun extractReceive(fields: DisplayFields, receive: ByteJson.Node): JsonObject = buildJsonObject {
        putOptionalText(fields, receive, "mode")
        putOptionalUnsigned(fields, receive, "committed_cursor")
        putOptionalUnsigned(fields, receive, "live_sessions")
        putOptionalUnsigned(fields, receive, "catch_up_passes")
        putOptionalUnsigned(fields, receive, "catch_ups_total")
        putOptionalUnsigned(fields, receive, "resume_requests")
        putOptionalUnsigned(fields, receive, "deliver_frames")
        putOptionalUnsigned(fields, receive, "inbox_gaps_total")
        putOptionalUnsigned(fields, receive, "inbox_resets_total")
        putOptionalUnsigned(fields, receive, "held_entries")
        putOptionalUnsigned(fields, receive, "held_evicted_total")
        putOptionalUnsigned(fields, receive, "ack_intents_pending")
        putOptionalUnsigned(fields, receive, "legacy_unverified_total")
        putOptionalText(fields, receive, "paused_reason")
        putOptionalUnsigned(fields, receive, "incarnation_unverified")
        putOptionalBoolean(fields, receive, "fallback_clock_unverified")
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putOptionalText(
        fields: DisplayFields,
        parent: ByteJson.Node,
        key: String
    ) {
        val node = fields.field(parent, key) ?: return
        when (node.kind) {
            110 -> put(key, JsonNull)
            34 -> put(key, JsonPrimitive(requireNotNull(fields.text(parent, key, required = false))))
            else -> throw IllegalArgumentException("invalid text field $key")
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putOptionalBoolean(
        fields: DisplayFields,
        parent: ByteJson.Node,
        key: String
    ) {
        val node = fields.field(parent, key) ?: return
        when (node.kind) {
            110 -> put(key, JsonNull)
            116 -> put(key, JsonPrimitive(true))
            102 -> put(key, JsonPrimitive(false))
            else -> throw IllegalArgumentException("invalid boolean field $key")
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun kotlinx.serialization.json.JsonObjectBuilder.putOptionalUnsigned(
        fields: DisplayFields,
        parent: ByteJson.Node,
        key: String
    ) {
        val node = fields.field(parent, key) ?: return
        if (node.kind == 110) {
            put(key, JsonNull)
            return
        }
        val value = fields.unsigned(parent, key)
        put(key, if (value <= Long.MAX_VALUE.toULong()) JsonPrimitive(value.toLong()) else JsonUnquotedLiteral(value.toString()))
    }
}
