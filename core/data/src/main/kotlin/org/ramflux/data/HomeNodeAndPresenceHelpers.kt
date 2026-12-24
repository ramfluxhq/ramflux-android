// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.ramflux.sdk.AccountListMetadataReader
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult

/**
 * Refreshes an account's stale 24-hour home node profile (`home_profile_stale`) by resolving the
 * account's home `node_id` (`account.status` / `node.list`) and issuing a single `node.probe`
 * before retrying the refused operation once transparently.
 */
internal class HomeNodeProfileRefresher(transport: RepositoryTransport) {
    private val accounts = DefaultAccountsRepository(transport)
    private val nodes = DefaultNodesRepository(transport)

    fun isHomeProfileStale(failure: CoreResult.Failure): Boolean {
        val code = failure.error.reasonCode ?: failure.error.statusName ?: return false
        return code.lowercase(Locale.ROOT) == HOME_PROFILE_STALE
    }

    suspend fun probeHomeNode(account: String): Boolean {
        if (account.isBlank() || account.length > 4096) return false
        val nodeId = resolveHomeNodeId(account) ?: return false
        return nodes.probe(
            RepositoryContext(account),
            buildJsonObject { put("node_id", nodeId) },
        ) is CoreResult.Success
    }

    suspend fun <R> executeWithStaleRetry(
        account: String,
        call: suspend () -> CoreResult<R>,
    ): CoreResult<R> {
        val first = call()
        if (first !is CoreResult.Failure || !isHomeProfileStale(first)) return first
        if (!probeHomeNode(account)) return first
        return call()
    }

    private suspend fun resolveHomeNodeId(account: String): String? {
        val context = RepositoryContext(account)
        when (val status = accounts.accountStatus(context, buildJsonObject {})) {
            is CoreResult.Success -> {
                val id = (AccountListMetadataReader.homeNodeId(status.value) as? CoreResult.Success)?.value
                if (!id.isNullOrBlank()) return id
            }
            is CoreResult.Failure -> Unit
        }
        val listed = (nodes.list(context, buildJsonObject {}) as? CoreResult.Success)?.value ?: return null
        val payload = (listed["body"] as? JsonObject) ?: listed
        textField(payload, "default_node_id", "defaultNodeId")?.let { return it }
        val entries = (payload["nodes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val enabled = entries.firstOrNull { entry ->
            ((entry["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true) &&
                textField(entry, "node_id", "nodeId", "id") != null
        } ?: entries.firstOrNull()
        return enabled?.let { textField(it, "node_id", "nodeId", "id") }
    }

    private fun textField(obj: JsonObject, vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val HOME_PROFILE_STALE = "home_profile_stale"
    }
}

/**
 * Mints a single-use human presence proof (`account.presence.note`) bound to [account] and an
 * authority approval or task reference when Core refuses a decision with `presence_required`.
 */
internal class PresenceProofMinter(transport: RepositoryTransport) {
    private val accounts = DefaultAccountsRepository(transport)

    fun isPresenceRequired(failure: CoreResult.Failure): Boolean {
        val code = failure.error.reasonCode ?: failure.error.statusName ?: return false
        return code.lowercase(Locale.ROOT) == PRESENCE_REQUIRED
    }

    suspend fun mint(account: String, reference: String): CoreResult<String> {
        if (account.isBlank() || account.length > 4096 || reference.isBlank() || reference.length > 1024) {
            return CoreResult.Failure(CoreError.InvalidResponse())
        }
        val reply = accounts.accountPresenceNote(
            RepositoryContext(account),
            buildJsonObject { put("reference", reference) },
        )
        return when (reply) {
            is CoreResult.Failure -> reply
            is CoreResult.Success -> {
                val payload = (reply.value["body"] as? JsonObject) ?: reply.value
                val proof = (payload["presence_proof"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                    ?.takeIf { it.length == PROOF_HEX_LEN && it.all(::isLowerHex) }
                if (proof != null) CoreResult.Success(proof) else CoreResult.Failure(CoreError.InvalidResponse())
            }
        }
    }

    private fun isLowerHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f'

    companion object {
        const val PRESENCE_REQUIRED = "presence_required"
        private const val PROOF_HEX_LEN = 64
    }
}
