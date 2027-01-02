// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** [ai] is the SDK-verified AI marker: an agent is shown exactly like a person plus this marker. */
data class ContactSummary(
    val id: String,
    val principal: String,
    val name: String?,
    val verified: Boolean,
    val root: String? = null,
    val ai: Boolean = false,
    val requestState: ContactRequestStatus? = null,
    val requestId: String? = null,
    val voiceCallCapable: Boolean = false
) {
    /** True when Core returned a contact link whose outgoing contact request is still pending peer acceptance. */
    val requestPending: Boolean
        get() = requestState == ContactRequestStatus.PENDING

    override fun toString() = "ContactSummary(<redacted>)"
}
enum class RequestDirection { INBOUND, OUTBOUND }
enum class ContactRequestStatus { PENDING, ACCEPTED, DECLINED, BLOCKED, EXPIRED, UNKNOWN }
data class ContactRequestSummary(
    val id: String,
    val principal: String,
    val name: String?,
    val direction: RequestDirection,
    val status: ContactRequestStatus,
    val note: String?,
    val messageCount: ULong,
    val expiresAt: Long,
    val root: String? = null,
    val ai: Boolean = false,
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "ContactRequestSummary(<redacted>)"
}
/**
 * ACCEPT, DECLINE and BLOCK decide an inbound request (target: request id). REMOVE, BLOCK_CONTACT and UNBLOCK
 * act on a contact link (target: link id).
 */
enum class ContactOperation { ADD, ACCEPT, DECLINE, BLOCK, REPORT, REPLY, BATCH_DECLINE, REMOVE, BLOCK_CONTACT, UNBLOCK }

/** Which contact links a page lists. */
enum class ContactListScope { ACCEPTED, BLOCKED }

/** Which requests a page lists: pending inbound (the strangers area) or every outbound request (sent). */
enum class ContactRequestScope { STRANGERS, SENT }

/** One live change from the shared event subscription: reload the loaded window of that kind. */
enum class ContactChange { CONTACTS, REQUESTS, RELOAD }
interface ContactDirectoryRepository {
    /** Unpaged; for small pickers only. Lists read [contactPage]. */
    suspend fun contacts(account: String): ClientResult<List<ContactSummary>>
    suspend fun requests(account: String): ClientResult<List<ContactRequestSummary>>

    /**
     * A window page of contacts filtered by [query] (name or principal, case-insensitive). A null cursor starts a
     * new read; a page's cursors continue it in either direction.
     */
    suspend fun contactPage(account: String, scope: ContactListScope, query: String = "", cursor: String? = null): ClientResult<WindowedPage<ContactSummary>> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    suspend fun requestPage(account: String, scope: ContactRequestScope, query: String = "", cursor: String? = null): ClientResult<WindowedPage<ContactRequestSummary>> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Cached contact list for [account] and [scope] in memory for instant first-frame display, if available. */
    fun cachedContacts(account: String, scope: ContactListScope): List<ContactSummary>? = null

    /** Cached contact requests for [account] and [scope] in memory for instant first-frame display, if available. */
    fun cachedRequests(account: String, scope: ContactRequestScope): List<ContactRequestSummary>? = null

    /** The direct conversation with the contact whose identity root is [root] (see [DirectConversations]). */
    suspend fun conversation(account: String, root: String): ClientResult<String?> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * This account's own signed contact card (`contact.card.export`): [OwnContactCard.text] for pasting, and
     * [OwnContactCard.link] for a QR code. It names the home node, so a peer that adds the phone by this card
     * pins that node. Public values only.
     */
    suspend fun ownCard(account: String): ClientResult<OwnContactCard> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `username.resolve` for `@name`: what the directory publishes for it. A refusal names its typed code (`not_found`, ...). */
    suspend fun resolveUsername(account: String, name: String): ClientResult<org.ramflux.sdk.UsernameMatch> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `conversation.start` for an open `@name`: sends an unsolicited message and returns the conversation id if reported. */
    suspend fun startOpenConversation(account: String, name: String, text: String): ClientResult<String?> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `contact.requests.reply`: replies to an inbound contact request or open-message thread without accepting. */
    suspend fun replyContactRequest(account: String, requestId: String, text: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Live changes for [account]; collect while a contacts screen is visible. */
    fun changes(account: String): Flow<ClientResult<ContactChange>> = emptyFlow()
    suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit>
    fun attempts(account: String): List<ContactAttempt>
    /** Reports SDK support; does not execute or grant consent. */
    suspend fun availability(operation: ContactOperation): ClientResult<Unit>
}

/** Fallback repository for tests and previews that do not wire a contact directory. */
object UnavailableContactDirectory : ContactDirectoryRepository {
    private fun unavailable() = ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> = unavailable()
    override suspend fun requests(account: String): ClientResult<List<ContactRequestSummary>> = unavailable()
    override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = unavailable()
    override fun attempts(account: String): List<ContactAttempt> = emptyList()
    override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = unavailable()
}

data class ContactCommand(val account: String, val operationId: String, val operation: ContactOperation, val target: String, val principal: String) {
    override fun toString() = "ContactCommand(<redacted>)"
}
enum class ContactAttemptPhase { CONFIRMED, REFUSED, FAILED, UNKNOWN }
data class ContactAttempt(val operationId: String, val operation: ContactOperation, val target: String, val phase: ContactAttemptPhase) {
    override fun toString() = "ContactAttempt(<redacted>)"
}

/** A signed contact card: `ramflux-card:v3:...` text and the `ramflux://contact/v3/...` link (public). */
data class OwnContactCard(val text: String, val link: String) {
    override fun toString() = "OwnContactCard(<redacted>)"
}

