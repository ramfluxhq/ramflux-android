// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** App-owned values: no native reply, secret holder, or SDK error crosses this contract. */
enum class ClientPhase { CLOSED, OPENING, OPEN, CLOSING, FAILED }
enum class ClientFeature(val id: String) { CHAT("chat"), ONBOARDING("onboarding"), CONVERSATIONS("conversations"), CONTACTS("contacts"), SETTINGS("settings"), GROUPS("groups"), AGENTS("agents"), TASKS("tasks"), CARDS("cards"), CALLS("calls") }
enum class ClientFailureKind { INCOMPATIBLE, UNAVAILABLE, STORAGE, AUTHORIZATION, SHUTDOWN_PENDING, FAILED }
enum class ClientOutcome { NONE, REFUSED, UNKNOWN }
enum class ClientFailureReason { GROUP_CAPACITY, GROUP_INVALID }
data class ClientProblem(
    val kind: ClientFailureKind,
    val code: Int,
    val outcome: ClientOutcome,
    val reason: ClientFailureReason? = null,
    val statusName: String? = null,
    val check: String? = null,
    /** A wait the SDK reported before the same request may be tried again (seconds). */
    val retryAfterSecs: Long? = null,
    /** A number a typed refusal carries: `max_bytes` of `too_large`, `retry_at` (unix ms) of `paced`. */
    val detail: Long? = null,
    /** Account-code attempts left before exhaustion, as a wrong-code refusal reports them; null when not reported. */
    val codeAttemptsLeft: Long? = null,
    /**
     * The refusal's field or cause text (`field`, `cause` and `message` of the error frame), at most 1024 characters. It only selects a known
     * field label (for example an agent profile field PRX refused) and is never shown.
     */
    val cause: String? = null,
    /** Whether the SDK marked this refusal as retryable (`details.retryable`). */
    val retryable: Boolean = false,
) {
    /** True when Core refused the call due to per-account command mailbox saturation (`account_command_backpressure`). */
    val isAccountCommandBackpressure: Boolean
        get() = statusName == ACCOUNT_COMMAND_BACKPRESSURE || check == ACCOUNT_COMMAND_BACKPRESSURE

    override fun toString() = "ClientProblem(kind=$kind, code=$code, outcome=$outcome, reason=$reason, statusName=$statusName, " +
        "check=$check, retryAfterSecs=$retryAfterSecs, retryable=$retryable, codeAttemptsLeft=$codeAttemptsLeft, cause=${if (cause == null) "null" else "<redacted>"})"

    companion object {
        const val ACCOUNT_COMMAND_BACKPRESSURE = "account_command_backpressure"
    }
}
/**
 * [suspended] is true while the app is in the background: the open client has released its files and network but
 * keeps its unlocked accounts, so [phase] stays OPEN and [generation] is unchanged; screens keep their state.
 */
data class ClientSnapshot(
    val phase: ClientPhase = ClientPhase.CLOSED,
    val generation: Long = 0,
    val problem: ClientProblem? = null,
    val suspended: Boolean = false,
    /** Read after every open and resume; UNKNOWN until then, and whenever the read fails. Only meaningful while OPEN. */
    val appLock: AppLockPhase = AppLockPhase.UNKNOWN,
    /** Whether the account has the app lock switched on; notifications stay generic while it is on. */
    val appLockEnabled: Boolean = false,
    /** The account the cover unlocks while LOCKED (never the active account: a locked account is not active). */
    val appLockAccount: String? = null,
    /**
     * While LOCKED: the lock is the only account's own lock page at the root of the app, not a
     * cover over the window; no account is open, and the page offers "Add another account".
     */
    val appLockPage: Boolean = false,
    /** Set when an open session failed (resume or suspend) while the lock was on, engaged or unread: the cover stays up. */
    val lockHeld: Boolean = false,
    /** While [appLock] is OPEN: the account the window shows, read with the lock. Media work opens only for it. */
    val shownAccount: String? = null,
    /** True while a background suspend fence is armed (cards suspending or native suspend in flight). */
    val suspending: Boolean = false,
)

/** True when the native client is open, running, and not suspended or fenced for background suspension. */
fun ClientSnapshot.isLive(): Boolean = phase == ClientPhase.OPEN && !suspended && !suspending
/**
 * Whether the app-lock cover is up: the session is open and its lock is on or its state is unread, or the session failed
 * after the lock was on, engaged or unread (a failed resume or suspend must not drop the cover). The only account's lock
 * page ([appLockPageShown]) is a root page, not a cover.
 */
fun ClientSnapshot.appLockCovers(): Boolean =
    (phase == ClientPhase.OPEN && appLock != AppLockPhase.OPEN && !appLockPageShown()) ||
        ((phase == ClientPhase.FAILED || phase == ClientPhase.OPENING) && lockHeld)

/** Whether the only account's own lock page shows at the root of the app. */
fun ClientSnapshot.appLockPageShown(): Boolean = phase == ClientPhase.OPEN && appLock == AppLockPhase.LOCKED && appLockPage

/**
 * Whether the window must refuse capture right now, readable synchronously from a lifecycle callback: the lock was
 * read as on, or the session is open and its state is not read yet.
 */
fun ClientSnapshot.appLockGuarded(): Boolean = appLockEnabled || appLockCovers()

enum class UnavailableReason { FEATURE_NOT_INSTALLED, UNSUPPORTED_BY_CORE, CUSTODY_PROVIDER_REQUIRED }
sealed interface ClientResult<out T> {
    data class Ready<T>(val value: T) : ClientResult<T>
    data class Failed(val problem: ClientProblem) : ClientResult<Nothing>
    data class Unavailable(val feature: ClientFeature, val reason: UnavailableReason = UnavailableReason.FEATURE_NOT_INSTALLED) : ClientResult<Nothing>
}

/** Terminal account session notice surfaced to the app shell for user feedback after `account.session.changed`. */
enum class AccountSessionTerminationKind { DELETED, REMOTE_DELETED, UNLINKED }
data class AccountSessionNotice(val accountId: String, val kind: AccountSessionTerminationKind)

/** Foreground/background are serialized. OPEN means the supervisor opened, not account authentication. */
interface ClientSessionRepository {
    val status: StateFlow<ClientSnapshot>
    val sessionNotices: Flow<AccountSessionNotice>
        get() = emptyFlow()
    suspend fun foreground()

    /**
     * Brings the client to foreground, optionally forwarding [networkBeforeResume] onto a suspended native client
     * *before* `resume()` so Core starts its first session dial with current reachability instead of aborting on a
     * post-resume `CHANGED` notification.
     */
    suspend fun foreground(networkBeforeResume: NetworkChange?) {
        foreground()
    }
    suspend fun background()

    /**
     * Suspends the client for the background, aborting before native `suspend()` if [shouldProceed] returns false
     * (for example, when UI returns to foreground while cards are suspending).
     */
    suspend fun background(shouldProceed: () -> Boolean) {
        background()
    }
    suspend fun availability(feature: ClientFeature): ClientResult<Unit>

    /** Reads the app lock again, for example after the account code opened it. Serialized with foreground and background. */
    suspend fun recheckAppLock() {}

    /** The screen went off or the device locked: an open, running client arms the app-lock deadlines (`device_locked`). */
    suspend fun deviceLocked() {}

    /**
     * Forwards an OS default-network transition to the running native client.
     * Non-blocking and safe to call from any OS network callback thread; ignored when not open or while suspended.
     */
    fun notifyNetworkChanged(kind: NetworkChangeKind, label: String? = null) {}
}
