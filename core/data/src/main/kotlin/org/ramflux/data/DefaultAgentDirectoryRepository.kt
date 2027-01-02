// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.ramflux.sdk.CoreResult

/**
 * The agent methods of the pinned SDK (`bus/agent_methods.rs`). They are connection-level calls without an
 * operation id; the reply body is the `AgentConfigResult` oneof (`page`, `record` or `custody`) in ProtoJSON.
 *
 * `agent.list` pages forward only; [ForwardCursorIndex] serves the start cursor of each page read in the current
 * listing as the page's `previous` cursor, so a bounded window can reload pages it dropped at its start.
 */
internal class DefaultAgentDirectoryRepository(transport: RepositoryTransport) :
    AgentDirectoryRepository, AccountScopedStore, AccountActivityListener {
    private val source = DefaultAgentsRepository(transport)
    private val direct = DirectConversations(transport)
    private val presence = PresenceProofMinter(transport)
    private val starts = ForwardCursorIndex()
    private val firstPageCache = ConcurrentHashMap<String, AgentPage>()

    override fun cachedFirstPage(account: String): AgentPage? = firstPageCache[account]

    override suspend fun purgeAccount(account: String) {
        firstPageCache.remove(account)
    }

    override suspend fun appLocked(account: String?) {
        if (account == null) firstPageCache.clear() else firstPageCache.remove(account)
    }

    override suspend fun appUnlocked() = Unit

    override suspend fun accountLocked(account: String) {
        firstPageCache.remove(account)
    }

    override suspend fun switched(active: String?) {
        firstPageCache.keys.filter { it != active }.forEach { firstPageCache.remove(it) }
    }

    override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> {
        if (!valid(account) || (cursor?.length ?: 0) > MAX_CURSOR) return invalid()
        val index = starts.begin(account, cursor) ?: return invalid()
        val body = buildJsonObject {
            put("limit", PAGE)
            starts.sdkCursor(cursor)?.let { put("cursor", it) }
        }
        return when (val reply = result(source.agentList(RepositoryContext(account), body), "page")) {
            is ClientResult.Ready -> try {
                val page = reply.value
                val rows = (page["records"] as? JsonArray).orEmpty().map { record(it as JsonObject) }
                require(rows.map { it.anchor }.distinct().size == rows.size)
                val next = text(page, "next")?.takeIf { it.isNotEmpty() && it.length <= MAX_CURSOR && rows.isNotEmpty() }
                val windowed = starts.page(account, index, rows, next) ?: return invalid()
                val resultPage = AgentPage(windowed, requireNotNull(text(page, "journalCursor")))
                if (cursor == null) firstPageCache[account] = resultPage
                ClientResult.Ready(resultPage)
            } catch (_: Exception) {
                malformed()
            }
            is ClientResult.Failed -> reply
            is ClientResult.Unavailable -> reply
        }
    }

    override suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary> {
        if (!valid(account) || !valid(anchor)) return invalid()
        return recordOf(source.agentGet(RepositoryContext(account), buildJsonObject { put("agent_anchor", anchor) }), anchor)
    }

    override suspend fun changes(account: String, journal: String): ClientResult<AgentChanges> {
        if (!valid(account) || journal.length > MAX_CURSOR) return invalid()
        return when (val reply = result(source.agentWatch(RepositoryContext(account), buildJsonObject { put("journal_cursor", journal) }), "page")) {
            is ClientResult.Ready -> try {
                val page = reply.value
                val rows = (page["records"] as? JsonArray).orEmpty().map { record(it as JsonObject) }
                ClientResult.Ready(AgentChanges(rows, requireNotNull(text(page, "journalCursor")), !text(page, "next").isNullOrEmpty()))
            } catch (_: Exception) {
                malformed()
            }
            is ClientResult.Failed -> reply
            is ClientResult.Unavailable -> reply
        }
    }

    override suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?> {
        if (!valid(account)) return invalid()
        return when (val reply = result(source.agentOperationGet(RepositoryContext(account), buildJsonObject { put("operation_id", "") }), "custody")) {
            is ClientResult.Ready -> try {
                ClientResult.Ready(custody(reply.value))
            } catch (_: Exception) {
                malformed()
            }
            // An empty id that finds nothing waiting is answered with this refusal, not an empty result.
            is ClientResult.Failed -> if (reply.problem.statusName == "creation_request_unknown") ClientResult.Ready(null) else reply
            is ClientResult.Unavailable -> reply
        }
    }

    override suspend fun decideCreation(
        account: String,
        requestId: String,
        requestHash: String,
        approved: Boolean
    ): ClientResult<PendingAgentCreation> {
        if (!valid(account) || !valid(requestId) || !valid(requestHash)) return invalid()
        val body = buildJsonObject {
            put("request_id", requestId)
            put("request_hash", requestHash)
            put("approved", approved)
        }
        return when (val reply = result(source.agentCreationDecide(RepositoryContext(account), body), "custody")) {
            is ClientResult.Ready -> try {
                ClientResult.Ready(custody(reply.value))
            } catch (_: Exception) {
                malformed()
            }
            is ClientResult.Failed -> reply
            is ClientResult.Unavailable -> reply
        }
    }

    private fun custody(status: JsonObject): PendingAgentCreation {
        val plan = text(status, "requestJson")?.let(::decodePlan) ?: DecodedRegisterPlan()
        return PendingAgentCreation(
            requestId = requireNotNull(text(status, "requestId")),
            state = requireNotNull(text(status, "state")),
            anchor = text(status, "agentAnchor"),
            name = plan.name,
            expiresAt = number(status, "expiresAt"),
            requestHash = text(status, "requestHash")?.takeIf { it.isNotBlank() },
            responsibility = plan.responsibility,
            provider = plan.provider,
            model = plan.model,
            desktopDeviceId = plan.desktopDeviceId
        )
    }

    override suspend fun editPersona(account: String, anchor: String, persona: AgentPersona, confirmed: Boolean): ClientResult<AgentSummary> {
        if (!valid(account) || !valid(anchor) || !persona.valid) return invalid()
        if (!confirmed) return unconfirmed()
        val body = buildJsonObject {
            put("agent_anchor", anchor)
            put(
                "persona",
                buildJsonObject {
                    put("name", persona.name)
                    put("avatar", persona.avatar)
                    put("responsibility", persona.responsibility)
                }
            )
            put("confirmed", true)
        }
        return recordOf(source.agentPersonaEdit(RepositoryContext(account), body), anchor).also {
            if (it is ClientResult.Ready) firstPageCache.remove(account)
        }
    }

    override suspend fun delete(account: String, anchor: String, confirmed: Boolean): ClientResult<AgentSummary> {
        if (!valid(account) || !valid(anchor)) return invalid()
        if (!confirmed) return unconfirmed()
        val body = buildJsonObject {
            put("agent_anchor", anchor)
            put("confirmed", true)
        }
        return recordOf(source.agentDelete(RepositoryContext(account), body), anchor).also {
            if (it is ClientResult.Ready) firstPageCache.remove(account)
        }
    }

    /** The ordinary direct conversation with the agent, addressed by its anchor through [DirectConversations]. */
    override suspend fun conversation(account: String, anchor: String): ClientResult<String?> {
        if (!valid(account) || !valid(anchor)) return invalid()
        return direct.resolve(account, anchor)
    }

    override suspend fun stopTurn(
        account: String,
        agentAccountId: String,
        conversationId: String,
        turnId: String?
    ): ClientResult<Boolean> {
        if (!valid(account) || !valid(agentAccountId) || conversationId.isBlank() || conversationId.length > MAX_CONVERSATION_ID) {
            return invalid()
        }
        if (turnId != null && (turnId.isBlank() || turnId.length > MAX_TURN_ID)) return invalid()
        val body = buildJsonObject {
            put("agent_account_id", agentAccountId)
            put("conversation_id", conversationId)
            turnId?.let { put("turn_id", it) }
        }
        return when (val reply = source.agentTurnStop(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> {
                val stopped = ((reply.value["body"] as? JsonObject)?.get("stopped") as? JsonPrimitive)?.contentOrNull == "true"
                ClientResult.Ready(stopped)
            }
        }
    }

    override suspend fun listApprovals(
        account: String,
        includeDecided: Boolean,
    ): ClientResult<List<AgentRunApproval>> {
        if (!valid(account)) return invalid()
        val body = buildJsonObject {
            if (includeDecided) put("include_decided", true)
        }
        return when (val reply = source.agentApprovalList(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> try {
                val payload = (reply.value["body"] as? JsonObject) ?: reply.value
                val rows = (payload["approvals"] as? JsonArray).orEmpty().map { item ->
                    parseRunApproval(item as JsonObject)
                }
                val filtered = if (includeDecided) rows else rows.filter { it.pending }
                ClientResult.Ready(filtered)
            } catch (_: Exception) {
                malformed()
            }
        }
    }

    override suspend fun decideApproval(
        account: String,
        approvalId: String,
        approved: Boolean,
    ): ClientResult<AgentRunApproval> {
        if (!valid(account) || !valid(approvalId)) return invalid()
        val decision = if (approved) "approved" else "denied"
        val context = RepositoryContext(account)
        fun requestBody(proof: String? = null) = buildJsonObject {
            put("approval_id", approvalId)
            put("decision", decision)
            proof?.let { put("presence_proof", it) }
        }
        val first = source.agentApprovalDecide(context, requestBody())
        val reply = if (first is CoreResult.Failure && presence.isPresenceRequired(first)) {
            when (val proof = presence.mint(account, approvalId)) {
                is CoreResult.Failure -> return ClientResult.Failed(proof.appProblem())
                is CoreResult.Success -> source.agentApprovalDecide(context, requestBody(proof.value))
            }
        } else {
            first
        }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> try {
                val payload = (reply.value["body"] as? JsonObject) ?: reply.value
                val approvalObj = (payload["approval"] as? JsonObject) ?: payload
                ClientResult.Ready(parseRunApproval(approvalObj))
            } catch (_: Exception) {
                malformed()
            }
        }
    }

    private fun parseRunApproval(row: JsonObject): AgentRunApproval {
        val rawOutcome = field(row, "outcome")
        val outcomeValue = when (rawOutcome) {
            null -> null
            is JsonPrimitive -> if (rawOutcome.isString) rawOutcome.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } else rawOutcome.contentOrNull?.takeUnless { it == "null" }
            else -> "decided"
        }
        return AgentRunApproval(
            approvalId = requireNotNull(nonBlankText(row, "approvalId")),
            conversationId = requireNotNull(nonBlankText(row, "conversationId")),
            agent = nonBlankText(row, "agent")
                ?: nonBlankText(row, "agentAnchor")
                ?: nonBlankText(row, "agentAccountId")
                ?: nonBlankText(row, "agentName")
                ?: "",
            status = requireNotNull(nonBlankText(row, "status")),
            tool = text(row, "tool") ?: text(row, "toolName") ?: "",
            preview = text(row, "preview") ?: text(row, "summary") ?: "",
            expiresAt = text(row, "expiresAt") ?: number(row, "expiresAt")?.toString() ?: "",
            runId = nonBlankText(row, "runId"),
            decision = nonBlankText(row, "decision"),
            outcome = outcomeValue,
        )
    }

    private fun recordOf(reply: CoreResult<JsonObject>, anchor: String): ClientResult<AgentSummary> = when (val value = result(reply, "record")) {
        is ClientResult.Ready -> try {
            record(value.value).takeIf { it.anchor == anchor }?.let { ClientResult.Ready(it) } ?: malformed()
        } catch (_: Exception) {
            malformed()
        }
        is ClientResult.Failed -> value
        is ClientResult.Unavailable -> value
    }

    /** The `AgentConfigResult` variant [variant] of a reply, or the reply's failure. */
    private fun result(reply: CoreResult<JsonObject>, variant: String): ClientResult<JsonObject> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> ((reply.value["body"] as? JsonObject)?.get(variant) as? JsonObject)?.let { ClientResult.Ready(it) } ?: malformed()
    }

    private fun record(row: JsonObject): AgentSummary {
        val persona = row["persona"] as? JsonObject
        val access = row["access"] as? JsonObject
        val anchor = requireNotNull(text(row, "agentAnchor")).also { require(it.isNotEmpty() && it.length <= MAX_ID) }
        return AgentSummary(
            anchor,
            AgentPersona(
                persona?.let { text(it, "name") }.orEmpty(),
                persona?.let { text(it, "avatar") }.orEmpty(),
                persona?.let { text(it, "responsibility") }.orEmpty()
            ),
            when (text(row, "lifecycle")) {
                "U" -> AgentLifecycle.ACTIVE
                "X" -> AgentLifecycle.RETIRED
                else -> AgentLifecycle.UNKNOWN
            },
            text(row, "role").orEmpty(),
            AgentAccess(
                access?.let { text(it, "dm") }.orEmpty(),
                access?.let { text(it, "groupInviters") }.orEmpty(),
                (access?.let { it["allowedHumans"] ?: it["allowed_humans"] } as? JsonArray)?.size ?: 0
            ),
            text(row, "cleanup").orEmpty(),
            voiceCallCapable = flag(row, "voiceCallCapable")
        )
    }

    /** ProtoJSON writes lowerCamelCase names; the snake_case spelling is accepted as well. */
    private fun field(row: JsonObject, camel: String): JsonElement? = row[camel] ?: row[camel.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }]

    private fun flag(row: JsonObject, camel: String): Boolean = (field(row, camel) as? JsonPrimitive)?.booleanOrNull == true

    private fun text(row: JsonObject, camel: String): String? = (field(row, camel) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun number(row: JsonObject, camel: String): Long? = (field(row, camel) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }

    private fun nonBlankText(row: JsonObject, camel: String): String? = text(row, camel)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Decodes a creation plan (canonical JSON, base64 or base64url with or without padding in ProtoJSON).
     * Fails closed to an empty plan when the payload is malformed, invalid UTF-8/JSON, or exceeds [MAX_PLAN_BYTES].
     */
    private fun decodePlan(encoded: String): DecodedRegisterPlan = try {
        val bytes = decodePlanBytes(encoded) ?: return DecodedRegisterPlan()
        val plan = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as JsonObject
        val profile = plan["profile"] as? JsonObject
        val desktop = plan["desktop"] as? JsonObject
        DecodedRegisterPlan(
            name = nonBlankText(plan, "displayName") ?: profile?.let { nonBlankText(it, "displayName") },
            responsibility = profile?.let { nonBlankText(it, "responsibility") },
            provider = profile?.let { nonBlankText(it, "provider") },
            model = profile?.let { nonBlankText(it, "model") },
            desktopDeviceId = desktop?.let { nonBlankText(it, "deviceId") }
        )
    } catch (_: Exception) {
        DecodedRegisterPlan()
    }

    private fun decodePlanBytes(encoded: String): ByteArray? {
        if (encoded.isEmpty() || encoded.length > MAX_PLAN_ENCODED_CHARS) return null
        val hasStandard = '+' in encoded || '/' in encoded
        val hasUrl = '-' in encoded || '_' in encoded
        if (hasStandard && hasUrl) return null
        val decoder = if (hasUrl) Base64.getUrlDecoder() else Base64.getDecoder()
        val bytes = decoder.decode(encoded)
        return bytes.takeIf { it.size <= MAX_PLAN_BYTES }
    }

    private data class DecodedRegisterPlan(
        val name: String? = null,
        val responsibility: String? = null,
        val provider: String? = null,
        val model: String? = null,
        val desktopDeviceId: String? = null
    )

    private fun valid(value: String) = value.isNotBlank() && value.length <= MAX_ID
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    private fun malformed() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE))
    private fun unconfirmed() = ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))

    private companion object {
        /** One SDK reply is serialized into at most 8 KiB (`custody_response::success`); eight typical records fit. */
        const val PAGE = 8
        const val MAX_CURSOR = 512
        const val MAX_ID = 4096
        const val MAX_CONVERSATION_ID = 512
        const val MAX_TURN_ID = 128
        const val MAX_PLAN_BYTES = 16 * 1024
        const val MAX_PLAN_ENCODED_CHARS = ((MAX_PLAN_BYTES + 2) / 3) * 4
    }
}
