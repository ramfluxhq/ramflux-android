// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.ramflux.data.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.ramflux.feature.agents.impl.R

/**
 * The agent directory of the active account: `agent.list` pages into a bounded [PageWindow], filtered by name
 * over the loaded rows off the main thread. The SDK projects no agent event topic, so a refresh (resume, pull,
 * after an own change) asks `agent.watch` for the records changed after the list's journal cursor and reloads
 * only when something changed. Edits and deletes need the host confirmation; creation stays on the desktop.
 */
@HiltViewModel
class AgentsViewModel @Inject constructor(
    private val agents: AgentDirectoryRepository,
    private val accounts: AccountAccessRepository,
    private val session: ClientSessionRepository
) : ViewModel() {
    private val local = MutableStateFlow(AgentsState())
    private val channel = Channel<AgentsEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    val state = combine(local, session.status) { value, status ->
        if (status.phase == ClientPhase.OPEN) value else AgentsState(problem = uiText(R.string.agents_closed))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), AgentsState())
    private val window = PageWindow<AgentSummary>(WINDOW_PAGES) { it.anchor }
    private var visible = false
    private var owner: String? = null
    private var ownerLabel: String? = null
    private var journal: String? = null
    private var request: Job? = null
    private var reopening: Job? = null
    private var pendingJob: Job? = null
    private var pageJob: Job? = null
    private var filterJob: Job? = null
    private var ticket = 0L

    /** The reviewed change waiting for the host confirmation. */
    private sealed interface PendingOp {
        class Record(val delete: Boolean, val run: suspend () -> ClientResult<AgentSummary>) : PendingOp
        class Creation(val approved: Boolean, val run: suspend () -> ClientResult<PendingAgentCreation>) : PendingOp
    }
    private var pendingChange: PendingOp? = null
    private var pendingCreation: PendingAgentCreation? = null
    private val settledRunApprovals = HashSet<String>()
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect {
            reset()
            local.value = AgentsState()
            if (visible && it.first == ClientPhase.OPEN && session.status.value.isLive()) read()
        }
    }
    private val suspendWatch = viewModelScope.launch {
        var wasPausedWhileOpen = false
        session.status.map { it.phase to it.isLive() }.distinctUntilChanged().collect { (phase, live) ->
            if (!live) {
                if (phase == ClientPhase.OPEN) {
                    pauseJobs()
                    wasPausedWhileOpen = true
                } else {
                    wasPausedWhileOpen = false
                }
            } else if (wasPausedWhileOpen) {
                wasPausedWhileOpen = false
                if (visible && !local.value.busy) {
                    if (local.value.loaded && owner != null && local.value.problem == null) refresh() else read()
                }
            }
        }
    }
    private val accountWatch = viewModelScope.launch {
        val initialRevision = (accounts.revisions as? SharedFlow<Int>)?.replayCache?.lastOrNull()
        var skippedInitial = false
        accounts.revisions.collect { revision ->
            if (!skippedInitial && initialRevision != null && revision == initialRevision) {
                skippedInitial = true
                return@collect
            }
            skippedInitial = true
            if (!session.status.value.isLive()) return@collect
            val currentOwner = owner
            if (currentOwner != null) {
                val listed = accounts.list()
                if (!session.status.value.isLive()) return@collect
                val active = (listed as? ClientResult.Ready)?.value?.let { catalog ->
                    catalog.accounts.singleOrNull { it.id == catalog.activeId && it.unlocked }
                }
                if (active != null && active.id == currentOwner) {
                    val label = active.label?.takeIf { it.isNotBlank() }
                    ownerLabel = label
                    local.update { it.copy(account = label) }
                    if (visible) refresh()
                    return@collect
                }
            }
            reset()
            local.value = AgentsState()
            if (visible) read()
        }
    }

    fun onAction(action: AgentsAction) {
        val overlay = action == AgentsAction.Confirm || action == AgentsAction.Deny || action is AgentsAction.Visible
        if (local.value.review != null && !overlay) return
        when (action) {
            is AgentsAction.Visible -> {
                visible = action.value
                if (visible) {
                    if (session.status.value.isLive()) {
                        if (local.value.loaded && owner != null && local.value.problem == null) refresh() else read()
                    }
                } else {
                    pauseJobs()
                }
            }
            AgentsAction.Refresh -> {
                val status = session.status.value
                if (status.phase != ClientPhase.OPEN) {
                    if (status.phase != ClientPhase.OPENING && reopening?.isActive != true) {
                        reopening = viewModelScope.launch { session.foreground() }
                    }
                } else if (status.isLive() && request?.isActive != true) {
                    refresh()
                }
            }
            AgentsAction.Back -> when (local.value.page) {
                AgentsPage.LIST -> {
                    reset()
                    local.value = AgentsState()
                    viewModelScope.launch { channel.send(AgentsEvent.Back) }
                }
                AgentsPage.PROFILE -> local.update {
                    it.copy(page = AgentsPage.LIST, selected = null, selectedSyncing = false, notice = null, problem = null)
                }
                AgentsPage.EDIT -> local.update { it.copy(page = AgentsPage.PROFILE, nameIssue = null, responsibilityIssue = null) }
            }
            AgentsAction.SetupAccount -> viewModelScope.launch { channel.send(AgentsEvent.SetupAccount) }
            is AgentsAction.Query -> {
                val text = action.value.take(MAX_QUERY)
                if (text == local.value.query) return
                local.update { it.copy(query = text) }
                publish()
            }
            is AgentsAction.More -> more(action.forward)
            is AgentsAction.Select -> window.rows().find { it.anchor == action.id }?.let { record ->
                local.update {
                    it.copy(page = AgentsPage.PROFILE, selected = record.profile(), selectedSyncing = false, notice = null, problem = null)
                }
                reread(record.anchor)
            }
            AgentsAction.Edit -> local.value.selected?.takeIf { it.row.active && !local.value.selectedSyncing }?.let { profile ->
                local.update {
                    it.copy(
                        page = AgentsPage.EDIT,
                        name = profile.row.name,
                        responsibility = profile.row.responsibility,
                        nameIssue = null,
                        responsibilityIssue = null,
                        notice = null
                    )
                }
            }
            is AgentsAction.Name -> if (!local.value.busy) local.update { it.copy(name = action.value, nameIssue = null) }
            is AgentsAction.Responsibility -> if (!local.value.busy) {
                local.update {
                    it.copy(
                        responsibility = action.value,
                        responsibilityIssue = null
                    )
                }
            }
            AgentsAction.Save -> save()
            AgentsAction.Delete -> local.value.selected?.takeIf { it.row.active && !local.value.busy }?.let { profile ->
                val account = owner ?: return
                pendingChange = PendingOp.Record(delete = true) { agents.delete(account, profile.row.id, confirmed = true) }
                local.update {
                    it.copy(
                        review = AgentReview(
                            uiText(R.string.agents_delete),
                            profile.row.name,
                            uiText(R.string.agents_delete_explanation),
                            ownerLabel.orEmpty()
                        )
                    )
                }
            }
            AgentsAction.Message -> message()
            AgentsAction.ApprovePending -> reviewCreation(approved = true)
            AgentsAction.DeclinePending -> reviewCreation(approved = false)
            is AgentsAction.DecideRunApproval -> decideRunApproval(action.approvalId, action.approved)
            AgentsAction.Deny -> {
                pendingChange = null
                local.update { it.copy(review = null) }
            }
            AgentsAction.Confirm -> if (local.value.review != null && request?.isActive != true) apply()
        }
    }

    private fun pauseJobs() {
        request?.cancel()
        pendingJob?.cancel()
        pageJob?.cancel()
        filterJob?.cancel()
        ticket++
        local.update { it.copy(loading = false, loadingMore = false) }
    }

    private fun reset() {
        request?.cancel()
        pendingJob?.cancel()
        pageJob?.cancel()
        filterJob?.cancel()
        ticket++
        owner = null
        ownerLabel = null
        journal = null
        pendingChange = null
        pendingCreation = null
        settledRunApprovals.clear()
        window.reset(WindowedPage(emptyList(), null, null))
    }

    /** Reads the first page of agents (hydrating cached first page on frame 0 when available) and loads pending items asynchronously. */
    private fun read() {
        if (!visible || !session.status.value.isLive() || local.value.busy) return
        request?.cancel()
        pendingJob?.cancel()
        pageJob?.cancel()
        val expected = ++ticket
        val generation = session.status.value.generation
        val hydratedFromCache = seedCachedFirstPage()
        if (!hydratedFromCache) {
            local.update { it.copy(loading = !it.loaded, problem = null) }
        }
        request = viewModelScope.launch {
            try {
                val account = account(expected, generation) ?: return@launch
                val listed = agents.agentPage(account.id)
                current(expected, generation)
                if (account(expected, generation, account.id) == null) return@launch
                when (listed) {
                    is ClientResult.Ready -> {
                        window.reset(listed.value.page)
                        journal = listed.value.journal
                        local.update {
                            it.copy(
                                loaded = true,
                                loading = false,
                                account = account.label?.takeIf { label -> label.isNotBlank() }
                            )
                        }
                        publish()
                        loadPendingCreation(account.id, expected, generation)
                    }
                    else -> failure(listed)
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loading = false) }
            }
        }
    }

    private fun seedCachedFirstPage(): Boolean {
        if (local.value.loaded) return false
        val cachedAccount = accounts.cachedActiveAccount() ?: return false
        val cached = agents.cachedFirstPage(cachedAccount.id) ?: return false
        owner = cachedAccount.id
        ownerLabel = cachedAccount.label?.takeIf { it.isNotBlank() }
        journal = cached.journal
        window.reset(cached.page)
        val query = local.value.query
        val shown = cached.page.rows
            .filter { query.isBlank() || it.persona.name.contains(query, ignoreCase = true) }
            .map { it.row() }
            .toPersistentList()
        local.update {
            it.copy(
                loaded = true,
                loading = false,
                account = ownerLabel,
                rows = shown,
                loadedCount = cached.page.rows.size,
                hasMore = window.next != null,
                hasBefore = window.previous != null,
                problem = null
            )
        }
        return true
    }

    /** Loads pending desktop agent creation and pending tool run approvals concurrently without blocking an already-loaded agent list. */
    private fun loadPendingCreation(accountId: String, expected: Long, generation: Long) {
        pendingJob?.cancel()
        pendingJob = viewModelScope.launch {
            val (waiting, approvalsRes) = coroutineScope {
                val waitingDeferred = async { agents.pendingCreation(accountId) }
                val approvalsDeferred = async { agents.listApprovals(accountId, includeDecided = false) }
                waitingDeferred.await() to approvalsDeferred.await()
            }
            if (!visible || ticket != expected || owner != accountId ||
                session.status.value.generation != generation ||
                !session.status.value.isLive()
            ) {
                return@launch
            }
            if (waiting is ClientResult.Ready) {
                pendingCreation = waiting.value
                local.update { it.copy(pending = waiting.value?.row()) }
            }
            if (approvalsRes is ClientResult.Ready) {
                val activeIds = approvalsRes.value.filter { it.pending }.mapTo(HashSet()) { it.approvalId }
                settledRunApprovals.retainAll(activeIds)
                val rows = approvalsRes.value
                    .filter { it.pending && it.approvalId !in settledRunApprovals }
                    .map { it.toRow(window.rows()) }
                    .toPersistentList()
                local.update { it.copy(runApprovals = rows) }
            }
        }
    }

    private fun decideRunApproval(approvalId: String, approved: Boolean) {
        val accountId = owner ?: return
        if (!session.status.value.isLive()) return
        val existing = local.value.runApprovals.firstOrNull { it.approvalId == approvalId } ?: return
        settledRunApprovals += approvalId
        local.update { screen ->
            screen.copy(
                runApprovals = screen.runApprovals.filterNot { it.approvalId == approvalId }.toPersistentList(),
                problem = null
            )
        }
        val expected = ticket
        val generation = session.status.value.generation
        viewModelScope.launch {
            when (val res = agents.decideApproval(accountId, approvalId, approved)) {
                is ClientResult.Ready -> {
                    loadPendingCreation(accountId, expected, generation)
                }
                is ClientResult.Failed -> {
                    if (isStaleApprovalFailure(res.problem)) {
                        loadPendingCreation(accountId, expected, generation)
                    } else {
                        settledRunApprovals -= approvalId
                        if (owner == accountId && session.status.value.generation == generation) {
                            local.update { screen ->
                                val restored = if (screen.runApprovals.any { it.approvalId == approvalId }) {
                                    screen.runApprovals
                                } else {
                                    (listOf(existing) + screen.runApprovals).toPersistentList()
                                }
                                screen.copy(
                                    runApprovals = restored,
                                    problem = if (res.problem.outcome == ClientOutcome.UNKNOWN) {
                                        uiText(R.string.agents_unknown)
                                    } else {
                                        res.problem.message()
                                    }
                                )
                            }
                        }
                    }
                }
                is ClientResult.Unavailable -> {
                    settledRunApprovals -= approvalId
                    if (owner == accountId && session.status.value.generation == generation) {
                        local.update { it.copy(problem = uiText(R.string.agents_unavailable)) }
                    }
                }
            }
        }
    }

    /** Asks `agent.watch` what changed after the journal cursor; reloads the window only when something did. */
    private fun refresh() {
        val account = owner
        val cursor = journal
        if (account == null || cursor == null || !local.value.loaded) {
            read()
            return
        }
        if (!visible || !session.status.value.isLive() || local.value.busy) return
        val expected = ++ticket
        val generation = session.status.value.generation
        request = viewModelScope.launch {
            val changed = agents.changes(account, cursor)
            current(expected, generation)
            when (changed) {
                is ClientResult.Ready -> if (changed.value.records.isEmpty() && !changed.value.more) {
                    journal = changed.value.journal
                    loadPendingCreation(account, expected, generation)
                } else {
                    val selected = local.value.selected?.row?.id
                    read()
                    selected?.let { id -> changed.value.records.find { it.anchor == id } }?.let { record ->
                        local.update { screen ->
                            screen.copy(
                                selected = record.profile(),
                                selectedSyncing = false,
                                notice = if (screen.selectedSyncing) null else screen.notice
                            )
                        }
                    }
                }
                // A cursor the SDK no longer accepts (or any failure) falls back to a full read.
                else -> read()
            }
        }
    }

    private fun more(forward: Boolean) {
        val account = owner ?: return
        if (local.value.page != AgentsPage.LIST || request?.isActive == true || pageJob?.isActive == true) return
        val cursor = (if (forward) window.next else window.previous) ?: return
        val expected = ticket
        val generation = session.status.value.generation
        local.update { it.copy(loadingMore = true) }
        pageJob = viewModelScope.launch {
            try {
                val result = agents.agentPage(account, cursor)
                current(expected, generation)
                when (result) {
                    is ClientResult.Ready -> {
                        if (forward) window.append(result.value.page) else window.prepend(result.value.page)
                        publish()
                    }
                    else -> failure(result)
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loadingMore = false) }
            }
        }
    }

    /** Projects and filters the loaded window off the main thread (at most a few hundred rows). */
    private fun publish() {
        val rows = window.rows()
        val query = local.value.query
        val more = window.next != null
        val before = window.previous != null
        filterJob?.cancel()
        filterJob = viewModelScope.launch {
            val shown = withContext(Dispatchers.Default) {
                rows.asSequence().filter { query.isBlank() || it.persona.name.contains(query, ignoreCase = true) }.map { it.row() }.toList()
            }
            local.update { it.copy(rows = shown.toPersistentList(), loadedCount = rows.size, hasMore = more, hasBefore = before) }
        }
    }

    private fun reread(anchor: String) {
        val account = owner ?: return
        val expected = ++ticket
        val generation = session.status.value.generation
        request?.cancel()
        request = viewModelScope.launch {
            val result = agents.agent(account, anchor)
            current(expected, generation)
            when (result) {
                is ClientResult.Ready -> local.update { screen ->
                    if (screen.selected?.row?.id == anchor) {
                        screen.copy(selected = result.value.profile(), selectedSyncing = false, notice = null)
                    } else {
                        screen
                    }
                }
                is ClientResult.Failed -> if (
                    result.problem.statusName == AGENT_NOT_FOUND &&
                    local.value.selected?.row?.id == anchor
                ) {
                    local.update { screen ->
                        if (screen.selected?.row?.id == anchor) {
                            screen.copy(
                                selectedSyncing = true,
                                notice = uiText(R.string.agents_syncing_details),
                                problem = null
                            )
                        } else {
                            screen
                        }
                    }
                } else {
                    failure(result)
                }
                is ClientResult.Unavailable -> failure(result)
            }
        }
    }

    private fun save() {
        val screen = local.value
        val profile = screen.selected?.takeIf { it.row.active && !screen.selectedSyncing } ?: return
        val account = owner ?: return
        if (screen.busy) return
        val persona = AgentPersona(screen.name, profile.avatar, screen.responsibility)
        val nameIssue = when {
            persona.name.isBlank() -> uiText(R.string.agents_name_required)
            persona.name.toByteArray().size > AgentPersona.MAX_NAME_BYTES -> uiText(R.string.agents_name_limit)
            else -> null
        }
        val responsibilityIssue = when {
            persona.responsibility.isBlank() -> uiText(R.string.agents_responsibility_required)
            persona.responsibility.toByteArray().size > AgentPersona.MAX_RESPONSIBILITY_BYTES -> uiText(
                R.string.agents_responsibility_limit
            )
            else -> null
        }
        if (nameIssue != null || responsibilityIssue != null || !persona.valid) {
            local.update { it.copy(nameIssue = nameIssue, responsibilityIssue = responsibilityIssue) }
            return
        }
        pendingChange = PendingOp.Record(delete = false) { agents.editPersona(account, profile.row.id, persona, confirmed = true) }
        local.update {
            it.copy(
                review = AgentReview(
                    uiText(R.string.agents_edit),
                    persona.name,
                    uiText(R.string.agents_edit_explanation),
                    ownerLabel.orEmpty()
                )
            )
        }
    }

    private fun reviewCreation(approved: Boolean) {
        val creation = pendingCreation ?: return
        val hash = creation.requestHash?.takeIf { it.isNotBlank() } ?: return
        val account = owner ?: return
        if (creation.state != "authorization_pending" || local.value.busy) return
        pendingChange = PendingOp.Creation(approved) {
            agents.decideCreation(account, creation.requestId, hash, approved)
        }
        val operation = uiText(if (approved) R.string.agents_pending_approve else R.string.agents_pending_decline)
        val explanation = uiText(if (approved) R.string.agents_pending_approve_explanation else R.string.agents_pending_decline_explanation)
        local.update {
            it.copy(
                review = AgentReview(
                    operation = operation,
                    target = creation.name?.takeIf { n -> n.isNotBlank() } ?: creation.requestId,
                    explanation = explanation,
                    account = ownerLabel.orEmpty()
                )
            )
        }
    }

    /** Runs the reviewed edit, delete, or creation decision after the host confirmation. */
    private fun apply() {
        val change = pendingChange ?: return
        val account = owner ?: return
        pendingChange = null
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(review = null, busy = true, problem = null, notice = null) }
        request = viewModelScope.launch {
            var done = false
            try {
                if (account(expected, generation, account) == null) return@launch
                when (change) {
                    is PendingOp.Record -> {
                        val result = change.run()
                        current(expected, generation)
                        when (result) {
                            is ClientResult.Ready -> {
                                done = true
                                if (change.delete) {
                                    window.remove(result.value.anchor)
                                    publish()
                                    local.update {
                                        it.copy(
                                            page = AgentsPage.LIST,
                                            selected = null,
                                            selectedSyncing = false,
                                            notice = uiText(R.string.agents_deleted)
                                        )
                                    }
                                } else {
                                    local.update {
                                        val saved = result.value.profile()
                                        it.copy(
                                            page = AgentsPage.PROFILE,
                                            selected = saved,
                                            selectedSyncing = false,
                                            notice = uiText(R.string.agents_saved)
                                        )
                                    }
                                }
                            }
                            is ClientResult.Failed -> local.update {
                                it.copy(
                                    problem = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                                        uiText(R.string.agents_unknown)
                                    } else {
                                        result.problem.message()
                                    }
                                )
                            }
                            is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.agents_unavailable)) }
                        }
                    }
                    is PendingOp.Creation -> {
                        val result = change.run()
                        current(expected, generation)
                        when (result) {
                            is ClientResult.Ready -> {
                                done = true
                                val stillPending = result.value.takeIf { it.state == "authorization_pending" }
                                pendingCreation = stillPending
                                local.update {
                                    it.copy(
                                        pending = stillPending?.row(),
                                        notice = uiText(
                                            if (change.approved) R.string.agents_pending_approved else R.string.agents_pending_declined
                                        )
                                    )
                                }
                            }
                            is ClientResult.Failed -> local.update {
                                it.copy(
                                    problem = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                                        uiText(R.string.agents_unknown)
                                    } else {
                                        result.problem.message()
                                    }
                                )
                            }
                            is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.agents_unavailable)) }
                        }
                    }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(busy = false) }
            }
            if (done) refresh()
        }
    }

    /** Opens the existing direct conversation with the agent, or explains that none exists on this phone yet. */
    private fun message() {
        val profile = local.value.selected?.takeIf { it.row.active } ?: return
        val account = owner ?: return
        if (request?.isActive == true || local.value.busy) return
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(busy = true, notice = null, problem = null) }
        request = viewModelScope.launch {
            try {
                val result = agents.conversation(account, profile.row.id)
                current(expected, generation)
                if (account(expected, generation, account) == null) return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        val conversation = result.value
                        if (conversation == null) {
                            local.update { it.copy(notice = uiText(R.string.agents_no_conversation)) }
                        } else {
                            channel.send(AgentsEvent.OpenChat(account, conversation))
                        }
                    }
                    else -> failure(result)
                }
            } finally {
                if (expected == ticket) local.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun account(expected: Long, generation: Long, required: String? = null): AccountSummary? {
        val result = accounts.list()
        current(expected, generation)
        if (result !is ClientResult.Ready) {
            owner = null
            local.value = AgentsState(
                problem = when (result) {
                    is ClientResult.Failed -> result.problem.message()
                    else -> uiText(R.string.agents_unavailable)
                }
            )
            return null
        }
        val selected = result.value.accounts.singleOrNull { it.id == result.value.activeId && it.unlocked }
        if (selected == null || (required != null && selected.id != required) || (owner != null && owner != selected.id)) {
            reset()
            local.value = AgentsState(
                accountRequired = selected == null,
                problem = selected?.let { uiText(R.string.agents_account_changed) }
            )
            return null
        }
        owner = selected.id
        ownerLabel = selected.label?.takeIf { it.isNotBlank() }
        local.update { it.copy(accountRequired = false) }
        return selected
    }

    private fun failure(result: ClientResult<*>) {
        local.update {
            it.copy(
                problem = when (result) {
                    is ClientResult.Failed -> result.problem.message()
                    is ClientResult.Unavailable -> uiText(R.string.agents_unavailable)
                    is ClientResult.Ready -> null
                }
            )
        }
    }

    private suspend fun current(expected: Long, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (!visible || ticket != expected || session.status.value.generation != generation ||
            !session.status.value.isLive()
        ) {
            throw CancellationException("retired agents")
        }
    }

    private companion object {
        /** Twelve SDK pages of eight agents: at most 96 rows held. */
        const val WINDOW_PAGES = 12
        const val MAX_QUERY = 256
        const val AGENT_NOT_FOUND = "agent_not_found"
    }
}

