// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/** Account session state transition published by Core on `account.session.changed`. */
data class SessionChangedEvent(val accountId: String, val state: String, val reason: String?)

/**
 * The shared event fan-out. The C ABI has one event queue per core, so every collector in the app
 * (two panes, the shell, background work) shares one native subscription whose topics are the union
 * of what the collectors asked for.
 *
 * - Back-pressure: each collector has its own bounded buffer. The native pump never waits for a
 *   collector; a collector that falls [capacity] events behind loses its buffered events and gets a
 *   `resync_required` terminal of its own, while the other collectors continue unaffected.
 * - Automatic resync: on native overflow (status 27) or an in-band `stream.lagged` frame (whatever its
 *   reason, `backlog_overflow` included, except the terminal close below) the hub resets the native queue itself, tells every collector
 *   `resync_required` (they reload their snapshots) and reopens the subscription. Collectors stay
 *   registered across the reopen, so no event after the reopen is lost; [CoreUpdate.Terminal] does not
 *   end a collector's flow.
 * - A subscription the SDK closed without being asked (status 26 `Closed`, or a native stream that
 *   ended without a terminal while the client is not closing) is not terminal either: the SDK can drop
 *   an unread subscription with a large backlog without a `stream.lagged` first. The hub waits a
 *   capped exponential backoff ([closeBackoffMs], up to 30 s), tells every collector `resync_required`
 *   and opens a fresh subscription from the journal head. It never locks an account and is not the app
 *   lock (the terminal close below is never reopened by this backoff). A client that is closing
 *   ([closing]) still ends its collectors at once.
 * - A collector whose topics are not yet covered reopens the shared subscription with the union;
 *   the existing collectors get `resync_required` because the reopen starts at the journal head.
 * - The subscription follows one account. A collector for another account replaces it; collectors
 *   of the previous account receive [CoreError.Closed] and end.
 * - The shared subscription is cancelled when its last collector leaves.
 * - Terminal close: a `stream.lagged` frame with `terminal:true` and `reason:"app_locked"` (the account really locked,
 *   or a permission check failed) is not a lag. The pump stops without a reset or a reopen; collectors stay registered
 *   and hear nothing; the account (`locked_account_id`, else the subscription's own) is published on [terminations].
 *   The subscription of that scope opens afresh only through [resubscribeAfterUnlock] for that account, and every
 *   collector then gets `resync_required`. A collector for another account opens its own subscription as usual.
 *
 * Only the `topics` field of a filter body is honoured; any other field is refused, because a
 * per-collector cursor cannot be expressed on a shared subscription.
 */
