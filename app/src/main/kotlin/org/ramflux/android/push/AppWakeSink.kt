// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.push

import android.content.Context
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.ramflux.android.SessionLifecycle
import org.ramflux.android.notify.AndroidMessageNotifier
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.NotepadSpec
import org.ramflux.data.clientDebugEvent
import org.ramflux.feature.calls.CallForegroundService
import org.ramflux.feature.calls.CallManager
import org.ramflux.push.api.PushToken
import org.ramflux.push.api.WakeClass
import org.ramflux.push.api.WakeSignal
import org.ramflux.push.api.WakeSink
import org.ramflux.push.store.DeliveryLocalStore

/** Platform hooks for [AppWakeSink] so unit tests can exercise wake handling cleanly on the JVM. */
internal interface WakePlatformHooks {
    fun acquireWakeLock(timeoutMs: Long): AutoCloseable
    fun isForeground(): Boolean
    fun postGenericMessage(routeTag: String)
    fun cancelGenericMessage(routeTag: String)
    fun startIncomingCallService(routeTag: String)
    fun nowMs(): Long = System.currentTimeMillis()
}

private class AndroidWakePlatformHooks(context: Context) : WakePlatformHooks {
    private val app = context.applicationContext

    // Generic wake notifications contain zero sender/body metadata; VISIBILITY_PRIVATE + publicVersion
    // reveals only "New message" on the lock screen instead of hiding the alert completely in Release.
    private val notifier = AndroidMessageNotifier(app, secret = false)

