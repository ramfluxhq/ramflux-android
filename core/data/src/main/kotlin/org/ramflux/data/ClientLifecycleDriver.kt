// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.ramflux.sdk.*

/** Data-internal native boundary, so lifecycle ordering can be verified without a native process. */
internal interface ClientLifecycleDriver {
    suspend fun open(): ClientResult<Unit>

    /** Opens or resumes the client, optionally resyncing [networkBeforeResume] on a suspended client before `resume()`. */
    suspend fun open(networkBeforeResume: NetworkChange?): ClientResult<Unit> = open()
    /** Suspends the open client for the background (files and network released, accounts kept unlocked). */
    suspend fun suspend(): ClientResult<Unit>

    /** Arms the transport suspend fence before card suspension and native suspend begin. */
    fun prepareSuspend() = Unit

    /** Clears the transport suspend fence when a suspend attempt aborts or stays running (`AccountBusy`). */
    fun cancelSuspendFence() = Unit

    /** The app lock of the open account. The default is an unreadable state, so nothing is shown until a driver says otherwise. */
    suspend fun appLockRead(): AppLockReading = UNKNOWN_APP_LOCK

    /** Sends `account.app_lock.lifecycle` for the open account and returns the state its reply carries (null when none). */
    suspend fun appLockLifecycle(state: String): AppLockState? = null

    /** Registers the one listener called for every SDK refusal that names the app lock. */
    fun onAppLockRefused(listener: () -> Unit) = Unit

    /**
     * Registers the one listener called with the account whose event subscription the core closed for good (a terminal
     * `stream.lagged`: the account locked, or a permission check failed).
     */
    fun onSubscriptionTerminated(listener: (String) -> Unit) = Unit

    /** Registers the one listener called on `account.session.changed` events (`deleted`, `remote_deleted`, `unlinked`, ...). */
    fun onSessionChanged(listener: (SessionChangedEvent) -> Unit) = Unit

    /** [account] reads open again: a subscription the core closed for good on its lock opens afresh. */
    fun resubscribeAfterUnlock(account: String) = Unit

    /** Non-blocking OS default-network transition notification forwarded to the running core client. */
    fun notifyNetworkChanged(kind: NetworkChangeKind, label: String? = null) = Unit
}
internal class AndroidClientLifecycleDriver(
    private val context: Context,
    private val descriptor: String,
    private val openConfig: CoreOpenConfig = CoreOpenConfig(),
    presented: PresentedAccount = PresentedAccount(),
) : ClientLifecycleDriver {
    @Volatile private var host: AndroidCoreHost? = null
    @Volatile private var refused: (() -> Unit)? = null
    @Volatile private var terminated: ((String) -> Unit)? = null
    @Volatile private var sessionChanged: ((SessionChangedEvent) -> Unit)? = null
    private val watcher = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var watching: Job? = null
    @Volatile private var watchingSessions: Job? = null
    private val sdk: RepositoryTransport = SdkRepositoryTransport { (host?.state?.value as? HostState.Running)?.client }
    private val throttled = ThrottledRepositoryTransport(sdk)
    val transport: RepositoryTransport = AppLockRefusalTransport(throttled) { refused?.invoke() }
    private val reader = AppLockReader(transport, presented)
    override suspend fun open(): ClientResult<Unit> = open(networkBeforeResume = null)

    override suspend fun open(networkBeforeResume: NetworkChange?): ClientResult<Unit> {
        if (host == null) when (val created = AndroidCoreHost.create(context, descriptor, openConfig)) {
            is CoreResult.Failure -> return ClientResult.Failed(created.error.appProblem())
            is CoreResult.Success -> host = created.value
        }
        val sdkNetwork = networkBeforeResume?.let { it.kind.toSdk() to it.label }
        return when (val opened = host?.foreground(sdkNetwork)) {
            is CoreResult.Success -> {
                throttled.endSuspend()
                watchTerminations()
                ClientResult.Ready(Unit)
            }
            is CoreResult.Failure -> ClientResult.Failed(opened.error.appProblem())
            null -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, -1, ClientOutcome.NONE))
        }
    }

    override fun prepareSuspend() {
        throttled.beginSuspend()
    }

    override fun cancelSuspendFence() {
        throttled.endSuspend()
    }
    override suspend fun suspend(): ClientResult<Unit> {
        val current = host ?: return ClientResult.Ready(Unit)
        throttled.beginSuspend()
        return when (val suspended = current.background()) {
            is CoreResult.Failure -> {
                if (suspended.error.code == SdkStatus.ACCOUNT_BUSY.code && current.state.value is HostState.Running) {
                    throttled.endSuspend()
                }
                ClientResult.Failed(suspended.error.appProblem())
            }
            is CoreResult.Success -> ClientResult.Ready(Unit)
        }
    }
    override suspend fun appLockRead(): AppLockReading = reader.read()
    override suspend fun appLockLifecycle(state: String): AppLockState? = reader.lifecycle(state)
    override fun onAppLockRefused(listener: () -> Unit) {
        refused = listener
    }
    override fun onSubscriptionTerminated(listener: (String) -> Unit) {
        terminated = listener
    }
    override fun onSessionChanged(listener: (SessionChangedEvent) -> Unit) {
        sessionChanged = listener
    }
    override fun resubscribeAfterUnlock(account: String) = transport.resubscribeAfterUnlock(account)

    override fun notifyNetworkChanged(kind: NetworkChangeKind, label: String?) {
        host?.notifyNetworkChanged(kind.toSdk(), label)
    }

    private fun NetworkChangeKind.toSdk(): org.ramflux.sdk.NetworkChangeKind = when (this) {
        NetworkChangeKind.AVAILABLE -> org.ramflux.sdk.NetworkChangeKind.AVAILABLE
        NetworkChangeKind.CHANGED -> org.ramflux.sdk.NetworkChangeKind.CHANGED
        NetworkChangeKind.LOST -> org.ramflux.sdk.NetworkChangeKind.LOST
    }

    /** Follows the terminal closes and session changes of the client that is open now; a later open follows its own client. */
    private fun watchTerminations() {
        watching?.cancel()
        watching = watcher.launch { transport.subscriptionTerminations().collect { terminated?.invoke(it) } }
        watchingSessions?.cancel()
        watchingSessions = watcher.launch { transport.sessionChanges().collect { sessionChanged?.invoke(it) } }
    }
}
