// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlinx.coroutines.CancellationException
import org.ramflux.sdk.*

/** Account-scoped, process-lifetime journal retains uncertain identities across feature recreation. */
internal class ContactCommandAdapter(transport: RepositoryTransport) {
    private val source = DefaultContactsRepository(transport)
    private val usernames = DefaultUsernamesRepository(transport)
    private val homeProfile = HomeNodeProfileRefresher(transport)
    private val presence = PresenceProofMinter(transport)
    private val journal = mutableMapOf<Pair<String, String>, Pair<ContactCommand, ContactAttemptPhase>>()
    fun attempts(account: String): List<ContactAttempt> = synchronized(journal) {
        journal.values.filter { it.first.account == account }.map { (command, phase) ->
            ContactAttempt(command.operationId, command.operation, command.target, phase)
        }
    }
    suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> {
        if (!confirmed) return ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
        val card = command.operation == ContactOperation.ADD &&
            (command.target.startsWith("ramflux-card:") || command.target.startsWith("ramflux://contact/"))
        val maxTarget = if (card) MAX_CARD_LENGTH else MAX_TARGET_LENGTH
        if (command.account.isBlank() || command.account.length > MAX_TARGET_LENGTH || command.target.isBlank() ||
            command.target.length > maxTarget || !Regex("[a-z0-9-]{1,128}").matches(command.operationId)
        ) {
            return failed(1, ClientOutcome.NONE)
        }
        if (command.operation !in SUPPORTED) {
            return ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
        }
        if (
            (command.operation == ContactOperation.BLOCK ||
                command.operation == ContactOperation.BLOCK_CONTACT ||
                command.operation == ContactOperation.REMOVE ||
                command.operation == ContactOperation.ADD) &&
            (NotepadSpec.isNotepadId(command.target) ||
                command.target == command.account ||
                NotepadSpec.isNotepadId(command.principal) ||
                command.principal == command.account)
        ) {
            return ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "InvalidTarget",
                    check = "InvalidTarget",
                ),
            )
        }
        val key = command.account to command.operationId
        val prior = synchronized(journal) { journal[key] }
        if (prior != null) {
            if (prior.first != command) return failed(1, ClientOutcome.NONE)
            return when(prior.second) {
                ContactAttemptPhase.CONFIRMED -> ClientResult.Ready(Unit)
                ContactAttemptPhase.REFUSED -> failed(12, ClientOutcome.REFUSED)
                ContactAttemptPhase.FAILED -> failed(16, ClientOutcome.NONE)
                ContactAttemptPhase.UNKNOWN -> failed(18, ClientOutcome.UNKNOWN)
            }
        }
        val reserved = synchronized(journal) {
            if (journal.size >= 64) {
                journal.entries.firstOrNull { it.value.second != ContactAttemptPhase.UNKNOWN }?.key?.let { journal.remove(it) }
            }
            val existing = journal[key]
            when {
                existing != null -> false
                journal.values.any {
                    it.first.account == command.account && it.first.target == command.target && it.second == ContactAttemptPhase.UNKNOWN
                } -> false
                journal.size >= 64 -> false
                else -> { journal[key] = command to ContactAttemptPhase.UNKNOWN; true }
            }
        }
        if (!reserved) return failed(18, ClientOutcome.NONE)
        val context = RepositoryContext(command.account, command.operationId)
        // "@name" adds through the username directory (`username.contact.add`, admitted on phones since OPEN-USERNAME-ABI-01).
        val username = command.operation == ContactOperation.ADD && command.target.startsWith("@")
        val field = when (command.operation) {
            ContactOperation.ADD -> if (card) "card" else "principal_id"
            ContactOperation.REMOVE, ContactOperation.BLOCK_CONTACT, ContactOperation.UNBLOCK -> "link_id"
            else -> "request_id"
        }
        fun buildBody(presenceProof: String? = null): SecretBody = when (command.operation) {
            // "me" is the reference caller's default scope (`apps/rf/src/cli/contact.rs`).
            ContactOperation.REMOVE -> SecretBody.fields {
                publicText(field, command.target)
                publicText("scope", "me")
                if (presenceProof != null) publicText("presence_proof", presenceProof)
            }
            ContactOperation.ADD if username -> SecretBody.fields { publicText("name", command.target.removePrefix("@")) }
            else -> SecretBody.fields {
                publicText(field, command.target)
                if (presenceProof != null) publicText("presence_proof", presenceProof)
            }
        }
        var activeBody: SecretBody? = try {
            buildBody()
        } catch (_: Exception) {
            synchronized(journal) { journal[key] = command to ContactAttemptPhase.FAILED }
            return failed(1, ClientOutcome.NONE)
        }
        suspend fun executeDecisionOrLink(call: suspend (SecretBody) -> CoreResult<SecretReply>): CoreResult<SecretReply> {
            val first = call(requireNotNull(activeBody))
            if (first !is CoreResult.Failure || !presence.isPresenceRequired(first)) return first
            val minted = presence.mint(command.account, command.target)
            if (minted !is CoreResult.Success) return first
            activeBody?.close()
            val retryBody = buildBody(minted.value).also { activeBody = it }
            return call(retryBody)
        }
        try {
            val result = when (command.operation) {
                ContactOperation.ADD -> {
                    var firstAttempt = true
                    homeProfile.executeWithStaleRetry(command.account) {
                        val callBody = if (firstAttempt) {
                            firstAttempt = false
                            requireNotNull(activeBody)
                        } else {
                            activeBody?.close()
                            buildBody().also { activeBody = it }
                        }
                        if (username) usernames.contactAdd(context, callBody) else source.add(context, callBody)
                    }
                }
                ContactOperation.ACCEPT -> executeDecisionOrLink { source.accept(context, it) }
                ContactOperation.DECLINE -> executeDecisionOrLink { source.decline(context, it) }
                ContactOperation.BLOCK, ContactOperation.BLOCK_CONTACT -> executeDecisionOrLink { source.block(context, it) }
                ContactOperation.REMOVE -> executeDecisionOrLink { source.remove(context, it) }
                ContactOperation.UNBLOCK -> executeDecisionOrLink { source.unblock(context, it) }
                else -> { activeBody?.close(); return failed(1, ClientOutcome.NONE) }
            }
            val decoded = when (result) {
                is CoreResult.Failure -> result
                is CoreResult.Success -> when (command.operation) {
                    ContactOperation.ADD -> if (username) {
                        result.value.close()
                        CoreResult.Success(Unit)
                    } else {
                        ContactCompletionMetadataReader.added(result.value, if (card) null else command.target)
                    }
                    ContactOperation.REMOVE -> ContactCompletionMetadataReader.link(result.value, command.target, null)
                    ContactOperation.BLOCK_CONTACT -> ContactCompletionMetadataReader.link(result.value, command.target, true)
                    ContactOperation.UNBLOCK -> ContactCompletionMetadataReader.link(result.value, command.target, false)
                    else -> ContactCompletionMetadataReader.decision(result.value, command.target, command.principal, when(command.operation) {
                        ContactOperation.ACCEPT -> "accepted"
                        ContactOperation.DECLINE -> "declined"
                        else -> "blocked"
                    })
                }
            }
            val outcome = when (decoded) {
                is CoreResult.Success -> ClientResult.Ready(Unit)
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
            }
            synchronized(journal) { journal[key] = command to when(outcome) {
                is ClientResult.Ready -> ContactAttemptPhase.CONFIRMED
                is ClientResult.Unavailable -> ContactAttemptPhase.FAILED
                is ClientResult.Failed -> when(outcome.problem.outcome) {
                    ClientOutcome.UNKNOWN -> ContactAttemptPhase.UNKNOWN
                    ClientOutcome.REFUSED -> ContactAttemptPhase.REFUSED
                    ClientOutcome.NONE -> ContactAttemptPhase.FAILED
                }
            } }
            return outcome
        } catch (cancelled: CancellationException) {
            synchronized(journal) { journal[key] = command to ContactAttemptPhase.UNKNOWN }
            throw cancelled
        } finally { activeBody?.close() }
    }
    companion object {
        const val MAX_TARGET_LENGTH = 4096
        const val MAX_CARD_LENGTH = 64 * 1024
        val SUPPORTED = setOf(
            ContactOperation.ADD, ContactOperation.ACCEPT, ContactOperation.DECLINE, ContactOperation.BLOCK,
            ContactOperation.REMOVE, ContactOperation.BLOCK_CONTACT, ContactOperation.UNBLOCK
        )
    }
    private fun failed(code: Int, outcome: ClientOutcome) = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, code, outcome))
}