class EventHub internal constructor(
    private val upstream: (SubscriptionFilter) -> Flow<CoreUpdate>,
    private val reset: suspend (ULong) -> CoreResult<JsonObject>,
    private val scope: CoroutineScope,
    private val capacity: Int = SUBSCRIBER_CAPACITY,
    /** Whether the client is closing: a stream that ends then is the end, not a close to recover from. */
    private val closing: suspend () -> Boolean = { false },
) {
    private class Subscriber(val account: String?, val topics: Set<String>, val channel: Channel<CoreUpdate>)

    private val lock = Any()
    private val subscribers = LinkedHashSet<Subscriber>()
    private var pump: Job? = null
    private var pumpAccount: String? = null
    private var pumpTopics: Set<String> = emptySet()
    private var generation = 0uL
    private var paused = false
    private var detached = 0
    /** The scope the core closed for good, and the account its lock names; nothing opens for that scope until unlocked. */
    private data class Termination(val scope: String?, val account: String?)
    private var termination: Termination? = null
    private val terminated = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val sessions = MutableSharedFlow<SessionChangedEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Account ids whose subscription the core closed for good (app lock, failed permission check), in order. */
    val terminations: SharedFlow<String> = terminated.asSharedFlow()

    /** Account session state transitions emitted by `account.session.changed` (including `deleted`, `remote_deleted`, `unlinked`). */
    val sessionChanges: SharedFlow<SessionChangedEvent> = sessions.asSharedFlow()

    /** Whether the core closed the current scope's subscription for good (for tests and diagnostics). */
    val isTerminated: Boolean get() = synchronized(lock) { termination != null }
    // Pumps that were cancelled but have not finished yet: their native subscription is still open or closing.
    private val stopping = LinkedHashSet<Job>()

    /** Number of collectors currently registered (for tests and diagnostics). */
    val collectorCount: Int get() = synchronized(lock) { subscribers.size }

    fun subscribe(filter: SubscriptionFilter): Flow<CoreUpdate> = flow {
        val topics = topicsOf(filter.body)
        if (topics == null) {
            emit(CoreUpdate.Failure(CoreError.InvalidArgument(Effect.NONE)))
            return@flow
        }
        val subscriber = Subscriber(filter.accountId, topics, Channel(capacity + 1))
        register(subscriber)
        try {
            for (update in subscriber.channel) emit(update)
        } finally {
            unregister(subscriber)
            drain(subscriber.channel)
        }
    }

    /**
     * The client is suspending: the pump stops without telling its collectors (they stay registered and keep their
     * flows open). [resume] restarts it and asks every collector to reload.
     */
    suspend fun pause() {
        val job = synchronized(lock) {
            paused = true
            retire(pump).also { pump = null }
        }
        job?.join()
    }

    /** The client resumed: the pump reopens from the journal head and every collector gets `resync_required`. */
    fun resume() = synchronized(lock) {
        paused = false
        if (detached == 0 && pump == null && subscribers.isNotEmpty() && !blocked(pumpAccount)) {
            val account = pumpAccount
            start(account, union(subscribers.filter { it.account == account }))
            subscribers.forEach { offer(it, resync()) }
        }
    }

    /**
     * Runs [block] while the shared subscription is not attended for an account other than [account] (null: for any
     * account). Core refuses app-lock calls for another account on an attended connection (`refuse_attended`).
     */
    suspend fun <T> unattended(account: String?, block: suspend () -> T): T {
        // The lease always holds: while it runs no pump is started, and a collector that registers meanwhile detaches
        // a live pump. Before the block runs, every pump that is cancelled but not finished is awaited, whether or not
        // this call cancelled it, so core no longer sees an attended mark for another account.
        val pending = synchronized(lock) {
            val current = pumpAccount
            val needed = detached > 0 || (pump != null && current != null && (account == null || account != current))
            detached++
            if (needed) {
                retire(pump)
                pump = null
            }
            stopping.toList()
        }
        try {
            // Core drops its attended mark when a subscribe is refused or the C ABI drops the subscription on lock, so a pump
            // that ended on its own leaves nothing behind.
            pending.forEach { it.join() }
            return block()
        } finally {
            withContext(NonCancellable) {
                synchronized(lock) {
                    if (detached > 0) detached--
                    if (detached == 0) {
                        if (!paused && pump == null && subscribers.isNotEmpty() && !blocked(pumpAccount)) {
                            val current = pumpAccount
                            start(current, union(subscribers.filter { it.account == current }))
                            subscribers.forEach { offer(it, resync()) }
                        }
                    }
                }
            }
        }
    }

    /**
     * [account] was unlocked: a scope the core closed for good because of that account opens a fresh subscription (a new
     * native subscription from the journal head, no cursor carried over) and every collector gets `resync_required`.
     * Another account's unlock, or no termination held, changes nothing.
     */
    fun resubscribeAfterUnlock(account: String) = synchronized(lock) {
        val held = termination ?: return@synchronized
        if (held.account != null && held.account != account) return@synchronized
        termination = null
        if (!paused && detached == 0 && pump == null && subscribers.isNotEmpty()) {
            val current = pumpAccount
            start(current, union(subscribers.filter { it.account == current }))
            subscribers.forEach { offer(it, resync()) }
        }
    }

    private fun blocked(account: String?): Boolean = termination?.let { it.scope == account } == true

    private fun register(subscriber: Subscriber) = synchronized(lock) {
        if (paused || detached > 0 || blocked(subscriber.account)) {
            // Collectors that join while the client is suspended or leased wait for [resume] or the lease end; a live
            // pump (lease that did not detach) stops so the lease end restarts it with the new topics or account.
            // Collectors of a terminated scope wait for [resubscribeAfterUnlock].
            retire(pump)
            pump = null
            pumpTopics = emptySet()
            if (pumpAccount != subscriber.account) {
                subscribers.filter { it.account != subscriber.account }.forEach { other ->
                    subscribers.remove(other)
                    drain(other.channel)
                    other.channel.trySend(CoreUpdate.Failure(CoreError.Closed()))
                    other.channel.close()
                }
                pumpAccount = subscriber.account
            }
            subscribers.add(subscriber)
            return@synchronized
        }
        val running = pump?.isActive == true
        // Collectors of a terminated scope are replaced like those of a running one when another account subscribes.
        if ((running || blocked(pumpAccount)) && pumpAccount != subscriber.account) {
            subscribers.filter { it.account != subscriber.account }.forEach { other ->
                subscribers.remove(other)
                drain(other.channel)
                other.channel.trySend(CoreUpdate.Failure(CoreError.Closed()))
                other.channel.close()
            }
        }
        subscribers.add(subscriber)
        val wanted = union(subscribers.filter { it.account == subscriber.account })
        val covered = running && pumpAccount == subscriber.account && covers(pumpTopics, subscriber.topics)
        if (!covered) {
            val restarting = running && pumpAccount == subscriber.account
            retire(pump)
            if (restarting) {
                subscribers.filter { it !== subscriber }.forEach { offer(it, resync()) }
            }
            start(subscriber.account, wanted)
        }
    }

    private fun unregister(subscriber: Subscriber) = synchronized(lock) {
        subscribers.remove(subscriber)
        if (subscribers.isEmpty()) {
            retire(pump)
            pump = null
            pumpTopics = emptySet()
        }
    }

    /** Cancels [job] and tracks it until it has finished, so later pumps and leases can wait for its cleanup. */
    private fun retire(job: Job?): Job? {
        if (job == null) return null
        job.cancel()
        synchronized(lock) {
            if (stopping.add(job)) job.invokeOnCompletion { synchronized(lock) { stopping.remove(job) } }
        }
        return job
    }

    private fun start(account: String?, topics: Set<String>) {
        retire(pump)
        val previous = stopping.toList()
        pumpAccount = account
        pumpTopics = topics
        pump = scope.launch {
            // The native lane admits one subscription: every cancelled pump finishes its cleanup first.
            previous.forEach { it.join() }
            pumpLoop(account, topics, coroutineContext.job)
        }
    }

    private suspend fun CoroutineScope.pumpLoop(account: String?, topics: Set<String>, self: Job) {
        // The app is a human frontend that subscribes only while a screen is shown, so its subscription is
        // attended: the SDK admits backup jobs from an attended connection (`bus/backup_jobs/routing.rs`).
        val body = buildJsonObject {
            put("topics", JsonArray(topics.sorted().map(::JsonPrimitive)))
            put("attended_frontend", JsonPrimitive(true))
        }
        var closes = 0
        while (isActive) {
            var resyncToken: ULong? = null
            var reopen = false
            var ended = false
            var closed: CoreUpdate.Failure? = null
            var terminal: Closed? = null
            upstream(SubscriptionFilter(account, body)).takeWhile { update ->
                when (update) {
                    is CoreUpdate.Events -> {
                        generation = update.subscriptionGeneration
                        closes = 0
                        when (val outcome = dispatch(update, self)) {
                            Dispatched.Delivered -> true
                            Dispatched.Lagged -> { reopen = true; false }
                            is Closed -> { terminal = outcome; false }
                        }
                    }
                    is CoreUpdate.Terminal -> {
                        if (update.kind == RESYNC) resyncToken = update.subscriptionGeneration
                        else { broadcastAndClose(update, self); ended = true }
                        false
                    }
                    is CoreUpdate.Failure -> {
                        if (closedBySdk(update.error)) closed = update
                        else { broadcastAndClose(update, self); ended = true }
                        false
                    }
                }
            }.collect()
            // A terminal close is checked first: neither the resync nor the close backoff below may reopen it.
            terminal?.let { terminate(it, self); return }
            if (ended || !isActive) return
            val token = resyncToken
            if (token != null) {
                val outcome = reset(token)
                if (outcome is CoreResult.Failure) {
                    broadcastAndClose(CoreUpdate.Failure(outcome.error), self)
                    return
                }
                synchronized(lock) { if (pump === self) subscribers.forEach { offer(it, CoreUpdate.Terminal(RESYNC, null, token)) } }
            } else if (reopen) {
                synchronized(lock) { if (pump === self) subscribers.forEach { offer(it, resync()) } }
            } else if (closing()) {
                // The native stream ended without a terminal because the client is closing: collectors end too.
                closeAll(self)
                return
            } else {
                // The SDK closed the subscription by itself ("local bus closed", status 26, or a plain end): reopen from the
                // head after a capped exponential backoff (up to 30 s) while foregrounded, and every collector reloads.
                // Never a lock and never permanently kills foreground collectors while the client stays open.
                closes = (closes + 1).coerceAtMost(CLOSE_BACKOFF_CAP_STEP)
                delay(closeBackoffMs(closes))
                if (!isActive || closing()) { closeAll(self); return }
                synchronized(lock) { if (pump === self) subscribers.forEach { offer(it, resync()) } }
            }
        }
    }

    /** A failure that means the SDK closed the subscription (status 26), not that this client is closing. */
    private fun closedBySdk(error: CoreError): Boolean = error is CoreError.Native && error.code == SdkStatus.CLOSED.code

    private sealed interface Dispatched {
        data object Delivered : Dispatched
        data object Lagged : Dispatched
    }

    /** The core's terminal close; [account] is its `locked_account_id`, when present. */
    private data class Closed(val account: String?) : Dispatched

    /**
     * The pump that read a terminal close stops for good: no reset, no reopen. Collectors stay registered and the scope
     * stays closed until [resubscribeAfterUnlock]; the account is published once.
     */
    private fun terminate(closed: Closed, self: Job) {
        val account = synchronized(lock) {
            if (pump !== self) return
            // The ending pump is tracked like a retired one, so a later pump waits for its native cleanup.
            if (stopping.add(self)) self.invokeOnCompletion { synchronized(lock) { stopping.remove(self) } }
            pump = null
            pumpTopics = emptySet()
            val named = closed.account ?: pumpAccount
            termination = Termination(pumpAccount, named)
            named
        }
        if (account != null) terminated.tryEmit(account)
    }

    /** Copies each event into an owned buffer per matching collector; a lag asks for a resync, a terminal close ends. */
    private fun dispatch(update: CoreUpdate.Events, self: Job): Dispatched = update.body.useOnce { raw ->
        val topic = topicOf(raw)
        if (topic == LAGGED) return@useOnce terminalOf(raw) ?: Dispatched.Lagged
        if (topic == SESSION_CHANGED) {
            sessionChangedOf(raw)?.let { sessions.tryEmit(it) }
        }
        synchronized(lock) {
            if (pump !== self) return@useOnce Dispatched.Delivered
            for (subscriber in subscribers) {
                if (subscriber.account != pumpAccount) continue
                if (WILDCARD !in subscriber.topics && (topic == null || topic !in subscriber.topics)) continue
                val copy = CoreUpdate.Events(SecretReply(SecretBytes.take(raw.copyOf())), update.subscriptionGeneration)
                if (!subscriber.channel.trySend(copy).isSuccess) {
                    copy.body.close()
                    offer(subscriber, resync())
                }
            }
        }
        Dispatched.Delivered
    }

    /** A terminal or failure always fits: a full buffer is dropped first (the collector reloads anyway). */
    private fun offer(subscriber: Subscriber, update: CoreUpdate) {
        if (!subscriber.channel.trySend(update).isSuccess) {
            drain(subscriber.channel)
            subscriber.channel.trySend(update)
        }
    }

    /** Only the current pump may end the collectors; a superseded pump's late outcome is ignored. */
    private fun broadcastAndClose(update: CoreUpdate, self: Job) = synchronized(lock) {
        if (pump !== self) return@synchronized
        subscribers.forEach { offer(it, update); it.channel.close() }
        subscribers.clear()
        pump = null
        pumpTopics = emptySet()
    }

    private fun closeAll(self: Job) = synchronized(lock) {
        if (pump !== self) return@synchronized
        subscribers.forEach { it.channel.close() }
        subscribers.clear()
        pump = null
        pumpTopics = emptySet()
    }

    private fun union(of: Collection<Subscriber>): Set<String> =
        of.flatMapTo(sortedSetOf()) { it.topics }.let { if (WILDCARD in it) setOf(WILDCARD) else it }

    private fun resync() = CoreUpdate.Terminal(RESYNC, null, generation)

    private fun drain(channel: Channel<CoreUpdate>) {
        while (true) {
            val next = channel.tryReceive().getOrNull() ?: break
            if (next is CoreUpdate.Events) next.body.close()
        }
    }

    companion object {
        const val SUBSCRIBER_CAPACITY = 64
        /** Retained for compatibility with diagnostics/tests; unrequested closes now keep retrying up to 30 s. */
        const val CLOSE_LIMIT = 6
        private const val CLOSE_BACKOFF_CAP_STEP = 16
        const val MAX_CLOSE_BACKOFF_MS = 30_000L

        /** The wait before reopen [attempt] (1-based) after the SDK closed the subscription: 250 ms doubling, capped at 30 s. */
        fun closeBackoffMs(attempt: Int): Long = (250L shl (attempt - 1).coerceIn(0, 7)).coerceAtMost(MAX_CLOSE_BACKOFF_MS)
        private const val RESYNC = "resync_required"
        private const val LAGGED = "stream.lagged"
        private const val SESSION_CHANGED = "account.session.changed"
        private const val TERMINAL_REASON = "app_locked"
        private const val WILDCARD = "*"

        internal fun topicsOf(body: JsonObject): Set<String>? {
            if (body.keys.any { it != "topics" }) return null
            val array = body["topics"] ?: return emptySet()
            if (array !is JsonArray) return null
            return array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull ?: return null }.toSet()
        }

        internal fun covers(have: Set<String>, want: Set<String>) = WILDCARD in have || have.containsAll(want)


        /**
         * The terminal close of a `stream.lagged` frame: `body.terminal` true and `body.reason` `app_locked`, with the
         * optional `body.locked_account_id`. Null for every other lag frame. The body carries no message content.
         */
        private fun terminalOf(raw: ByteArray): Closed? = try {
            val parser = ByteJson(raw)
            val body = parser.field(parser.parse(), "body")?.takeIf { it.kind == 123 }
            val terminal = body?.let { parser.field(it, "terminal") }
            val reason = body?.let { parser.field(it, "reason") }?.takeIf { it.kind == 34 }?.let { text(parser, it) }
            if (body == null || terminal?.kind != 116 || reason != TERMINAL_REASON) null
            else Closed(parser.field(body, "locked_account_id")?.takeIf { it.kind == 34 }?.let { text(parser, it) }?.takeIf { it.isNotEmpty() })
        } catch (_: Exception) { null }

        private fun text(parser: ByteJson, node: ByteJson.Node): String {
            val chars = parser.chars(node)
            return try { String(chars) } finally { chars.fill('\u0000') }
        }

        private fun sessionChangedOf(raw: ByteArray): SessionChangedEvent? = try {
            val parser = ByteJson(raw)
            val root = parser.parse()
            val body = parser.field(root, "body")?.takeIf { it.kind == 123 } ?: return null
            val accountId = (parser.field(body, "local_account_id") ?: parser.field(root, "account_id"))
                ?.takeIf { it.kind == 34 }?.let { text(parser, it) }?.takeIf { it.isNotEmpty() } ?: return null
            val state = parser.field(body, "state")?.takeIf { it.kind == 34 }?.let { text(parser, it) }?.takeIf { it.isNotEmpty() }
                ?: return null
            val reason = parser.field(body, "reason")?.takeIf { it.kind == 34 }?.let { text(parser, it) }?.takeIf { it.isNotEmpty() }
            SessionChangedEvent(accountId, state, reason)
        } catch (_: Exception) { null }

        /** The event's topic is the frame's `method`; it is metadata, never message content. */
        private fun topicOf(raw: ByteArray): String? = try {
            val parser = ByteJson(raw)
            val method = parser.field(parser.parse(), "method")
            if (method == null || method.kind != 34) null else {
                val chars = parser.chars(method)
                try { String(chars) } finally { chars.fill('\u0000') }
            }
        } catch (_: Exception) { null }
    }
}
