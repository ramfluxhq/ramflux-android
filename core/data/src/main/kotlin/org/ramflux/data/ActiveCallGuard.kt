// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks whether a 1:1 voice or video call is currently live in this process so moving the app to
 * the background does not suspend the live call transport or raise the app-lock cover over an
 * active call. Local camera capture is still released immediately on background/lock.
 */
object ActiveCallGuard {
    private val active = AtomicBoolean(false)

    val isActive: Boolean
        get() = active.get()

    fun setActive(live: Boolean) {
        active.set(live)
    }
}