private fun ClientProblem.message() = if (check == "field_invalid" || statusName == "field_invalid") {
    fieldInvalid(cause)
} else {
    failureSentence(code, statusName, check)
}

/**
 * PRX refused an agent profile value (`field_invalid`). A known profile field is named by its label; any other field
 * gets the generic line. The PRX field key and message are never shown.
 */
internal fun fieldInvalid(cause: String?): UiText {
    val label = PROFILE_FIELDS.entries.firstOrNull { (key, _) -> cause?.contains(key) == true }?.value
        ?: return uiText(R.string.agents_value_rejected)
    return uiText(R.string.agents_field_not_accepted, uiText(label))
}

/** PRX agent configuration keys and the labels of the profile fields they hold; the longest keys are matched first. */
private val PROFILE_FIELDS = linkedMapOf(
    "profile.display_name" to R.string.agents_name,
    "profile.description" to R.string.agents_responsibility,
    "profile.avatar" to R.string.agents_field_avatar,
    "system_prompt" to R.string.agents_field_instructions
)

/** The Kit glyph for a stored avatar token; anything else is the generic agent glyph. */
private fun avatarIcon(avatar: String) = when (avatar.lowercase()) {
    "orbit" -> "orbit"
    "prism", "gem", "diamond" -> "gem"
    "waves" -> "waves"
    "star" -> "star"
    "user", "person" -> "user-round"
    else -> "bot"
}