    override fun acquireWakeLock(timeoutMs: Long): AutoCloseable {
        val power = app.getSystemService(PowerManager::class.java) ?: return AutoCloseable {}
        val lock = runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull() ?: return AutoCloseable {}
        return AutoCloseable {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    override fun isForeground(): Boolean = runCatching {
        // Match SessionLifecycle's ON_START boundary so a launching activity is never treated as background.
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(false)

    override fun postGenericMessage(routeTag: String) = notifier.postWake(routeTag)

    override fun cancelGenericMessage(routeTag: String) = notifier.cancelWake(routeTag)

    override fun startIncomingCallService(routeTag: String) = CallForegroundService.startIncomingWake(app, routeTag)

    private companion object {
        const val WAKE_LOCK_TAG = "ramflux:push_wake"
    }
}

/**
 * Handles zero-content FCM wakes (`m`, `call`, `x`, `t`) and token rotations with a bounded
 * `PARTIAL_WAKE_LOCK` (max 15 s, always released in `finally`).
 */
@Singleton
class AppWakeSink internal constructor(
    private val session: ClientSessionRepository,
    private val accounts: AccountAccessRepository,
    private val conversations: ConversationDirectoryRepository,
    private val calls: CallDirectoryRepository,
    private val callManager: CallManager,
    private val coordinator: PushRouteCoordinator,
    private val deliveryStore: DeliveryLocalStore?,
    private val platform: WakePlatformHooks,
    private val sessionLifecycle: SessionLifecycle? = null,
    private val routeTags: RouteTagStore? = null,
    private val mlsGroups: MlsGroupSession? = null
) : WakeSink {
    @Inject constructor(
        @ApplicationContext context: Context,
        session: ClientSessionRepository,
        accounts: AccountAccessRepository,
        conversations: ConversationDirectoryRepository,
        calls: CallDirectoryRepository,
        callManager: CallManager,
        coordinator: PushRouteCoordinator,
        deliveryStore: DeliveryLocalStore,
        sessionLifecycle: SessionLifecycle,
        routeTags: RouteTagStore,
        mlsGroups: MlsGroupSession
    ) : this(
        session = session,
        accounts = accounts,
        conversations = conversations,
        calls = calls,
        callManager = callManager,
        coordinator = coordinator,
        deliveryStore = deliveryStore,
        platform = AndroidWakePlatformHooks(context),
        sessionLifecycle = sessionLifecycle,
        routeTags = routeTags,
        mlsGroups = mlsGroups
    )

    override fun onNewToken(token: PushToken) {
        coordinator.onNewToken(token)
    }

    override fun onWake(signal: WakeSignal, deadlineMs: Long) {
        val now = platform.nowMs()
        deliveryStore?.recordWake(now)
        val lockBudgetMs = (deadlineMs - now).coerceIn(MIN_WAKE_MS, MAX_WAKE_LOCK_MS)
        val wakeLock = platform.acquireWakeLock(lockBudgetMs)
        try {
            when (signal.wakeClass) {
                WakeClass.CLEAR -> {
                    clientDebugEvent("push.wake.clear")
                    platform.cancelGenericMessage(signal.routeTag)
                }
                WakeClass.MESSAGE, WakeClass.TEST -> handleMessageWake(signal, deadlineMs)
                WakeClass.CALL -> handleCallWake(signal, deadlineMs)
                WakeClass.UNKNOWN -> Unit
            }
        } finally {
            runCatching { wakeLock.close() }
        }
    }

    private fun isUiForeground(): Boolean = platform.isForeground() || sessionLifecycle?.isUiForeground == true

    private fun handleMessageWake(signal: WakeSignal, deadlineMs: Long) {
        clientDebugEvent("push.wake.message")
        if (isUiForeground()) return
        if (signal.wakeClass == WakeClass.TEST) {
            platform.postGenericMessage(signal.routeTag)
        }
        val budgetMs = (deadlineMs - platform.nowMs()).coerceIn(MIN_WAKE_MS, MESSAGE_DRAIN_MS)
        val shouldPost = runBlocking {
            val lifecycle = sessionLifecycle
            if (lifecycle != null) {
                lifecycle.withBackgroundWake(
                    shouldSuspendOnFinish = { _, wasSuspendedOrClosed ->
                        wasSuspendedOrClosed && !platform.isForeground() && !ActiveCallGuard.isActive
                    }
                ) {
                    runCatching {
                        withTimeoutOrNull(budgetMs) {
                            lifecycle.ensureForegroundForWake()
                            drainActiveAccount(signal.routeTag, budgetMs)
                        }
                    }.getOrNull() ?: true
                }
            } else {
                val wasSuspendedOrClosed = session.status.value.suspended || session.status.value.phase != ClientPhase.OPEN
                try {
                    runCatching {
                        withTimeoutOrNull(budgetMs) {
                            session.foreground()
                            drainActiveAccount(signal.routeTag, budgetMs)
                        }
                    }.getOrNull() ?: true
                } finally {
                    if (wasSuspendedOrClosed && !platform.isForeground() && !ActiveCallGuard.isActive) {
                        runCatching { session.background() }
                    }
                }
            }
        }
        if (signal.wakeClass != WakeClass.TEST && shouldPost && !isUiForeground()) {
            platform.postGenericMessage(signal.routeTag)
        }
    }

    private suspend fun drainActiveAccount(routeTag: String, budgetMs: Long): Boolean {
        val catalog = (accounts.list() as? ClientResult.Ready)?.value
        val unlocked = catalog?.accounts?.filter { it.unlocked }.orEmpty()
        val matched = routeTags?.findAccount(routeTag, unlocked.map { it.id })
            ?.let { id -> unlocked.firstOrNull { it.id == id } }
        val target = matched
            ?: unlocked.firstOrNull { it.id == catalog?.activeId }
            ?: unlocked.firstOrNull()
            ?: return true
        // Trigger a short pull/drain pass for both direct conversations and MLS groups, suppressing wake alerts
        // when the wake belongs exclusively to archived or muted threads.
        val beforeVisible = (conversations.page(target.id, null) as? ClientResult.Ready)?.value?.rows
        val beforeArchived = (conversations.archivedPage(target.id, null) as? ClientResult.Ready)?.value?.rows
        mlsGroups?.loadGroups(target.id)
        delay(DRAIN_SETTLE_MS.coerceAtMost(budgetMs / 2L))
        val afterVisible = (conversations.page(target.id, null) as? ClientResult.Ready)?.value?.rows
        val afterArchived = (conversations.archivedPage(target.id, null) as? ClientResult.Ready)?.value?.rows
        mlsGroups?.loadGroups(target.id)

        fun ConversationSummary.isQuietOrNotepad(): Boolean =
            archived || hidden || muted || isNotepad || notificationSuppressed || NotepadSpec.isNotepadId(id)

        val visible = afterVisible ?: beforeVisible ?: return true
        val archived = afterArchived ?: beforeArchived.orEmpty()
        if (beforeVisible != null && afterVisible != null) {
            val prevVisibleUnread = beforeVisible.associate { it.id to it.unread }
            val visibleGrew = afterVisible.any {
                !it.isQuietOrNotepad() && it.unread > (prevVisibleUnread[it.id] ?: 0uL)
            }
            if (visibleGrew) return true
            if (beforeArchived != null && afterArchived != null) {
                val prevArchivedUnread = beforeArchived.associate { it.id to it.unread }
                val archivedGrew = afterArchived.any { it.unread > (prevArchivedUnread[it.id] ?: 0uL) }
                if (archivedGrew) {
                    clientDebugEvent("push.wake.message.suppressed.archived")
                    return false
                }
            }
        }
        val hasActiveUnmutedUnread = visible.any { !it.isQuietOrNotepad() && (it.unread > 0uL || it.isUnread) }
        if (hasActiveUnmutedUnread) return true
        if (archived.isNotEmpty() || visible.isNotEmpty()) {
            clientDebugEvent("push.wake.message.suppressed.quiet")
            return false
        }
        return true
    }

    private fun handleCallWake(signal: WakeSignal, deadlineMs: Long) {
        clientDebugEvent("push.wake.call")
        // Start foreground call service + full-screen IncomingCallActivity immediately before network sync finishes.
        ActiveCallGuard.setActive(true)
        platform.startIncomingCallService(signal.routeTag)
        val budgetMs = (deadlineMs - platform.nowMs()).coerceIn(MIN_WAKE_MS, CALL_SYNC_MS)
        runBlocking {
            val lifecycle = sessionLifecycle
            if (lifecycle != null) {
                lifecycle.withBackgroundWake(
                    shouldSuspendOnFinish = { found, wasSuspendedOrClosed ->
                        found == null && wasSuspendedOrClosed && !platform.isForeground() && !ActiveCallGuard.isActive
                    }
                ) {
                    syncIncomingCall(budgetMs) { lifecycle.ensureForegroundForWake() }
                }
            } else {
                val wasSuspendedOrClosed = session.status.value.suspended || session.status.value.phase != ClientPhase.OPEN
                val found = syncIncomingCall(budgetMs) { session.foreground() }
                if (found == null && wasSuspendedOrClosed && !platform.isForeground() && !ActiveCallGuard.isActive) {
                    runCatching { session.background() }
                }
            }
        }
    }

    private suspend fun syncIncomingCall(budgetMs: Long, ensureForeground: suspend () -> Unit): Pair<String, CallRecord>? {
        var matched: Pair<String, CallRecord>? = null
        runCatching {
            withTimeoutOrNull(budgetMs) {
                ensureForeground()
                val startMs = platform.nowMs()
                while (platform.nowMs() - startMs < budgetMs) {
                    val catalog = (accounts.list() as? ClientResult.Ready)?.value
                    val unlocked = catalog?.accounts?.filter { it.unlocked }.orEmpty()
                    for (account in unlocked) {
                        val list = (calls.list(account.id) as? ClientResult.Ready)?.value.orEmpty()
                        val ringing = list.firstOrNull {
                            it.direction == CallDirection.INCOMING &&
                                it.phase == CallPhase.INCOMING_RINGING &&
                                !NotepadSpec.isNotepadId(it.conversation) &&
                                !NotepadSpec.isNotepadId(it.peer)
                        }
                        if (ringing != null) {
                            matched = account.id to ringing
                            break
                        }
                    }
                    if (matched != null) break
                    delay(CALL_POLL_STEP_MS)
                }
            }
        }
        val found = matched
        if (found != null) {
            callManager.onIncomingCallDetected(found.first, found.second)
        } else {
            callManager.teardown()
        }
        return found
    }

    private companion object {
        const val MIN_WAKE_MS = 1_000L
        const val MAX_WAKE_LOCK_MS = 15_000L
        const val MESSAGE_DRAIN_MS = 5_000L
        const val DRAIN_SETTLE_MS = 1_500L
        const val CALL_SYNC_MS = 8_000L
        const val CALL_POLL_STEP_MS = 500L
    }
}
