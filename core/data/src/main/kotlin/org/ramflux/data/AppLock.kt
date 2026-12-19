// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.ramflux.sdk.CoreResult

/**
 * Whether the account's screens may show. [UNKNOWN] is the state until the SDK has answered after an open, a
 * resume or a background, and whenever the answer cannot be read: the cover stays up (fails closed).
 */
enum class AppLockPhase { UNKNOWN, OPEN, LOCKED }

/**
 * The SDK's `account.app_lock.state` value, as far as this client reads it. [ARMED] is an unlocked account whose
 * timeout is running: the return from the background has not yet been confirmed by the foreground call.
 */
enum class AppLockState {
    UNLOCKED, LOCKED, ARMED, UNAVAILABLE;

    companion object {
        /** The SDK's state word; anything else is no state at all (null), which the caller treats as unknown. */
        fun parse(word: String?): AppLockState? = when (word) {
            "unlocked" -> UNLOCKED
            "locked" -> LOCKED
            "armed" -> ARMED
            "unavailable" -> UNAVAILABLE
            else -> null
        }
    }
}

/**
 * One reading of `account.app_lock.state` for one account. [timeoutMs] is zero for "immediately". [codeRetryAfterSecs] is
 * the wait the account-code throttle holds now (null when none), and [codeAttemptsExhausted] is set once the code
 * attempts are used up. Both come from core, so a host shows the wait before it asks for a code. [codeAttemptsLeft] is
 * core's `code_attempts_before_exhausted` (null when core did not send it).
 *
 * [engaged] is core's `engaged`: true only when this run of the core authenticated the account and the app lock has
 * closed it since (`manual` or `timeout`); false for an account merely not opened since the core started (`cold_start`)
 * and while the lock is open or off. Null when the reply has no such field, which the lock rule reads as engaged.
 */
