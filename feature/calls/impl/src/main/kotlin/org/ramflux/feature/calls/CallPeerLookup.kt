// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.AgentSummary
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.IdentityDirectoryRepository
import org.ramflux.data.IdentitySummary
import org.ramflux.data.MessageHistoryRepository

internal data class ResolvedCallPeer(
    val displayName: String? = null,
    val isAi: Boolean = false
)

/**
 * Resolves a 1:1 call peer's display name and verified AI classification across contact, agent,
 * identity, and conversation header directories so outgoing/incoming/active call surfaces and
 * [CallReturnBar] show human-readable persona titles instead of raw `principal-...` identifiers
 * and hide camera controls on AI agent voice calls.
 */
internal class CallPeerLookup(
    private val contacts: ContactDirectoryRepository? = null,
    private val agents: AgentDirectoryRepository? = null,
    private val identities: IdentityDirectoryRepository? = null,
    private val history: MessageHistoryRepository? = null
) {
    val hasSources: Boolean
        get() = contacts != null || agents != null || identities != null || history != null

    suspend fun resolve(accountId: String, rawPeer: String?, conversationId: String?): ResolvedCallPeer {
        if (!hasSources || accountId.isBlank()) return ResolvedCallPeer()
        val header = if (!conversationId.isNullOrBlank() && history != null) {
            (history.header(accountId, conversationId) as? ClientResult.Ready)?.value
        } else {
            null
        }
        val peerKeys = LinkedHashSet<String>()
        fun addKeys(raw: String?) {
            peerKeys.addAll(candidatePeerKeys(raw))
        }
        addKeys(rawPeer)
        addKeys(header?.peer)
        addKeys(header?.peerPrincipalId)

        var matchedContact = if (peerKeys.isNotEmpty() && contacts != null) {
            (contacts.contacts(accountId) as? ClientResult.Ready)?.value?.firstOrNull { row ->
                row.principal in peerKeys ||
                    row.principal.removePrefix("principal-") in peerKeys ||
                    (row.root != null && row.root in peerKeys)
            }
        } else {
            null
        }
        matchedContact?.let { row ->
            addKeys(row.principal)
            addKeys(row.root)
        }

        val matchedIdentity = if (peerKeys.isNotEmpty() && identities != null) {
            findIdentity(accountId, identities, peerKeys)
        } else {
            null
        }
        matchedIdentity?.let { row ->
            addKeys(row.id)
            addKeys(row.principal)
            addKeys(row.root)
        }

        if (matchedContact == null && peerKeys.isNotEmpty() && contacts != null) {
            matchedContact = (contacts.contacts(accountId) as? ClientResult.Ready)?.value?.firstOrNull { row ->
                row.principal in peerKeys ||
                    row.principal.removePrefix("principal-") in peerKeys ||
                    (row.root != null && row.root in peerKeys)
            }
            matchedContact?.let { row ->
                addKeys(row.principal)
                addKeys(row.root)
            }
        }

        val matchedAgent = if (peerKeys.isNotEmpty() && agents != null) {
            findAgent(accountId, agents, peerKeys)
        } else {
            null
        }

        val isAi = matchedContact?.ai == true ||
            matchedAgent != null ||
            matchedIdentity?.ai == true ||
            header?.ai == true

        val contactName = matchedContact?.name?.trim()?.takeIf { it.isNotEmpty() }
        val agentName = matchedAgent?.persona?.name?.trim()?.takeIf { it.isNotEmpty() }
        val identityName = matchedIdentity?.name?.trim()?.takeIf { it.isNotEmpty() }
        val headerName = header?.title?.trim()?.takeIf { it.isNotEmpty() }

        val displayName = listOfNotNull(contactName, agentName, identityName, headerName)
            .firstOrNull { !isRawCallIdentifier(it) }
            ?: listOfNotNull(contactName, agentName, identityName, headerName).firstOrNull()

        return ResolvedCallPeer(displayName = displayName, isAi = isAi)
    }

    private suspend fun findAgent(accountId: String, repo: AgentDirectoryRepository, peerKeys: Set<String>): AgentSummary? {
        for (key in peerKeys) {
            val anchor = key.removePrefix("principal-")
            if (anchor.isNotEmpty()) {
                val direct = (repo.agent(accountId, anchor) as? ClientResult.Ready)?.value
                if (direct != null) return direct
            }
        }
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(MAX_LOOKUP_PAGES) {
            val page = (repo.agentPage(accountId, cursor) as? ClientResult.Ready)?.value ?: return null
            val hit = page.page.rows.firstOrNull { row ->
                row.anchor in peerKeys || ("principal-" + row.anchor) in peerKeys
            }
            if (hit != null) return hit
            val next = page.page.next?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return null
            cursor = next
        }
        return null
    }

    private suspend fun findIdentity(accountId: String, repo: IdentityDirectoryRepository, peerKeys: Set<String>): IdentitySummary? {
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(MAX_LOOKUP_PAGES) {
            val page = (repo.page(accountId, cursor) as? ClientResult.Ready)?.value ?: return null
            val hit = page.rows.firstOrNull { row ->
                row.id in peerKeys ||
                    row.id.removePrefix("principal-") in peerKeys ||
                    (row.principal != null && (row.principal in peerKeys || row.principal!!.removePrefix("principal-") in peerKeys)) ||
                    (row.root != null && row.root in peerKeys)
            }
            if (hit != null) return hit
            val next = page.nextCursor?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return null
            cursor = next
        }
        return null
    }

    companion object {
        private const val MAX_LOOKUP_PAGES = 4

        fun candidatePeerKeys(rawPeer: String?): Set<String> = buildSet {
            val trimmed = rawPeer?.trim()?.takeIf { it.isNotEmpty() } ?: return@buildSet
            add(trimmed)
            val bare = trimmed.removePrefix("principal-")
            if (bare.isNotEmpty()) {
                add(bare)
                add("principal-$bare")
            }
        }

        fun isRawCallIdentifier(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.startsWith("principal-") || trimmed.startsWith("dm:")
        }
    }
}