private fun AgentSummary.row() = AgentRow(
    anchor,
    persona.name.trim(),
    persona.responsibility.trim(),
    avatarIcon(persona.avatar),
    uiText(
        when (lifecycle) {
            AgentLifecycle.ACTIVE -> R.string.agents_status_active
            AgentLifecycle.RETIRED -> R.string.agents_status_deleted
            AgentLifecycle.UNKNOWN -> R.string.agents_status_unknown
        }
    ),
    lifecycle == AgentLifecycle.ACTIVE
)

private fun AgentSummary.profile(): AgentProfile {
    val syncingStub = persona.name.isBlank()
    return AgentProfile(
        row(),
        persona.avatar,
        when {
            role == "named" -> uiText(R.string.agents_role_named)
            role.isBlank() && syncingStub -> uiText(R.string.agents_status_syncing)
            else -> uiText(R.string.agents_role_other, UiText.Data(role.ifBlank { "-" }))
        },
        access.dm.audience(access.allowedHumans, syncingStub),
        access.groupInviters.audience(access.allowedHumans, syncingStub)
    )
}

private fun String.audience(allowed: Int, syncingStub: Boolean) = when (this) {
    "owner" -> uiText(R.string.agents_access_owner)
    "contacts" -> uiText(R.string.agents_access_contacts)
    "allowlist" -> UiText.Quantity(R.plurals.agents_access_allowlist, allowed.toULong())
    "open" -> uiText(R.string.agents_access_open)
    else -> if (isBlank() && syncingStub) {
        uiText(R.string.agents_status_syncing)
    } else {
        uiText(R.string.agents_status_unknown)
    }
}

