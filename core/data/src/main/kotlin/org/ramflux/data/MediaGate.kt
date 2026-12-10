// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/**
 * Which accounts media work may act for. An account is open only after [open], which the app calls once the account is
 * unlocked and its app lock reads open; a new gate holds no account, so nothing acts before that (deny by default).
 * Every opening starts a new epoch. Work captures the epoch when it starts and asks [isOpen] before every SDK call it
 * makes and after every wait, so work begun before a lock never continues after it, even when the account opens again.
 *
 * [isOpen] is the only check of the open set; nothing else reads it.
 */
class MediaGate {
    private val open = HashSet<String>()
    private val epochs = HashMap<String, Long>()

    /** Opens [account] in a new epoch and returns it. */
    @Synchronized
    fun open(account: String): Long {
        val epoch = (epochs[account] ?: 0L) + 1
        epochs[account] = epoch
        open += account
        return epoch
    }

    /** Closes [account] at once: every epoch of it that was handed out stops passing [isOpen]. */
    @Synchronized
    fun close(account: String) {
        open -= account
        epochs[account] = (epochs[account] ?: 0L) + 1
    }

    /** The epoch of [account] while it is open; null while it is closed. */
    @Synchronized
    fun epoch(account: String): Long? = if (isOpen(account, epochs[account] ?: return null)) epochs[account] else null

    /** The one gate: true only while [account] is open in the same [epoch]. */
    @Synchronized
    fun isOpen(account: String, epoch: Long): Boolean = account in open && epochs[account] == epoch

    /** The accounts open now, to close them all when the app lock state becomes unknown. */
    @Synchronized
    fun openAccounts(): Set<String> = open.toSet()
}
