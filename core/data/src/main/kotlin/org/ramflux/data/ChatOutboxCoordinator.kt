// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reconciled state of an outbox row after consulting `conversation.send.pending` and `conversation.send.status`. */
enum class ReconciledSendState {
    /** Not known to be running or failed in the SDK; eligible for automatic resend when open. */
    QUEUED,
    /** Still live / delivering in the SDK; stay in `SENDING` and await `conversation.send.changed`. */
    IN_FLIGHT,
    /** Terminal failure reported by `conversation.send.status` (`phase == "failed"`); show failed with tap-to-retry. */
    FAILED,
}

/** Result of [ChatOutboxCoordinator.reconcileDetailed]: remaining rows, their reconciled states, and pruned rows. */
data class ReconciledOutbox(
    val sends: List<QueuedSend>,
    val states: Map<String, ReconciledSendState> = emptyMap(),
    val pruned: List<QueuedSend> = emptyList(),
    val errorCodes: Map<String, String> = emptyMap(),
    val deliveredMessageIds: Map<String, String> = emptyMap(),
) {
    override fun toString() = "ReconciledOutbox(count=${sends.size}, pruned=${pruned.size})"
}

/**
 * The chat outbox of the process and the one gate of its sends. Every read and write of the outbox store goes through it,
 * the view models' and the media queue's alike, and every send of an outbox entry runs through [send] in [scope], not in a
 * screen's scope, so the send and the bookkeeping of its outcome go on when the chat closes, the account locks or the screen
 * is recreated.
 *
 * A send refused until an identity or membership review ([SendBlock]) is marked blocked in the store before its result is
 * returned to anyone, and its operation is never sent again by any path of this process: [send] refuses it without calling,
 * every write keeps the mark (a stale unblocked snapshot never undoes it), and a load reports it blocked. Only the person's
 * resend after the review sends the entry again, under a new operation id. A delivered send leaves the store here, whether
 * or not its chat is still open.
 *
 * The [Mutex] serialises the store accesses that read or apply the refused operations; it is never held across the send call
 * itself, and nothing under it waits for a send lock.
 */
class ChatOutboxCoordinator(private val store: ChatOutboxRepository, private val scope: CoroutineScope) : ChatOutboxRepository by store {
    private data class Key(val account: String, val conversation: String, val operation: String)

    private val guard = Mutex()
    private val refused = LinkedHashSet<Key>()
    private val inflight = HashMap<Key, Deferred<ClientResult<SendReceipt>>>()
    private val knownConversations = HashMap<String, LinkedHashSet<String>>()
    private var flushJob: Job? = null

    /**
     * The rows of the conversation under the lock. A row is blocked when it is stored blocked or its operation was refused in
     * this process. Blocked rows seed the refused set.
     */
    override suspend fun load(account: String, conversation: String): List<QueuedSend> = guard.withLock {
        store.load(account, conversation).also { rows ->
            trackConversationLocked(account, conversation, rows.isNotEmpty())
            rows.filter { it.blocked }.forEach { remember(Key(account, conversation, it.operation)) }
        }.let { rows -> applyRefused(account, conversation, rows) }
    }

    /**
     * A whole-list write under the lock. A row stays blocked when the stored row with the same id and operation is blocked,
     * or its operation was refused in this process.
     */
    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> = guard.withLock {
        val stored = store.load(account, conversation)
        val merged = applyRefused(account, conversation, sends).map { send ->
            if (!send.blocked && stored.any { it.id == send.id && it.operation == send.operation && it.blocked }) send.copy(blocked = true) else send
        }
        store.save(account, conversation, merged).also {
            if (it is ClientResult.Ready) trackConversationLocked(account, conversation, merged.isNotEmpty())
        }
    }

    override suspend fun update(account: String, conversation: String, change: (List<QueuedSend>) -> List<QueuedSend>): ClientResult<Unit> =
        guard.withLock {
            var nextEmpty = false
            store.update(account, conversation) {
                val updated = applyRefused(account, conversation, change(it))
                nextEmpty = updated.isEmpty()
                updated
            }.also {
                if (it is ClientResult.Ready) trackConversationLocked(account, conversation, !nextEmpty)
            }
        }

