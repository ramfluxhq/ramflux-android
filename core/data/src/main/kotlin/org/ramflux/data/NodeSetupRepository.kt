// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data

/** Public identity facts; confirmation always carries the exact reviewed key. [builtin] marks a node the core ships with. */
data class SavedNode(val id: String, val url: String, val publicKey: String, val isDefault: Boolean, val keyChanged: Boolean, val enabled: Boolean,
    val pinSource: String? = null, val builtin: Boolean = false)
data class DiscoveredNode(val node: SavedNode, val fingerprint: String)
interface NodeSetupRepository {
    suspend fun list(): ClientResult<List<SavedNode>>
    suspend fun discover(address: String): ClientResult<DiscoveredNode>
    suspend fun confirm(candidate: DiscoveredNode, operatorKey: String): ClientResult<Unit>
    suspend fun select(id: String): ClientResult<Unit>
}
