// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

/**
 * The SDK's attachment send as the repository sees it through the C ABI, behaving like core: prepare rows with the
 * cancel transitions (`committed|granted|admitted` become `cleaning`, every other state including `cleaning` becomes
 * `fenced`, so a second cancel is caught), the reply carrying the state after the cancel, the operation journal (a
 * completed send answers its replay with the stored body and delivers nothing; a canonical body difference is refused
 * `EventIdConflict`), parked copies of a send ("twins"), peer devices that tests can grow, and refusals as the C ABI
 * writes them: no `effects` field, the stable code in `response.error`. [Watch] records calls the client makes for a
 * closed account.
 */
class CoreMock(private val abi: FakeAbi) {
    // The mock answers on the client's I/O threads while tests arrange and read it on theirs: every shared collection
    // is concurrent (snapshot iteration, no ConcurrentModificationException) and every shared field is volatile.
    data class Row(@Volatile var state: String, @Volatile var generation: Long = 1)
    class Journal(val fingerprint: String, @Volatile var completed: JsonObject? = null)

    val rows: MutableMap<String, Row> = ConcurrentHashMap()

    /** Prepare ids by item operation id (`op:index`), so a begin of the same intent finds its row. */
    val intents: MutableMap<String, String> = ConcurrentHashMap()
    val journal: MutableMap<String, Journal> = ConcurrentHashMap()

    /** Operations with a copy still admitted in the SDK (a send that went on after a suspend). */
    val twins: MutableMap<String, List<String>> = ConcurrentHashMap()
    val devices: MutableList<String> = CopyOnWriteArrayList(listOf("peer-1"))

    /** (operation, message id, device), in order. */
    val deliveries: MutableList<Triple<String, String, String>> = CopyOnWriteArrayList()
    val calls: MutableList<JsonObject> = CopyOnWriteArrayList()
    val violations: MutableList<String> = CopyOnWriteArrayList()
    private val messageIds: MutableMap<String, String> = ConcurrentHashMap()

    /** Deliveries made by sends that reached the mock after [markA0], except the [ownSends] the person issued before. */
    @Volatile var clientDeliveriesAfterA0 = 0
        private set
    @Volatile private var afterA0 = false
    @Volatile var ownSends = 0

    /** Whether a cancel retires grants; by default it does not, so no test passes by assuming it did. */
    @Volatile var cancelRetiresGrants = false

    /** Runs once at the next `attachment.prepare.cancel`, before it is answered (a continuation that ran first). */
    @Volatile var beforeCancel: (() -> Unit)? = null

    /** Answers chosen calls with a frame of its own (code 30, a transport failure); null lets the mock answer. */
    @Volatile var override: ((String, JsonObject, Int) -> JsonObject?)? = null
    private val counts: MutableMap<String, Int> = ConcurrentHashMap()

    /** Upload prepares paused in the SDK, and whether an automatic resume is refused. */
    val paused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile var refuseResume = false
    val deletes: MutableList<Pair<String, String>> = CopyOnWriteArrayList()
    @Volatile var deleteAnswer: (Int) -> JsonObject? = { null }
    @Volatile var revokePending = false

    init {
        abi.frameFor = { frame -> answer(frame) }
    }

    fun markA0() {
        afterA0 = true
    }

    fun method(frame: JsonObject) = frame["method"]?.jsonPrimitive?.content.orEmpty()

    fun count(method: String) = calls.count { method(it) == method }

    fun of(method: String) = calls.filter { method(it) == method }

    /** Finishes the continuation of a parked copy of [operation]: rows admitted, delivered to every device, journal [complete]. */
    fun finishTwin(operation: String, body: JsonObject, complete: Boolean = true) {
        val prepares = twins.remove(operation) ?: prepareIds(body)
        val message = messageIds.getOrPut(operation) { "m-$operation" }
        devices.forEach { deliveries += Triple(operation, message, it) }
        prepares.forEach { rows[it]?.state = "admitted" }
        val entry = journal.getOrPut(operation) { Journal(fingerprint(body)) }
        if (complete) entry.completed = sent(message, body, "submitted", devices.map { it to "submitted" })
    }

    /** A first run of [operation] delivered to the first [k] devices, then stopped with no record of completion. */
    fun interrupt(operation: String, body: JsonObject, k: Int) {
        val prepares = prepareIds(body)
        val message = messageIds.getOrPut(operation) { "m-$operation" }
        devices.take(k).forEach { deliveries += Triple(operation, message, it) }
        prepares.forEach { rows[it]?.state = "granted" }
        journal.getOrPut(operation) { Journal(fingerprint(body)) }
    }

