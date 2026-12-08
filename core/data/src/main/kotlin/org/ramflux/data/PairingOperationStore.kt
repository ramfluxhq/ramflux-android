// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/** Public operation handle for an active primary-device pairing ceremony; contains no secret token. */
data class SavedPairingOperation(val operationId: String, val generation: ULong)

/**
 * Per-account persistence for an active primary-device pairing operation handle so reopening
 * Link a Device or receiving `Busy` from `device.pair.begin` can resume or cleanly cancel it.
 */
interface PairingOperationStore {
    fun load(account: String): SavedPairingOperation?
    fun save(account: String, operation: SavedPairingOperation)
    fun clear(account: String)
}

/** In-memory store for tests and previews. */
class MemoryPairingOperationStore : PairingOperationStore {
    private val map = ConcurrentHashMap<String, SavedPairingOperation>()

    override fun load(account: String): SavedPairingOperation? = map[account]

    override fun save(account: String, operation: SavedPairingOperation) {
        map[account] = operation
    }

    override fun clear(account: String) {
        map.remove(account)
    }
}

/** Private device-local SharedPreferences store for public pairing operation handles (never tokens). */
class SharedPrefsPairingOperationStore(context: Context) : PairingOperationStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(account: String): SavedPairingOperation? {
        if (account.isBlank()) return null
        val op = prefs.getString(opKey(account), null)?.takeIf { it.isNotBlank() } ?: return null
        val gen = prefs.getString(genKey(account), null)?.toULongOrNull() ?: return null
        return SavedPairingOperation(op, gen)
    }

    override fun save(account: String, operation: SavedPairingOperation) {
        if (account.isBlank() || operation.operationId.isBlank()) return
        prefs.edit()
            .putString(opKey(account), operation.operationId)
            .putString(genKey(account), operation.generation.toString())
            .apply()
    }

    override fun clear(account: String) {
        if (account.isBlank()) return
        prefs.edit()
            .remove(opKey(account))
            .remove(genKey(account))
            .apply()
    }

    private fun opKey(account: String) = "op:$account"
    private fun genKey(account: String) = "gen:$account"

    private companion object {
        const val PREFS_NAME = "org.ramflux.pairing.operations.v1"
    }
}