    override suspend fun edit(account: String, conversation: String, change: (List<QueuedSend>) -> List<QueuedSend>?): ClientResult<Boolean> =
        guard.withLock {
            var changedToEmpty: Boolean? = null
            store.edit(account, conversation) { list ->
                change(list)?.let {
                    val updated = applyRefused(account, conversation, it)
                    changedToEmpty = updated.isEmpty()
                    updated
                }
            }.also {
                val empty = changedToEmpty
                if (it is ClientResult.Ready && it.value && empty != null) {
                    trackConversationLocked(account, conversation, !empty)
                }
            }
        }

    /** Removes the stored sends of [account] and forgets its refused operations. */
    override suspend fun clearAccount(account: String) {
        guard.withLock {
            store.clearAccount(account)
            refused.removeAll { it.account == account }
            knownConversations.remove(account)
        }
    }

    override suspend fun pendingConversations(account: String): Set<String> {
        val persisted = store.pendingConversations(account)
        val tracked = guard.withLock { knownConversations[account]?.toSet().orEmpty() }
        return persisted + tracked
    }

    /**
     * Subscribes process-wide to [connectivity.networkChanges] (and open/resumed session transitions) so queued text
     * sends across every conversation flush automatically as soon as the phone regains connectivity.
     */
    fun startNetworkFlush(
        connectivity: NetworkConnectivity,
        session: ClientSessionRepository,
        history: MessageHistoryRepository,
    ): Job {
        flushJob?.cancel()
        val job = scope.launch {
            launch {
                connectivity.networkChanges.collect {
                    triggerFlush(session, connectivity, history)
                }
            }
            launch {
                session.status
                    .map { Triple(it.phase == ClientPhase.OPEN && !it.suspended && it.appLock == AppLockPhase.OPEN, it.shownAccount, it.generation) }
                    .distinctUntilChanged()
                    .collect { (ready, account, _) ->
                        if (ready && account != null && connectivity.isOnline()) {
                            scope.launch { flushAllQueued(account, history) }
                        }
                    }
            }
        }
        flushJob = job
        return job
    }

    /**
     * Triggers an immediate non-blocking flush of all queued text sends for the active open account if the session is
     * foregrounded, unlocked, and online. Safe to call after foreground resume or notification-wake handoff even when
     * `session.status` was already `OPEN && !suspended` during a background push wake.
     */
    fun triggerFlush(
        session: ClientSessionRepository,
        connectivity: NetworkConnectivity,
        history: MessageHistoryRepository,
    ) {
        val snapshot = session.status.value
        val account = snapshot.shownAccount ?: return
        if (snapshot.phase != ClientPhase.OPEN || snapshot.suspended || snapshot.appLock != AppLockPhase.OPEN) return
        if (!connectivity.isOnline()) return
        scope.launch { flushAllQueued(account, history) }
    }

    /**
     * Reconciles and retries every eligible `QUEUED` text send across ALL conversations of [account], not only the
     * currently visible chat. Refused, blocked, paused, cancelled, deleting, definite-failed, and media-backed entries
     * are untouched (media uploads are driven by [MediaTransfers]).
     */
    suspend fun flushAllQueued(account: String, history: MessageHistoryRepository): Int {
        if (!readable(account)) return 0
        val fromSdk = (history.pendingSends(account) as? ClientResult.Ready)?.value?.sends
            ?.mapTo(LinkedHashSet()) { it.conversationId }.orEmpty()
        val conversations = pendingConversations(account) + fromSdk
        if (conversations.isEmpty()) return 0
        var attempted = 0
        coroutineScope {
            for (conversation in conversations) {
                if (!readable(account)) break
                val reconciled = reconcileDetailed(account, conversation, history)
                for (row in reconciled.sends) {
                    if (row.blocked || row.cancelled || row.deleting || row.paused || row.stopped || row.definite) continue
                    if (row.media.isNotEmpty() || row.prepares.isNotEmpty()) continue
                    if (reconciled.states[row.operation] != ReconciledSendState.QUEUED) continue
                    attempted++
                    launch {
                        send(account, conversation, row.id, row.operation) {
                            history.send(account, conversation, row.text, row.operation)
                        }
                    }
                }
            }
        }
        return attempted
    }