private fun PendingAgentCreation.row() = PendingRow(
    id = requestId,
    name = name,
    state = uiText(if (state == "authorization_pending") R.string.agents_pending_waiting else R.string.agents_status_unknown),
    expiry = expiresAt?.let { UiText.DateTime(it) },
    canDecide = state == "authorization_pending" && !requestHash.isNullOrBlank(),
    model = formattedModel,
    responsibility = responsibility,
    desktopDeviceId = desktopDeviceId
)

private fun AgentRunApproval.toRow(knownAgents: List<AgentSummary>): AgentRunApprovalRow {
    val resolvedName = knownAgents.firstOrNull { it.anchor == agent }?.persona?.name?.trim()?.takeIf { it.isNotEmpty() }
        ?: agent.trim()
    return AgentRunApprovalRow(
        approvalId = approvalId,
        conversationId = conversationId,
        agentLabel = resolvedName,
        tool = tool.trim(),
        preview = preview.trim(),
        expiresAt = expiresAt.trim()
    )
}

private fun isStaleApprovalFailure(problem: ClientProblem): Boolean {
    val tokens = listOfNotNull(problem.statusName, problem.check, problem.cause)
        .map { it.lowercase(java.util.Locale.ROOT) }
    return problem.code == 18 || tokens.any { token ->
        "approval_already_decided" in token ||
            "approval_expired" in token ||
            "approval_not_found" in token ||
            "already_decided" in token ||
            "not_pending" in token ||
            token == "expired" ||
            token == "not_found"
    }
}
