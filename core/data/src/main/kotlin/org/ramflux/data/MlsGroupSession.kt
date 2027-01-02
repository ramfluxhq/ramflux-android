// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.text.BreakIterator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The local check of a join link (S2): trimmed of ASCII whitespace, 1 to 4096 printable ASCII characters. */
object MlsJoinLink {
    const val MAX = 4096

    /** The trimmed link, or null when it fails the check (the join is then refused locally, with no call). */
    fun check(raw: String): String? {
        val link = raw.trim { it == ' ' || it in '\t'..'\r' }
        return link.takeIf { it.length in 1..MAX && it.all { c -> c.code in 0x21..0x7E } }
    }
}

/**
 * The one process-wide owner of everything the MLS groups screens act on: the join owner, the send owner, the timeline stores
 * (a window of 600 rows, kept for the 3 most recently opened groups), the member pages, the invites, the group list and the
 * AI marker set. Calls run in [scope], never in a screen's scope, so an outcome is recorded even when the screen closed. The
 * state is one immutable value; every change goes through [guard], which is never held across a repository call. Results
 * carry their account epoch and are dropped after [clearAccount] until [admit]. Nothing is ever retried or resent here: a call
 * is made once per explicit action of a screen. Nothing is persisted.
 */
class MlsGroupSession(
    internal val repository: MlsGroupRepository,
    internal val scope: CoroutineScope,
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val newId: () -> String = { UUID.randomUUID().toString() },
) {
    internal val guard = Mutex()

    /** The core offers ownership transfer; see [MlsGroupRepository.ownerTransfer]. */
    val ownerTransfer: Boolean get() = repository.ownerTransfer
    internal val data = MutableStateFlow(MlsSessionData())
    private val watchers = HashMap<String, Job>()

    /** One wake per `(account, group)` at the reset time of a temporary rate limit. A wake only lifts the lock; it never sends. */
    private val limitTimers = HashMap<String, Pair<Long, Job>>()

    /** One wake per `(account, group)` at the earliest `pacedUntil` or request expiry. A wake only bumps a tick; it never calls. */
    internal val adminTimers = HashMap<String, Pair<Long, Job>>()

    /**
     * Jobs that call again after a wait or a page (the gap fill, the member search, the delayed info read), by account. A clear
     * cancels them, so no call goes out for an account that is not shown.
     */
    private val repeating = ConcurrentHashMap<String, MutableSet<Job>>()

    // ---- published state -------------------------------------------------------------------------------------------

    fun groups(account: String): Flow<MlsGroupListState> = view(account) { it.list }
    fun join(account: String): Flow<MlsJoinState> = view(account) { it.join }
    fun create(account: String): Flow<MlsCreateState> = view(account) { it.create }
    fun info(account: String, group: String): Flow<MlsInfoState> = view(account) { resolvedInfo(it, group) }
    fun invites(account: String, group: String): Flow<MlsInvitesState> = view(account) { it.groups[group]?.invites ?: MlsInvitesState() }
    fun members(account: String, group: String): Flow<MlsMembersState> = view(account) { it.groups[group]?.members ?: MlsMembersState() }
    fun timeline(account: String, group: String): Flow<MlsTimelineState> = view(account) { it.groups[group]?.timeline ?: MlsTimelineState() }

    /** Current in-memory [MlsInfoState] snapshot (seeded from cached group list summary when available) for instant first-frame display. */
    fun infoSnapshot(account: String, group: String): MlsInfoState =
        resolvedInfo(data.value.accounts[account] ?: MlsAccountData(), group)

    /** Current in-memory [MlsMembersState] snapshot for instant first-frame display. */
    fun membersSnapshot(account: String, group: String): MlsMembersState =
        data.value.accounts[account]?.groups?.get(group)?.members ?: MlsMembersState()

    /** Current in-memory [MlsAdminState] snapshot for instant first-frame display. */
    fun adminSnapshot(account: String, group: String): MlsAdminState =
        data.value.accounts[account]?.groups?.get(group)?.admin ?: MlsAdminState()

    /** Current in-memory [MlsTimelineState] snapshot for instant first-frame display. */
    fun timelineSnapshot(account: String, group: String): MlsTimelineState =
        data.value.accounts[account]?.groups?.get(group)?.timeline ?: MlsTimelineState()

    private fun resolvedInfo(accountData: MlsAccountData, group: String): MlsInfoState {
        val groupData = accountData.groups[group]
        val info = groupData?.info ?: MlsInfoState()
        if (info.group != null || info.notMember || groupData?.timeline?.readOnly != null) return info
        val listed = accountData.list.rows.firstOrNull { it.groupId == group } ?: return info
        val avatarId = listed.avatar?.avatarId
        val avatarPath = groupData?.resolvedAvatar?.takeIf { av -> av.avatarId == avatarId }?.path
        return info.copy(
            group = listed,
            avatarId = info.avatarId ?: avatarId,
            avatarPath = info.avatarPath ?: avatarPath,
        )
    }

    /** Live resolved `(avatarId, path)` map per group for [account]; invalidated immediately whenever `avatarId` changes or clears. */
    fun resolvedAvatars(account: String): Flow<Map<String, MlsResolvedAvatar>> = view(account) { a ->
        if (a.groups.isEmpty()) {
            emptyMap()
        } else {
            buildMap {
                val listAvatarIds = a.list.rows.associate { it.groupId to it.avatar?.avatarId }
                for ((gid, g) in a.groups) {
                    val resolved = g.resolvedAvatar ?: continue
                    val expectedId = g.info.group?.avatar?.avatarId ?: listAvatarIds[gid]
                    if (expectedId == null && (g.info.group != null || gid in listAvatarIds)) continue
                    if (expectedId == null || expectedId == resolved.avatarId) {
                        put(gid, resolved)
                    }
                }
            }
        }
    }

    /** Current monotonic summary revision for [account] (0 when no MLS group summary state is recorded). */
    fun revision(account: String): Long = data.value.accounts[account]?.stateRevision ?: 0L

    /**
     * Live per-group unread/activity snapshots for [account], combining `group.list`, `group.info`, and confirmed
     * `group.mark_read` / `group.event{read}` outcomes even before the Groups tab has loaded `group.list`.
     */
    fun liveStates(account: String): Flow<Map<String, MlsGroupLiveState>> = view(account) { a ->
        if (a.list.rows.isEmpty() && a.groups.isEmpty()) {
            emptyMap()
        } else {
            buildMap {
                val listById = a.list.rows.associateBy { it.groupId }
                val ids = LinkedHashSet<String>(listById.size + a.groups.size)
                ids.addAll(listById.keys)
                ids.addAll(a.groups.keys)
                for (id in ids) {
                    val listRow = listById[id]
                    val groupData = a.groups[id]
                    val infoRow = groupData?.info?.group
                    val confirmedRead = groupData?.confirmedRead
                    val rev = groupData?.summaryRevision ?: 0L
                    val base = when {
                        listRow != null && infoRow != null ->
                            if ((infoRow.lastActivityAt ?: 0L) >= (listRow.lastActivityAt ?: 0L) && infoRow.lastLogSeq >= listRow.lastLogSeq) {
                                infoRow
                            } else {
                                listRow
                            }
                        infoRow != null -> infoRow
                        listRow != null -> listRow
                        else -> null
                    }
                    if (base != null) {
                        val appliedRead = confirmedRead?.takeIf {
                            it.readLogSeq >= base.readLogSeq && base.lastLogSeq <= it.readLogSeq
                        }
                        val maxActivity = when {
                            listRow?.lastActivityAt == null -> infoRow?.lastActivityAt
                            infoRow?.lastActivityAt == null -> listRow.lastActivityAt
                            else -> maxOf(listRow.lastActivityAt, infoRow.lastActivityAt)
                        }
                        val currentAvatarId = base.avatar?.avatarId
                        val matchedPath = groupData?.resolvedAvatar?.takeIf { it.avatarId == currentAvatarId }?.path
                        put(
                            id,
                            MlsGroupLiveState(
                                groupId = id,
                                unread = appliedRead?.unread ?: base.unread,
                                unreadMentions = appliedRead?.unreadMentions ?: base.unreadMentions,
                                readLogSeq = appliedRead?.readLogSeq ?: base.readLogSeq,
                                lastLogSeq = maxOf(base.lastLogSeq, appliedRead?.readLogSeq ?: 0L),
                                lastActivityAt = maxActivity,
                                muted = base.push == MlsGroupPush.NONE,
                                dissolved = base.dissolved,
                                revision = rev,
                                archived = base.archived,
                                hidden = base.hidden,
                                pinned = base.pinned,
                                pinOrder = base.pinOrder,
                                avatarId = currentAvatarId,
                                avatarPath = matchedPath,
                            ),
                        )
                    } else if (confirmedRead != null) {
                        put(
                            id,
                            MlsGroupLiveState(
                                groupId = id,
                                unread = confirmedRead.unread,
                                unreadMentions = confirmedRead.unreadMentions,
                                readLogSeq = confirmedRead.readLogSeq,
                                lastLogSeq = confirmedRead.readLogSeq,
                                lastActivityAt = null,
                                muted = null,
                                dissolved = false,
                                revision = rev,
                            ),
                        )
                    }
                }
            }
        }
    }

    internal fun <T> view(account: String, read: (MlsAccountData) -> T): Flow<T> {
        seen.add(account)
        return data.map { read(it.accounts[account] ?: MlsAccountData()) }.distinctUntilChanged()
    }

    // ---- account lifecycle -----------------------------------------------------------------------------------------

    /** Every account a screen or a call has named in this process: the app lock that names no account clears all of them. */
    internal val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Accounts the app lock cleared (guarded by [guard]): the app lock opening again admits exactly these. */
    private val appLockHeld = HashSet<String>()

    /**
     * Empties everything of [account] and marks it purged: late results and new calls are dropped until [admit], and the lock
     * epoch moves, so every open screen of the account closes. Registered by [attach] for sign-out and removal
     * (`AccountScopedStore`), an account lock and a switch away from the account; the app lock goes through [appLocked].
     */
    suspend fun clearAccount(account: String) {
        val jobs = guard.withLock {
            appLockHeld.remove(account)
            purge(account)
        }
        jobs.forEach(Job::cancel)
    }

    /**
     * The app lock engaged for [account], or for every account when null: each is cleared like [clearAccount] and admitted
     * again by [appUnlocked] only. With no account named, every account this process has seen is cleared. An account that is
     * already cleared by something else (a switch away, an account lock, sign-out or removal) is skipped, named or not, so the
     * release never admits it.
     */
    suspend fun appLocked(account: String?) {
        val jobs = guard.withLock {
            val targets = account?.let(::setOf) ?: (seen + data.value.accounts.keys + data.value.epochs.keys + watchers.keys)
            val purged = data.value.purged
            targets.filter { it !in purged || it in appLockHeld }.flatMap { name ->
                appLockHeld.add(name)
                purge(name)
            }
        }
        jobs.forEach(Job::cancel)
    }

    /** The app lock opened again: the accounts it cleared are admitted. An account signed out or switched away meanwhile is not. */
    suspend fun appUnlocked() {
        val held = guard.withLock { appLockHeld.toList().also { appLockHeld.clear() } }
        held.forEach { admit(it) }
    }

    /**
     * [active] became the presented account (null: no account is shown): every other account this process holds is cleared
     * until it is admitted again.
     */
    suspend fun switched(active: String?) {
        val kept = setOfNotNull(active)
        val others = guard.withLock {
            // An account the app lock cleared and that is not the presented one any more is not admitted when the lock opens.
            appLockHeld.retainAll(kept)
            (seen + data.value.accounts.keys + watchers.keys) - kept - data.value.purged
        }
        others.forEach { clearAccount(it) }
    }

    /**
     * Under [guard]: drops the state of [account], marks it purged and moves its epoch. Returns its event watcher and its
     * repeating jobs, to cancel outside the guard.
     */
    private fun purge(account: String): List<Job> {
        val now = data.value
        data.value = now.copy(
            accounts = now.accounts - account,
            purged = now.purged + account,
            epochs = now.epochs + (account to (now.epochs[account] ?: 0L) + 1L),
        )
        limitTimers.keys.filter { it.startsWith(account + TIMER_SEPARATOR) }.forEach { key -> limitTimers.remove(key)?.second?.cancel() }
        adminTimers.keys.filter { it.startsWith(account + TIMER_SEPARATOR) }.forEach { key -> adminTimers.remove(key)?.second?.cancel() }
        return listOfNotNull(watchers.remove(account)) + repeating.remove(account).orEmpty()
    }

    /**
     * Lifts the purge mark of [account] (an unlock, a switch to it, an app lock opening again). The epoch moves once more, so
     * a screen opened while the account was purged (its loads were dropped) closes instead of staying empty. An account that
     * is not purged is left as it is.
     */
    suspend fun admit(account: String) {
        guard.withLock {
            val now = data.value
            if (account in now.purged) {
                data.value = now.copy(purged = now.purged - account, epochs = now.epochs + (account to (now.epochs[account] ?: 0L) + 1L))
            }
        }
    }

    /**
     * The non-suspending form for the `onAdmit` listener. It starts undispatched, so it queues on the fair guard in call order:
     * an admit can never run after a later [clearAccount] of the same account.
     */
    fun admitInOrder(account: String) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { admit(account) }
    }

    /**
     * Registers this session with the host's account hook points: sign-out and removal clear the account before it closes, an
     * unlock or a switch admits it, and the app lock, an account lock and a switch away clear what may not stay on screen.
     */
    fun attach(stores: AccountScopedStores) {
        stores.register { clearAccount(it) }
        stores.onAdmit(::admitInOrder)
        stores.onActivity(
            object : AccountActivityListener {
                override suspend fun appLocked(account: String?) = this@MlsGroupSession.appLocked(account)
                override suspend fun appUnlocked() = this@MlsGroupSession.appUnlocked()
                override suspend fun accountLocked(account: String) = clearAccount(account)
                override suspend fun switched(active: String?) = this@MlsGroupSession.switched(active)
            }
        )
    }

    /** Follows the `group.event` topic of [account] while a surface needs it. One active subscription per account, retrying with capped backoff on transient ends. */
    fun watch(account: String) {
        seen.add(account)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val epoch = epochOf(account)
            val started = guard.withLock {
                val existing = watchers[account]
                if (account in data.value.purged || existing?.isActive == true) {
                    false
                } else {
                    if (existing != null) watchers.remove(account)
                    lateinit var job: Job
                    job = scope.launch {
                        try {
                            var backoffMs = WATCH_RETRY_INITIAL_MS
                            while (epochOf(account) == epoch && account !in data.value.purged) {
                                var delivered = false
                                try {
                                    repository.events(account).collect { signal ->
                                        delivered = true
                                        backoffMs = WATCH_RETRY_INITIAL_MS
                                        handle(account, epoch, signal)
                                    }
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    // Retry with capped backoff until purged or epoch advances.
                                }
                                if (epochOf(account) != epoch || account in data.value.purged) break
                                if (delivered) backoffMs = WATCH_RETRY_INITIAL_MS
                                delay(backoffMs)
                                backoffMs = (backoffMs * 2L).coerceAtMost(WATCH_RETRY_MAX_MS)
                            }
                        } finally {
                            withContext(NonCancellable) {
                                guard.withLock {
                                    if (watchers[account] === job) watchers.remove(account)
                                }
                            }
                        }
                    }
                    job.invokeOnCompletion {
                        scope.launch {
                            guard.withLock {
                                if (watchers[account] === job) watchers.remove(account)
                            }
                        }
                    }
                    watchers[account] = job
                    true
                }
            }
            if (started) rebuildPending(account, epoch)
        }
    }

    // ---- group list ------------------------------------------------------------------------------------------------

    /** Loads the first page again; the rows stay until it arrives. */
    fun loadGroups(account: String) = launchFor(account) { epoch ->
        val ticket = txn(account, epoch) { a ->
            val next = a.list.ticket + 1
            a.copy(list = a.list.copy(ticket = next, loading = true, loadingMore = false, failure = null)) to next
        } ?: return@launchFor
        val result = repository.list(account, null)
        val moves = mutableListOf<MlsMembershipMove>()
        val avatarsToFetch = mutableListOf<Pair<String, String>>()
        update(account, epoch) { a ->
            if (a.list.ticket != ticket) return@update a
            when (result) {
                is ClientResult.Ready -> {
                    val rev = a.stateRevision + 1L
                    var updated = a.listed(result.value.items, moves)
                    val reconciled = result.value.items.map { item ->
                        val (row, nextConfirmed) = reconcileRead(item, updated.groups[item.groupId]?.confirmedRead)
                        updated = updated.withGroup(item.groupId) { g ->
                            val synced = reconcileGroupAvatar(g, row.avatar?.avatarId, item.groupId, avatarsToFetch)
                            synced.copy(confirmedRead = nextConfirmed, summaryRevision = rev)
                        }
                        row
                    }
                    updated.copy(
                        list = updated.list.copy(
                            rows = mergeRows(updated.list.rows, reconciled, replace = true),
                            cursor = result.value.cursor,
                            loading = false,
                            loaded = true,
                        ),
                        stateRevision = rev,
                    )
                }
                else -> a.copy(list = a.list.copy(loading = false, loaded = true, failure = failure(result)))
            }
        }
        afterMembership(account, epoch, moves)
        avatarsToFetch.forEach { (gid, avId) -> fetchAndCacheAvatar(account, epoch, gid, avId) }
        rebuildPending(account, epoch)
    }

    /** Loads the next page. Ignored while a page is loading or when the last page was read. */
    fun loadMoreGroups(account: String) = launchFor(account) { epoch ->
        val started = txn(account, epoch) { a ->
            val list = a.list
            if (list.cursor == null || list.loading || list.loadingMore) {
                a to null
            } else {
                a.copy(list = list.copy(loadingMore = true, failure = null)) to (list.cursor to list.ticket)
            }
        } ?: return@launchFor
        val (cursor, ticket) = started ?: return@launchFor
        val result = repository.list(account, cursor)
        val moves = mutableListOf<MlsMembershipMove>()
        val avatarsToFetch = mutableListOf<Pair<String, String>>()
        update(account, epoch) { a ->
            if (a.list.ticket != ticket) return@update a
            when (result) {
                is ClientResult.Ready -> {
                    val rev = a.stateRevision + 1L
                    var updated = a.listed(result.value.items, moves)
                    val reconciled = result.value.items.map { item ->
                        val (row, nextConfirmed) = reconcileRead(item, updated.groups[item.groupId]?.confirmedRead)
                        updated = updated.withGroup(item.groupId) { g ->
                            val synced = reconcileGroupAvatar(g, row.avatar?.avatarId, item.groupId, avatarsToFetch)
                            synced.copy(confirmedRead = nextConfirmed, summaryRevision = rev)
                        }
                        row
                    }
                    updated.copy(
                        list = updated.list.copy(
                            rows = mergeRows(updated.list.rows, reconciled, replace = false),
                            cursor = result.value.cursor,
                            loadingMore = false,
                        ),
                        stateRevision = rev,
                    )
                }
                else -> a.copy(list = a.list.copy(loadingMore = false, failure = failure(result)))
            }
        }
        afterMembership(account, epoch, moves)
        avatarsToFetch.forEach { (gid, avId) -> fetchAndCacheAvatar(account, epoch, gid, avId) }
    }

    // ---- join owner ------------------------------------------------------------------------------------------------

    /** A join sheet opened or closed: the next result shows only for an attempt of the new sheet. The call in flight goes on. */
    fun joinSheetChanged(account: String) = launchFor(account) { epoch ->
        update(account, epoch) { a -> a.copy(join = a.join.copy(attempt = a.join.attempt + 1, outcome = null)) }
    }

    /**
     * One tap on Join. A tap while a call is in flight is ignored. A link that fails the local check (S2) is refused without a
     * call. No outcome starts another call. The link is held only by this coroutine for the duration of the call.
     */
    fun submitJoin(account: String, raw: String) = launchFor(account) { epoch ->
        val link = MlsJoinLink.check(raw)
        val attempt = txn(account, epoch) { a ->
            if (a.join.inFlight) return@txn a to IGNORED
            val next = a.join.attempt + 1
            if (link == null) {
                val refusal = MlsGroupJoin.Refused(MlsGroupRefusal.LINK_INVALID, local = true)
                a.copy(join = a.join.copy(attempt = next, outcome = MlsJoinOutcome.Refused(refusal))) to LOCAL
            } else {
                a.copy(join = a.join.copy(attempt = next, inFlight = true, outcome = null)) to next
            }
        } ?: return@launchFor
        if (attempt <= 0 || link == null) return@launchFor
        val result = try {
            repository.join(account, link)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { update(account, epoch) { a -> a.copy(join = a.join.copy(inFlight = false)) } }
            throw cancelled
        }
        var joined: String? = null
        val moves = mutableListOf<MlsMembershipMove>()
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                val current = a.join.attempt == attempt
                val join = a.join.copy(inFlight = false)
                when (result) {
                    is ClientResult.Ready -> when (val value = result.value) {
                        is MlsGroupJoin.Joined -> {
                            joined = value.groupId
                            // The group is a member again before its info read is launched below (a re-entry lifts the read block).
                            a.copy(
                                join = join.copy(
                                    outcome = if (current) MlsJoinOutcome.Joined(value.groupId) else join.outcome,
                                    pending = join.pending.filterNot { it.groupId == value.groupId },
                                )
                            ).moveMembership(value.groupId, MlsMembershipInput.JOIN_REPLY, moves)
                        }
                        is MlsGroupJoin.Pending -> {
                            val record = MlsPendingJoinRecord(value.requestId, value.groupId, value.reason, value.expiresAt, attempt)
                            a.copy(
                                join = join.copy(
                                    outcome = if (current) MlsJoinOutcome.Pending(record) else join.outcome,
                                    pending = join.pending.filterNot { it.requestId == record.requestId } + record,
                                )
                            )
                        }
                        is MlsGroupJoin.Refused -> {
                            val next = a.copy(join = join.copy(outcome = if (current) MlsJoinOutcome.Refused(value) else join.outcome))
                            val id = value.groupId
                            if (value.reason == MlsGroupRefusal.ALREADY_MEMBER && id != null) {
                                next.moveMembership(id, MlsMembershipInput.ALREADY_MEMBER, moves)
                            } else {
                                next
                            }
                        }
                    }
                    else -> a.copy(join = join.copy(outcome = if (current) MlsJoinOutcome.Failed(failure(result)) else join.outcome))
                }
            }
        }
        afterMembership(account, epoch, moves)
        // The joined group is read through the list and its info; this is not a join call.
        joined?.let {
            loadGroups(account)
            loadInfo(account, it)
        }
        // An already-member refusal that ended an exit state reads the group again.
        moves.filter { it.reentered && it.group != joined }.forEach { loadInfo(account, it.group) }
    }

    /**
     * Rebuilds the pending joins from the SDK. A record added while the SDK read ran (not in the snapshot taken before it) is kept,
     * and a record removed meanwhile (a `join_result`) is not brought back by the older read.
     */
    private suspend fun rebuildPending(account: String, epoch: Long) {
        val before = txn(account, epoch) { a -> a to a.join.pending.map { it.requestId }.toSet() } ?: return
        val result = repository.pendingJoins(account)
        if (result !is ClientResult.Ready) return
        update(account, epoch) { a ->
            val known = a.join.pending.associateBy { it.requestId }
            val removed = before - known.keys
            val fromSdk = result.value.filterNot { it.requestId in removed }
                .map { MlsPendingJoinRecord(it.requestId, it.groupId, it.reason, it.expiresAt, known[it.requestId]?.attempt ?: 0) }
            val seen = fromSdk.map { it.requestId }.toSet()
            val fresh = a.join.pending.filter { it.requestId !in before && it.requestId !in seen }
            a.copy(join = a.join.copy(pending = fromSdk + fresh))
        }
    }

    // ---- create, info, invites -------------------------------------------------------------------------------------

    /** One tap on Create. The name (1..=64 graphemes) and optional description (0..=512 Unicode chars, `\n` allowed) are checked here. */
    fun createGroup(account: String, name: String, approval: Boolean, description: String = "") = launchFor(account) { epoch ->
        val trimmed = name.trim()
        val error = when {
            trimmed.isEmpty() -> MlsNameError.REQUIRED
            graphemes(trimmed) > NAME_MAX -> MlsNameError.TOO_LONG
            else -> null
        }
        val descError = when {
            MlsGroupDescription.hasInvalidControlChars(description) -> MlsDescriptionError.INVALID
            MlsGroupDescription.codePoints(MlsGroupDescription.trimPreservingNewlines(description)) > MlsGroupDescription.MAX_CHARS ->
                MlsDescriptionError.TOO_LONG
            else -> null
        }
        val normalizedDesc = if (descError == null) MlsGroupDescription.trimPreservingNewlines(description) else ""
        val attempt = txn(account, epoch) { a ->
            if (a.create.creating) return@txn a to IGNORED
            val next = a.create.attempt + 1
            if (error != null || descError != null) {
                a.copy(create = MlsCreateState(nameError = error, descriptionError = descError, attempt = next)) to LOCAL
            } else {
                a.copy(create = MlsCreateState(creating = true, attempt = next)) to next
            }
        } ?: return@launchFor
        if (attempt <= 0) return@launchFor
        val result = if (normalizedDesc.isEmpty()) {
            repository.create(account, trimmed, approval)
        } else {
            repository.create(account, trimmed, approval, normalizedDesc)
        }
        var created: String? = null
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                when (result) {
                    is ClientResult.Ready -> {
                        created = result.value.groupId
                        val member = a.moveMembership(result.value.groupId, MlsMembershipInput.CREATED, mutableListOf())
                        val seeded = member.withGroup(result.value.groupId) { it.copy(invites = it.invites.copy(fresh = result.value.invite, loaded = false)) }
                        seeded.copy(create = MlsCreateState(created = result.value, attempt = attempt))
                    }
                    else -> a.copy(create = MlsCreateState(failure = failure(result), attempt = attempt))
                }
            }
        }
        created?.let {
            loadGroups(account)
            loadInfo(account, it)
        }
    }

    /** The create result was handled by the screen (it opened the group): the next create starts clean. */
    fun createHandled(account: String) = launchFor(account) { epoch ->
        update(account, epoch) { a -> a.copy(create = MlsCreateState(attempt = a.create.attempt)) }
    }

    /** `group.info`: also the probe that settles an UNKNOWN membership. */
    fun loadInfo(account: String, group: String) = launchFor(account) { epoch ->
        // The warning counter, the catch-up version and the membership version when the read is issued: the info only replaces
        // what no event touched since, and moves the membership only when nothing moved it since.
        val issued = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val mark = Triple(g.admin.warnings.counter, g.admin.catchUp.version, g.membershipVersion)
            // A group this account is not a member of is not read again.
            if (a.gate(group, MlsGroupCall.INFO) != MlsGate.ALLOW) a to null else a.withGroup(group) { it.copy(info = it.info.copy(loading = true)) } to mark
        } ?: return@launchFor
        val result = repository.info(account, group)
        var rejoined = false
        var unhideOpened = false
        val moves = mutableListOf<MlsMembershipMove>()
        val avatarsToFetch = mutableListOf<Pair<String, String>>()
        update(account, epoch) { a ->
            when {
                result is ClientResult.Ready -> {
                    val promoted = a.moveMembership(group, MlsMembershipInput.INFO_READY, moves, issuedVersion = issued.third)
                    // A read that answers in an exit state lands nothing: it neither writes data nor moves the state.
                    if (promoted.groups[group]?.membership != MlsMembership.MEMBER) {
                        return@update promoted.withGroup(group) { it.copy(info = it.info.copy(loading = false)) }
                    }
                    if (result.value.hidden && group in promoted.opened) {
                        unhideOpened = true
                    }
                    val rev = promoted.stateRevision + 1L
                    var reconciledInfo = result.value
                    promoted.withGroup(group) {
                        val (adjusted, nextConfirmed) = reconcileRead(result.value, it.confirmedRead)
                        reconciledInfo = if (unhideOpened) adjusted.copy(hidden = false) else adjusted
                        val syncedAvatar = reconcileGroupAvatar(it, reconciledInfo.avatar?.avatarId, group, avatarsToFetch)
                        val base = if (reconciledInfo.dissolved) {
                            syncedAvatar.copy(timeline = syncedAvatar.timeline.copy(readOnly = MlsReadOnly.DISSOLVED))
                        } else {
                            syncedAvatar
                        }
                        val read = adminReadInfo(base, reconciledInfo, issued.first, issued.second)
                        rejoined = read.second
                        val nextAvatarId = reconciledInfo.avatar?.avatarId
                        val nextAvatarPath = read.first.resolvedAvatar?.takeIf { av -> av.avatarId == nextAvatarId }?.path
                        read.first.copy(
                            info = read.first.info.copy(
                                group = reconciledInfo,
                                loading = false,
                                failure = null,
                                avatarId = nextAvatarId,
                                avatarPath = nextAvatarPath,
                            ),
                            confirmedRead = nextConfirmed,
                            summaryRevision = rev,
                        )
                    }.withListRow(reconciledInfo).copy(stateRevision = rev)
                }
                // A refusal as a non-member is not an error line: the not-member notice replaces it.
                result.isNotMember() -> a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued.third)
                    .withGroup(group) { it.copy(info = it.info.copy(loading = false)) }
                // Any other failure: the reads waiting for this probe fail with it, so their screens show the failure and "Try
                // again" instead of waiting for good (a retry queues the read again and starts one new probe).
                else -> a.withGroup(group) { g ->
                    val f = failure(result)
                    val waiting = if (g.membership == MlsMembership.UNKNOWN && g.membershipVersion == issued.third) g.wanted else emptySet()
                    g.copy(
                        info = g.info.copy(loading = false, failure = f),
                        wanted = g.wanted - waiting,
                        members = if (MlsDeferredRead.MEMBERS in waiting) g.members.copy(failure = f) else g.members,
                        invites = if (MlsDeferredRead.INVITES in waiting) g.invites.copy(failure = f) else g.invites,
                    )
                }
            }
        }
        afterMembership(account, epoch, moves)
        avatarsToFetch.forEach { (gid, avId) -> fetchAndCacheAvatar(account, epoch, gid, avId) }
        if (unhideOpened) {
            hideGroup(account, group, hidden = false)
        }
        if (rejoined) reloadAfterRejoin(account, epoch, group)
        armAdminTimer(account, epoch, group)
    }

    /** Re-reads the info after an event, at most once per second (the extra request is queued once). */
    internal suspend fun scheduleInfo(account: String, epoch: Long, group: String) {
        val wait = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val elapsed = clock() - g.infoRefreshAt
            when {
                elapsed >= INFO_MIN_GAP -> a.withGroup(group) { it.copy(infoRefreshAt = clock()) } to 0L
                g.infoRefreshQueued -> a to -1L
                else -> a.withGroup(group) { it.copy(infoRefreshQueued = true) } to (INFO_MIN_GAP - elapsed)
            }
        } ?: return
        if (wait < 0) return
        if (wait == 0L) {
            loadInfo(account, group)
        } else {
            launchRepeating(account) {
                delay(wait)
                // A clear or a new epoch since the wait began: the read belongs to a state that is gone.
                if (update(account, epoch) { a -> a.withGroup(group) { it.copy(infoRefreshQueued = false, infoRefreshAt = clock()) } }) {
                    loadInfo(account, group)
                }
            }
        }
    }

    /** `group.invite.list`. While the membership is UNKNOWN it waits for the info read. */
    fun loadInvites(account: String, group: String) = launchFor(account) { epoch ->
        var probe = false
        val issued = txn(account, epoch) { a ->
            when (a.gate(group, MlsGroupCall.INVITES)) {
                MlsGate.ALLOW -> a.withGroup(group) { it.copy(invites = it.invites.copy(loading = true, failure = null)) } to a.versionOf(group)
                MlsGate.DEFER -> a.defer(group, MlsDeferredRead.INVITES).let { (next, start) -> probe = start; next to null }
                MlsGate.DENY -> a to null
            }
        }
        if (issued == null) {
            if (probe) loadInfo(account, group)
            return@launchFor
        }
        val result = repository.invites(account, group)
        val moves = mutableListOf<MlsMembershipMove>()
        update(account, epoch) { a ->
            when {
                result is ClientResult.Ready && a.current(group, issued) ->
                    a.withGroup(group) { it.copy(invites = it.invites.copy(invites = result.value, loaded = true, loading = false)) }
                result is ClientResult.Ready -> a.withGroup(group) { it.copy(invites = it.invites.copy(loading = false)) }
                result.isNotMember() -> a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued)
                    .withGroup(group) { it.copy(invites = it.invites.copy(loading = false)) }
                else -> a.withGroup(group) { it.copy(invites = it.invites.copy(loading = false, failure = failure(result))) }
            }
        }
        afterMembership(account, epoch, moves)
    }

    /** One tap on "New link". */
    fun createInvite(account: String, group: String, maxUses: Int, ttlSecs: Long) = launchFor(account) { epoch ->
        val go = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val isAdmin = g.info.group?.let { MlsAdminRules.isAdmin(it.myRole) } == true
            when {
                g.invites.creating || a.gate(group, MlsGroupCall.COMMIT) != MlsGate.ALLOW -> a to false
                !isAdmin -> a.withGroup(group) { it.copy(invites = it.invites.copy(failure = MlsFailure("not_admin"))) } to false
                else -> a.withGroup(group) { it.copy(invites = it.invites.copy(creating = true, failure = null)) } to true
            }
        } ?: return@launchFor
        if (!go) return@launchFor
        val result = repository.createInvite(account, group, maxUses, ttlSecs)
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                a.withGroup(group) {
                    when (result) {
                        is ClientResult.Ready -> it.copy(
                            invites = it.invites.copy(
                                creating = false,
                                fresh = result.value,
                                invites = listOf(result.value) + it.invites.invites.filterNot { old -> old.inviteId == result.value.inviteId },
                            )
                        )
                        else -> it.copy(invites = it.invites.copy(creating = false, failure = failure(result)))
                    }
                }
            }
        }
    }

    /** One tap on the confirmed "Revoke". "Revoked" shows only after the reply (S6). */
    fun revokeInvite(account: String, group: String, inviteId: String) = launchFor(account) { epoch ->
        val go = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val isAdmin = g.info.group?.let { MlsAdminRules.isAdmin(it.myRole) } == true
            when {
                inviteId in g.invites.revoking || a.gate(group, MlsGroupCall.COMMIT) != MlsGate.ALLOW -> a to false
                !isAdmin -> a.withGroup(group) { it.copy(invites = it.invites.copy(failure = MlsFailure("not_admin"))) } to false
                else -> a.withGroup(group) { it.copy(invites = it.invites.copy(revoking = it.invites.revoking + inviteId, failure = null)) } to true
            }
        } ?: return@launchFor
        if (!go) return@launchFor
        val result = repository.revokeInvite(account, group, inviteId)
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                a.withGroup(group) {
                    val rest = it.invites.revoking - inviteId
                    when (result) {
                        is ClientResult.Ready -> it.copy(
                            invites = it.invites.copy(
                                revoking = rest,
                                invites = it.invites.invites.map { row -> if (row.inviteId == inviteId) row.copy(revoked = true) else row },
                                fresh = it.invites.fresh?.takeUnless { row -> row.inviteId == inviteId },
                            )
                        )
                        else -> it.copy(invites = it.invites.copy(revoking = rest, failure = failure(result)))
                    }
                }
            }
        }
        if (result is ClientResult.Ready) loadInfo(account, group)
    }

    // ---- members ---------------------------------------------------------------------------------------------------

    /** The first page of members (200 rows). While the membership is UNKNOWN it waits for the info read. */
    fun loadMembers(account: String, group: String) = launchFor(account) { epoch ->
        var probe = false
        val issued = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            when (a.gate(group, MlsGroupCall.MEMBERS)) {
                MlsGate.ALLOW -> if (g.members.loading) a to null else a.withGroup(group) {
                    it.copy(members = it.members.copy(loading = true, failure = null))
                } to g.membershipVersion
                MlsGate.DEFER -> a.defer(group, MlsDeferredRead.MEMBERS).let { (next, start) -> probe = start; next to null }
                MlsGate.DENY -> a to null
            }
        }
        if (issued != null) membersPage(account, epoch, group, null, replace = true, issued) else if (probe) loadInfo(account, group)
    }

    /**
     * Reads the first page of a loaded member list again, keeping the rows on screen until it lands: after a refusal that says
     * this account's role moved, its own row must leave the old section.
     */
    internal suspend fun rereadMembers(account: String, epoch: Long, group: String) {
        val issued = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            if (!g.members.loaded || g.members.loading || a.gate(group, MlsGroupCall.MEMBERS) != MlsGate.ALLOW) a to null
            else a.withGroup(group) { it.copy(members = it.members.copy(loading = true, failure = null)) } to g.membershipVersion
        } ?: return
        membersPage(account, epoch, group, null, replace = true, issued)
    }

    /** An explicit tap asks for the loaded member list again: one read of the first page, through the read gate, rows kept meanwhile. */
    fun refreshMembers(account: String, group: String) = launchFor(account) { epoch -> rereadMembers(account, epoch, group) }

    /** The next page, or the retry of a failed one (an explicit tap). One page at a time. */
    fun loadMoreMembers(account: String, group: String) = launchFor(account) { epoch ->
        val (cursor, issued) = membersStart(account, epoch, group) ?: return@launchFor
        membersPage(account, epoch, group, cursor, replace = false, issued)
    }

    /** A search started: the remaining pages load, at most [SEARCH_PAGES], one at a time. */
    fun loadAllMembers(account: String, group: String) = launchRepeating(account) { epoch ->
        var pages = 0
        while (pages < SEARCH_PAGES) {
            val (cursor, issued) = membersStart(account, epoch, group) ?: return@launchRepeating
            val ok = membersPage(account, epoch, group, cursor, replace = false, issued)
            if (!ok) return@launchRepeating
            pages += 1
            if (!update(account, epoch) { a -> a.withGroup(group) { it.copy(members = it.members.copy(searchPages = pages)) } }) return@launchRepeating
        }
    }

    /** The cursor of the next page and the membership version, when a next page may be read now. */
    private suspend fun membersStart(account: String, epoch: Long, group: String): Pair<String, Long>? = txn(account, epoch) { a ->
        val g = a.groups[group] ?: MlsGroupData()
        val cursor = g.members.cursor
        if (cursor == null || g.members.loading || a.gate(group, MlsGroupCall.MEMBERS) != MlsGate.ALLOW) a to null
        else a.withGroup(group) { it.copy(members = it.members.copy(loading = true, failure = null)) } to (cursor to g.membershipVersion)
    }

    /**
     * One page; true when it was read and landed (false also when the account was cleared or its epoch moved meanwhile). A page
     * that answers once this account is out of the group brings no row back, and a `not_member` refusal ends the membership.
     */
    private suspend fun membersPage(account: String, epoch: Long, group: String, cursor: String?, replace: Boolean, issued: Long): Boolean {
        val result = repository.members(account, group, cursor)
        var current = false
        val moves = mutableListOf<MlsMembershipMove>()
        val landed = update(account, epoch) { a ->
            current = a.current(group, issued)
            if (result.isNotMember()) {
                return@update a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued)
                    .withGroup(group) { it.copy(members = it.members.copy(loading = false)) }
            }
            if (result is ClientResult.Ready && !current) return@update a.withGroup(group) { it.copy(members = it.members.copy(loading = false)) }
            a.withGroup(group) { g ->
                when (result) {
                    is ClientResult.Ready -> {
                        val known = MlsAiFlags.learnMembers(g.aiAnchors, result.value.items)
                        val merged = LinkedHashMap<String, MlsGroupMember>()
                        if (!replace) g.members.rows.forEach { merged[it.anchor] = it }
                        result.value.items.forEach { merged[it.anchor] = MlsAiFlags.apply(known, it) }
                        adminReadMembers(
                            g.copy(
                                aiAnchors = known,
                                members = g.members.copy(
                                    rows = merged.values.toList(),
                                    cursor = result.value.cursor,
                                    loaded = true,
                                    loading = false,
                                    failure = null,
                                ),
                            )
                        )
                    }
                    else -> g.copy(members = g.members.copy(loading = false, loaded = true, failure = failure(result)))
                }
            }
        }
        afterMembership(account, epoch, moves)
        return landed && result is ClientResult.Ready && current
    }

    // ---- timeline, send owner --------------------------------------------------------------------------------------

    /**
     * Opens a group: the newest history page, then the info (local reader, settling membership before member reads),
     * then a pull from the host (once per 5 s). A group whose window is already loaded only fills the gap after its
     * newest row; a window that was trimmed at the newest end is loaded again.
     */
    fun openGroup(account: String, group: String) = launchFor(account) { epoch ->
        var wasHidden = false
        val first = txn(account, epoch) { a ->
            wasHidden = a.groups[group]?.info?.group?.hidden == true ||
                a.list.rows.firstOrNull { it.groupId == group }?.hidden == true
            val opened = (listOf(group) + a.opened.filterNot { it == group })
            val evicted = opened.drop(KEPT_WINDOWS)
            var next = a.copy(opened = opened.take(KEPT_WINDOWS))
            evicted.forEach { id ->
                next = next.withGroup(id) { it.copy(timeline = it.timeline.copy(window = it.timeline.window.reset(), loaded = false, loading = false)) }
            }
            val t = (a.groups[group] ?: MlsGroupData()).timeline
            if (a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) {
                // Not a member: the window already in memory stays on screen and nothing is asked for.
                next to null
            } else if (t.loaded && !t.window.trimmedNewest) {
                next to false
            } else {
                // A window that lost its newest rows is reloaded from the newest page when the chat opens again.
                next.withGroup(group) {
                    it.copy(timeline = it.timeline.copy(window = t.window.reset(), loaded = false, loading = true, failure = null))
                } to true
            }
        }
        if (first == null) return@launchFor
        if (wasHidden) {
            hideGroup(account, group, hidden = false)
        }
        if (first) {
            loadNewest(account, epoch, group)
        } else {
            refreshNewestLoaded(account, epoch, group)
            fillGap(account, group, force = true)
        }
        loadInfo(account, group)
        refreshNow(account, epoch, group)
    }

    /** A reload of the newest page (the "Refresh" action when the window was trimmed or loading failed). */
    fun reloadGroup(account: String, group: String) = launchFor(account) { epoch ->
        val go = txn(account, epoch) { a ->
            if (a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) {
                a to false
            } else {
                a.withGroup(group) { it.copy(timeline = it.timeline.copy(window = it.timeline.window.reset(), loaded = false, loading = true, failure = null)) } to true
            }
        } ?: return@launchFor
        if (!go) return@launchFor
        loadNewest(account, epoch, group)
        refreshNow(account, epoch, group)
    }

    internal suspend fun loadNewest(
        account: String,
        epoch: Long,
        group: String,
        started: Long? = data.value.accounts[account]?.groups?.get(group)?.timeline?.window?.gen,
    ) {
        val issued = txn(account, epoch) { a ->
            if (a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) {
                a.withGroup(group) { it.copy(timeline = it.timeline.copy(loading = false)) } to null
            } else {
                a to a.versionOf(group)
            }
        } ?: return
        val result = repository.history(account, group, null, null, PAGE)
        val moves = mutableListOf<MlsMembershipMove>()
        update(account, epoch) { a ->
            if (result.isNotMember()) {
                return@update a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued)
                    .withGroup(group) { it.copy(timeline = it.timeline.copy(loading = false)) }
            }
            // A group that was evicted, or a window that was reset again, while the page was read takes no rows (S14).
            if (group !in a.opened) return@update a.withGroup(group) { it.copy(timeline = it.timeline.copy(loading = false)) }
            if (a.groups[group]?.timeline?.window?.gen != started) return@update a
            a.withGroup(group) { g ->
                when (result) {
                    is ClientResult.Ready -> ingest(g, result.value.posts).let { rows ->
                        val window = rows.timeline.window.page(result.value, older = false, newestPage = true)
                        rows.copy(timeline = rows.timeline.copy(window = window, loaded = true, loading = false, failure = null))
                    }
                    else -> g.copy(timeline = g.timeline.copy(loading = false, failure = failure(result)))
                }
            }
        }
        afterMembership(account, epoch, moves)
    }

    /** The timeline reached its oldest loaded row. */
    fun loadOlder(account: String, group: String) = launchFor(account) { epoch ->
        val before = txn(account, epoch) { a ->
            val t = (a.groups[group] ?: MlsGroupData()).timeline
            val oldest = t.window.oldest
            if (!t.loaded || t.loadingOlder || !t.window.hasOlder || oldest == null || a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) a to null
            else a.withGroup(group) { it.copy(timeline = it.timeline.copy(loadingOlder = true)) } to Triple(oldest, t.window.gen, a.versionOf(group))
        } ?: return@launchFor
        val result = repository.history(account, group, null, before.first, PAGE)
        val moves = mutableListOf<MlsMembershipMove>()
        update(account, epoch) { a ->
            if (result.isNotMember()) {
                return@update a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = before.third)
                    .withGroup(group) { it.copy(timeline = it.timeline.copy(loadingOlder = false)) }
            }
            a.withGroup(group) { g ->
                // The window was reset, restarted or evicted while the page was read: its rows would leave a hole.
                if (group !in a.opened || g.timeline.window.gen != before.second) return@withGroup g.copy(timeline = g.timeline.copy(loadingOlder = false))
                when (result) {
                    is ClientResult.Ready -> ingest(g, result.value.posts).let { rows ->
                        rows.copy(
                            timeline = rows.timeline.copy(
                                window = rows.timeline.window.page(result.value, older = true, newestPage = false),
                                loadingOlder = false,
                            )
                        )
                    }
                    else -> g.copy(timeline = g.timeline.copy(loadingOlder = false, failure = failure(result)))
                }
            }
        }
        afterMembership(account, epoch, moves)
    }

    internal suspend fun refreshNewestLoaded(
        account: String,
        epoch: Long,
        group: String,
        started: Long? = data.value.accounts[account]?.groups?.get(group)?.timeline?.window?.gen,
    ) {
        val issued = txn(account, epoch) { a ->
            val t = a.groups[group]?.timeline
            if (t == null || !t.loaded || t.window.trimmedNewest || a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) {
                a to null
            } else {
                a to a.versionOf(group)
            }
        } ?: return
        val result = repository.history(account, group, null, null, PAGE)
        val moves = mutableListOf<MlsMembershipMove>()
        update(account, epoch) { a ->
            if (result.isNotMember()) {
                return@update a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued)
            }
            if (group !in a.opened || a.groups[group]?.timeline?.window?.gen != started) return@update a
            a.withGroup(group) { g ->
                if (!g.timeline.loaded || g.timeline.window.trimmedNewest) return@withGroup g
                when (result) {
                    is ClientResult.Ready -> {
                        val wasEmpty = g.timeline.window.posts.isEmpty()
                        ingest(g, result.value.posts).let { rows ->
                            val window = rows.timeline.window.page(result.value, older = false, newestPage = wasEmpty)
                            rows.copy(timeline = rows.timeline.copy(window = window, failure = null))
                        }
                    }
                    else -> g
                }
            }
        }
        afterMembership(account, epoch, moves)
    }

    /** The app returned to the foreground with [group] open: fill the gap and pull from the host. */
    fun onForeground(account: String, group: String) = launchFor(account) { epoch ->
        // A trimmed window holds out new posts of others: it shows the newest page again instead of a gap fill.
        if (!reloadIfTrimmed(account, epoch, group)) {
            refreshNewestLoaded(account, epoch, group)
            fillGap(account, group, force = true)
        }
        refreshNow(account, epoch, group)
    }

    /** "Refresh" or pull to refresh: pulls from the host first, then reloads a trimmed window or syncs newest history and gap. */
    fun refreshGroup(account: String, group: String) = launchFor(account) { epoch ->
        syncAfterRefresh(account, epoch, group, forceRefresh = true)
    }

    /**
     * Pulls the latest group log from the host first (unthrottled when [forceRefresh] is true, such as post-send or explicit
     * refresh) so newly committed `log_seq` entries are in local storage before reloading or filling the open timeline window.
     */
    internal suspend fun syncAfterRefresh(account: String, epoch: Long, group: String, forceRefresh: Boolean) {
        refreshNow(account, epoch, group, force = forceRefresh)
        // A window trimmed at the newest end shows the newest page again, so own and new posts reappear.
        if (!reloadIfTrimmed(account, epoch, group)) {
            refreshNewestLoaded(account, epoch, group)
            fillGap(account, group, force = true)
        }
        scheduleInfo(account, epoch, group)
    }

    /**
     * Reloads the newest page of a window that lost its newest rows (they hold out the posts of others), when [minNewest] is
     * not above the window's newest row: the newest row of the window is on screen, or the caller does not know (null).
     * True when the reload ran. When the read gate refuses the history read (this account is out of the group), the window in
     * memory is kept untouched: clearing it would leave nothing on screen, because the read that refills it is refused too.
     */
    internal suspend fun reloadIfTrimmed(account: String, epoch: Long, group: String, minNewest: Long? = null): Boolean {
        val trimmed = txn(account, epoch) { a ->
            val t = (a.groups[group] ?: MlsGroupData()).timeline
            if (a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW) {
                a to false
            } else if (group in a.opened && t.window.trimmedNewest && (minNewest == null || minNewest >= t.window.newest)) {
                a.withGroup(group) { it.copy(timeline = it.timeline.copy(window = it.timeline.window.reset(), loaded = false, loading = true, failure = null)) } to true
            } else {
                a to false
            }
        } ?: return false
        if (trimmed) loadNewest(account, epoch, group)
        return trimmed
    }

    internal suspend fun refreshNow(account: String, epoch: Long, group: String, force: Boolean = false) {
        val go = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val now = clock()
            if (a.gate(group, MlsGroupCall.REFRESH) != MlsGate.ALLOW || (!force && now - g.lastRefreshAt < REFRESH_MIN_GAP)) {
                a to false
            } else {
                a.withGroup(group) { it.copy(lastRefreshAt = now) } to true
            }
        } ?: return
        if (go) repository.refresh(account, group)
    }

    /** Reading position: [logSeq] is the newest visible row (or group tail) on screen. Moves forward only, coalescing newer positions while one call is in flight. */
    fun markRead(account: String, group: String, logSeq: Long): Unit = launchFor(account) { epoch ->
        if (logSeq <= 0L) return@launchFor
        // The newest row of a trimmed window is on screen: posts of others were held out below it, so the window reloads.
        reloadIfTrimmed(account, epoch, group, minNewest = logSeq)
        val issued = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            when {
                a.gate(group, MlsGroupCall.MARK_READ) != MlsGate.ALLOW -> a to null
                logSeq <= maxOf(g.lastMarkedRead, g.markingReadSeq) -> a to null
                g.markingRead -> {
                    val pending = maxOf(g.pendingMarkRead ?: 0L, logSeq)
                    a.withGroup(group) { it.copy(pendingMarkRead = pending) } to null
                }
                else -> a.withGroup(group) {
                    it.copy(markingRead = true, markingReadSeq = logSeq, pendingMarkRead = null)
                } to g.membershipVersion
            }
        } ?: return@launchFor
        val result = try {
            repository.markRead(account, group, logSeq)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) {
                update(account, epoch) { a ->
                    a.withGroup(group) { it.copy(markingRead = false, markingReadSeq = 0L, pendingMarkRead = null) }
                }
            }
            throw cancelled
        } catch (error: Exception) {
            clientDebugEvent("mls.mark_read.failed:exception:${error.javaClass.simpleName}")
            withContext(NonCancellable) {
                update(account, epoch) { a ->
                    a.withGroup(group) { it.copy(markingRead = false, markingReadSeq = 0L, pendingMarkRead = null) }
                }
            }
            return@launchFor
        }
        if (result !is ClientResult.Ready) {
            val code = when (result) {
                is ClientResult.Failed -> if (result.problem.isAccountCommandBackpressure) {
                    MlsFailure.ACCOUNT_COMMAND_BACKPRESSURE
                } else {
                    result.problem.statusName ?: result.problem.check ?: "code_${result.problem.code}"
                }
                is ClientResult.Unavailable -> "unavailable_${result.reason.name}"
                is ClientResult.Ready -> "ok"
            }
            clientDebugEvent("mls.mark_read.failed:$code")
        }
        val moves = mutableListOf<MlsMembershipMove>()
        var followUp: Long? = null
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                val moved = if (result.isNotMember()) a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued) else a
                val next = moved.withGroup(group) { g ->
                    val confirmed = if (result is ClientResult.Ready) {
                        if (result.value.unread == 0L) {
                            maxOf(g.lastMarkedRead, logSeq, result.value.readLogSeq)
                        } else {
                            maxOf(g.lastMarkedRead, result.value.readLogSeq)
                        }
                    } else {
                        g.lastMarkedRead
                    }
                    val queued = g.pendingMarkRead
                    if (queued != null && queued > confirmed && (result is ClientResult.Ready || queued > logSeq) && !result.isNotMember()) {
                        followUp = queued
                    }
                    g.copy(markingRead = false, markingReadSeq = 0L, pendingMarkRead = null, lastMarkedRead = confirmed)
                }
                if (result is ClientResult.Ready) next.withRead(group, result.value) else next
            }
        }
        afterMembership(account, epoch, moves)
        followUp?.let { markRead(account, group, it) }
    }

    /**
     * Fills the gap after the newest loaded row (or [force]d from it), 200 rows per call while `more`. One fill runs per group; a
     * gap found during a fill queues one more round.
     */
    internal fun fillGap(account: String, group: String, force: Boolean = false): Unit = launchRepeating(account) { epoch ->
        val start = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val t = g.timeline
            when {
                !t.loaded || t.window.trimmedNewest || (t.window.gapAfter == null && !force) -> a to null
                a.gate(group, MlsGroupCall.HISTORY) != MlsGate.ALLOW -> a to null
                g.gapRunning -> a.withGroup(group) { it.copy(gapQueued = true) } to null
                else -> a.withGroup(group) { it.copy(gapRunning = true, gapQueued = false) } to
                    Triple(t.window.gapAfter ?: t.window.newest, t.window.gen, g.membershipVersion)
            }
        } ?: return@launchRepeating
        if (start == null) return@launchRepeating
        val gen = start.second
        var after = start.first
        var again = false
        try {
            while (true) {
                val result = repository.history(account, group, after, null, GAP_PAGE)
                if (result.isNotMember()) {
                    val moves = mutableListOf<MlsMembershipMove>()
                    update(account, epoch) { a -> a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = start.third) }
                    afterMembership(account, epoch, moves)
                }
                if (result !is ClientResult.Ready) break
                val rows = result.value
                var stale = false
                // A clear of the account or a new epoch since the fill began: no further page is read for it.
                val landed = update(account, epoch) { a ->
                    a.withGroup(group) { g ->
                        // A reset, restart, eviction or trim since the fill began: the page would leave a hole.
                        if (group !in a.opened || g.timeline.window.gen != gen || g.timeline.window.trimmedNewest) {
                            stale = true
                            return@withGroup g
                        }
                        val ingested = ingest(g, rows.posts)
                        val window = ingested.timeline.window.copy(gapAfter = if (rows.more) ingested.timeline.window.gapAfter else null)
                        ingested.copy(timeline = ingested.timeline.copy(window = window))
                    }
                }
                if (!landed || stale) break
                val last = rows.posts.mapNotNull { it.logSeq }.maxOrNull()
                if (!rows.more || last == null || last <= after) break
                after = last
            }
        } finally {
            withContext(NonCancellable) {
                update(account, epoch) { a ->
                    a.withGroup(group) {
                        again = it.gapQueued
                        it.copy(gapRunning = false, gapQueued = false)
                    }
                }
            }
        }
        if (again) fillGap(account, group)
    }

    /** One tap on Send. Refused without a call while the group is read-only or the composer is limited. */
    fun send(account: String, group: String, text: String, replyTo: String?, mentions: List<String>) = launchFor(account) { epoch ->
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return@launchFor
        val local = MlsLocalSend(newId(), trimmed, replyTo, mentions.take(MENTIONS_MAX), null, MlsLocalPhase.SUBMITTING, createdAt = clock())
        submit(account, epoch, group, local)
    }

    /** The explicit Retry tap of a NOT_SENT item: a new `group.send` under a new local id; the old bubble goes at once. */
    fun retry(account: String, group: String, localId: String) = launchFor(account) { epoch ->
        val local = txn(account, epoch) { a ->
            val timeline = (a.groups[group] ?: MlsGroupData()).timeline
            val old = timeline.locals.firstOrNull { it.localId == localId && it.phase == MlsLocalPhase.NOT_SENT }
            // A locked composer (temporary rate limit) or a read-only group keeps the bubble and sends nothing.
            val locked = a.gate(group, MlsGroupCall.SEND) != MlsGate.ALLOW || timeline.limitedUntil?.let { it > clock() } == true
            if (old == null || locked) a to null
            else a.withGroup(group) { it.copy(timeline = it.timeline.copy(locals = it.timeline.locals.filterNot { l -> l.localId == localId })) } to
                old.copy(
                    localId = newId(),
                    postId = null,
                    phase = MlsLocalPhase.SUBMITTING,
                    queuedReason = null,
                    sendAfter = null,
                    failure = null,
                    createdAt = clock(),
                    anchorLogSeq = null,
                    baselinePostIds = emptySet()
                )
        } ?: return@launchFor
        if (local != null) submit(account, epoch, group, local)
    }

    /** Drops a NOT_SENT item (the person's choice). */
    fun discard(account: String, group: String, localId: String) = launchFor(account) { epoch ->
        update(account, epoch) { a ->
            a.withGroup(group) { it.copy(timeline = it.timeline.copy(locals = it.timeline.locals.filterNot { l -> l.localId == localId && l.phase == MlsLocalPhase.NOT_SENT })) }
        }
    }

    private suspend fun submit(account: String, epoch: Long, group: String, local: MlsLocalSend) {
        val issued = txn(account, epoch) { a ->
            val t = (a.groups[group] ?: MlsGroupData()).timeline
            val limited = t.limitedUntil?.let { it > clock() } == true
            if (a.gate(group, MlsGroupCall.SEND) != MlsGate.ALLOW || limited) a to null
            else {
                val baseline = if (local.baselinePostIds.isNotEmpty()) {
                    local.baselinePostIds
                } else {
                    t.window.posts.mapNotNullTo(HashSet()) { it.postId.takeIf(String::isNotEmpty) }
                }
                val anchored = local.copy(
                    anchorLogSeq = local.anchorLogSeq ?: t.window.newest.takeIf { it > 0L },
                    baselinePostIds = baseline
                )
                a.withGroup(group) { it.copy(timeline = it.timeline.copy(locals = it.timeline.locals + anchored)) } to a.versionOf(group)
            }
        } ?: return
        val result = repository.send(account, group, local.text, local.replyTo, local.mentions)
        val moves = mutableListOf<MlsMembershipMove>()
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                val moved = if (result.isNotMember()) a.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued) else a
                moved.withGroup(group) { applySend(it, local.localId, result) }
            }
        }
        afterMembership(account, epoch, moves)
        val sendState = (result as? ClientResult.Ready)?.value?.state
        if (sendState is MlsGroupPostState.Sent && sendState.logSeq == null) {
            refreshNow(account, epoch, group, force = true)
            if (data.value.accounts[account]?.groups?.get(group)?.timeline?.window?.trimmedNewest == false) {
                refreshNewestLoaded(account, epoch, group)
                fillGap(account, group, force = true)
            }
        } else if (data.value.accounts[account]?.groups?.get(group)?.timeline?.window?.gapAfter != null) {
            fillGap(account, group)
        }
        if (sendState is MlsGroupPostState.Sent || sendState is MlsGroupPostState.RateLimited) {
            scheduleInfo(account, epoch, group)
        }
        armLimitTimer(account, epoch, group)
    }

    /**
     * The composer lock of a temporary rate limit lifts at its reset time while the chat stays open. The wake is a timer: it
     * clears the lock and calls nothing. A lock of the account (clear) cancels it, and a later reset time re-arms it (the same time is
     * not armed twice).
     */
    private suspend fun armLimitTimer(account: String, epoch: Long, group: String) {
        val key = account + TIMER_SEPARATOR + group
        guard.withLock {
            val now = data.value
            val until = now.accounts[account]?.groups?.get(group)?.timeline?.limitedUntil
            if (account in now.purged || epoch != (now.epochs[account] ?: 0L)) return
            val armed = limitTimers[key]
            if (until == null || armed?.first == until) return
            // A later reset time replaces the timer, so the lock always lifts at the latest reset.
            armed?.second?.cancel()
            limitTimers[key] = until to scope.launch {
                delay(maxOf(0L, until - clock()))
                update(account, epoch) { a -> a.withGroup(group) { g -> lift(g, until) } }
                guard.withLock { if (limitTimers[key]?.first == until) limitTimers.remove(key) }
            }
        }
    }

    private fun lift(g: MlsGroupData, until: Long) =
        if (g.timeline.limitedUntil == until) g.copy(timeline = g.timeline.copy(limitedUntil = null)) else g

    private fun applySend(g: MlsGroupData, localId: String, result: ClientResult<MlsGroupSend>): MlsGroupData {
        val local = g.timeline.locals.firstOrNull { it.localId == localId } ?: return g
        // A pending row of the SDK that arrived while this call ran has the same post id: this item adopts it (r4 item 8).
        val adopted = (result as? ClientResult.Ready)?.value?.postId
        val rest = g.timeline.locals.filterNot { it.localId == localId || (adopted != null && it.postId == adopted) }
        fun keep(next: MlsLocalSend) = g.copy(timeline = g.timeline.timelineWith(locals = rest + next))
        return when (result) {
            is ClientResult.Ready -> {
                val sent = result.value
                val state = sent.state
                if (g.timeline.window.contains(sent.postId) && state !is MlsGroupPostState.Failed && state !is MlsGroupPostState.RateLimited) {
                    return g.copy(timeline = g.timeline.copy(locals = rest))
                }
                when (state) {
                    is MlsGroupPostState.Sent -> {
                        val slot = state.logSeq
                        if (slot == null) keep(local.copy(postId = sent.postId, phase = MlsLocalPhase.QUEUED, queuedReason = MlsGroupQueuedReason.UNKNOWN))
                        else g.copy(timeline = g.timeline.copy(locals = rest, window = windowWithSent(g.timeline.window, local, sent.postId, slot)))
                    }
                    is MlsGroupPostState.Queued -> keep(local.copy(postId = sent.postId, phase = MlsLocalPhase.QUEUED, queuedReason = state.reason))
                    is MlsGroupPostState.Delayed -> keep(local.copy(postId = sent.postId, phase = MlsLocalPhase.DELAYED, sendAfter = state.sendAfter))
                    is MlsGroupPostState.RateLimited -> notSent(g, local, rest, MlsSendFailure("rate_limited", rateLimited = true, quota = state.quota))
                    is MlsGroupPostState.Failed -> notSent(g, local, rest, MlsSendFailure(state.reason))
                    else -> keep(local.copy(postId = sent.postId, phase = MlsLocalPhase.QUEUED, queuedReason = MlsGroupQueuedReason.UNKNOWN))
                }
            }
            is ClientResult.Failed -> notSent(
                g,
                local,
                rest,
                MlsSendFailure(
                    if (result.problem.isAccountCommandBackpressure) {
                        ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                    } else {
                        result.problem.statusName ?: result.problem.check
                    },
                    detail = result.problem.detail
                )
            )
            is ClientResult.Unavailable -> notSent(g, local, rest, MlsSendFailure(null, unavailable = true))
        }
    }

    private fun notSent(g: MlsGroupData, local: MlsLocalSend, rest: List<MlsLocalSend>, why: MlsSendFailure): MlsGroupData {
        val until = why.quota?.takeIf { it.remaining <= 0 }?.resetsAt?.takeIf { it > clock() }
        val next = local.copy(phase = MlsLocalPhase.NOT_SENT, failure = why, queuedReason = null, sendAfter = null)
        return g.copy(timeline = g.timeline.copy(locals = rest + next, limitedUntil = until ?: g.timeline.limitedUntil))
    }

    private fun MlsTimelineState.timelineWith(locals: List<MlsLocalSend>) = copy(locals = locals)

    /** The own post that reached its log slot: the row an event or history already put there wins. */
    private fun windowWithSent(window: MlsTimelineWindow, local: MlsLocalSend, postId: String, slot: Long): MlsTimelineWindow {
        if (window.posts.any { it.logSeq == slot }) return window
        val row = MlsGroupPost(
            slot, postId, MlsGroupAuthor("", null, aiFlag = false, isMe = true), clock(), MlsGroupPostKind.TEXT, local.text, local.replyTo,
            local.mentions, MlsGroupPostState.Sent(slot), emptyList(), null, null, null,
            revision = 1L,
        )
        // A trimmed window restarts at the own post, which is the newest row the person knows; newer rows load by the gap fill.
        return if (window.trimmedNewest) window.restartAt(row) else window.merge(listOf(row))
    }

    /** One tap on the confirmed "Delete for everyone" of an own posted row (or any posted row when owner/admin). "Deleting…" until the reply or `post_deleted` (S6). */
    fun deletePost(account: String, group: String, postId: String) = launchFor(account) { epoch ->
        val go = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            val t = g.timeline
            val row = t.window.posts.firstOrNull { it.postId == postId }
            val myRole = g.info.group?.myRole ?: a.list.rows.firstOrNull { it.groupId == group }?.myRole
            val canDelete = row?.author?.isMe == true || (myRole != null && MlsAdminRules.isAdmin(myRole))
            if (a.gate(group, MlsGroupCall.SEND) != MlsGate.ALLOW || postId in t.deleting || row?.logSeq == null || !canDelete || row.state == MlsGroupPostState.Deleted) {
                a to false
            } else {
                a.withGroup(group) { it.copy(timeline = it.timeline.copy(deleting = it.timeline.deleting + postId, deleteFailure = null)) } to true
            }
        } ?: return@launchFor
        if (!go) return@launchFor
        val result = repository.delete(account, group, postId)
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                a.withGroup(group) { g ->
                    val rest = g.timeline.deleting - postId
                    when (result) {
                        is ClientResult.Ready -> when (result.value.state) {
                            is MlsGroupPostState.Deleted, is MlsGroupPostState.Sent ->
                                g.copy(
                                    timeline = g.timeline.copy(
                                        deleting = rest,
                                        window = g.timeline.window.tombstone(postId, null),
                                        transcriptStates = g.timeline.transcriptStates - postId,
                                    ),
                                )
                            // Queued or delayed: the delete record is not written yet; the row keeps "Deleting…" until the event.
                            else -> g
                        }
                        else -> g.copy(timeline = g.timeline.copy(deleting = rest, deleteFailure = failure(result)))
                    }
                }
            }
        }
    }

    /** The delete failure was shown. */
    fun deleteFailureShown(account: String, group: String) = launchFor(account) { epoch ->
        update(account, epoch) { a -> a.withGroup(group) { it.copy(timeline = it.timeline.copy(deleteFailure = null)) } }
    }

    /**
     * One tap on the confirmed "Leave". The group is read-only only after `committed`; nothing of it is read afterwards (it would
     * only be refused).
     */
    fun leaveGroup(account: String, group: String) = launchFor(account) { epoch ->
        val issued = txn(account, epoch) { a ->
            val g = a.groups[group] ?: MlsGroupData()
            if (g.info.leaving || a.gate(group, MlsGroupCall.COMMIT) != MlsGate.ALLOW) a to null
            else a.withGroup(group) { it.copy(info = it.info.copy(leaving = true, leaveFailure = null)) } to g.membershipVersion
        } ?: return@launchFor
        val result = repository.leave(account, group)
        val moves = mutableListOf<MlsMembershipMove>()
        withContext(NonCancellable) {
            update(account, epoch) { a ->
                val done = a.withGroup(group) { it.copy(info = it.info.copy(leaving = false)) }
                when {
                    result is ClientResult.Ready -> done.moveMembership(group, MlsMembershipInput.LEFT, moves)
                    result.isNotMember() -> done.moveMembership(group, MlsMembershipInput.NOT_MEMBER_REFUSAL, moves, issuedVersion = issued)
                    else -> done.withGroup(group) { it.copy(info = it.info.copy(leaveFailure = failure(result))) }
                }
            }
        }
        afterMembership(account, epoch, moves)
    }

    /** Clears the last recorded leave refusal for [group], e.g. when the owner-leave sheet is dismissed. */
    fun clearLeaveFailure(account: String, group: String) = launchFor(account) { epoch ->
        update(account, epoch) { a -> a.withGroup(group) { it.copy(info = it.info.copy(leaveFailure = null)) } }
    }

    // ---- events ----------------------------------------------------------------------------------------------------

    private suspend fun handle(account: String, epoch: Long, incoming: MlsGroupSignal) {
        // A void, membership or settings row may arrive as `post{kind: …}` (2.6); it resolves like the dedicated event.
        val signal = if (incoming is MlsGroupSignal.Post && incoming.post.kind in ADMIN_ROW_KINDS) {
            MlsGroupSignal.Service(incoming.groupId, incoming.post)
        } else {
            incoming
        }
        val group = signal.groupId
        var unknownGroup = false
        var infoFor: String? = null
        var syncTimelineFor: String? = null
        var joined: String? = null
        var resync = false
        var voidFor: String? = null
        var mutationRefusedFor: String? = null
        var rejoined = false
        val moves = mutableListOf<MlsMembershipMove>()
        val avatarsToFetch = mutableListOf<Pair<String, String>>()
        update(account, epoch) { a ->
            // Only the most recently opened groups hold a window; the others keep what the list row needs (S14).
            val live = group != null && group in a.opened
            when (signal) {
                is MlsGroupSignal.Post -> {
                    val id = group ?: return@update a
                    if (a.list.rows.none { it.groupId == id }) unknownGroup = true
                    var next = a.withGroup(id) { g -> ingest(g, listOf(signal.post), event = true, live = live) }
                    next = next.bumpList(id, signal.post)
                    next
                }
                is MlsGroupSignal.PostState -> {
                    val id = group ?: return@update a
                    val sentSlot = (signal.state as? MlsGroupPostState.Sent)?.logSeq ?: signal.logSeq
                    val committedSend = (signal.state is MlsGroupPostState.Sent && sentSlot != null) ||
                        signal.state is MlsGroupPostState.RateLimited
                    if (committedSend) infoFor = id
                    val g = a.groups[id]
                    val local = g?.timeline?.locals?.firstOrNull { it.postId == signal.postId }
                    val existing = g?.timeline?.window?.posts?.firstOrNull { it.postId == signal.postId }
                    val needsHydration = live &&
                        signal.state is MlsGroupPostState.Sent &&
                        sentSlot != null &&
                        (
                            (local == null && existing == null) ||
                                local?.localId?.startsWith("post:") == true ||
                                (
                                    existing != null &&
                                        existing.kind == MlsGroupPostKind.TEXT &&
                                        existing.text.isNullOrEmpty() &&
                                        existing.attachments.isEmpty()
                                    )
                            )
                    if (needsHydration) syncTimelineFor = id
                    a.withGroup(id) { applyPostState(it, signal, live) }
                }
                is MlsGroupSignal.PostDeleted -> {
                    val id = group ?: return@update a
                    infoFor = id
                    a.withGroup(id) {
                        val window = if (live) {
                            it.timeline.window.tombstone(signal.postId, signal.postLogSeq, signal.logSeq)
                        } else {
                            it.timeline.window
                        }
                        it.copy(
                            timeline = it.timeline.copy(
                                window = window,
                                deleting = it.timeline.deleting - signal.postId,
                                transcriptStates = it.timeline.transcriptStates - signal.postId,
                            ),
                        )
                    }
                }
                is MlsGroupSignal.Service -> {
                    val id = group ?: return@update a
                    infoFor = id
                    // The roster follows the row first; then the own changes move the membership (an exit drops the roster, the
                    // invites, the requests and the list row, and ends an action in flight); then the commit position resolves.
                    var next = a.withGroup(id) { g -> applyRoster(ingest(g, listOf(signal.post), event = true, live = live), signal.post) }
                    signal.post.changes.filter { it.isMe }.forEach { change ->
                        MlsMembershipRules.inputOf(change.change)?.let { input -> next = next.ownChange(id, input, signal.post.logSeq, moves) }
                    }
                    next = next.withGroup(id) { g -> adminService(g, signal.post) }
                    if (signal.post.kind == MlsGroupPostKind.SETTINGS) {
                        next = applySettingsEvent(next, id, signal.post, avatarsToFetch)
                    }
                    if (signal.post.kind == MlsGroupPostKind.VOID) voidFor = id
                    if (signal.post.kind == MlsGroupPostKind.DISSOLVED) {
                        next = next.withGroup(id) { g ->
                            val updatedInfo = g.info.group?.copy(
                                dissolved = true,
                                dissolvedAtLogSeq = signal.post.logSeq ?: g.info.group.dissolvedAtLogSeq,
                                closerReason = signal.post.closerReason ?: g.info.group.closerReason,
                            )
                            g.copy(
                                info = g.info.copy(group = updatedInfo),
                                timeline = g.timeline.copy(readOnly = MlsReadOnly.DISSOLVED),
                            )
                        }
                    }
                    next = next.bumpList(id, signal.post)
                    if (next.groups[id]?.membership?.let(MlsMembershipRules::isExit) == true) infoFor = null
                    next
                }
                is MlsGroupSignal.JoinResult -> {
                    val record = a.join.pending.firstOrNull { it.requestId == signal.requestId }
                    if (record == null) {
                        unknownGroup = true
                        a
                    } else {
                        val current = a.join.attempt == record.attempt
                        val rest = a.join.pending.filterNot { it.requestId == record.requestId }
                        if (signal.joined) joined = signal.groupId ?: record.groupId
                        val outcome = when {
                            !current -> a.join.outcome
                            signal.joined -> (signal.groupId ?: record.groupId)?.let { MlsJoinOutcome.Joined(it) } ?: a.join.outcome
                            else -> signal.refusal?.let { MlsJoinOutcome.Refused(it) } ?: a.join.outcome
                        }
                        val next = a.copy(join = a.join.copy(pending = rest, outcome = outcome))
                        // A member again before the info read below is launched.
                        joined?.let { next.moveMembership(it, MlsMembershipInput.JOIN_RESULT, moves) } ?: next
                    }
                }
                is MlsGroupSignal.Read -> {
                    val id = group ?: return@update a
                    a.withRead(id, signal.read)
                }
                is MlsGroupSignal.PendingJoin -> {
                    val id = group ?: return@update a
                    a.withGroup(id) { adminPendingJoin(it, signal.request) }
                }
                is MlsGroupSignal.CatchUp -> {
                    val id = group ?: return@update a
                    a.withGroup(id) {
                        val applied = adminCatchUp(it, signal)
                        rejoined = applied.second
                        applied.first
                    }
                }
                is MlsGroupSignal.Warning -> {
                    val id = group ?: return@update a
                    a.withGroup(id) { it.copy(admin = it.admin.copy(warnings = MlsAdminRules.applyWarning(it.admin.warnings, signal.warning, signal.cleared))) }
                }
                is MlsGroupSignal.PostEdited -> {
                    val id = group ?: return@update a
                    a.withGroup(id) {
                        val window = if (live) {
                            it.timeline.window.applyEdit(signal.postId, signal.text, signal.revision, signal.editedAt, signal.logSeq)
                        } else {
                            it.timeline.window
                        }
                        it.copy(
                            timeline = it.timeline.copy(
                                window = window,
                                pendingMutations = it.timeline.pendingMutations - signal.postId,
                            ),
                        )
                    }
                }
                is MlsGroupSignal.Reaction -> {
                    val id = group ?: return@update a
                    a.withGroup(id) {
                        val window = if (live) {
                            it.timeline.window.applyReactions(signal.postId, signal.reactions, signal.logSeq)
                        } else {
                            it.timeline.window
                        }
                        it.copy(
                            timeline = it.timeline.copy(
                                window = window,
                                pendingMutations = it.timeline.pendingMutations - signal.postId,
                            ),
                        )
                    }
                }
                is MlsGroupSignal.MutationRefused -> {
                    val id = group ?: return@update a
                    if (live) mutationRefusedFor = id
                    a.withGroup(id) {
                        it.copy(
                            timeline = it.timeline.copy(
                                pendingMutations = it.timeline.pendingMutations - signal.postId,
                                mutationNotice = MlsFailure(signal.reason ?: "mutation_refused"),
                            ),
                        )
                    }
                }
                is MlsGroupSignal.VoiceTranscript -> {
                    val id = group ?: return@update a
                    if (!live || signal.postId in (a.groups[id]?.timeline?.window?.deleted ?: emptySet())) return@update a
                    if (signal.update.status == VoiceTranscriptStatus.READY && signal.update.text.isNullOrBlank()) {
                        val currentGroup = a.groups[id] ?: return@update a
                        val existingReady = currentGroup.timeline.transcriptStates[signal.postId] is VoiceTranscriptUiState.Ready ||
                            currentGroup.timeline.window.posts.firstOrNull { it.postId == signal.postId }
                                ?.voiceTranscript?.status == VoiceTranscriptStatus.READY
                        if (existingReady) return@update a
                        syncTimelineFor = id
                        a.withGroup(id) { cur ->
                            cur.copy(
                                timeline = cur.timeline.copy(
                                    transcriptStates = if (cur.timeline.transcriptStates[signal.postId] is VoiceTranscriptUiState.Loading) {
                                        cur.timeline.transcriptStates - signal.postId
                                    } else {
                                        cur.timeline.transcriptStates
                                    },
                                ),
                            )
                        }
                    } else {
                        a.withGroup(id) { g ->
                            val nextUi = signal.update.toUiState()
                            val record = signal.update.toRecordOrNull()
                            val nextWindow = if (record != null) g.timeline.window.applyVoiceTranscript(signal.postId, record) else g.timeline.window
                            g.copy(
                                timeline = g.timeline.copy(
                                    window = nextWindow,
                                    transcriptStates = g.timeline.transcriptStates + (signal.postId to nextUi),
                                ),
                            )
                        }
                    }
                }
                MlsGroupSignal.Resync -> {
                    resync = true
                    a
                }
            }
        }
        afterMembership(account, epoch, moves)
        avatarsToFetch.forEach { (gid, avId) -> fetchAndCacheAvatar(account, epoch, gid, avId) }
        if (unknownGroup || joined != null) loadGroups(account)
        joined?.let { loadInfo(account, it) }
        if (resync) {
            loadGroups(account)
            data.value.accounts[account]?.groups?.forEach { (id, g) ->
                if (g.timeline.loaded && id in (data.value.accounts[account]?.opened ?: emptyList())) {
                    if (g.timeline.window.trimmedNewest) launchFor(account) { e -> reloadIfTrimmed(account, e, id) } else fillGap(account, id, force = true)
                }
            }
        }
        if (syncTimelineFor != null) {
            syncAfterRefresh(account, epoch, syncTimelineFor!!, forceRefresh = true)
            infoFor = null
        }
        if (group != null && data.value.accounts[account]?.groups?.get(group)?.timeline?.window?.gapAfter != null) fillGap(account, group)
        group?.let { armLimitTimer(account, epoch, it) }
        infoFor?.let { scheduleInfo(account, epoch, it) }
        if (rejoined && group != null) reloadAfterRejoin(account, epoch, group)
        if (voidFor != null && group != null) {
            // The roster may revert with a void: the loaded member pages and the info are read again (2.6).
            if (data.value.accounts[account]?.groups?.get(group)?.members?.loaded == true) loadMembers(account, group)
            scheduleInfo(account, epoch, group)
        }
        mutationRefusedFor?.let { fillGap(account, it, force = true) }
        group?.let { armAdminTimer(account, epoch, it) }
    }

    private fun applyPostState(g: MlsGroupData, signal: MlsGroupSignal.PostState, live: Boolean): MlsGroupData {
        val state = signal.state
        val local = g.timeline.locals.firstOrNull { it.postId == signal.postId }
        var next = g
        if (local != null) {
            val rest = g.timeline.locals.filterNot { it.localId == local.localId }
            next = when (state) {
                is MlsGroupPostState.Sent -> {
                    val slot = state.logSeq ?: signal.logSeq
                    if (slot == null) next.copy(timeline = next.timeline.copy(locals = rest + local.copy(phase = MlsLocalPhase.QUEUED)))
                    else if (!live) next.copy(timeline = next.timeline.copy(locals = rest))
                    else next.copy(timeline = next.timeline.copy(locals = rest, window = windowWithSent(next.timeline.window, local, signal.postId, slot)))
                }
                is MlsGroupPostState.Queued -> next.copy(timeline = next.timeline.copy(locals = rest + local.copy(phase = MlsLocalPhase.QUEUED, queuedReason = state.reason)))
                is MlsGroupPostState.Delayed -> next.copy(timeline = next.timeline.copy(locals = rest + local.copy(phase = MlsLocalPhase.DELAYED, sendAfter = state.sendAfter)))
                is MlsGroupPostState.Failed -> notSent(next, local, rest, MlsSendFailure(state.reason))
                is MlsGroupPostState.RateLimited -> notSent(next, local, rest, MlsSendFailure("rate_limited", rateLimited = true, quota = state.quota))
                else -> next
            }
        } else if (live && (state is MlsGroupPostState.Sent || state is MlsGroupPostState.Deleted)) {
            next = next.copy(timeline = next.timeline.copy(window = next.timeline.window.withState(signal.postId, state)))
        }
        return next
    }

    /** A membership row: the member list of the group follows it. The own membership moves separately ([ownChange]). */
    private fun applyRoster(g: MlsGroupData, post: MlsGroupPost): MlsGroupData {
        var next = g
        post.changes.forEach { change ->
            if (change.anchor.isEmpty()) return@forEach
            next = when (change.change) {
                MlsGroupChangeKind.JOINED -> if (next.members.loaded && next.members.rows.none { it.anchor == change.anchor }) {
                    // The marker learned for this group and anchor is never dropped by a change that says `ai_flag: false` (S8).
                    val row = MlsGroupMember(change.anchor, change.display, change.role ?: MlsGroupRole.MEMBER, change.aiFlag, 1, change.isMe)
                    next.copy(members = next.members.copy(rows = next.members.rows + MlsAiFlags.apply(next.aiAnchors, row)))
                } else next
                MlsGroupChangeKind.LEFT, MlsGroupChangeKind.REMOVED, MlsGroupChangeKind.BANNED ->
                    next.copy(members = next.members.copy(rows = next.members.rows.filterNot { it.anchor == change.anchor }))
                MlsGroupChangeKind.ROLE_CHANGED -> next.copy(
                    members = next.members.copy(rows = next.members.rows.map { if (it.anchor == change.anchor) it.copy(role = change.role ?: it.role) else it })
                )
                else -> next
            }
        }
        return next
    }

    /**
     * Puts history or event rows into the group: the AI marker set learns first (S8), posted rows go into the window by
     * `log_seq`, and own unsent rows (`log_seq` null) become local items unless a local item already has the post id. A posted
     * row removes the local item with the same post id, so a post shows once.
     */
    private fun ingest(g: MlsGroupData, rows: List<MlsGroupPost>, event: Boolean = false, live: Boolean = true): MlsGroupData {
        var known = g.aiAnchors
        rows.forEach { known = MlsAiFlags.learn(known, it) }
        val marked = rows.map { MlsAiFlags.apply(known, it) }
        val posted = marked.filter { it.logSeq != null }
        val unsent = marked.filter { it.logSeq == null && it.postId.isNotEmpty() }
        var t = g.timeline
        var window = t.window
        var locals = t.locals.filterNot { local ->
            local.postId != null && (posted.any { it.postId == local.postId } || window.contains(local.postId))
        }
        if (live) {
            // An own post of a trimmed window that reaches its slot by an event restarts the window there, so it never vanishes.
            val own = if (event && window.trimmedNewest) posted.firstOrNull { row -> t.locals.any { it.postId != null && it.postId == row.postId } } else null
            if (own != null) window = window.restartAt(own)
            window = if (event) posted.fold(window) { w, row -> w.event(row) } else window.merge(posted)
        }
        if (live) unsent.forEach { row ->
            if (locals.none { it.postId == row.postId } && !window.contains(row.postId)) {
                val phase = if (row.state is MlsGroupPostState.Delayed) MlsLocalPhase.DELAYED else MlsLocalPhase.QUEUED
                locals = locals + MlsLocalSend(
                    "post:" + row.postId, row.text.orEmpty(), row.replyTo, row.mentions, row.postId, phase,
                    (row.state as? MlsGroupPostState.Queued)?.reason, (row.state as? MlsGroupPostState.Delayed)?.sendAfter,
                    createdAt = row.appendedAt ?: clock(),
                )
            }
        }
        t = t.copy(window = window, locals = locals)
        return g.copy(aiAnchors = known, timeline = t)
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    /**
     * Reconciles [g]'s cached [MlsResolvedAvatar] against [newAvatarId]: invalidates any stale `resolvedAvatar` whose
     * `avatarId` differs from [newAvatarId] immediately and records `(groupId, newAvatarId)` in [toFetch] so
     * `group.avatar.get` refreshes the local file path.
     */
    internal fun reconcileGroupAvatar(
        g: MlsGroupData,
        newAvatarId: String?,
        groupId: String,
        toFetch: MutableList<Pair<String, String>>,
    ): MlsGroupData {
        if (newAvatarId == null) {
            return if (g.resolvedAvatar == null && g.info.avatarId == null && g.info.avatarPath == null) {
                g
            } else {
                g.copy(resolvedAvatar = null, info = g.info.copy(avatarId = null, avatarPath = null))
            }
        }
        val current = g.resolvedAvatar
        if (current != null && current.avatarId == newAvatarId) {
            return if (g.info.avatarId == newAvatarId && g.info.avatarPath == current.path) {
                g
            } else {
                g.copy(info = g.info.copy(avatarId = newAvatarId, avatarPath = current.path))
            }
        }
        toFetch += groupId to newAvatarId
        return g.copy(resolvedAvatar = null, info = g.info.copy(avatarId = newAvatarId, avatarPath = null))
    }

    private fun applySettingsEvent(
        a: MlsAccountData,
        groupId: String,
        post: MlsGroupPost,
        avatarsToFetch: MutableList<Pair<String, String>>,
    ): MlsAccountData {
        val hasChange = post.settingsName != null ||
            post.settingsDescription != null ||
            post.settingsApproval != null ||
            post.settingsAvatar != null ||
            post.settingsAvatarCleared
        if (!hasChange) return a
        fun patchGroup(row: MlsGroup): MlsGroup = row.copy(
            name = post.settingsName ?: row.name,
            description = post.settingsDescription ?: row.description,
            approval = post.settingsApproval ?: row.approval,
            avatar = when {
                post.settingsAvatarCleared -> null
                post.settingsAvatar != null -> post.settingsAvatar
                else -> row.avatar
            },
        )
        val rev = a.stateRevision + 1L
        val updatedRows = a.list.rows.map { row -> if (row.groupId == groupId) patchGroup(row) else row }
        val targetAvatarId = when {
            post.settingsAvatarCleared -> null
            post.settingsAvatar != null -> post.settingsAvatar.avatarId
            else -> a.groups[groupId]?.info?.group?.avatar?.avatarId
                ?: updatedRows.firstOrNull { it.groupId == groupId }?.avatar?.avatarId
        }
        return a.withGroup(groupId) { g ->
            val patchedInfo = g.info.group?.let(::patchGroup)
            val withPatched = g.copy(info = g.info.copy(group = patchedInfo), summaryRevision = rev)
            if (post.settingsAvatarCleared || post.settingsAvatar != null) {
                reconcileGroupAvatar(withPatched, targetAvatarId, groupId, avatarsToFetch)
            } else {
                withPatched
            }
        }.copy(list = a.list.copy(rows = updatedRows), stateRevision = rev)
    }

    internal fun fetchAndCacheAvatar(account: String, epoch: Long, groupId: String, expectedAvatarId: String) {
        launchFor(account) { currentEpoch ->
            if (currentEpoch != epoch) return@launchFor
            val res = repository.avatarGet(account, groupId)
            val file = (res as? ClientResult.Ready)?.value ?: return@launchFor
            val path = file.path?.takeIf { it.isNotBlank() }
            val resolvedId = file.avatar?.avatarId ?: expectedAvatarId
            update(account, epoch) { a ->
                val g = a.groups[groupId] ?: MlsGroupData()
                val currentExpected = g.info.group?.avatar?.avatarId
                    ?: a.list.rows.firstOrNull { it.groupId == groupId }?.avatar?.avatarId
                    ?: expectedAvatarId
                if (path == null) {
                    if (file.avatar == null && currentExpected == expectedAvatarId) {
                        val rev = a.stateRevision + 1L
                        a.withGroup(groupId) {
                            it.copy(
                                resolvedAvatar = null,
                                info = it.info.copy(avatarId = null, avatarPath = null),
                                summaryRevision = rev,
                            )
                        }.copy(stateRevision = rev)
                    } else {
                        a
                    }
                } else if (currentExpected != resolvedId && currentExpected != expectedAvatarId) {
                    a
                } else {
                    val effectiveId = currentExpected.ifBlank { resolvedId }
                    val nextResolved = MlsResolvedAvatar(effectiveId, path)
                    if (g.resolvedAvatar == nextResolved && g.info.avatarId == effectiveId && g.info.avatarPath == path) {
                        a
                    } else {
                        val rev = a.stateRevision + 1L
                        a.withGroup(groupId) {
                            it.copy(
                                resolvedAvatar = nextResolved,
                                info = it.info.copy(avatarId = effectiveId, avatarPath = path),
                                summaryRevision = rev,
                            )
                        }.copy(stateRevision = rev)
                    }
                }
            }
        }
    }

    internal fun launchFor(account: String, block: suspend (epoch: Long) -> Unit) {
        seen.add(account)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (account in data.value.purged) return@launch
            block(epochOf(account))
        }
    }

    /**
     * [launchFor] for a job that calls again after a wait or a page: it is registered under the account, so a clear cancels it.
     * A clear that ran before the registration is seen by the purge check that follows it.
     */
    private fun launchRepeating(account: String, block: suspend (epoch: Long) -> Unit) {
        seen.add(account)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext[Job] ?: return@launch
            val jobs = repeating.computeIfAbsent(account) { ConcurrentHashMap.newKeySet() }
            jobs.add(job)
            try {
                if (account in data.value.purged) return@launch
                block(epochOf(account))
            } finally {
                jobs.remove(job)
            }
        }
    }

    internal fun epochOf(account: String) = data.value.epochs[account] ?: 0L

    /** Runs [block] on the account under the guard; null when the account is purged or no longer in [epoch] (a busy flag never lands in a newer epoch). */
    internal suspend fun <R> txn(account: String, epoch: Long, block: (MlsAccountData) -> Pair<MlsAccountData, R>): R? = guard.withLock {
        val now = data.value
        if (account in now.purged || epoch != (now.epochs[account] ?: 0L)) return null
        val (next, result) = block(now.accounts[account] ?: MlsAccountData())
        data.value = now.copy(accounts = now.accounts + (account to next))
        result
    }

    /** Applies [block] only while the account is not purged and still in [epoch]: a late result never lands. */
    internal suspend fun update(account: String, epoch: Long, block: (MlsAccountData) -> MlsAccountData): Boolean = guard.withLock {
        val now = data.value
        if (account in now.purged || epoch != (now.epochs[account] ?: 0L)) return false
        data.value = now.copy(accounts = now.accounts + (account to block(now.accounts[account] ?: MlsAccountData())))
        true
    }

    // ---- own membership ----------------------------------------------------------------------------------------------

    /** The membership of [group] the read gate and the screens see: PENDING while a join request names a group this is not a member of. */
    internal fun MlsAccountData.membershipOf(group: String): MlsMembership =
        MlsMembershipRules.effective(groups[group]?.membership ?: MlsMembership.UNKNOWN, join.pending.any { it.groupId == group })

    /** The read gate for [call] on [group]. */
    internal fun MlsAccountData.gate(group: String, call: MlsGroupCall): MlsGate = MlsMembershipRules.allows(membershipOf(group), call)

    internal fun MlsAccountData.versionOf(group: String): Long = groups[group]?.membershipVersion ?: 0L

    /** A member-scoped result issued at version [issued] lands now: the group is a member, or still UNKNOWN with nothing moved. */
    internal fun MlsAccountData.current(group: String, issued: Long): Boolean {
        val g = groups[group] ?: MlsGroupData()
        return g.membership == MlsMembership.MEMBER || (g.membership == MlsMembership.UNKNOWN && g.membershipVersion == issued)
    }

    /**
     * Records [read] as waiting for the info read, clearing a failure an earlier probe handed it; the second value is true when no
     * info read is in flight, so one must start.
     */
    internal fun MlsAccountData.defer(group: String, read: MlsDeferredRead): Pair<MlsAccountData, Boolean> {
        val g = groups[group] ?: MlsGroupData()
        return withGroup(group) {
            when (read) {
                MlsDeferredRead.MEMBERS -> it.copy(wanted = it.wanted + read, members = it.members.copy(failure = null))
                MlsDeferredRead.INVITES -> it.copy(wanted = it.wanted + read, invites = it.invites.copy(failure = null))
            }
        } to !g.info.loading
    }

    /** Every group of a list page that was UNKNOWN is a member; a list row never ends an exit state. */
    private fun MlsAccountData.listed(rows: List<MlsGroup>, moves: MutableList<MlsMembershipMove>): MlsAccountData =
        rows.fold(this) { a, row ->
            if ((a.groups[row.groupId]?.membership ?: MlsMembership.UNKNOWN) == MlsMembership.UNKNOWN) {
                a.moveMembership(row.groupId, MlsMembershipInput.LISTED, moves)
            } else {
                a
            }
        }

    /** An own membership change at [logSeq]: one at or below the last applied own change is a replay and changes nothing. */
    private fun MlsAccountData.ownChange(group: String, input: MlsMembershipInput, logSeq: Long?, moves: MutableList<MlsMembershipMove>): MlsAccountData {
        if (MlsMembershipRules.replayed(logSeq, groups[group]?.ownLogSeq)) return this
        return moveMembership(group, input, moves, ownLogSeq = logSeq)
    }

    /**
     * Applies [input] to the membership of [group], when the transition table allows it from the current state and, for a call
     * result, when nothing moved the membership since the call was issued at [issuedVersion]. The only path to [withMembership]. An
     * exit also drops the list row. The effects that call (the deferred reads, the window of a re-entry) go to [moves].
     */
    internal fun MlsAccountData.moveMembership(
        group: String,
        input: MlsMembershipInput,
        moves: MutableList<MlsMembershipMove>,
        issuedVersion: Long? = null,
        ownLogSeq: Long? = null,
    ): MlsAccountData {
        val g = groups[group] ?: MlsGroupData()
        if (issuedVersion != null && issuedVersion != g.membershipVersion) return this
        val to = MlsMembershipRules.transition(g.membership, input) ?: return this
        moves += MlsMembershipMove(group, g.membership, to, if (to == MlsMembership.MEMBER) g.wanted else emptySet())
        val next = copy(groups = groups + (group to withMembership(g, to, ownLogSeq)))
        return if (MlsMembershipRules.isExit(to)) next.copy(list = next.list.copy(rows = next.list.rows.filterNot { it.groupId == group })) else next
    }

    /**
     * The one writer of the membership, its version, the read-only reason and the not-member mirror. Entering an exit state drops
     * other members' rows, the invites, the requests, the admin slot and pending action (recorded as ended by the exit) and the
     * deferred reads; the history window, the AI marker set and the group name stay. Entering MEMBER from an exit state (a
     * re-entry) starts the roster, invites, requests and admin state afresh.
     */
    private fun withMembership(g: MlsGroupData, to: MlsMembership, ownLogSeq: Long?): MlsGroupData {
        val from = g.membership
        val base = g.copy(
            membership = to,
            membershipVersion = g.membershipVersion + 1,
            ownLogSeq = ownLogSeq ?: g.ownLogSeq,
            timeline = g.timeline.copy(readOnly = MlsMembershipRules.readOnlyOf(to)),
            info = g.info.copy(notMember = to == MlsMembership.NOT_MEMBER),
            wanted = emptySet(),
        )
        return when {
            MlsMembershipRules.isExit(to) -> {
                val running = base.admin.slot ?: base.admin.pending?.action
                base.copy(
                    members = MlsMembersState(),
                    invites = MlsInvitesState(),
                    admin = base.admin.copy(
                        slot = null,
                        pending = null,
                        expect = null,
                        pushSaving = null,
                        requests = MlsRequestsState(pageGen = base.admin.requests.pageGen + 1, goneTicks = base.admin.requests.goneTicks),
                        outcome = running?.let { MlsAdminOutcome(it.actionId, it.kind, it.target, MlsAdminResult.EXITED) } ?: base.admin.outcome,
                    ),
                )
            }
            to == MlsMembership.MEMBER && MlsMembershipRules.isExit(from) -> base.copy(
                members = MlsMembersState(),
                invites = MlsInvitesState(),
                admin = base.admin.copy(
                    slot = null,
                    pending = null,
                    expect = null,
                    lastFailure = null,
                    outcome = null,
                    requests = MlsRequestsState(pageGen = base.admin.requests.pageGen + 1, goneTicks = base.admin.requests.goneTicks),
                ),
            )
            else -> base
        }
    }

    /** The calls a membership transition needs once its update landed: the deferred reads of a new member, the window of a re-entry. */
    internal suspend fun afterMembership(account: String, epoch: Long, moves: List<MlsMembershipMove>) {
        moves.forEach { move ->
            if (move.to == MlsMembership.MEMBER) {
                if (MlsDeferredRead.MEMBERS in move.wanted) loadMembers(account, move.group)
                if (MlsDeferredRead.INVITES in move.wanted) loadInvites(account, move.group)
            }
            // A re-entry with the chat open reads the newest page again; the info read is the caller's.
            if (move.reentered) reloadAfterRejoin(account, epoch, move.group, readInfo = false)
        }
    }

    internal fun MlsAccountData.withGroup(id: String, change: (MlsGroupData) -> MlsGroupData): MlsAccountData =
        copy(groups = groups + (id to change(groups[id] ?: MlsGroupData())))

    /** A fresh info row replaces the list row of the group when it is not older. */
    private fun MlsAccountData.withListRow(row: MlsGroup): MlsAccountData {
        if (list.rows.none { it.groupId == row.groupId }) return this
        return copy(list = list.copy(rows = mergeRows(list.rows, listOf(row), replace = false)))
    }

    /** An event is newer than any list row: it moves the row to the top with the post's time and preview. */
    private fun MlsAccountData.bumpList(id: String, post: MlsGroupPost): MlsAccountData {
        val postSeq = post.logSeq
        val clearedConfirmed = if (postSeq != null) {
            val existing = groups[id]?.confirmedRead
            if (existing != null && postSeq > existing.readLogSeq) {
                withGroup(id) { it.copy(confirmedRead = null) }
            } else {
                this
            }
        } else {
            this
        }
        val at = post.appendedAt ?: return clearedConfirmed
        val preview = if (post.kind == MlsGroupPostKind.TEXT || post.kind == MlsGroupPostKind.ATTACHMENT) {
            MlsGroupLastPost(post.logSeq, post.kind, post.author, post.text?.take(LAST_POST_SNIPPET_MAX), at)
        } else {
            null
        }
        val rows = clearedConfirmed.list.rows.map {
            if (it.groupId == id && at >= (it.lastActivityAt ?: 0L)) {
                it.copy(
                    lastActivityAt = at,
                    lastLogSeq = maxOf(it.lastLogSeq, post.logSeq ?: 0L),
                    lastPost = preview ?: it.lastPost,
                )
            } else {
                it
            }
        }
        return clearedConfirmed.copy(list = clearedConfirmed.list.copy(rows = sortRows(rows)))
    }

    private fun MlsAccountData.withRead(id: String, read: MlsGroupRead): MlsAccountData {
        val rev = stateRevision + 1L
        val rows = list.rows.map {
            if (it.groupId == id) it.copy(unread = read.unread, unreadMentions = read.unreadMentions, readLogSeq = read.readLogSeq) else it
        }
        return withGroup(id) { g ->
            val nextConfirmed = if (read.readLogSeq >= (g.confirmedRead?.readLogSeq ?: -1L)) read else g.confirmedRead
            g.copy(
                info = g.info.copy(
                    group = g.info.group?.copy(unread = read.unread, unreadMentions = read.unreadMentions, readLogSeq = read.readLogSeq)
                ),
                confirmedRead = nextConfirmed,
                summaryRevision = rev,
            )
        }.copy(list = list.copy(rows = rows), stateRevision = rev)
    }

    /** Preserves a confirmed read receipt when an older `group.list` / `group.info` snapshot lags behind it; drops it once newer posts arrive. */
    private fun reconcileRead(row: MlsGroup, confirmed: MlsGroupRead?): Pair<MlsGroup, MlsGroupRead?> {
        if (confirmed == null) return row to null
        return when {
            row.lastLogSeq > confirmed.readLogSeq -> row to null
            confirmed.readLogSeq > row.readLogSeq -> row.copy(
                unread = confirmed.unread,
                unreadMentions = confirmed.unreadMentions,
                readLogSeq = confirmed.readLogSeq,
            ) to confirmed
            else -> row to confirmed
        }
    }

    internal fun ClientResult<*>.isNotMember(): Boolean =
        (this as? ClientResult.Failed)?.problem?.let { (it.statusName ?: it.check) == "not_member" } == true

    internal fun failure(result: ClientResult<*>): MlsFailure = when (result) {
        is ClientResult.Failed -> MlsFailure.of(result.problem)
        is ClientResult.Unavailable -> MlsFailure.UNAVAILABLE
        is ClientResult.Ready -> MlsFailure(null)
    }

    /** `group.refresh {}` for all groups of [account] (called on foreground or group wake). */
    fun refreshAll(account: String) {
        launchFor(account) {
            repository.refreshAll(account)
        }
    }

    /** `group.message.edit` for an author's sent text post. Accepts `state == "queued"` without error. */
    suspend fun editPost(account: String, groupId: String, postId: String, text: String, expectedRevision: Long): ClientResult<MlsGroupEdit> {
        val epoch = epochOf(account)
        update(account, epoch) { a ->
            a.withGroup(groupId) {
                it.copy(timeline = it.timeline.copy(pendingMutations = it.timeline.pendingMutations + postId, mutationNotice = null))
            }
        }
        val effectiveExpected = expectedRevision.coerceAtLeast(1L)
        val result = repository.editPost(account, groupId, postId, text, effectiveExpected)
        var reconcileHistory = false
        update(account, epoch) { a ->
            val live = groupId in a.opened
            a.withGroup(groupId) { g ->
                when (result) {
                    is ClientResult.Ready -> if (result.value.queued) {
                        g
                    } else {
                        val existingRev = g.timeline.window.posts.firstOrNull { it.postId == postId }?.revision ?: effectiveExpected
                        val nextRev = result.value.revision?.takeIf { it >= 2L }
                            ?: maxOf(existingRev + 1L, effectiveExpected + 1L)
                        val nextEditedAt = result.value.editedAt ?: clock()
                        val window = if (live) {
                            g.timeline.window.applyEdit(postId, text, nextRev, nextEditedAt, result.value.logSeq)
                        } else {
                            g.timeline.window
                        }
                        if (live && (window.gapAfter != null || result.value.logSeq == null)) {
                            reconcileHistory = true
                        }
                        g.copy(timeline = g.timeline.copy(window = window, pendingMutations = g.timeline.pendingMutations - postId))
                    }
                    is ClientResult.Failed -> {
                        val isConflict = result.problem.statusName == "edit_conflict" || result.problem.check == "edit_conflict"
                        val currentRev = result.problem.detail?.takeIf { isConflict && it >= 1L }
                        val window = if (live && currentRev != null) {
                            g.timeline.window.copy(
                                posts = g.timeline.window.posts.map { post ->
                                    if (post.postId == postId && post.state != MlsGroupPostState.Deleted) {
                                        post.copy(revision = maxOf(post.revision, currentRev))
                                    } else {
                                        post
                                    }
                                },
                            )
                        } else {
                            g.timeline.window
                        }
                        if (live && isConflict) reconcileHistory = true
                        g.copy(
                            timeline = g.timeline.copy(
                                window = window,
                                pendingMutations = g.timeline.pendingMutations - postId,
                                mutationNotice = failure(result),
                            ),
                        )
                    }
                    is ClientResult.Unavailable -> g.copy(
                        timeline = g.timeline.copy(
                            pendingMutations = g.timeline.pendingMutations - postId,
                            mutationNotice = failure(result),
                        ),
                    )
                }
            }
        }
        if (reconcileHistory) {
            fillGap(account, groupId, force = true)
        }
        return result
    }

    /** `group.message.react` on a group post. Accepts `state == "queued"` without error. */
    suspend fun reactPost(account: String, groupId: String, postId: String, token: String, remove: Boolean = false): ClientResult<MlsGroupReact> {
        val epoch = epochOf(account)
        update(account, epoch) { a ->
            a.withGroup(groupId) {
                it.copy(timeline = it.timeline.copy(pendingMutations = it.timeline.pendingMutations + postId, mutationNotice = null))
            }
        }
        val result = repository.reactPost(account, groupId, postId, token, remove)
        update(account, epoch) { a ->
            val live = groupId in a.opened
            a.withGroup(groupId) { g ->
                when (result) {
                    is ClientResult.Ready -> if (result.value.queued) {
                        g
                    } else {
                        val window = if (live) {
                            g.timeline.window.applyReactions(postId, result.value.reactions, result.value.logSeq)
                        } else {
                            g.timeline.window
                        }
                        g.copy(timeline = g.timeline.copy(window = window, pendingMutations = g.timeline.pendingMutations - postId))
                    }
                    else -> g.copy(
                        timeline = g.timeline.copy(
                            pendingMutations = g.timeline.pendingMutations - postId,
                            mutationNotice = failure(result),
                        ),
                    )
                }
            }
        }
        return result
    }

    /** Clears the subtle mutation refusal notice once shown or superseded. */
    fun mutationNoticeShown(account: String, group: String) = launchFor(account) { epoch ->
        update(account, epoch) { a -> a.withGroup(group) { it.copy(timeline = it.timeline.copy(mutationNotice = null)) } }
    }

    /** `group.archive`: archives or unarchives [group] and updates live session list/info state. */
    suspend fun archiveGroup(account: String, group: String, archived: Boolean): ClientResult<Unit> {
        val epoch = epochOf(account)
        val result = repository.setArchived(account, group, archived)
        if (result is ClientResult.Ready) {
            update(account, epoch) { a ->
                val rev = a.stateRevision + 1L
                a.withGroup(group) { g ->
                    g.copy(
                        info = g.info.copy(group = g.info.group?.copy(archived = archived)),
                        summaryRevision = rev,
                    )
                }.copy(
                    list = a.list.copy(
                        rows = a.list.rows.map { if (it.groupId == group) it.copy(archived = archived) else it }
                    ),
                    stateRevision = rev,
                )
            }
        }
        return result
    }

    /** `group.hide`: hides or unhides [group] while preserving 100% of stored group history. */
    suspend fun hideGroup(account: String, group: String, hidden: Boolean): ClientResult<Unit> {
        val epoch = epochOf(account)
        val result = repository.setHidden(account, group, hidden)
        if (result is ClientResult.Ready) {
            update(account, epoch) { a ->
                val rev = a.stateRevision + 1L
                a.withGroup(group) { g ->
                    g.copy(
                        info = g.info.copy(group = g.info.group?.copy(hidden = hidden)),
                        summaryRevision = rev,
                    )
                }.copy(
                    list = a.list.copy(
                        rows = a.list.copy().rows.map { if (it.groupId == group) it.copy(hidden = hidden) else it }
                    ),
                    stateRevision = rev,
                )
            }
        }
        return result
    }

    /** `group.pin`: pins or unpins [group] and resorts live session list/info state. */
    suspend fun pinGroup(account: String, group: String, pinned: Boolean): ClientResult<Unit> {
        val epoch = epochOf(account)
        val result = repository.setPinned(account, group, pinned)
        if (result is ClientResult.Ready) {
            val order = if (pinned) clock() else null
            update(account, epoch) { a ->
                val rev = a.stateRevision + 1L
                val updatedRows = sortRows(
                    a.list.rows.map {
                        if (it.groupId == group) it.copy(pinned = pinned, pinOrder = if (pinned) (it.pinOrder ?: order) else null) else it
                    }
                )
                a.withGroup(group) { g ->
                    g.copy(
                        info = g.info.copy(
                            group = g.info.group?.let { info ->
                                info.copy(pinned = pinned, pinOrder = if (pinned) (info.pinOrder ?: order) else null)
                            }
                        ),
                        summaryRevision = rev,
                    )
                }.copy(
                    list = a.list.copy(rows = updatedRows),
                    stateRevision = rev,
                )
            }
        }
        return result
    }

    /** `conversation.save_to_notepad` from an MLS group post. */
    suspend fun savePostToNotepad(
        account: String,
        group: String,
        postId: String,
        sourceLabel: String?,
    ): ClientResult<SavedNoteReceipt> = repository.savePostToNotepad(
        account = account,
        groupId = group,
        postId = postId,
        sourceLabel = sourceLabel,
        operationId = newId(),
    )

    /** `group.purge`: permanently erases local group history/media cache and marks [group] hidden in list state. */
    suspend fun purgeGroup(account: String, group: String): ClientResult<Unit> {
        val epoch = epochOf(account)
        val result = repository.purgeGroup(account, group)
        if (result is ClientResult.Ready) {
            update(account, epoch) { a ->
                val rev = a.stateRevision + 1L
                a.withGroup(group) { g ->
                    g.copy(
                        info = g.info.copy(
                            group = g.info.group?.copy(
                                hidden = true,
                                archived = false,
                                unread = 0L,
                                unreadMentions = 0L,
                                lastPost = null,
                            )
                        ),
                        timeline = MlsTimelineState(readOnly = g.timeline.readOnly),
                        confirmedRead = null,
                        summaryRevision = rev,
                    )
                }.copy(
                    list = a.list.copy(
                        rows = a.list.rows.map {
                            if (it.groupId == group) {
                                it.copy(hidden = true, archived = false, unread = 0L, unreadMentions = 0L, lastPost = null)
                            } else {
                                it
                            }
                        }
                    ),
                    opened = a.opened.filterNot { it == group },
                    stateRevision = rev,
                )
            }
        }
        return result
    }

    companion object {
        private val ADMIN_ROW_KINDS = setOf(
            MlsGroupPostKind.VOID, MlsGroupPostKind.MEMBERSHIP, MlsGroupPostKind.SETTINGS, MlsGroupPostKind.DISSOLVED,
        )
        const val NAME_MAX = 64
        private const val LAST_POST_SNIPPET_MAX = 100
        internal const val TIMER_SEPARATOR = '\u0000'
        const val PAGE = 50
        const val GAP_PAGE = 200
        const val KEPT_WINDOWS = 3
        const val SEARCH_PAGES = 5
        const val MENTIONS_MAX = 50
        const val REFRESH_MIN_GAP = 5_000L
        const val INFO_MIN_GAP = 1_000L
        internal const val WATCH_RETRY_INITIAL_MS = 250L
        internal const val WATCH_RETRY_MAX_MS = 30_000L
        private const val IGNORED = 0
        private const val LOCAL = -1

        /** Grapheme clusters of [text]. */
        fun graphemes(text: String): Int {
            val it = BreakIterator.getCharacterInstance()
            it.setText(text)
            var count = 0
            while (it.next() != BreakIterator.DONE) count += 1
            return count
        }

        fun sortRows(rows: Collection<MlsGroup>): List<MlsGroup> =
            rows.sortedWith(
                compareByDescending<MlsGroup> { it.pinned }
                    .thenBy { if (it.pinned) (it.pinOrder ?: Long.MAX_VALUE) else 0L }
                    .thenByDescending { it.lastActivityAt ?: 0L }
                    .thenBy { it.groupId }
            )

        /**
         * Rows by `group_id`. An incoming row replaces a stored one only when its `last_activity_at` is not older (an event
         * is newer than any list row). A first page ([replace]) keeps only the incoming ids.
         */
        fun mergeRows(existing: List<MlsGroup>, incoming: List<MlsGroup>, replace: Boolean): List<MlsGroup> {
            val old = existing.associateBy { it.groupId }
            val merged = LinkedHashMap<String, MlsGroup>()
            if (!replace) merged.putAll(old)
            for (row in incoming) {
                val prior = old[row.groupId]
                merged[row.groupId] = if (prior != null && (prior.lastActivityAt ?: 0L) > (row.lastActivityAt ?: 0L)) prior else row
            }
            return sortRows(merged.values)
        }
    }
}

/** One membership transition, for the calls that follow its update. */
internal class MlsMembershipMove(val group: String, val from: MlsMembership, val to: MlsMembership, val wanted: Set<MlsDeferredRead>) {
    /** MEMBER again after an exit state. */
    val reentered: Boolean get() = to == MlsMembership.MEMBER && MlsMembershipRules.isExit(from)
}