    private fun answer(frame: JsonObject): JsonObject {
        calls += frame
        val method = method(frame)
        val count = counts.merge(method, 1, Int::plus)!!
        override?.invoke(method, frame, count)?.let { return it }
        val body = frame["body"] as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "attachment.prepare.begin" -> {
                // The same intent (item operation id) returns the existing row whatever its state, and creates nothing.
                val intent = body["operation_id"]?.jsonPrimitive?.content.orEmpty()
                val id = intents.getOrPut(intent) { ("p-" + (rows.size + 1)).also { rows[it] = Row("accepting") } }
                val row = rows.getValue(id)
                ok(method, buildJsonObject { put("prepare_id", id); put("generation", row.generation); put("state", row.state) })
            }
            "attachment.prepare.chunk" -> ok(method, buildJsonObject { put("accepted_through", 0) })
            "attachment.prepare.finish" -> {
                val id = body["prepare_id"]?.jsonPrimitive?.content.orEmpty()
                rows[id]?.state = "accepted"
                ok(method, buildJsonObject { put("prepare_id", id); put("state", "accepted") })
            }
            "attachment.prepare.status" -> status(method, body)
            "attachment.prepare.cancel" -> cancel(method, body)
            "conversation.send" -> send(method, frame, body)
            "conversation.delete" -> delete(method, frame, body, count)
            "attachment.revoke" -> ok(method, buildJsonObject { put("retirement_pending", revokePending) })
            "attachment.transfer.list" -> ok(
                method,
                buildJsonObject {
                    put("transfers", buildJsonArray { paused.forEach { add(buildJsonObject { put("direction", "upload"); put("prepare_id", it); put("paused", true) }) } })
                },
            )
            "attachment.transfer.resume" -> {
                val id = body["prepare_id"]?.jsonPrimitive?.content.orEmpty()
                if (refuseResume) refused(method, "not_ready") else ok(method, buildJsonObject { put("prepare_id", id) }).also { paused -= id }
            }
            "attachment.transfer.pause" -> ok(method, buildJsonObject { put("prepare_id", body["prepare_id"]?.jsonPrimitive?.content.orEmpty()) }).also {
                paused += body["prepare_id"]?.jsonPrimitive?.content.orEmpty()
            }
            else -> ok(method, buildJsonObject { put("enabled", true) })
        }
    }

    private fun status(method: String, body: JsonObject): JsonObject {
        val id = body["prepare_id"]?.jsonPrimitive?.content.orEmpty()
        val row = rows[id] ?: return refused(method, "not_owner")
        return ok(method, buildJsonObject { put("prepare_id", id); put("generation", row.generation); put("state", row.state) })
    }

    private fun cancel(method: String, body: JsonObject): JsonObject {
        beforeCancel?.let {
            beforeCancel = null
            it()
        }
        val id = body["prepare_id"]?.jsonPrimitive?.content.orEmpty()
        val row = rows[id] ?: return refused(method, "not_owner")
        val generation = body["generation"]?.jsonPrimitive?.content?.toLongOrNull()
        if (generation != row.generation) return refused(method, "stale_generation")
        // A parked copy holding the prepare is drained first: its waiter is answered `cancelled`, nothing continues.
        twins.entries.removeAll { id in it.value }
        row.state = if (row.state in setOf("committed", "granted", "admitted")) "cleaning" else "fenced"
        return ok(method, buildJsonObject { put("prepare_id", id); put("generation", row.generation); put("state", row.state) })
    }

    private fun send(method: String, frame: JsonObject, body: JsonObject): JsonObject {
        val operation = frame["operation_id"]?.jsonPrimitive?.content.orEmpty()
        val counted = afterA0 && ownSends-- <= 0
        if (operation in twins) return reconcile(method)
        val print = fingerprint(body)
        journal[operation]?.let { entry ->
            if (entry.fingerprint != print) return refused(method, "EventIdConflict")
            entry.completed?.let { return ok(method, it) }
        }
        val prepares = prepareIds(body)
        val states = prepares.map { rows[it]?.state }
        if (states.any { it == null }) return refused(method, "not_owner")
        if (states.any { it == "accepting" }) return refused(method, "stream_closed")
        if (states.any { it == "cleaning" || it == "fenced" }) return refused(method, "cancelled")
        val message = messageIds.getOrPut(operation) { "m-$operation" }
        val entry = journal.getOrPut(operation) { Journal(print) }
        if (states.all { it != "admitted" }) prepares.forEach { rows.getValue(it).state = "granted" }
        devices.forEach {
            deliveries += Triple(operation, message, it)
            if (counted) clientDeliveriesAfterA0++
        }
        prepares.forEach { rows.getValue(it).state = "admitted" }
        val completed = sent(message, body, "submitted", devices.map { it to "submitted" })
        entry.completed = completed
        return ok(method, completed)
    }

    private fun delete(method: String, frame: JsonObject, body: JsonObject, count: Int): JsonObject {
        deleteAnswer(count)?.let { return it }
        val message = body["message_id"]?.jsonPrimitive?.content.orEmpty()
        val operation = frame["operation_id"]?.jsonPrimitive?.content.orEmpty()
        if (deletes.any { it.first == message }) return refused(method, "target_deleted").also { deletes += message to operation }
        deletes += message to operation
        return ok(method, buildJsonObject { put("conversation_id", body["conversation_id"]!!); put("message_id", message); put("delivery_state", "submitted") })
    }

    private fun sent(message: String, body: JsonObject, state: String, results: List<Pair<String, String>>) = buildJsonObject {
        put("message_id", message)
        put("conversation_id", body["conversation_id"]!!)
        put("client_message_id", "client-hash")
        put("delivery_state", state)
        put("deliveries", buildJsonArray { results.forEach { (device, result) -> add(buildJsonObject { put("device", device); put("state", result) }) } })
    }

    fun prepareIds(body: JsonObject) = (body["prepares"] as? JsonArray).orEmpty().map { it.jsonObject["prepare_id"]!!.jsonPrimitive.content }

    companion object {
        fun ok(method: String, body: JsonObject) = buildJsonObject {
            put("code", 0)
            put("response", buildJsonObject { put("ok", true); put("method", method); put("body", body) })
        }

        /** A bus refusal as the C ABI completes it: numeric status, the stable code in `response.error`, no `effects`. */
        fun refused(method: String, code: String, status: Int = 1) = buildJsonObject {
            put("code", status)
            put("response", buildJsonObject {
                put("ok", false)
                put("method", method)
                put("error", buildJsonObject { put("code", code); put("name", "InvalidArgument"); put("reason_code", code) })
            })
            put("reason_code", code)
        }

        /** Another run of the key is admitted: only `reason_code` tells it; the other fields deliberately do not. */
        fun reconcile(method: String) = buildJsonObject {
            put("code", 1)
            put("response", buildJsonObject {
                put("ok", false)
                put("method", method)
                put("error", buildJsonObject {
                    put("code", "InvalidArgument")
                    put("name", "InvalidArgument")
                    put("message", "the request could not be completed")
                    put("reason_code", SendRefusals.RECONCILE)
                })
            })
            put("reason_code", SendRefusals.RECONCILE)
        }

        /** No answer: the client was suspended while the call ran (status 30). */
        fun suspended(method: String) = buildJsonObject {
            put("code", 30)
            put("response", buildJsonObject { put("ok", false); put("method", method); put("error", buildJsonObject { put("name", "Suspended") }) })
        }

        /** The canonical form core compares: keys sorted at every level, absent and null kept apart. */
        fun fingerprint(element: JsonElement): String = when (element) {
            is JsonObject -> element.keys.sorted().joinToString(",", "{", "}") { "\"$it\":" + fingerprint(element.getValue(it)) }
            is JsonArray -> element.joinToString(",", "[", "]") { fingerprint(it) }
            JsonNull -> "null"
            is JsonPrimitive -> element.toString()
        }
    }
}

/**
 * The client side of the SDK boundary in tests: a call issued for an account [closed] says is closed is recorded in
 * [violations] the moment the client issues it. Calls of [hold] wait for [release] once [entered] completes.
 */
class Watch(
    private val inner: RepositoryTransport,
    private val closed: (String) -> Boolean,
    private val hold: String? = null,
) : RepositoryTransport by inner {
    val violations = java.util.concurrent.CopyOnWriteArrayList<String>()
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    private suspend fun check(method: String, account: String?) {
        if (account != null && closed(account)) violations += method
        if (method == hold && !release.isCompleted) {
            entered.complete(Unit)
            release.await()
        }
    }

    override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
        check(request.method, request.accountId)
        return inner.execute(request)
    }

    override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
        check(request.method, request.accountId)
        return inner.executeSecret(request)
    }
}
