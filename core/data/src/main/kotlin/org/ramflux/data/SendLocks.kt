// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One cancel sequence per send at a time. Each media send (`account|operation`) has a first-in, first-out lock that a
 * coroutine waits on without blocking a thread. The local cancel, the commit point, the new-key decision, the delete for
 * everyone and Remove each hold it from their first read to their last store write; a second requester waits, then reads
 * again before it decides. The map holds keys only, and a key leaves it when nobody holds or waits for it. The lock lives
 * in memory only: across a restart, the stored marks (cancelled, the delete journal, the stored prepares and request,
 * stopped) carry what it protected.
 */
class SendLocks {
    private class Entry {
        val mutex = Mutex()
        var users = 0
    }

    private val entries = HashMap<String, Entry>()

    /** Runs [block] holding the lock of [operation]; released when it returns, throws or is cancelled. */
    suspend fun <T> withLock(account: String, operation: String, block: suspend () -> T): T {
        val key = key(account, operation)
        val entry = synchronized(entries) { entries.getOrPut(key) { Entry() }.also { it.users++ } }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) {
                entry.users--
                if (entry.users == 0 && entries[key] === entry) entries.remove(key)
            }
        }
    }

    /** Whether someone holds the lock of [operation] now (tests). */
    fun isHeld(account: String, operation: String): Boolean = synchronized(entries) { entries[key(account, operation)]?.mutex?.isLocked == true }

    /** The keys of [account] leave the map (its purge, after its jobs were joined). */
    fun forget(account: String) {
        synchronized(entries) { entries.keys.removeAll { it.startsWith("$account|") } }
    }

    /** How many hold or wait for the lock of [operation] now (tests). */
    fun users(account: String, operation: String): Int = synchronized(entries) { entries[key(account, operation)]?.users ?: 0 }

    /** Keys held in the map now (tests). */
    fun size(): Int = synchronized(entries) { entries.size }

    private fun key(account: String, operation: String) = "$account|$operation"
}