    private fun trackConversationLocked(account: String, conversation: String, hasRows: Boolean) {
        if (hasRows) {
            knownConversations.getOrPut(account) { LinkedHashSet() }.add(conversation)
        } else {
            knownConversations[account]?.let { set ->
                set.remove(conversation)
                if (set.isEmpty()) knownConversations.remove(account)
            }
        }
    }

    /**
     * Runs [call] in [scope] for the entry [id] under [operation]. A refused or stored-blocked operation returns its refusal
     * without calling; an operation in flight joins the running call. A refusal is recorded (refused set and stored flag), and a
     * delivered entry removed from the store, before this returns, for every caller and even when the caller went away.
     */
    suspend fun send(
        account: String,
        conversation: String,
        id: String,
        operation: String,
        call: suspend () -> ClientResult<SendReceipt>
    ): ClientResult<SendReceipt> {
        val key = Key(account, conversation, operation)
        var fresh = false
        val running = guard.withLock {
            if (key in refused) return refusal()
            if (store.load(account, conversation).any { it.operation == operation && it.blocked }) {
                remember(key)
                return refusal()
            }
            inflight[key] ?: scope.async(start = CoroutineStart.LAZY) { run(key, id, call) }.also {
                inflight[key] = it
                fresh = true
            }
        }
        if (fresh) running.start()
        return running.await()
    }

    /** True when [operation] of the conversation was refused for a review in this process or is stored blocked. */
    suspend fun blocked(account: String, conversation: String, operation: String): Boolean = guard.withLock {
        Key(account, conversation, operation) in refused || store.load(account, conversation).any { it.operation == operation && it.blocked }
    }

    /**
     * Reconciles stored outbox entries for [conversation] against the SDK's `conversation.send.pending` and
     * `conversation.send.status` after reconnect or unlock. Entries that the SDK already delivered, completed, or
     * cancelled are pruned from the local outbox so they are never re-sent.
     */
    suspend fun reconcile(
        account: String,
        conversation: String,
        history: MessageHistoryRepository
    ): List<QueuedSend> = reconcileDetailed(account, conversation, history).sends

    /**
     * Like [reconcile], also reporting whether each remaining entry is still [ReconciledSendState.IN_FLIGHT],
     * [ReconciledSendState.FAILED] (`phase == "failed"`), or [ReconciledSendState.QUEUED].
     */
    suspend fun reconcileDetailed(
        account: String,
        conversation: String,
        history: MessageHistoryRepository
    ): ReconciledOutbox {
        val current = load(account, conversation)
        if (current.isEmpty()) return ReconciledOutbox(current)
        val activeKeys = guard.withLock { inflight.keys.toSet() }
        // Warm pending list for observability / prepare-backed sends; ignore unavailable/failed gracefully.
        val pendingByOp = when (val page = history.pendingSends(account)) {
            is ClientResult.Ready -> page.value.sends
                .filter { it.conversationId == conversation }
                .associateBy { it.operationId }
            else -> emptyMap()
        }
        val pruneOps = HashSet<String>()
        val states = HashMap<String, ReconciledSendState>()
        val errorCodes = HashMap<String, String>()
        val deliveredMessageIds = HashMap<String, String>()
        for (row in current) {
            val key = Key(account, conversation, row.operation)
            if (key in activeKeys) {
                // An in-process send is already running under this key; restore as QUEUED so a reopened screen joins it.
                states[row.operation] = ReconciledSendState.QUEUED
                continue
            }
            // A send still listed in conversation.send.pending stays in outbox; live non-paused ones wait for events.
            val pending = pendingByOp[row.operation]
            if (pending != null) {
                states[row.operation] = if (pending.live && !pending.drainPaused) {
                    ReconciledSendState.IN_FLIGHT
                } else {
                    ReconciledSendState.QUEUED
                }
                continue
            }
            when (val status = history.sendStatus(account, row.operation)) {
                is ClientResult.Ready -> {
                    val info = status.value
                    when {
                        info.delivered == true || info.phase == "completed" || info.cancelled -> {
                            pruneOps += row.operation
                            if (!info.cancelled && (info.delivered == true || info.phase == "completed")) {
                                info.messageId?.takeIf { it.isNotEmpty() }?.let { deliveredMessageIds[row.operation] = it }
                            }
                        }
                        info.phase == "failed" -> {
                            states[row.operation] = ReconciledSendState.FAILED
                            info.errorCode?.let { errorCodes[row.operation] = it }
                        }
                        info.phase in IN_FLIGHT_PHASES -> states[row.operation] = ReconciledSendState.IN_FLIGHT
                        else -> states[row.operation] = ReconciledSendState.QUEUED
                    }
                }
                else -> states[row.operation] = ReconciledSendState.QUEUED
            }
        }
        if (pruneOps.isEmpty()) return ReconciledOutbox(current, states, errorCodes = errorCodes)
        val pruned = current.filter { it.operation in pruneOps }
        guard.withLock {
            store.update(account, conversation) { rows -> rows.filterNot { it.operation in pruneOps } }
        }
        return ReconciledOutbox(load(account, conversation), states, pruned, errorCodes, deliveredMessageIds)
    }

