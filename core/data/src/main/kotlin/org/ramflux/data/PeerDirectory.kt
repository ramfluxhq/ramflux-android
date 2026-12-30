// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ramflux.sdk.ConversationDirectoryEntry

/** A person as the contact list knows them: display name, the SDK-verified AI marker, and live voice-call capability. */
data class Peer(val name: String?, val ai: Boolean, val voiceCallCapable: Boolean = false) {
    override fun toString() = "Peer(<redacted>)"
}

/**
 * The people of the contact list keyed by root commitment and principal id, for places that show a person the SDK row
 * names only by key: the AI marker of a direct conversation row and its header, group members and the authors of
 * group messages (whose rows carry the author's root commitment and device). One contact read serves a whole page;
 * the map is reused for [freshForMillis] and read again earlier only when a page asks for a peer the map does not
 * know (a new contact) and the last read is older than [missRetryMillis]. The map is built off the caller's thread.
 */
internal class PeerDirectory(
    private val contacts: ContactDirectoryRepository,
    private val agents: AgentDirectoryRepository? = null,
    private val identities: IdentityDirectoryRepository? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val freshForMillis: Long = 60_000,
    private val missRetryMillis: Long = 5_000
) {
    private class Entry(val peers: Map<String, Peer>, val readAt: Long, val stamp: Long)

    private val gate = Mutex()
    private val cache = HashMap<String, Entry>()
    private val invalidation = AtomicLong(0L)

    fun invalidate() {
        invalidation.incrementAndGet()
    }

    suspend fun peers(account: String, wanted: Set<String>): Map<String, Peer> {
        if (wanted.isEmpty()) return emptyMap()
        return gate.withLock {
            val current = now()
            val stamp = invalidation.get()
            val entry = cache[account]
            if (entry != null && entry.stamp == stamp) {
                val age = current - entry.readAt
                val missing = !entry.peers.keys.containsAll(wanted)
                if (age < freshForMillis && (!missing || age < missRetryMillis)) return@withLock entry.peers
            }
            val listedContacts = contacts.contacts(account) as? ClientResult.Ready
            val listedAgents = readAgents(account)
            val listedIdentities = readIdentities(account)
            if (listedContacts == null && listedAgents.isEmpty() && listedIdentities.isEmpty()) {
                return@withLock entry?.peers ?: emptyMap()
            }
            val peers = withContext(Dispatchers.Default) {
                val excluded = selfKeysOf(account = account)
                mergePeerRecords(
                    excludedSelfKeys = excluded,
                    contactRows = listedContacts?.value.orEmpty().map { row ->
                        PeerFactInput(
                            keys = expandPeerKeySet(listOf(row.principal, row.root), excluded),
                            contactName = row.name?.takeIf { it.isNotBlank() },
                            ai = row.ai,
                            voiceCallCapable = row.voiceCallCapable
                        )
                    },
                    agents = listedAgents,
                    identities = listedIdentities
                )
            }
            // Only the active account's map is kept.
            cache.clear()
            cache[account] = Entry(peers, current, stamp)
            peers
        }
    }

    private suspend fun readAgents(account: String): List<AgentSummary> {
        val repo = agents ?: return emptyList()
        val out = ArrayList<AgentSummary>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(MAX_AGENT_PAGES) {
            val page = (repo.agentPage(account, cursor) as? ClientResult.Ready)?.value ?: return out
            out.addAll(page.page.rows)
            val next = page.page.next?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return out
            cursor = next
        }
        return out
    }

    private suspend fun readIdentities(account: String): List<IdentitySummary> {
        val repo = identities ?: return emptyList()
        val out = ArrayList<IdentitySummary>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(MAX_AGENT_PAGES) {
            val page = (repo.page(account, cursor) as? ClientResult.Ready)?.value ?: return out
            out.addAll(page.rows)
            val next = page.nextCursor?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return out
            cursor = next
        }
        return out
    }

    companion object {
        private const val MAX_AGENT_PAGES = 8

        internal data class PeerFactInput(
            val keys: List<String>,
            val contactName: String? = null,
            val agentName: String? = null,
            val identityName: String? = null,
            val ai: Boolean = false,
            val voiceCallCapable: Boolean = false
        )

        /** Expands raw peer identifiers (`principal-*`, bare principal, or `root_commitment` / `agent_anchor`) excluding self aliases. */
        internal fun expandPeerKeySet(rawValues: Iterable<String?>, excluded: Set<String> = emptySet()): List<String> {
            val out = LinkedHashSet<String>()
            for (raw in rawValues) {
                val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (trimmed !in excluded) out.add(trimmed)
                val bare = trimmed.removePrefix("principal-")
                if (bare.isNotEmpty()) {
                    if (bare !in excluded) out.add(bare)
                    val prefixed = "principal-$bare"
                    if (prefixed !in excluded) out.add(prefixed)
                }
            }
            return out.toList()
        }

        /**
         * Order-independent equivalence-class merge bridging `principal-*` <-> `root_commitment`
         * (`contact_identity_commitment` / `root`) <-> [AgentSummary.anchor] across contacts, agents, and
         * identity directory rows so every alias of a peer shares the union of `ai` and `voiceCallCapable`.
         */
        internal fun mergePeerRecords(
            excludedSelfKeys: Set<String>,
            contactRows: List<PeerFactInput>,
            agents: List<AgentSummary>,
            identities: List<IdentitySummary>
        ): Map<String, Peer> {
            val records = ArrayList<PeerFactInput>(contactRows.size + agents.size + identities.size)
            records.addAll(contactRows)
            for (agent in agents) {
                val keys = expandPeerKeySet(listOf(agent.anchor), excludedSelfKeys)
                if (keys.isNotEmpty()) {
                    records.add(
                        PeerFactInput(
                            keys = keys,
                            agentName = agent.persona.name.takeIf { it.isNotBlank() },
                            ai = true,
                            voiceCallCapable = agent.voiceCallCapable && agent.lifecycle != AgentLifecycle.RETIRED
                        )
                    )
                }
            }
            for (identityRow in identities) {
                val keys = expandPeerKeySet(
                    listOf(identityRow.id, identityRow.principal, identityRow.root),
                    excludedSelfKeys
                )
                if (keys.isNotEmpty()) {
                    records.add(
                        PeerFactInput(
                            keys = keys,
                            identityName = identityRow.name?.takeIf { it.isNotBlank() },
                            ai = identityRow.ai,
                            voiceCallCapable = identityRow.voiceCallCapable
                        )
                    )
                }
            }
            if (records.isEmpty()) return emptyMap()

            val parent = LinkedHashMap<String, String>()
            fun find(x: String): String {
                var root = x
                while (true) {
                    val p = parent[root] ?: break
                    if (p == root) break
                    root = p
                }
                var cur = x
                while (cur != root) {
                    val next = parent[cur] ?: break
                    parent[cur] = root
                    cur = next
                }
                return root
            }
            fun union(a: String, b: String) {
                val ra = find(a)
                val rb = find(b)
                if (ra != rb) parent[rb] = ra
            }

            for (record in records) {
                val first = record.keys.firstOrNull() ?: continue
                if (first !in parent) parent[first] = first
                for (i in 1 until record.keys.size) {
                    val k = record.keys[i]
                    if (k !in parent) parent[k] = k
                    union(first, k)
                }
            }

            class Accumulator {
                var contactName: String? = null
                var agentName: String? = null
                var identityName: String? = null
                var ai: Boolean = false
                var voiceCallCapable: Boolean = false
            }

            val byRoot = HashMap<String, Accumulator>()
            for (record in records) {
                val first = record.keys.firstOrNull() ?: continue
                val acc = byRoot.getOrPut(find(first)) { Accumulator() }
                if (acc.contactName == null && record.contactName != null) acc.contactName = record.contactName
                if (acc.agentName == null && record.agentName != null) acc.agentName = record.agentName
                if (acc.identityName == null && record.identityName != null) acc.identityName = record.identityName
                if (record.ai) acc.ai = true
                if (record.voiceCallCapable) acc.voiceCallCapable = true
            }

            val resolvedByRoot = HashMap<String, Peer>(byRoot.size)
            for ((root, acc) in byRoot) {
                resolvedByRoot[root] = Peer(
                    name = acc.contactName ?: acc.agentName ?: acc.identityName,
                    ai = acc.ai,
                    voiceCallCapable = acc.voiceCallCapable
                )
            }

            val out = HashMap<String, Peer>(parent.size)
            for (key in parent.keys) {
                resolvedByRoot[find(key)]?.let { peer -> out[key] = peer }
            }
            return out
        }

        /** The peer keys of a direct row: the route's root commitment, then the participants. */
        fun peers(peer: String?, participants: List<String>): List<String> =
            buildList {
                peer?.takeIf { it.isNotBlank() }?.let(::add)
                participants.asSequence().take(MAX_PARTICIPANTS).filter { it.isNotBlank() }.forEach(::add)
            }

        /**
         * A short form of an identifier for a direct row with no known name: the first characters of the peer's
         * root commitment, or of the conversation hash without its `dm:` prefix. Never the raw `dm:` id. The
         * screen shows it through the left-to-right identifier primitive.
         */
        fun shortIdentifier(peer: String?, conversationId: String): String {
            val body = peer?.takeIf { it.isNotBlank() } ?: conversationId.removePrefix("dm:")
            return if (body.length > SHORT_LENGTH + 2) body.take(SHORT_LENGTH) + "…" else body
        }

        private const val MAX_PARTICIPANTS = 8
        private const val SHORT_LENGTH = 10
    }
}

