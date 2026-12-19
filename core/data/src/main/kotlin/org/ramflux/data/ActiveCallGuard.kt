// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether a 1:1 voice or video call is currently live in this process so moving the app to
 * the background or turning off the screen does not suspend the live call transport or arm/enforce
 * the app-lock cover over an active call. Local camera capture is still released immediately on
 * background/lock.
 */
object ActiveCallGuard {
    private val active = AtomicBoolean(false)
    private val mutableActive = MutableStateFlow(false)
    private val endListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile
    private var endCallHandler: (suspend () -> Unit)? = null

    val isActive: Boolean
        get() = active.get()

    val activeFlow: StateFlow<Boolean> = mutableActive.asStateFlow()

    /** Registers the process-wide call manager hook that hangs up and tears down any live call. */
    fun registerEndCallHandler(handler: suspend () -> Unit) {
        endCallHandler = handler
    }

    /** Hangs up and tears down any live call before destructive account actions (`account.delete`, `device.unlink_self`). */
    suspend fun endActiveCall() {
        val handler = endCallHandler ?: return
        runCatching { handler() }
    }

    fun setActive(live: Boolean) {
        val previous = active.getAndSet(live)
        mutableActive.value = live
        if (previous && !live) {
            for (listener in endListeners) {
                runCatching { listener() }
            }
        }
    }

    /** Registers a callback invoked whenever an active call transitions to inactive; returns a handle to remove it. */
    fun onCallEnded(listener: () -> Unit): () -> Unit {
        endListeners.add(listener)
        return { endListeners.remove(listener) }
    }
}
