// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
import kotlinx.coroutines.flow.*
import org.ramflux.data.*

fun agentRecord(id: String, name: String = "Agent $id", lifecycle: AgentLifecycle = AgentLifecycle.ACTIVE) = AgentSummary(
    id,
    AgentPersona(name, "orbit", "Research partner"),
    lifecycle,
    "named",
    AgentAccess("owner", "contacts", 0)
)

/** Serves `agent.list` as offset pages of eight over [records]; records every call for assertions. */
open class FakeAgentDirectory : AgentDirectoryRepository {
    var records: List<AgentSummary> = listOf(agentRecord("nova", "Nova"), agentRecord("atlas", "Atlas"), agentRecord("mira", "Mira"))
    var listing: (suspend () -> ClientResult<Unit>)? = null
    var changed: List<AgentSummary> = emptyList()
    var waiting: PendingAgentCreation? = null
    var pendingHandler: (suspend (String) -> ClientResult<PendingAgentCreation?>)? = null
    var dm: String? = "dm:nova"
    var getFailure: ((String) -> ClientProblem?)? = null

    /** When set, `editPersona` is refused with this problem and changes nothing. */
    var editRefusal: ClientProblem? = null
    val cursors = mutableListOf<String?>()
    val edits = mutableListOf<Pair<String, AgentPersona>>()
    val deletes = mutableListOf<String>()
    val decisions = mutableListOf<Triple<String, String, Boolean>>()
    var decideRefusal: ClientProblem? = null
    var watches = 0
    override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> {
        cursors.add(cursor)
        listing?.let { gate -> (gate() as? ClientResult.Failed)?.let { return it } }
        val start = cursor?.toInt() ?: 0
        val end = minOf(start + 8, records.size)
        return ClientResult.Ready(
            AgentPage(
                WindowedPage(
                    records.subList(start, end).toList(),
                    if (end < records.size) "$end" else null,
                    if (start > 0) "${maxOf(start - 8, 0)}" else null
                ),
                "j${records.size}"
            )
        )
    }
    override suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary> {
        getFailure?.invoke(anchor)?.let { return ClientResult.Failed(it) }
        return records.find {
            it.anchor == anchor
        }?.let { ClientResult.Ready(it) } ?: ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    }
    override suspend fun changes(account: String, journal: String): ClientResult<AgentChanges> {
        watches++
        return ClientResult.Ready(AgentChanges(changed, journal + "+", false))
    }
    override suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?> =
        pendingHandler?.invoke(account) ?: ClientResult.Ready(waiting)
    override suspend fun decideCreation(
        account: String,
        requestId: String,
        requestHash: String,
        approved: Boolean
    ): ClientResult<PendingAgentCreation> {
        decideRefusal?.let { return ClientResult.Failed(it) }
        decisions.add(Triple(requestId, requestHash, approved))
        val current = waiting
        waiting = null
        return ClientResult.Ready(
            PendingAgentCreation(
                requestId = requestId,
                state = if (approved) "authorized" else "refused",
                anchor = current?.anchor,
                name = current?.name,
                expiresAt = current?.expiresAt,
                requestHash = requestHash,
                responsibility = current?.responsibility,
                provider = current?.provider,
                model = current?.model,
                desktopDeviceId = current?.desktopDeviceId
            )
        )
    }
    override suspend fun editPersona(
        account: String,
        anchor: String,
        persona: AgentPersona,
        confirmed: Boolean
    ): ClientResult<AgentSummary> {
        if (!confirmed) return ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
        editRefusal?.let { return ClientResult.Failed(it) }
        edits.add(anchor to persona)
        val updated = records.first { it.anchor == anchor }.copy(persona = persona)
        records = records.map { if (it.anchor == anchor) updated else it }
        return ClientResult.Ready(updated)
    }
    override suspend fun delete(account: String, anchor: String, confirmed: Boolean): ClientResult<AgentSummary> {
        if (!confirmed) return ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
        deletes.add(anchor)
        val retired = records.first { it.anchor == anchor }.copy(lifecycle = AgentLifecycle.RETIRED)
        records = records.filterNot { it.anchor == anchor }
        return ClientResult.Ready(retired)
    }
    override suspend fun conversation(account: String, anchor: String): ClientResult<String?> = ClientResult.Ready(dm)
}
class FakeAgentAccounts : AccountAccessRepository {
    val revisionFeed = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    override val revisions: Flow<Int> = revisionFeed
    var reads = 0
    var result: ClientResult<AccountCatalog> = ClientResult.Ready(
        AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a")
    )
    override suspend fun list(): ClientResult<AccountCatalog> {
        reads++
        return result
    }
    override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
    override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
}
class FakeAgentSession : ClientSessionRepository {
    override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1))
    var foregroundCalls = 0
    var onForeground: suspend () -> Unit = {}
    override suspend fun foreground() {
        foregroundCalls++
        onForeground()
    }
    override suspend fun background() {
        status.value = status.value.copy(phase = ClientPhase.CLOSED)
    }
    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
}
