// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ramflux.sdk.*

/** [decoding] runs snapshot decoding and projection, never the caller's (main) thread. */
internal class DefaultContactDirectoryRepository(
    private val transport: RepositoryTransport,
    private val decoding: CoroutineDispatcher = Dispatchers.Default,
    private val agents: AgentDirectoryRepository? = null,
    private val identities: IdentityDirectoryRepository? = null,
    private val onPeerDirectoryChanged: (() -> Unit)? = null
) : ContactDirectoryRepository {
    private val source = DefaultContactsRepository(transport)
    private val usernames = DefaultUsernamesRepository(transport)
    private val conversations = DefaultConversationsRepository(transport)
    private val homeProfile = HomeNodeProfileRefresher(transport)

    private val actions = ContactCommandAdapter(transport)
    private val direct = DirectConversations(transport)
    private val contactPages = SnapshotPager<ContactSummary>(PAGE)
    private val requestPages = SnapshotPager<ContactRequestSummary>(PAGE)
    override suspend fun submit(command: ContactCommand, confirmed: Boolean) = actions.submit(command, confirmed)

    override suspend fun ownCard(account: String): ClientResult<OwnContactCard> {
        if (account.isBlank() || account.length > 4096) return invalid()
        val reply = homeProfile.executeWithStaleRetry(account) {
            source.cardExport(
                RepositoryContext(account, java.util.UUID.randomUUID().toString()),
                SecretBody.fields {},
            )
        }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> try {
                val (text, link) = reply.value.twoTexts("card", "link")
                if (!text.startsWith("ramflux-card:") || !link.startsWith("ramflux://contact/")) invalid()
                else ClientResult.Ready(OwnContactCard(text, link))
            } catch (_: IllegalArgumentException) {
                invalid()
            } finally {
                reply.value.close()
            }
        }
    }
    override fun attempts(account: String) = actions.attempts(account)
    override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> = links(account, ContactListScope.ACCEPTED)

    override suspend fun contactPage(account: String, scope: ContactListScope, query: String, cursor: String?): ClientResult<WindowedPage<ContactSummary>> {
        if (query.length > 256) return invalid()
        return contactPages.page("$account\u0000$scope\u0000$query", cursor) {
            when (val listed = links(account, scope)) {
                is ClientResult.Ready -> ClientResult.Ready(withContext(decoding) { listed.value.filter { it.matches(query) } })
                else -> listed
            }
        }
    }

    override suspend fun requestPage(account: String, scope: ContactRequestScope, query: String, cursor: String?): ClientResult<WindowedPage<ContactRequestSummary>> {
        if (query.length > 256) return invalid()
        return requestPages.page("$account\u0000$scope\u0000$query", cursor) {
            when (val listed = requests(account)) {
                is ClientResult.Ready -> ClientResult.Ready(
                    withContext(decoding) {
                        listed.value.filter {
                            when (scope) {
                                ContactRequestScope.STRANGERS -> it.direction == RequestDirection.INBOUND && it.status == ContactRequestStatus.PENDING
                                ContactRequestScope.SENT -> it.direction == RequestDirection.OUTBOUND
                            } && it.matches(query)
                        }
                    }
                )
                else -> listed
            }
        }
    }

    override fun changes(account: String): Flow<ClientResult<ContactChange>> = flow {
        if (account.isBlank() || account.length > 4096) {
            emit(invalid())
            return@flow
        }
        val filter = SubscriptionFilter(account, buildJsonObject { put("topics", buildJsonArray { TOPICS.forEach { add(it) } }) })
        transport.updates(filter).collect { update ->
            when (update) {
                // Only the topic is read: every change invalidates shared peer facts and reloads the visible window.
                is CoreUpdate.Events -> {
                    onPeerDirectoryChanged?.invoke()
                    emit(ClientResult.Ready(change(update.body)))
                }
                is CoreUpdate.Failure -> emit(ClientResult.Failed(update.error.appProblem()))
                is CoreUpdate.Terminal -> {
                    onPeerDirectoryChanged?.invoke()
                    emit(
                        if (update.kind == "resync_required") ClientResult.Ready(ContactChange.RELOAD)
                        else ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE))
                    )
                }
            }
        }
    }

    private fun change(body: SecretReply): ContactChange = when (EventTopicReader.topic(body)) {
        in PEER_FACT_TOPICS -> ContactChange.CONTACTS
        in REQUEST_TOPICS -> ContactChange.REQUESTS
        else -> ContactChange.RELOAD
    }

    private suspend fun links(account: String, scope: ContactListScope): ClientResult<List<ContactSummary>> {
        if (account.isBlank() || account.length > 4096) return invalid()
        return when (val reply = source.list(RepositoryContext(account), buildJsonObject {})) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val result = ContactDirectoryMetadataReader.contacts(reply.value, decoding)) {
                is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> {
                    val listedAgents = readAllAgents(account)
                    val listedIdentities = readAllIdentities(account)
                    ClientResult.Ready(withContext(decoding) {
                        val latestByPrincipal = LinkedHashMap<String, ContactDisplayEntry>(result.value.size)
                        for (entry in result.value) {
                            latestByPrincipal[entry.principal] = entry
                        }
                        val excluded = selfKeysOf(account = account)
                        val mergedPeers = PeerDirectory.mergePeerRecords(
                            excludedSelfKeys = excluded,
                            contactRows = latestByPrincipal.values.map { row ->
                                PeerDirectory.Companion.PeerFactInput(
                                    keys = PeerDirectory.expandPeerKeySet(listOf(row.principal, row.root), excluded),
                                    contactName = row.name?.takeIf { it.isNotBlank() },
                                    ai = row.ai,
                                    voiceCallCapable = row.voiceCallCapable
                                )
                            },
                            agents = listedAgents,
                            identities = listedIdentities
                        )
                        latestByPrincipal.values.filter {
                            when (scope) {
                                ContactListScope.ACCEPTED -> it.relation == "accepted" && !it.blocked
                                ContactListScope.BLOCKED -> it.blocked && it.relation != "removed"
                            }
                        }.map {
                            val merged = mergedPeers[it.principal]
                                ?: mergedPeers[it.principal.removePrefix("principal-")]
                                ?: it.root?.takeIf { key -> key.isNotBlank() }?.let { key -> mergedPeers[key] }
                            ContactSummary(
                                id = it.id,
                                principal = it.principal,
                                name = it.name ?: merged?.name,
                                verified = it.verified,
                                root = it.root,
                                ai = it.ai || merged?.ai == true,
                                requestState = it.requestState?.let(::parseContactRequestStatus),
                                requestId = it.requestId,
                                voiceCallCapable = it.voiceCallCapable || merged?.voiceCallCapable == true
                            )
                        }
                    })
                }
            }
        }
    }

    private suspend fun readAllAgents(account: String): List<AgentSummary> {
        val repo = agents ?: return emptyList()
        val out = ArrayList<AgentSummary>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(8) {
            val page = (repo.agentPage(account, cursor) as? ClientResult.Ready)?.value ?: return out
            out.addAll(page.page.rows)
            val next = page.page.next?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return out
            cursor = next
        }
        return out
    }

    private suspend fun readAllIdentities(account: String): List<IdentitySummary> {
        val repo = identities ?: return emptyList()
        val out = ArrayList<IdentitySummary>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(8) {
            val page = (repo.page(account, cursor) as? ClientResult.Ready)?.value ?: return out
            out.addAll(page.rows)
            val next = page.nextCursor?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return out
            cursor = next
        }
        return out
    }
    override suspend fun requests(account: String): ClientResult<List<ContactRequestSummary>> {
        if (account.isBlank() || account.length > 4096) return invalid()
        return when (val reply = source.requestsList(RepositoryContext(account), buildJsonObject {})) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val result = ContactDirectoryMetadataReader.requests(reply.value, decoding)) {
                is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(withContext(decoding) { result.value.map {
                    ContactRequestSummary(
                        it.id,
                        it.principal,
                        it.name,
                        if (it.direction == "inbound") RequestDirection.INBOUND else RequestDirection.OUTBOUND,
                        parseContactRequestStatus(it.state),
                        it.note,
                        it.count,
                        it.expiresAt,
                        it.root,
                        it.ai,
                        it.voiceCallCapable
                    )
                } })
            }
        }
    }

    override suspend fun resolveUsername(account: String, name: String): ClientResult<org.ramflux.sdk.UsernameMatch> {
        if (account.isBlank() || account.length > 4096 || name.isBlank() || name.length > 65) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val body = kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(name)) }
        val reply = homeProfile.executeWithStaleRetry(account) {
            usernames.resolve(RepositoryContext(account), body)
        }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> org.ramflux.sdk.UsernameMatchReader.read(reply.value)?.let { ClientResult.Ready(it) }
                ?: ClientResult.Failed(CoreError.InvalidResponse().appProblem())
        }
    }

    override suspend fun startOpenConversation(account: String, name: String, text: String): ClientResult<String?> {
        val cleanName = name.trim().removePrefix("@").trim()
        val cleanText = text.trim()
        if (account.isBlank() || account.length > 4096 || cleanName.isEmpty() || cleanText.isEmpty()) return invalid()
        val reply = homeProfile.executeWithStaleRetry(account) {
            val op = java.util.UUID.randomUUID().toString()
            val body = SecretBody.fields {
                publicText("name", "@$cleanName")
                publicText("text", cleanText)
                publicText("operation_id", op)
            }
            conversations.conversationStart(RepositoryContext(account, op), body)
        }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> ClientResult.Ready(org.ramflux.sdk.AccountReachReader.conversationId(reply.value))
        }
    }

    override suspend fun replyContactRequest(account: String, requestId: String, text: String): ClientResult<Unit> {
        val cleanId = requestId.trim()
        val cleanText = text.trim()
        if (account.isBlank() || account.length > 4096 || cleanId.isEmpty() || cleanText.isEmpty()) return invalid()
        val op = java.util.UUID.randomUUID().toString()
        val body = SecretBody.fields {
            publicText("request_id", cleanId)
            publicText("text", cleanText)
            publicText("operation_id", op)
        }
        return when (val reply = source.requestsReply(RepositoryContext(account, op), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> {
                reply.value.close()
                ClientResult.Ready(Unit)
            }
        }
    }

    override suspend fun conversation(account: String, root: String): ClientResult<String?> = direct.resolve(account, root)

    override suspend fun availability(operation: ContactOperation): ClientResult<Unit> =
        if (operation in ContactCommandAdapter.SUPPORTED || operation == ContactOperation.BATCH_DECLINE) ClientResult.Ready(Unit)
        else ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))

    companion object {
        const val PAGE = 100

        /** Journal topics of the pinned SDK (`bus/journal/project.rs`) plus peer/agent capability updates. */
        private val PEER_FACT_TOPICS = setOf("contact.changed", "agent.changed", "identity.changed")
        private val REQUEST_TOPICS = setOf("contact.requested", "contact.accepted", "contact.declined", "contact.blocked", "contact.request.expired")
        val TOPICS = PEER_FACT_TOPICS.toList() + REQUEST_TOPICS
    }
}

private fun parseContactRequestStatus(raw: String): ContactRequestStatus = when (raw) {
    "pending" -> ContactRequestStatus.PENDING
    "accepted" -> ContactRequestStatus.ACCEPTED
    "declined" -> ContactRequestStatus.DECLINED
    "blocked" -> ContactRequestStatus.BLOCKED
    "expired" -> ContactRequestStatus.EXPIRED
    else -> ContactRequestStatus.UNKNOWN
}

private fun ContactSummary.matches(query: String) =
    query.isBlank() || name?.contains(query, ignoreCase = true) == true || principal.contains(query, ignoreCase = true)

private fun ContactRequestSummary.matches(query: String) =
    query.isBlank() || name?.contains(query, ignoreCase = true) == true || principal.contains(query, ignoreCase = true)
