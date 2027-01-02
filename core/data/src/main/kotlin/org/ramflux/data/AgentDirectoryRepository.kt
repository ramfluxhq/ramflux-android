// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/** `lifecycle` of a stored agent record: `U` (active) or `X` (retired). */
enum class AgentLifecycle { ACTIVE, RETIRED, UNKNOWN }

/** The access policy of an agent as stored (closed tokens `owner`, `contacts`, `allowlist`, `open`). Read only. */
data class AgentAccess(val dm: String, val groupInviters: String, val allowedHumans: Int)

/** Persona fields of `agent.persona.edit`; byte limits are the SDK's (`agent_record/policy.rs`). */
data class AgentPersona(val name: String, val avatar: String, val responsibility: String) {
    val valid: Boolean
        get() = name.isNotBlank() && responsibility.isNotBlank() && name.toByteArray().size <= MAX_NAME_BYTES &&
            avatar.toByteArray().size <= MAX_AVATAR_BYTES && responsibility.toByteArray().size <= MAX_RESPONSIBILITY_BYTES
    override fun toString() = "AgentPersona(<redacted>)"

    companion object {
        const val MAX_NAME_BYTES = 256
        const val MAX_AVATAR_BYTES = 2048
        const val MAX_RESPONSIBILITY_BYTES = 4096
    }
}

/** One stored agent record of this account. [anchor] is the agent's account anchor, the stable id. */
data class AgentSummary(
    val anchor: String,
    val persona: AgentPersona,
    val lifecycle: AgentLifecycle,
    val role: String,
    val access: AgentAccess,
    /** `node_record_retained` after a delete: the record published on the home node stays. */
    val cleanup: String = "",
    /** True when Core projects `voice_call_capable` (`voice_enabled` on an operable active agent). */
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "AgentSummary(<redacted>)"
}

/** A window page of agents plus the journal cursor at which a watch continues. */
data class AgentPage(val page: WindowedPage<AgentSummary>, val journal: String)

/** The records changed after a journal cursor (`agent.watch`). */
data class AgentChanges(val records: List<AgentSummary>, val journal: String, val more: Boolean) {
    override fun toString() = "AgentChanges(rows=${records.size})"
}

/**
 * A creation started on a paired desktop that waits for this device's decision (`agent.operation.get` with an
 * empty id). [requestHash] is the `register_plan_hash` repeated back to `agent.creation.decide`.
 */
data class PendingAgentCreation(
    val requestId: String,
    val state: String,
    val anchor: String?,
    val name: String?,
    val expiresAt: Long?,
    val requestHash: String? = null,
    val responsibility: String? = null,
    val provider: String? = null,
    val model: String? = null,
    val desktopDeviceId: String? = null
) {
    /** Formatted model identifier (`provider / model` when both are present, else `model` or `provider`). */
    val formattedModel: String?
        get() {
            val cleanProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
            val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                cleanProvider != null && cleanModel != null -> "$cleanProvider / $cleanModel"
                cleanModel != null -> cleanModel
                cleanProvider != null -> cleanProvider
                else -> null
            }
        }

    override fun toString() = "PendingAgentCreation(<redacted>)"
}

/** One owner-visible PRX agent run approval record (`agent.approval.list` / `agent.approval.decide`). */
data class AgentRunApproval(
    val approvalId: String,
    val conversationId: String,
    val agent: String,
    val status: String,
    val tool: String,
    val preview: String,
    val expiresAt: String,
    val runId: String? = null,
    val decision: String? = null,
    val outcome: String? = null,
) {
    val pending: Boolean
        get() = status == "pending" && decision.isNullOrBlank() && outcome.isNullOrBlank()

    override fun toString() = "AgentRunApproval(<redacted>)"
}

interface AgentDirectoryRepository {
    /** A window page of `agent.list`; a null cursor starts a new read. */
    suspend fun agentPage(account: String, cursor: String? = null): ClientResult<AgentPage>

