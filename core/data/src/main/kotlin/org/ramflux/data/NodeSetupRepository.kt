// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/** Public identity facts; confirmation always carries the exact reviewed key. [builtin] marks a node the core ships with. */
data class SavedNode(val id: String, val url: String, val publicKey: String, val isDefault: Boolean, val keyChanged: Boolean, val enabled: Boolean,
    val pinSource: String? = null, val builtin: Boolean = false)
data class DiscoveredNode(val node: SavedNode, val fingerprint: String)
interface NodeSetupRepository {
    /** Emits when a background probe changed what [list] returns; the listener reads the list again. */
    val revisions: kotlinx.coroutines.flow.Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()

    /** The nodes this build suggests at setup ([BuiltinNodes]); choosing one still discovers and checks it. */
    val builtinNodes: List<BuiltinNode> get() = emptyList()
    suspend fun list(): ClientResult<List<SavedNode>>
    suspend fun discover(address: String): ClientResult<DiscoveredNode>
    suspend fun confirm(candidate: DiscoveredNode, operatorKey: String): ClientResult<Unit>
    suspend fun select(id: String): ClientResult<Unit>
}