/** A direct peer conversation row (neither a group nor the account's own Personal Notepad). */
internal fun ConversationDirectoryEntry.isDirect(): Boolean =
    !isNotepad && !NotepadSpec.isNotepadId(id) && kind != "group" && kind != "notepad" && groupId == null

/** Identifiers belonging to the local account (`account` or `self_principal_id`) that must never match a direct peer. */
internal fun selfKeysOf(account: String? = null, selfPrincipalId: String? = null): Set<String> = buildSet {
    for (raw in listOf(account, selfPrincipalId)) {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        add(trimmed)
        val bare = trimmed.removePrefix("principal-")
        if (bare.isNotEmpty()) {
            add(bare)
            add("principal-$bare")
        }
    }
}

/**
 * The peer keys the conversation list and the chat header resolve a direct row's name through (see
 * [PeerDirectory.peers]); empty for a group, whose names come from the group directory.
 */
internal fun ConversationDirectoryEntry.directPeerKeys(account: String? = null): List<String> =
    if (isDirect()) {
        val excluded = selfKeysOf(account, selfPrincipalId)
        val directRoot = peer?.takeIf { it.isNotBlank() && it !in excluded }
        val principalId = peerPrincipalId?.takeIf { it.isNotBlank() && it !in excluded }
        val filteredParticipants = participants.filter { it.isNotBlank() && it !in excluded }
        val candidates = if (principalId == null) filteredParticipants else listOf(principalId) + filteredParticipants
        PeerDirectory.peers(directRoot, candidates)
    } else {
        emptyList()
    }