    /** Cached first page of `agent.list` in memory for instant first-frame display, if available. */
    fun cachedFirstPage(account: String): AgentPage? = null

    suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary>
    suspend fun changes(account: String, journal: String): ClientResult<AgentChanges>

    /** The oldest creation waiting for this device, or null when none waits. */
    suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?>

    /** Approves or declines a pending desktop agent creation (`agent.creation.decide`). */
    suspend fun decideCreation(
        account: String,
        requestId: String,
        requestHash: String,
        approved: Boolean
    ): ClientResult<PendingAgentCreation> = ClientResult.Unavailable(ClientFeature.AGENTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Requires the host confirmation ([confirmed]); returns the stored record after the edit. */
    suspend fun editPersona(account: String, anchor: String, persona: AgentPersona, confirmed: Boolean): ClientResult<AgentSummary>

    /** Requires the host confirmation; only an active record can be deleted. Returns the retired record. */
    suspend fun delete(account: String, anchor: String, confirmed: Boolean): ClientResult<AgentSummary>

    /** The existing direct conversation with the agent, or null when none exists on this device yet. */
    suspend fun conversation(account: String, anchor: String): ClientResult<String?>

    /**
     * Asks the agent host to stop a running turn in [conversationId] (`agent.turn.stop`).
     * Returns true when the stop request was accepted, false when no turn was running.
     */
    suspend fun stopTurn(
        account: String,
        agentAccountId: String,
        conversationId: String,
        turnId: String? = null
    ): ClientResult<Boolean> = ClientResult.Unavailable(ClientFeature.AGENTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Lists pending (or all when [includeDecided] is true) agent run approvals (`agent.approval.list`). */
    suspend fun listApprovals(
        account: String,
        includeDecided: Boolean = false,
    ): ClientResult<List<AgentRunApproval>> =
        ClientResult.Unavailable(ClientFeature.AGENTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Approves or denies a pending agent run approval (`agent.approval.decide`), minting `presence_proof` when required. */
    suspend fun decideApproval(
        account: String,
        approvalId: String,
        approved: Boolean,
    ): ClientResult<AgentRunApproval> =
        ClientResult.Unavailable(ClientFeature.AGENTS, UnavailableReason.UNSUPPORTED_BY_CORE)
}

/** Fallback repository for tests and previews that do not wire an agent directory. */
object UnavailableAgentDirectory : AgentDirectoryRepository {
    private fun unavailable() = ClientResult.Unavailable(ClientFeature.AGENTS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun agentPage(account: String, cursor: String?) = unavailable()
    override suspend fun agent(account: String, anchor: String) = unavailable()
    override suspend fun changes(account: String, journal: String) = unavailable()
    override suspend fun pendingCreation(account: String) = unavailable()
    override suspend fun editPersona(account: String, anchor: String, persona: AgentPersona, confirmed: Boolean) = unavailable()
    override suspend fun delete(account: String, anchor: String, confirmed: Boolean) = unavailable()
    override suspend fun conversation(account: String, anchor: String) = unavailable()
}

/**
 * Loads the anchors of active agents owned by [account] from `agent.list`, bounded by [maxPages].
 * Returns an empty set when the directory is unavailable or fails.
 */
suspend fun AgentDirectoryRepository.ownedActiveAnchors(account: String, maxPages: Int = 20): Set<String> {
    val anchors = LinkedHashSet<String>()
    var cursor: String? = null
    val seenCursors = HashSet<String>()
    for (step in 0 until maxPages) {
        val page = (agentPage(account, cursor) as? ClientResult.Ready)?.value?.page ?: break
        for (agent in page.rows) {
            if (agent.lifecycle == AgentLifecycle.ACTIVE && agent.anchor.isNotBlank()) {
                anchors.add(agent.anchor)
            }
        }
        val next = page.next?.takeIf { it.isNotBlank() } ?: break
        if (!seenCursors.add(next)) break
        cursor = next
    }
    return anchors
}