data class AppLockStatus(
    val enabled: Boolean,
    val timeoutMs: Long,
    val state: AppLockState,
    val codeRetryAfterSecs: Long? = null,
    val codeAttemptsExhausted: Boolean = false,
    val codeAttemptsLeft: Long? = null,
    val engaged: Boolean? = null,
) {
    companion object {
        /** Decodes the SDK reply; a missing field or an unknown state is no reading at all (null). */
        fun read(body: JsonObject): AppLockStatus? {
            val enabled = (body["enabled"] as? JsonPrimitive)?.booleanOrNull ?: return null
            val timeout = (body["timeout_ms"] as? JsonPrimitive)?.longOrNull ?: return null
            val state = AppLockState.parse((body["state"] as? JsonPrimitive)?.contentOrNull) ?: return null
            val retry = (body["code_retry_after_secs"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
            val exhausted = (body["code_attempts_exhausted"] as? JsonPrimitive)?.booleanOrNull ?: false
            val left = (body["code_attempts_before_exhausted"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0L }
            val engaged = (body["engaged"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            return AppLockStatus(enabled, timeout, state, retry, exhausted, left, engaged)
        }
    }
}

/**
 * What the session needs after a read: the cover phase, whether the lock is on (notifications stay generic), and the
 * account the lock page unlocks. [account] is set while LOCKED (the account the page is bound to: a locked account is not
 * the active one, so the id comes from the account list row) and, while OPEN, names the account the window shows.
 */
data class AppLockReading(
    val phase: AppLockPhase,
    val enabled: Boolean,
    val account: String? = null,
    /** True only when an unlocked account was read: only then does the foreground lifecycle call have a target. */
    val foreground: Boolean = false,
    /**
     * LOCKED for the only account on the phone, which no account presented in this process holds:
     * the account's own lock page at the root of the app, with "Add another account", not a cover over the window.
     */
    val page: Boolean = false,
)

/** A read that failed or a state nobody can interpret: the cover stays up and the lock counts as on. */
internal val UNKNOWN_APP_LOCK = AppLockReading(AppLockPhase.UNKNOWN, enabled = true)

/**
 * The cover phase for one SDK state. An unavailable lock only blocks when it is switched on; an armed timeout is an
 * open account; no state at all (a failed call, or a reply without a state) is unknown and keeps the cover up.
 */
internal fun AppLockState?.phase(enabled: Boolean): AppLockPhase = when (this) {
    AppLockState.LOCKED -> AppLockPhase.LOCKED
    AppLockState.UNLOCKED, AppLockState.ARMED -> AppLockPhase.OPEN
    AppLockState.UNAVAILABLE -> if (enabled) AppLockPhase.UNKNOWN else AppLockPhase.OPEN
    null -> AppLockPhase.UNKNOWN
}

/** The refusal the SDK returns for any call while the app lock holds the account. */
const val APP_LOCKED_REASON = "app_locked"

/** Lifecycle states sent to `account.app_lock.lifecycle`: background and device_locked arm the deadline, foreground cancels it. */
internal const val APP_LOCK_FOREGROUND = "foreground"
internal const val APP_LOCK_BACKGROUND = "background"
internal const val APP_LOCK_DEVICE_LOCKED = "device_locked"

internal fun ClientProblem.isAppLocked(): Boolean = check == APP_LOCKED_REASON || statusName == APP_LOCKED_REASON

/** The `account.list` state of an open session; every other state is a closed account for the lock rule. */
private const val LISTED_UNLOCKED = "unlocked"

/** The `account.list` state of an account the SDK is still reopening through its device key. */
private const val RESTORE_PENDING_STATE = "restore_pending"
private const val RESTORE_POLL_MS = 250L
private const val RESTORE_WAIT_MS = 30_000L

private fun AccountCatalog.restoring(): Boolean = accounts.any { it.state == RESTORE_PENDING_STATE }

/**
 * The presented account ("P" of the lock rule): the one person account the window shows. It is set when the user opens
 * an account (switch, unlock of a picked account, a new account) and by the lock rule ([lockRoute]); it never moves because
 * P became held by its app lock. Memory only: a new process chooses P afresh.
 *
 * Every change goes through [show] or [switchTo], which tell [stores] first, so the account left behind drops what it held
 * on screen whichever path moved P (a switch, or a lock read that shows another account or none).
 */
internal class PresentedAccount(private val stores: AccountScopedStores? = null) {
    @Volatile var id: String? = null
        private set
    private val moves = Mutex()

    /**
     * A lock read decided that P is [account] (null: no account is shown). It applies only while P is still [read], the value
     * the read started from, so a read that a switch overtook cannot move P back. The stores hear it only when P changes.
     */
    suspend fun show(account: String?, read: String?) {
        moves.withLock {
            withContext(NonCancellable) {
                if (id != read || account == id) return@withContext
                stores?.switched(account)
                id = account
            }
        }
    }

    /** The user opened [account]: the stores hear it even when it was already P, so every other account is cleared. */
    suspend fun switchTo(account: String) {
        moves.withLock {
            withContext(NonCancellable) {
                stores?.switched(account)
                id = account
            }
        }
    }
}

/** One listed account as the lock rule reads it. */
internal data class LockFacts(
    val id: String,
    /** The session is open (`account.list` state `unlocked`). */
    val sessionOpen: Boolean,
    /** Whether the app lock is on; null when its state could not be read. */
    val lockOn: Boolean?,
    /** The phase its `account.app_lock.state` gives; null when it could not be read. */
    val phase: AppLockPhase?,
    /** Core's `engaged` for the account ([AppLockStatus.engaged]); null when unread or not sent, which counts as engaged. */
    val engaged: Boolean? = null,
)

/** Where the window stands for the accounts. */
internal sealed interface LockRoute {
    /** Row 1: the presented account is held by its app lock: the cover, bound to it only. */
    data class Cover(val account: String) : LockRoute

    /** Row 2: an open account's app lock is not read: the blank cover. */
    data object Unread : LockRoute

    /** Rows 3-5: this account is open and shown. */
    data class Open(val account: String) : LockRoute

    /** Rows 6-7: no account is open; these accounts are closed (the picker, or the one account's lock page). */
    data class Closed(val accounts: List<String>) : LockRoute

    /** Row 8: no account is listed. */
    data object NoAccount : LockRoute
}

/**
 * The lock rule applied to the facts of every listed account, the presented account [presented] and the SDK's active
 * account [active]. A closed account with the app lock on is held only when it is the presented one and core does not
 * report it as merely closed (`engaged` false: never opened since the core started); any other closed account never covers.
 * An `engaged` that is missing or unread counts as held (fails closed).
 *
 * Row 17d (agents never cover, bind or hide the picker) does not apply on phones at this core: `account.list` gives the
 * phone no account kind (an app-locked row is reduced to its id and state), and agents are not local accounts here, so
 * every listed account is read as a person account.
 */
internal fun lockRoute(rows: List<LockFacts>, presented: String?, active: String?): LockRoute {
    val p = rows.firstOrNull { it.id == presented }
    if (p != null) {
        // P's session is open but its app lock reads locked, or P was closed while its app lock is on: P is held.
        if (p.sessionOpen && p.phase == AppLockPhase.LOCKED) return LockRoute.Cover(p.id)
        if (!p.sessionOpen && p.lockOn == true && p.engaged != false) return LockRoute.Cover(p.id)
        // A closed P whose app lock cannot be read may be held: fail closed.
        if (!p.sessionOpen && p.lockOn == null) return LockRoute.Unread
    }
    if (rows.any { it.sessionOpen && (it.phase == null || it.phase == AppLockPhase.UNKNOWN) }) return LockRoute.Unread
    val open = rows.filter { it.sessionOpen && it.phase == AppLockPhase.OPEN }
    val shown = open.firstOrNull { it.id == presented } ?: open.firstOrNull { it.id == active } ?: open.firstOrNull()
    if (shown != null) return LockRoute.Open(shown.id)
    // No open account, but a session that its app lock holds: the shell would open on it, so it is presented and covered.
    rows.firstOrNull { it.sessionOpen && it.phase == AppLockPhase.LOCKED }?.let { return LockRoute.Cover(it.id) }
    return if (rows.isEmpty()) LockRoute.NoAccount else LockRoute.Closed(rows.map { it.id })
}

/** A reading for the session and the presented account after it (see [lockReading]). */
internal data class PresentedReading(val reading: AppLockReading, val presented: String?)

/**
 * The session's reading for the lock rule's route ([lockRoute]), and the presented account after it: P stays while it is
 * held or unread, becomes the shown account while one is open, and is gone when no account is open (P was merely closed
 * or removed). Pure: the caller moves P through [PresentedAccount.show].
 */
internal fun lockReading(facts: List<LockFacts>, presented: String?, active: String?): PresentedReading {
    // A lock that could not be read counts as on: notifications stay generic.
    val enabled = facts.any { it.lockOn != false }
    return when (val route = lockRoute(facts, presented, active)) {
        is LockRoute.Cover -> PresentedReading(AppLockReading(AppLockPhase.LOCKED, enabled = true, account = route.account), route.account)
        LockRoute.Unread -> PresentedReading(UNKNOWN_APP_LOCK, presented)
        is LockRoute.Open ->
            PresentedReading(AppLockReading(AppLockPhase.OPEN, enabled, account = route.account, foreground = true), route.account)
        is LockRoute.Closed -> {
            // Row 7 for an account whose app lock is on (or unreadable): its own lock page. Otherwise (the picker, or
            // one account without an app lock) the session stays open and the start screens offer the accounts.
            val only = route.accounts.singleOrNull()?.let { id -> facts.firstOrNull { it.id == id } }
            val reading = if (only != null && only.lockOn != false) {
                AppLockReading(AppLockPhase.LOCKED, enabled = true, account = only.id, page = true)
            } else {
                AppLockReading(AppLockPhase.OPEN, enabled)
            }
            PresentedReading(reading, null)
        }
        LockRoute.NoAccount -> PresentedReading(AppLockReading(AppLockPhase.OPEN, enabled), null)
    }
}

/**
 * Reads the app lock for the session. A failed account list is an unknown state, not "no account". An empty catalog is
 * the only "nothing to lock" answer. Every row's app lock is read, and the lock rule ([lockRoute]) decides: only the
 * presented account covers the window; a closed account never covers an open one; with no open account the session stays
 * open for the account picker, or the only account's lock page shows.
 */
internal class AppLockReader(
    private val transport: RepositoryTransport,
    private val presented: PresentedAccount = PresentedAccount(),
) {
    private val accounts = DefaultAccountAccessRepository(transport)
    private val security = DefaultAccountSecurityRepository(transport)

    suspend fun read(): AppLockReading {
        // The presented account this read decides from; see [PresentedAccount.show].
        val before = presented.id
        // After a cold start the SDK reopens accounts by itself and publishes no event when it ends: wait for it, bounded.
        var catalog = listed() ?: return UNKNOWN_APP_LOCK
        var waited = 0L
        while (catalog.restoring() && waited < RESTORE_WAIT_MS) {
            delay(RESTORE_POLL_MS)
            waited += RESTORE_POLL_MS
            catalog = listed() ?: return UNKNOWN_APP_LOCK
        }
        // Rows still restoring after the wait are closed accounts for the rule.
        if (catalog.accounts.isEmpty()) {
            presented.show(null, before)
            return AppLockReading(AppLockPhase.OPEN, enabled = false)
        }
        // Core refuses app-lock reads for another account on an attended connection: with several rows the whole
        // survey runs with the event subscription detached, so it reopens once instead of between rows.
        val facts = if (catalog.accounts.size > 1) transport.unattended(null) { survey(catalog) } else survey(catalog)
        val outcome = lockReading(facts, before, catalog.activeId)
        // A read that shows another account (or none) moves P through the same hook as a switch.
        presented.show(outcome.presented, before)
        return outcome.reading
    }

    private suspend fun survey(catalog: AccountCatalog): List<LockFacts> = catalog.accounts.map { row ->
        val status = (security.appLockState(row.id) as? ClientResult.Ready)?.value
        LockFacts(row.id, row.state == LISTED_UNLOCKED, status?.enabled, status?.let { it.state.phase(it.enabled) }, status?.engaged)
    }

    private suspend fun listed(): AccountCatalog? = (accounts.list() as? ClientResult.Ready)?.value

    /**
     * Sends the lifecycle state to every unlocked account (the SDK arms and cancels one deadline per account) and returns
     * the state the reply of the account the window shows carries (the presented one when it is open). With no account on
     * the phone there is nothing to lock, so the answer is unlocked; with accounts but none unlocked, it is unknown. The
     * other accounts' replies are best effort: a failure there is traced and changes nothing the window shows.
     */
    suspend fun lifecycle(state: String): AppLockState? {
        val catalog = listed() ?: return null
        if (catalog.accounts.isEmpty()) return AppLockState.UNLOCKED
        val open = catalog.accounts.filter { it.unlocked }.map { it.id }
        val account = open.firstOrNull { it == presented.id }
            ?: open.firstOrNull { it == catalog.activeId }
            ?: open.firstOrNull()
            ?: return null
        val others = open.filter { it != account }
        val send: suspend () -> AppLockState? = {
            val reply = (security.appLockLifecycle(account, state) as? ClientResult.Ready)?.value
            for (other in others) {
                val result = security.appLockLifecycle(other, state)
                if (result !is ClientResult.Ready) clientDebugEvent("app_lock.lifecycle.other:$state:failed")
            }
            reply
        }
        // Core refuses app-lock calls for another account on an attended connection: several accounts go in one lease.
        return if (others.isEmpty()) send() else transport.unattended(null) { send() }
    }
}

/** Every SDK call passes here, so a refusal that names the app lock reaches the session once, whichever repository asked. */
internal class AppLockRefusalTransport(
    private val inner: RepositoryTransport,
    private val onRefused: () -> Unit,
) : RepositoryTransport {
    override suspend fun execute(request: org.ramflux.sdk.CoreRequest): CoreResult<JsonObject> =
        inner.execute(request).also { it.noteRefusal() }

    override suspend fun executeSecret(request: org.ramflux.sdk.SecretRequest): CoreResult<org.ramflux.sdk.SecretReply> =
        inner.executeSecret(request).also { it.noteRefusal() }

    override fun updates(filter: org.ramflux.sdk.SubscriptionFilter) = inner.updates(filter)

    override suspend fun resetEvents(generation: ULong): CoreResult<JsonObject> = inner.resetEvents(generation)

    override suspend fun <T> withAttendedCode(account: String, answer: suspend () -> CharArray?, body: suspend () -> T): T =
        inner.withAttendedCode(account, answer, body)

    override suspend fun <T> withAttendedCredential(account: String?, answer: suspend (Int) -> CharArray?, body: suspend () -> T): T =
        inner.withAttendedCredential(account, answer, body)

    override suspend fun <T> unattended(account: String?, body: suspend () -> T): T = inner.unattended(account, body)

    override fun subscriptionTerminations() = inner.subscriptionTerminations()

    override fun sessionChanges() = inner.sessionChanges()

    override fun resubscribeAfterUnlock(account: String) = inner.resubscribeAfterUnlock(account)

    override suspend fun prepareUsernameChange(
        request: org.ramflux.sdk.SecretRequest,
        change: JsonObject,
        phrase: org.ramflux.sdk.SecretBytes,
    ): CoreResult<org.ramflux.sdk.UsernamePrepared> = inner.prepareUsernameChange(request, change, phrase).also { it.noteRefusal() }

    override fun cardRuntimeAvailable(): Boolean = inner.cardRuntimeAvailable()

    override fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        inner.mediaCapture(mediaToken, ioGeneration, pcm, samples)

    override fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        inner.mediaRender(mediaToken, ioGeneration, pcm, samples)

    override fun videoSubmit(
        account: ByteArray,
        callId: ByteArray,
        frameId: Long,
        ptsUs: Long,
        trackRevision: Int,
        configRevision: Int,
        rotation: Int,
        flags: Int,
        au: ByteArray,
        auLen: Int,
    ): Int = inner.videoSubmit(account, callId, frameId, ptsUs, trackRevision, configRevision, rotation, flags, au, auLen)

    override fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int =
        inner.videoTake(account, callId, metaOut, auOut)

    override fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int =
        inner.videoStatus(account, callId, statusOut)

    private fun <T> CoreResult<T>.noteRefusal() {
        if (this is CoreResult.Failure && error.appProblem().isAppLocked()) onRefused()
    }
}
