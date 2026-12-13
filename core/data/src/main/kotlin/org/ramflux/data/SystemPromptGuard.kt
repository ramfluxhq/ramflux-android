// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks whether an in-app OS modal sheet (`BiometricPrompt` or `CredentialManager`) is currently
 * presented over the activity so transient lifecycle transitions do not tear down an active
 * fresh-install onboarding ceremony.
 */
object SystemPromptGuard {
    private val active = AtomicInteger(0)

    val isActive: Boolean
        get() = active.get() > 0

    suspend fun <T> withActivePrompt(block: suspend () -> T): T {
        active.incrementAndGet()
        return try {
            block()
        } finally {
            active.decrementAndGet()
        }
    }
}