    /** Removes a previously pending outbox entry once `conversation.send.changed` confirms submission. */
    suspend fun completePending(account: String, conversation: String, operation: String) {
        guard.withLock {
            store.update(account, conversation) { rows -> rows.filterNot { it.operation == operation } }
        }
    }

    /** Marks a pending outbox entry blocked when `conversation.send.changed` reports a review refusal. */
    suspend fun blockPending(account: String, conversation: String, operation: String) {
        val key = Key(account, conversation, operation)
        guard.withLock {
            remember(key)
            store.edit(account, conversation) { stored ->
                if (stored.none { it.operation == operation && !it.blocked }) {
                    null
                } else {
                    stored.map { if (it.operation == operation) it.copy(blocked = true) else it }
                }
            }
        }
    }

    private suspend fun run(key: Key, id: String, call: suspend () -> ClientResult<SendReceipt>): ClientResult<SendReceipt> {
        try {
            val result = call()
            withContext(NonCancellable) {
                if (result is ClientResult.Failed && SendBlock.of(result.problem) != null) {
                    guard.withLock {
                        remember(key)
                        store.edit(key.account, key.conversation) { stored ->
                            if (stored.none { it.id == id && it.operation == key.operation && !it.blocked }) {
                                null
                            } else {
                                stored.map { if (it.id == id && it.operation == key.operation) it.copy(blocked = true) else it }
                            }
                        }
                    }
                } else if (result is ClientResult.Ready && !result.value.pending) {
                    guard.withLock {
                        store.update(key.account, key.conversation) { stored -> stored.filterNot { it.id == id && it.operation == key.operation } }
                    }
                }
            }
            return result
        } finally {
            withContext(NonCancellable) { guard.withLock { inflight.remove(key) } }
        }
    }

    private fun applyRefused(account: String, conversation: String, rows: List<QueuedSend>): List<QueuedSend> = rows.map { row ->
        if (!row.blocked && Key(account, conversation, row.operation) in refused) row.copy(blocked = true) else row
    }

    private fun remember(key: Key) {
        refused.remove(key)
        refused.add(key)
        while (refused.size > REFUSED_LIMIT) refused.remove(refused.first())
    }

    private fun refusal(): ClientResult<SendReceipt> = ClientResult.Failed(
        ClientProblem(ClientFailureKind.FAILED, REFUSAL_CODE, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
    )

    private companion object {
        const val REFUSED_LIMIT = 512
        const val REFUSAL_CODE = 4
        val IN_FLIGHT_PHASES = setOf("committed", "granted", "admitted", "delivering", "submitting", "pending")
    }
}
