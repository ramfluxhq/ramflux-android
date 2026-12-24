// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ramflux.data.cards.CardLifecycleHooks
import org.ramflux.sdk.SdkStatus
import org.ramflux.sdk.SessionChangedEvent

internal class DefaultClientSessionRepository(
    private val driver: ClientLifecycleDriver,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Cards are suspended before the client goes to the background or the app lock engages, and resumed after. */
    private val cards: CardLifecycleHooks = NoCardLifecycle,
    /**
     * Host state that may not outlive the app lock (the MLS groups session) hears here when a lock read finds an account held
     * (or cannot be read) and when a later read finds the lock open again. A refusal alone never clears it: the read decides.
     */
    private val stores: AccountScopedStores = AccountScopedStores(),
    /** Waits before the suspend is asked again while the SDK answers that a call is still unfinished (`AccountBusy`). */
    private val busyWaits: List<Long> = listOf(250L, 500L, 1_000L, 2_000L),
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val onAccountSessionTerminated: suspend (String) -> Unit = {},
    /** Waits before retrying `open`/`resume` on transient `Timeout` (10) or `AccountBusy` (18) during Core drain. */
    private val resumeRetryWaits: List<Long> = listOf(500L, 1_500L),
) : ClientSessionRepository {
    private val transitions = Mutex()
    private val mutable = MutableStateFlow(ClientSnapshot())
    private val notices = Channel<AccountSessionNotice>(SESSION_NOTICES, BufferOverflow.DROP_OLDEST)
    override val sessionNotices: Flow<AccountSessionNotice> = notices.receiveAsFlow()
    /** The lock covered the screens since the last release: their reads failed behind the cover and must be redone. */
    @Volatile private var lockEngaged = false
    /** A read of the app lock is running; a refusal it meets is its own answer, not a reason to read again. */
    @Volatile private var readingLock = false
    /** A refusal arrived while a read was running; a read that then ends OPEN reads once more (see [readAppLock]). */
    @Volatile private var refusedDuringRead = false
    /** The cards were suspended and not yet resumed; guarded by [transitions]. */
    private var cardsSuspended = false
    /** [stores] heard the app lock engage and not yet open again; guarded by [transitions]. */
    private var storesHeld = false
    /** Screen turned off during an active call; defer `device_locked` until the call ends. */
    @Volatile private var deferredDeviceLock = false
    private val refusals = CoroutineScope(SupervisorJob() + io)
    override val status = mutable.asStateFlow()

    init {
        // A refusal that names the app lock covers the screens at once, outside the transition lock, so no card call or
        // lifecycle step can delay the cover. The cards suspend afterwards; they cannot resume while the lock is not open.
        driver.onAppLockRefused { locked(null) }
        // The core closed the event subscription for good (a terminal `stream.lagged`): the account it names is locked,
        // or a permission check failed. Only the account the window shows is covered; another account's close changes
        // nothing here. The subscription opens afresh once a read finds that account open again (see [readAppLock]).
        // Configuring the app lock while unlocked no longer closes the subscription, so nothing reopens it after a configure.
        driver.onSubscriptionTerminated { account ->
            val current = mutable.value
            if (current.phase == ClientPhase.OPEN && (current.shownAccount == null || current.shownAccount == account)) locked(account)
        }
        driver.onSessionChanged { event ->
            handleSessionChanged(event)
        }
        ActiveCallGuard.onCallEnded {
            if (deferredDeviceLock) {
                deferredDeviceLock = false
                refusals.launch { deviceLocked() }
            }
        }
    }

    private fun handleSessionChanged(event: SessionChangedEvent) {
        val kind = when (event.state) {
            "deleted" -> AccountSessionTerminationKind.DELETED
            "remote_deleted" -> AccountSessionTerminationKind.REMOTE_DELETED
            "unlinked" -> AccountSessionTerminationKind.UNLINKED
            else -> return
        }
        refusals.launch {
            transitions.withLock {
                withContext(io + NonCancellable) {
                    // Post-delete / post-unlink local cleanup runs strictly after Core commits the transition.
                    ActiveCallGuard.endActiveCall()
                    dropCards(event.accountId)
                    stores.purgeBeforeClose(event.accountId)
                    runCatching { onAccountSessionTerminated(event.accountId) }
                    notices.trySend(AccountSessionNotice(event.accountId, kind))
                    mutable.update { current ->
                        if (current.phase != ClientPhase.OPEN) {
                            current
                        } else {
                            val affected = current.shownAccount == event.accountId || current.appLockAccount == event.accountId
                            current.copy(
                                shownAccount = if (current.shownAccount == event.accountId) null else current.shownAccount,
                                appLockAccount = if (current.appLockAccount == event.accountId) null else current.appLockAccount,
                                generation = if (affected) current.generation + 1 else current.generation,
                            )
                        }
                    }
                    if (mutable.value.phase == ClientPhase.OPEN && !mutable.value.suspended) {
                        readAppLock()
                        resumeCards()
                    }
                    clientDebugEvent("session.account_terminated:${event.state}")
                }
            }
        }
    }

    /** An app-lock refusal ([account] null: whichever account) or a terminal subscription close for [account]. */
    private fun locked(account: String?) {
        // The cover rises at once; only a read that finds the presented account held marks the screens as locked
        // behind it (a refusal for an account that does not cover changes nothing the screens read).
        mutable.update { if (it.phase == ClientPhase.OPEN) it.copy(appLock = AppLockPhase.LOCKED, appLockPage = false) else it }
        // A refusal during a read is that read's own answer. Any other refusal is followed by a read, so the lock rule
        // decides which account the lock names: the cover stays only when the presented account is held.
        val recheck = !readingLock
        if (!recheck) refusedDuringRead = true
        refusals.launch {
            transitions.withLock {
                withContext(io + NonCancellable) {
                    if (mutable.value.phase == ClientPhase.OPEN) {
                        dropCards(account)
                        // A refusal met by a read was settled by that read, which ran first: when it left the lock open,
                        // the cards come back at once instead of staying down under an open phase.
                        if (recheck && !mutable.value.suspended) readAppLock() else resumeCards()
                    }
                }
            }
        }
    }

    // Acquire in caller order before dispatching IO, so a late foreground cannot overtake background.
    override suspend fun foreground() = foreground(networkBeforeResume = null)

    override suspend fun foreground(networkBeforeResume: NetworkChange?) {
        deferredDeviceLock = false
        transitions.withLock {
            withContext(io + NonCancellable) {
                val current = mutable.value
                if (current.phase == ClientPhase.OPEN && !current.suspended) {
                    // Already open and running (for example returning from a transient OS prompt): keep generation.
                    readAppLock()
                    resumeCards()
                    return@withContext
                }
                if (current.phase == ClientPhase.OPEN && current.suspended) {
                    // Return from the background: the same client resumes; no new generation, no account code.
                    if (holdsLock(current) || current.shownAccount != null) {
                        mutable.value = current.copy(appLock = AppLockPhase.UNKNOWN)
                    }
                    val held = holdsLock(current)
                    mutable.value = when (val result = openWithTransientRetry(networkBeforeResume)) {
                        is ClientResult.Ready -> current.copy(
                            appLock = AppLockPhase.UNKNOWN,
                            suspended = false,
                            suspending = false,
                            problem = null
                        )
                        is ClientResult.Failed -> current.copy(
                            phase = ClientPhase.FAILED,
                            problem = result.problem,
                            suspended = false,
                            suspending = false,
                            lockHeld = held
                        )
                        is ClientResult.Unavailable -> current.copy(
                            phase = ClientPhase.FAILED,
                            suspended = false,
                            suspending = false,
                            lockHeld = held,
                            problem = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE)
                        )
                    }
                    if (mutable.value.phase == ClientPhase.OPEN) readAppLock()
                    resumeCards()
                    clientDebugEvent("session.resume:" + mutable.value.phase)
                    return@withContext
                }
                mutable.value = current.copy(phase = ClientPhase.OPENING, problem = null, suspended = false, suspending = false)
                when (val result = openWithTransientRetry(networkBeforeResume = null)) {
                    is ClientResult.Ready -> {
                        mutable.value = ClientSnapshot(ClientPhase.OPEN, mutable.value.generation + 1)
                        clientDebugEvent("session.open")
                        readAppLock()
                        resumeCards()
                    }
                    is ClientResult.Failed -> mutable.value = mutable.value.copy(phase = ClientPhase.FAILED, problem = result.problem)
                    is ClientResult.Unavailable -> mutable.value = mutable.value.copy(phase = ClientPhase.FAILED,
                        problem = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE))
                }
            }
        }
    }

    private suspend fun openWithTransientRetry(networkBeforeResume: NetworkChange?): ClientResult<Unit> {
        var result = driver.open(networkBeforeResume)
        for (pause in resumeRetryWaits) {
            val code = (result as? ClientResult.Failed)?.problem?.code
            if (code != TIMEOUT && code != ACCOUNT_BUSY) break
            clientDebugEvent("session.resume:retry.$code.wait.$pause")
            wait(pause)
            result = driver.open(networkBeforeResume)
        }
        return result
    }

    /**
     * Background: the cover rises first and stays until the next foreground read. The open client then suspends
     * (files and network released, accounts kept unlocked); nothing else changes.
     */
    override suspend fun background() = background(shouldProceed = { true })

    override suspend fun background(shouldProceed: () -> Boolean) {
        transitions.withLock {
            withContext(io + NonCancellable) {
                val current = mutable.value
                if (current.phase != ClientPhase.OPEN || current.suspended) return@withContext
                // Keep live calls uninterrupted in the background without raising the app-lock cover.
                if (ActiveCallGuard.isActive) return@withContext
                if (!shouldProceed()) return@withContext
                val held = holdsLock(current)
                // Only raise the unknown cover when an account or lock exists; fresh-install onboarding has nothing to cover.
                mutable.value = if (held || current.shownAccount != null) {
                    current.copy(appLock = AppLockPhase.UNKNOWN, suspending = true)
                } else {
                    current.copy(suspending = true)
                }
                try {
                    driver.prepareSuspend()
                    suspendCards()
                    if (!shouldProceed()) {
                        driver.cancelSuspendFence()
                        mutable.update { it.copy(suspending = false) }
                        readAppLock()
                        clientDebugEvent("session.suspend:aborted_foreground")
                        return@withContext
                    }
                    // Best effort: the SDK arms the deadline on suspend as well.
                    driver.appLockLifecycle(APP_LOCK_BACKGROUND)
                    var suspended = driver.suspend()
                    // `AccountBusy`: a call is still unfinished, or the suspend raced a resume. Asked again, never shown.
                    for (pause in busyWaits) {
                        if ((suspended as? ClientResult.Failed)?.problem?.code != ACCOUNT_BUSY) break
                        if (!shouldProceed()) break
                        wait(pause)
                        if (!shouldProceed()) break
                        suspended = driver.suspend()
                    }
                    val stillBusy = (suspended as? ClientResult.Failed)?.problem?.code == ACCOUNT_BUSY
                    val timedOut = (suspended as? ClientResult.Failed)?.problem?.code == TIMEOUT
                    val storageFailed = (suspended as? ClientResult.Failed)?.problem?.code == STORAGE_FAILED
                    val parkedOnFailure = timedOut || storageFailed
                    val abortedBusy = stillBusy && !shouldProceed()
                    if (stillBusy) {
                        driver.cancelSuspendFence()
                    }
                    mutable.update {
                        when (suspended) {
                            is ClientResult.Ready -> it.copy(suspended = true, suspending = false, problem = null)
                            // Core timed out waiting for the 10 s suspend call while the actor continues its 30 s drain, or
                            // reported StorageFailed (8) after rolling back parked files (AndroidCoreHost parked
                            // HostState.Suspended and Core requires resume() on next foreground): keep phase OPEN and mark
                            // suspended so the next foreground calls resume(), while preserving the fail-closed cover.
                            is ClientResult.Failed -> when {
                                parkedOnFailure -> it.copy(suspended = true, suspending = false, problem = null)
                                abortedBusy -> it.copy(suspending = false)
                                // Still busy after every retry (an active call keeps core open): restore the prior appLock
                                // phase so the unknown cover is not left raised over the live call.
                                stillBusy -> it.copy(appLock = current.appLock, suspending = false)
                                else -> it.copy(
                                    phase = ClientPhase.FAILED,
                                    problem = suspended.problem,
                                    suspending = false,
                                    lockHeld = held
                                )
                            }
                            is ClientResult.Unavailable -> it.copy(phase = ClientPhase.FAILED, suspending = false, lockHeld = held,
                                problem = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE))
                        }
                    }
                    if (stillBusy) {
                        if (abortedBusy) readAppLock() else resumeCards()
                    }
                    val trace = when {
                        timedOut -> "timed_out_parked"
                        storageFailed -> "storage_failed_parked"
                        abortedBusy -> "aborted_busy"
                        mutable.value.suspended -> "ok"
                        stillBusy -> "busy"
                        else -> "failed." + mutable.value.problem?.code
                    }
                    clientDebugEvent("session.suspend:$trace")
                } finally {
                    if (mutable.value.suspending) {
                        mutable.update { it.copy(suspending = false) }
                    }
                }
            }
        }
    }
    /**
     * The screen went off or the device locked: every open account gets `device_locked`, which arms an enabled app lock's
     * deadline as the background does. Nothing is sent while the client is suspended (its suspend armed every enabled lock
     * and it refuses calls) or not open. Serialized with foreground and background.
     */
    override suspend fun deviceLocked() {
        transitions.withLock {
            withContext(io + NonCancellable) {
                val current = mutable.value
                if (current.phase != ClientPhase.OPEN || current.suspended) return@withContext
                // Never arm or enforce AppLock over an active voice/video call (proximity sensor or power button);
                // defer the lock check until the call ends.
                if (ActiveCallGuard.isActive) {
                    deferredDeviceLock = true
                    clientDebugEvent("session.device_locked.deferred")
                    return@withContext
                }
                deferredDeviceLock = false
                driver.appLockLifecycle(APP_LOCK_DEVICE_LOCKED)
                clientDebugEvent("session.device_locked")
            }
        }
    }

    override fun notifyNetworkChanged(kind: NetworkChangeKind, label: String?) {
        val current = mutable.value
        if (current.phase != ClientPhase.OPEN || current.suspended) return
        driver.notifyNetworkChanged(kind, label)
    }

    /** Whether the lock was on, engaged or unread before the session left OPEN: a later failure keeps the cover up. */
    private fun holdsLock(current: ClientSnapshot): Boolean =
        current.appLockEnabled || lockEngaged || current.appLock != AppLockPhase.OPEN

    override suspend fun recheckAppLock() {
        transitions.withLock {
            withContext(io + NonCancellable) {
                // A suspended client cannot answer; the next foreground reads the lock again.
                if (mutable.value.phase == ClientPhase.OPEN && !mutable.value.suspended) readAppLock()
            }
        }
    }
    /**
     * Reads the app lock of the open account. Only an unlocked account read is followed by the foreground lifecycle call, and
     * the state that reply carries decides the phase; a failed call, or any state that is not readable, leaves the cover up.
     */
    private suspend fun readAppLock(again: Boolean = true) {
        refusedDuringRead = false
        readingLock = true
        val (reading, phase) = try {
            val read = driver.appLockRead()
            read to when (read.phase) {
                AppLockPhase.OPEN ->
                    if (read.foreground) driver.appLockLifecycle(APP_LOCK_FOREGROUND).phase(read.enabled) else AppLockPhase.OPEN
                else -> read.phase
            }
        } catch (failed: Throwable) {
            // A read that did not complete may have met a real lock: the host state is held, as for an unknown read.
            holdStores(null)
            throw failed
        } finally {
            readingLock = false
        }
        if (phase == AppLockPhase.LOCKED) {
            lockEngaged = true
            dropCards(reading.account)
            holdStores(reading.account)
        } else if (phase == AppLockPhase.UNKNOWN) {
            // Fail closed: nobody can tell which account is held, so every account's host state is held until a read opens.
            holdStores(null)
        }
        // The lock closed the account in the SDK, so every screen read behind the cover failed or saw no active account.
        // The release is a new generation: open screens clear and read again, and the navigation stack stays as it was.
        val released = phase == AppLockPhase.OPEN && lockEngaged
        if (released) lockEngaged = false
        // Whatever an earlier read held is admitted again by the first read that finds the lock open.
        if (phase == AppLockPhase.OPEN && storesHeld) {
            storesHeld = false
            stores.appUnlocked()
        }
        mutable.update {
            if (it.phase == ClientPhase.OPEN) {
                it.copy(
                    appLock = phase,
                    appLockEnabled = reading.enabled,
                    appLockAccount = reading.account.takeIf { phase == AppLockPhase.LOCKED },
                    shownAccount = reading.account.takeIf { phase == AppLockPhase.OPEN },
                    appLockPage = reading.page && phase == AppLockPhase.LOCKED,
                    generation = if (released) it.generation + 1 else it.generation,
                )
            } else {
                it
            }
        }
        clientDebugEvent("session.app_lock:$phase")
        // The shown account reads open (after the account code, or it never locked): a subscription the core closed for good
        // on its lock opens afresh. The event hub ignores this when it holds no termination for that account.
        if (phase == AppLockPhase.OPEN && mutable.value.phase == ClientPhase.OPEN) reading.account?.let { driver.resubscribeAfterUnlock(it) }
        // Cards come back only after the cover is down, so a card never draws behind the lock. Idempotent: a recheck
        // that reads OPEN after a failed read still resumes cards an earlier cover suspended.
        resumeCards()
        // A refusal that met this read was not followed by a read of its own. If the read still ended OPEN it may predate the
        // refusal, so the lock is read once more. Bounded: the second read never reads again, whatever it meets, so a refusal
        // that every read provokes cannot loop.
        if (again && refusedDuringRead && phase == AppLockPhase.OPEN && mutable.value.phase == ClientPhase.OPEN) {
            readAppLock(again = false)
        }
    }

    /**
     * Suspends the cards on every cover or background. The call is idempotent per card, and it always runs: a card opened
     * or resumed while the flag was already set (a screen that opened under the cover) must not stay running.
     */
    private suspend fun suspendCards() {
        cardsSuspended = true
        cards.background()
    }

    /**
     * The app lock engaged: core dropped the locked account's card sessions (every account's when [account] is null), so the
     * handles are forgotten here with no bus call. Idempotent, and the cards come back through [resumeCards] only after the
     * lock lifts, as suspended cards that open on the next tap.
     */
    private suspend fun dropCards(account: String? = null) {
        cardsSuspended = true
        cards.locked(account)
    }

    /** A read found [account] held (null: unknown, every account): the host state that may not survive a lock is cleared. */
    private suspend fun holdStores(account: String?) {
        storesHeld = true
        stores.appLocked(account)
    }

    /** Resumes suspended cards only when the client is open and the app lock is open. */
    private suspend fun resumeCards() {
        val current = mutable.value
        if (!cardsSuspended || current.phase != ClientPhase.OPEN || current.appLock != AppLockPhase.OPEN) return
        cardsSuspended = false
        cards.foreground()
    }

    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> =
        if (status.value.phase != ClientPhase.OPEN) ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 9, ClientOutcome.NONE))
        else if (feature in setOf(ClientFeature.ONBOARDING, ClientFeature.CONVERSATIONS, ClientFeature.SETTINGS, ClientFeature.CONTACTS, ClientFeature.GROUPS, ClientFeature.CALLS, ClientFeature.AGENTS, ClientFeature.TASKS, ClientFeature.CARDS)) ClientResult.Ready(Unit)
        else ClientResult.Unavailable(feature)
}

/** The SDK status of a suspend refused while a call of the account is unfinished. */
private val ACCOUNT_BUSY = SdkStatus.ACCOUNT_BUSY.code

/** The SDK status of a lifecycle call that timed out while the actor continues draining. */
private val TIMEOUT = SdkStatus.TIMEOUT.code

/** The SDK status of a suspend release failure after rollback; Core requires resume on the next foreground. */
private val STORAGE_FAILED = SdkStatus.STORAGE_FAILED.code
private const val SESSION_NOTICES = 8

/** Hosts without card sessions: nothing to suspend or resume. */
private object NoCardLifecycle : CardLifecycleHooks {
    override suspend fun background() = Unit
    override suspend fun foreground() = Unit
    override suspend fun locked(account: String?) = Unit
}
