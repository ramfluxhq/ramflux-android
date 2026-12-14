// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.ramflux.sdk.*

internal class DefaultNodeSetupRepository(
    transport: RepositoryTransport,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    override val builtinNodes: List<BuiltinNode> = emptyList(),
) : NodeSetupRepository {
    private val nodes = DefaultNodesRepository(transport)
    private val probed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val revisions: Flow<Unit> = changed
    private val empty = JsonObject(emptyMap())
    private fun context(mutation: Boolean = false) = RepositoryContext(null, if (mutation) UUID.randomUUID().toString() else null)
    private val invalid get() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE))
    private fun node(row: JsonObject, default: String? = null): SavedNode {
        fun text(name: String) = (row[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 4096 }
            ?: throw IllegalArgumentException("missing node field")
        val id = text("node_id")
        val warnings = row["safety_warnings"] as? JsonArray ?: throw IllegalArgumentException("missing warnings")
        require(warnings.size <= 64)
        val enabled = (row["enabled"] as? JsonPrimitive)?.booleanOrNull ?: throw IllegalArgumentException("missing enabled")
        return SavedNode(id, text("discovery_url"), text("node_public_key"), id == default,
            warnings.any { it.jsonPrimitive.content == "key_changed" }, enabled,
            (row["pin_source"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= 64 },
            (row["builtin"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true)
    }
    private fun <T> decode(result: CoreResult<JsonObject>, mutation: Boolean = false, project: (JsonObject) -> T): ClientResult<T> = when (result) {
        is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
        is CoreResult.Success -> try {
            val body = result.value["body"] as? JsonObject ?: throw IllegalArgumentException("missing body")
            ClientResult.Ready(project(body))
        } catch (_: IllegalArgumentException) {
            ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16,
                if (mutation) ClientOutcome.UNKNOWN else ClientOutcome.NONE))
        }
    }
    /**
     * The saved nodes, as core stores them now; it returns at once. A built-in node that reads `key_changed` is probed
     * once per process, in the background: core then adopts the key it ships for that node, or a rotation signed by the
     * node's stored pinned key, and clears the warning. When the state changes [revisions] emits, and the caller reads
     * again. Any other changed key stays warned and is only ever accepted through the matching operator key.
     */
    override suspend fun list(): ClientResult<List<SavedNode>> {
        val first = read()
        val pending = (first as? ClientResult.Ready)?.value?.filter { it.builtin && it.keyChanged && probed.add(it.id) }.orEmpty()
        if (pending.isNotEmpty()) scope.launch {
            // The probe's own answer is not used: the list read after it is the state core keeps.
            pending.forEach { nodes.probe(context(), buildJsonObject { put("node_id", it.id) }) }
            if (read() != first) changed.emit(Unit)
        }
        return first
    }

    private suspend fun read(): ClientResult<List<SavedNode>> = decode(nodes.list(context(), empty)) { body ->
        val rows = body["nodes"] as? JsonArray ?: throw IllegalArgumentException("missing nodes")
        require(rows.size <= 256)
        val default = (body["default_node_id"] as? JsonPrimitive)?.contentOrNull
        rows.map { node(it.jsonObject, default) }.also { require(it.map { row -> row.id }.distinct().size == it.size) }
    }
    override suspend fun discover(address: String): ClientResult<DiscoveredNode> {
        if (DiscoveryOriginParser.preview(address)?.origin != address) return invalid
        return decode(nodes.add(context(true), buildJsonObject { put("url", address) })) { body ->
            val candidate = node(body["node"] as? JsonObject ?: throw IllegalArgumentException("missing node"))
            val fingerprint = (body["key_fingerprint"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("missing fingerprint")
            require(fingerprint.length == 64 && fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
            DiscoveredNode(candidate, fingerprint)
        }
    }
    override suspend fun confirm(candidate: DiscoveredNode, operatorKey: String): ClientResult<Unit> {
        // An entered operator key must equal the discovered key and pins as "operator"; without one the key the person was
        // shown is the expected key and the node pins on first connection ("tofu"). Both are the SDK's atomic predicate.
        // A changed key is only ever accepted through a matching operator key, never on first connection.
        if (operatorKey.isNotBlank() && operatorKey != candidate.node.publicKey) return invalid
        if (operatorKey.isBlank()) {
            if (candidate.node.keyChanged) return ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.UNSUPPORTED_BY_CORE)
            // First connection is https only; plain http needs the operator key.
            if (!candidate.node.url.startsWith("https://")) return invalid
        }
        val source = if (operatorKey.isBlank()) "tofu" else "operator"
        return decode(nodes.confirm(context(true), buildJsonObject {
            put("node_id", candidate.node.id); put("expected_public_key", candidate.node.publicKey); put("pin_source", source)
        }), mutation = true) { body ->
            val confirmed = node(body)
            require(confirmed.id == candidate.node.id && confirmed.publicKey == candidate.node.publicKey && !confirmed.keyChanged)
            Unit
        }.also { if (it is ClientResult.Ready) changed.tryEmit(Unit) }
    }
    override suspend fun select(id: String): ClientResult<Unit> {
        val current = when (val result = list()) {
            is ClientResult.Ready -> result.value
            is ClientResult.Failed -> return result
            is ClientResult.Unavailable -> return result
        }
        if (current.none { it.id == id && it.enabled && !it.keyChanged }) return invalid
        return decode(nodes.set_default(context(true), buildJsonObject { put("node_id", id) }), mutation = true) { body ->
            require((body["ok"] as? JsonPrimitive)?.booleanOrNull == true); Unit
        }.also { if (it is ClientResult.Ready) changed.tryEmit(Unit) }
    }
}
