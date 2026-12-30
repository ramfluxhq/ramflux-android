// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

enum class PermissionDisplayKind { GRANT, APPROVAL, RECEIPT }
data class PermissionDisplay(val id: String, val reference: String, val kind: PermissionDisplayKind, val server: String?, val tool: String?,
    val status: String?, val expires: Long, val scope: String?, val revoked: Boolean?, val fullDelegation: Boolean?,
    val capabilities: List<String>, val registryHash: String?, val manifestHash: String?, val argumentsHash: String?,
    val decision: String?, val grant: String?, val conversation: String?, val task: String?, val step: String?,
    val openingRevision: ULong?, val requester: String?, val assignee: String?, val executor: String?, val delivery: String?, val reason: String?,
    /** An approval's `confirmation_mode`: `attended_local`, `remote_app` (needs an app-signed grant) or `task_requester`. */
    val confirmation: String? = null,
    /** Explicit terminal decision/outcome (`"approved"`, `"denied"`, or `"decided"`) when present on an approval row. */
    val decisionOutcome: String? = null) {
    override fun toString() = "PermissionDisplay(<redacted>)"
}
object PermissionMetadataReader {
    fun read(reply: SecretReply): CoreResult<List<PermissionDisplay>> = try {
        reply.useOnce { raw ->
            val f = DisplayFields(raw)
            fun text(row: ByteJson.Node, key: String) = requireNotNull(f.text(row, key, true))
            fun expiry(row: ByteJson.Node) = requireNotNull(f.optionalSigned(row, "expires_at")).also { require(it in 0L..253402300799L) }
            val grants = f.rows("grants", MAX_ROWS).map { row ->
                val state = requireNotNull(f.field(row, "state")); val ref = text(row, "grant_id")
                val signing = f.field(row, "signing_body")?.takeIf { it.kind != 110 }
                val (server, tool, scope) = projectToolIdentity(
                    f = f,
                    rawServer = text(state, "server_id"),
                    rawTool = text(state, "tool_name"),
                    rawScope = f.text(state, "tool_scope"),
                    detailsContainer = signing,
                )
                PermissionDisplay("grant:" + ref, ref, PermissionDisplayKind.GRANT, server, tool,
                    null, expiry(state), scope, f.boolean(state, "revoked"), f.boolean(state, "full_delegation"),
                    f.texts(state, "allowed_capabilities", 128, minimum = 0, maximum = 4096), text(state, "registry_hash"), text(state, "tool_manifest_set_hash"),
                    signing?.let { f.text(it, "arguments_hash") }, null, null, null, null, null, null, null, null, null, null, null)
            }
            val approvals = f.rows("approvals", MAX_ROWS).map { row ->
                val ref = text(row, "approval_id"); val delivery = f.field(row, "delivery_state")?.takeIf { it.kind != 110 }
                if (delivery != null) {
                    val binding = requireNotNull(f.field(row, "task_binding"))
                    PermissionDisplay("receipt:" + ref, ref, PermissionDisplayKind.RECEIPT, null, null, text(row, "status"), expiry(row), null, null, null,
                        emptyList(), null, null, null, text(row, "decision_id"), text(row, "grant_id"), text(binding, "conversation_id"), text(binding, "task_id"), text(binding, "step_id"),
                        f.unsigned(binding, "opening_revision"), text(binding, "requester"), text(binding, "assignee"), text(binding, "executor_device_id"), text(row, "delivery_state"), f.text(row, "reason_code"))
                } else {
                    val details = f.field(row, "details")?.takeIf { it.kind != 110 }
                    val (server, tool, scope) = projectToolIdentity(
                        f = f,
                        rawServer = text(row, "server_id"),
                        rawTool = text(row, "tool_name"),
                        rawScope = f.text(row, "tool_scope"),
                        detailsContainer = details
                    )
                    val binding = safeOptionalObject(f, row, "task_binding")
                        ?: safeOptionalObject(f, details, "task_binding")
                    val arguments = safeOptionalObject(f, details, "arguments")
                    val summary = safeOptionalObject(f, arguments, "arguments_summary")
                    val conversationId = safeOptionalString(f, row, "conversation_id")
                        ?: safeOptionalString(f, binding, "conversation_id")
                        ?: safeOptionalString(f, summary, "conversation_id")
                        ?: safeOptionalString(f, arguments, "conversation_id")
                    val taskId = safeOptionalString(f, row, "task_id")
                        ?: safeOptionalString(f, binding, "task_id")
                    val stepId = safeOptionalString(f, row, "step_id")
                        ?: safeOptionalString(f, binding, "step_id")
                    val grantId = safeOptionalString(f, row, "grant_id")
                        ?: safeOptionalString(f, details, "requested_grant_id")
                    val openingRev = safeOptionalUnsigned(f, binding, "opening_revision")
                    val hasOutcome = try {
                        f.field(row, "outcome")?.takeIf { it.kind != 110 } != null
                    } catch (_: Exception) {
                        false
                    }
                    val decisionOutcome = safeOptionalString(f, row, "decision")
                        ?: if (hasOutcome) "decided" else null
                    PermissionDisplay(
                        "approval:" + ref,
                        ref,
                        PermissionDisplayKind.APPROVAL,
                        server,
                        tool,
                        text(row, "status"),
                        expiry(row),
                        scope,
                        null,
                        null,
                        listOf(text(row, "capability")),
                        null,
                        null,
                        safeOptionalString(f, details, "arguments_hash"),
                        safeOptionalString(f, row, "decision_id"),
                        grantId,
                        conversationId,
                        taskId,
                        stepId,
                        openingRev,
                        safeOptionalString(f, binding, "requester"),
                        safeOptionalString(f, binding, "assignee"),
                        safeOptionalString(f, binding, "executor_device_id"),
                        null,
                        safeOptionalString(f, row, "reason_code"),
                        safeOptionalString(f, row, "confirmation_mode"),
                        decisionOutcome
                    )
                }
            }
            val rows = grants + approvals
            require(rows.map { it.id }.distinct().size == rows.size)
            CoreResult.Success(rows)
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    private fun safeOptionalUnsigned(f: DisplayFields, parent: ByteJson.Node?, key: String): ULong? {
        if (parent == null || parent.kind != JSON_OBJECT) return null
        return try {
            val node = f.field(parent, key) ?: return null
            if (node.kind == 110) return null
            f.unsigned(parent, key)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Unwraps PRX bridge approval envelopes (`ramflux-prx-bridge` / `prx_pending_approval`) into a bounded,
     * sanitized human-readable tool label from `details.arguments.pending_tool` (falling back to
     * `details.arguments.arguments_summary.pending_tool`) without leaking raw bridge identifiers.
     * Ordinary non-bridge MCP servers are preserved verbatim.
     */
    private fun projectToolIdentity(
        f: DisplayFields,
        rawServer: String,
        rawTool: String,
        rawScope: String?,
        detailsContainer: ByteJson.Node?,
    ): Triple<String?, String?, String?> {
        if (rawServer != PRX_BRIDGE_SERVER_ID || rawTool != PRX_BRIDGE_TOOL_NAME) {
            return Triple(rawServer, rawTool, rawScope)
        }
        val arguments = safeOptionalObject(f, detailsContainer, "arguments")
        val summary = safeOptionalObject(f, arguments, "arguments_summary")
        val pendingTool = sanitizePendingTool(safeOptionalString(f, arguments, "pending_tool"))
            ?: sanitizePendingTool(safeOptionalString(f, summary, "pending_tool"))
        val cleanScope = rawScope
            ?.takeUnless { it == PRX_BRIDGE_TOOL_NAME || it == PRX_BRIDGE_SERVER_ID }
            ?.takeIf { it.isNotBlank() }
        return Triple(null, pendingTool, cleanScope)
    }

    private fun safeOptionalObject(f: DisplayFields, parent: ByteJson.Node?, key: String): ByteJson.Node? =
        try {
            parent?.takeIf { it.kind == JSON_OBJECT }?.let { f.field(it, key) }?.takeIf { it.kind == JSON_OBJECT }
        } catch (_: Exception) {
            null
        }

    private fun safeOptionalString(f: DisplayFields, parent: ByteJson.Node?, key: String): String? {
        if (parent == null || parent.kind != JSON_OBJECT) return null
        return try {
            val node = f.field(parent, key) ?: return null
            if (node.kind != JSON_STRING) return null
            f.text(parent, key, required = false)
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizePendingTool(raw: String?): String? {
        if (raw == null) return null
        val cleaned = buildString {
            for (ch in raw) {
                if (ch.isISOControl() || isBidiControl(ch)) continue
                append(ch)
            }
        }.trim().take(PRX_TOOL_MAX_LEN).trim()
        if (cleaned.isEmpty() || cleaned == PRX_BRIDGE_TOOL_NAME || cleaned == PRX_BRIDGE_SERVER_ID) return null
        return cleaned
    }

    private fun isBidiControl(ch: Char): Boolean {
        val code = ch.code
        return code in 0x202A..0x202E || code in 0x2066..0x2069 || code == 0x200E || code == 0x200F || code == 0x061C
    }

    /** Above what one 1 MiB frame can carry (a grant or approval row is at least about 300 bytes): no row cap below the frame. */
    private const val MAX_ROWS = 4096
    private const val JSON_OBJECT = 123
    private const val JSON_STRING = 34
    private const val PRX_BRIDGE_SERVER_ID = "ramflux-prx-bridge"
    private const val PRX_BRIDGE_TOOL_NAME = "prx_pending_approval"
    private const val PRX_TOOL_MAX_LEN = 128
}
