// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.ramflux.sdk.*

/** [decoding] runs snapshot decoding and projection, never the caller's (main) thread. */
internal class DefaultGroupDirectoryRepository(
    transport: RepositoryTransport,
    private val decoding: CoroutineDispatcher = Dispatchers.Default,
) : GroupDirectoryRepository {
    private val source = DefaultGroupsRepository(transport)
    private val accounts = DefaultAccountsRepository(transport)
    private data class Attempt(val id: String, val change: GroupChange, var result: ClientResult<GroupOutcome>?)
    private val journal = mutableMapOf<String, Attempt>()
    private val groupPages = SnapshotPager<GroupSummary>(PAGE)
    private val memberPages = SnapshotPager<GroupMember>(PAGE)
    private val requestPages = SnapshotPager<GroupRequest>(PAGE)

    override suspend fun groupPage(account: String, query: String, cursor: String?): ClientResult<WindowedPage<GroupSummary>> {
        if (!valid(account) || query.length > MAX_QUERY) return invalid()
        return groupPages.page("$account\u0000$query", cursor) {
            filtered(list(account)) { query.isBlank() || it.name?.contains(query, true) == true || it.id.contains(query, true) }
        }
    }

    override suspend fun memberPage(account: String, group: String, query: String, cursor: String?): ClientResult<WindowedPage<GroupMember>> {
        if (!valid(account) || !valid(group) || query.length > MAX_QUERY) return invalid()
        return memberPages.page("$account\u0000$group\u0000$query", cursor) {
            filtered(roster(account, group)) {
                query.isBlank() || it.principal.contains(query, true) || it.device.contains(query, true) || it.name?.contains(query, true) == true
            }
        }
    }

    /** `group.invitations.list` is gone from the MLS core; joining by invite link arrives with batch GROUP-MLS-UI. */
    override suspend fun invitationPage(account: String, cursor: String?): ClientResult<WindowedPage<GroupInvitation>> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    override suspend fun requestPage(account: String, group: String, cursor: String?): ClientResult<WindowedPage<GroupRequest>> {
        if (!valid(account) || !valid(group)) return invalid()
        return requestPages.page("$account\u0000$group", cursor) { requests(account, group) }
    }

    private suspend fun <T> filtered(rows: ClientResult<List<T>>, keep: (T) -> Boolean): ClientResult<List<T>> = when (rows) {
        is ClientResult.Ready -> ClientResult.Ready(withContext(decoding) { rows.value.filter(keep) })
        else -> rows
    }
    private fun valid(value: String) = value.isNotBlank() && value.length <= 4096
    override fun pending(account: String) = synchronized(journal) { journal[account]?.takeIf {
        it.result == null || (it.result as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN
    }?.let { PendingGroupOperation(it.id, it.change) } }

    /**
     * Follows the SDK's cursor through every page of one paged list (at most [GroupMetadataReader.MAX_ROWS] rows), so the
     * screen's window pages read one consistent snapshot. A cursor that repeats ends the read as invalid.
     */
    private suspend fun <T, R> pages(
        call: suspend (String?) -> CoreResult<SecretReply>,
        reader: suspend (SecretReply) -> CoreResult<GroupPageDisplay<T>>,
        map: (T) -> R,
    ): ClientResult<List<R>> {
        val rows = ArrayList<R>()
        val seen = HashSet<String>()
        var cursor: String? = null
        while (true) {
            val page = decoded(call(cursor), reader) { it }
            if (page !is ClientResult.Ready) return page.failure()
            rows.addAll(withContext(decoding) { page.value.rows.map(map) })
            val next = page.value.cursor ?: return ClientResult.Ready(rows)
            if (!seen.add(next) || rows.size >= GroupMetadataReader.MAX_ROWS) return if (rows.size >= GroupMetadataReader.MAX_ROWS) ClientResult.Ready(rows) else invalid()
            cursor = next
        }
    }
    private fun paged(cursor: String?, extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        extra(); put("limit", SDK_PAGE); cursor?.let { put("cursor", it) }
    }

    override suspend fun list(account: String): ClientResult<List<GroupSummary>> =
        pages({ source.list(RepositoryContext(account), paged(it)) }, { GroupMetadataReader.list(it, decoding) }) { it.appGroup() }

    private suspend fun roster(account: String, group: String): ClientResult<List<GroupMember>> =
        pages({ source.members(RepositoryContext(account), paged(it) { put("group_id", group) }) }, { GroupMetadataReader.members(it, decoding) }) { row ->
            GroupMember(row.anchor, row.anchor, row.devices.firstOrNull() ?: row.anchor, row.role.appRole(), true, row.display, row.ai, row.me)
        }

    override suspend fun detail(account: String, group: String): ClientResult<GroupDetail> {
        val authority = authority(account)
        if (authority !is ClientResult.Ready) return authority.failure()
        val info = decoded(source.info(RepositoryContext(account), buildJsonObject { put("group_id", group) }), GroupMetadataReader::info) {
            require(it.id == group); it
        }
        if (info !is ClientResult.Ready) return info.failure()
        val members = roster(account, group)
        if (members !is ClientResult.Ready) return members.failure()
        // The own row is the roster row the SDK marks as this account; its anchor and device stand for the own identity.
        val me = members.value.firstOrNull { it.me }
        val own = GroupAuthority(me?.principal ?: authority.value.principal, me?.root ?: authority.value.root, me?.device ?: authority.value.device,
            authority.value.authorized && me != null)
        return ClientResult.Ready(GroupDetail(info.value.appGroup(), members.value, own))
    }

    private suspend fun authority(account: String): ClientResult<GroupAuthority> = decoded(accounts.accountStatus(RepositoryContext(account), buildJsonObject {}), GroupMetadataReader::authority) {
        require(it.account == account)
        GroupAuthority(it.principal, it.root, it.device, it.authorized)
    }

    /** Group invitations held for consent do not exist for MLS groups (`group.invitations.list` was removed). */
    override suspend fun invitations(account: String): ClientResult<List<GroupInvitation>> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    override suspend fun requests(account: String, group: String): ClientResult<List<GroupRequest>> =
        pages({ source.requestsList(RepositoryContext(account), paged(it) { put("group_id", group) }) }, { GroupMetadataReader.requests(it, decoding) }) { row ->
            GroupRequest(row.id, group, "pending", true, row.expires)
        }

    /**
     * An MLS group has no separate conversation: its timeline is `group.history` of the group id, so the chat opens the
     * group id once `group.info` confirms this account holds the group.
     */
    override suspend fun conversation(account: String, group: String): ClientResult<String> =
        decoded(source.info(RepositoryContext(account), buildJsonObject { put("group_id", group) }), GroupMetadataReader::info) {
            require(it.id == group); it.id
        }

    /**
     * Group events of the MLS core arrive as `group.event` on every account subscription (`docs/mls_sdk_methods.md`,
     * section 8); `conversation.changed` follows the conversation rows.
     */
    override fun updates(account: String): Flow<ClientResult<Unit>> = source.updates(SubscriptionFilter(account, buildJsonObject {
        put("topics", buildJsonArray { GROUP_TOPICS.forEach { add(it) } })
    })).map { update ->
        when(update) {
            is CoreUpdate.Events -> { update.body.close(); ClientResult.Ready(Unit) }
            is CoreUpdate.Failure -> ClientResult.Failed(update.error.appProblem())
            // The shared event hub has already reset the native queue: reload the snapshot.
            is CoreUpdate.Terminal -> if (update.kind == "resync_required") ClientResult.Ready(Unit)
                else ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE))
        }
    }

    override suspend fun mutate(account: String, change: GroupChange, operationId: String): ClientResult<GroupOutcome> {
        if (account.isBlank() || account.length > 4096 || change.group.isBlank() || change.group.length > 4096 ||
            !Regex("[a-z0-9-]{1,128}").matches(operationId)) return invalid()
        // Renaming, adding a contact and answering an invitation used methods the MLS core removed; their replacements
        // (`group.settings.set`, invite links, `group.join`) arrive with batch GROUP-MLS-UI.
        if (change.operation in UNAVAILABLE_OPERATIONS) return ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
        val previous = synchronized(journal) { journal[account] }
        if (previous != null && previous.id == operationId) {
            if (previous.change != change) return invalid()
            return previous.result ?: unknown()
        }
        if (pending(account) != null) return unknown()
        if (change.operation == GroupOperation.CREATE && (change.name.isBlank() || change.name.toByteArray().size > 512)) return invalid()
        val fields = linkedMapOf<String, String>()
        var deadline = 0L
        when(change.operation) {
            GroupOperation.CREATE -> {
                val own = authority(account)
                if (own !is ClientResult.Ready) return own.failure()
                if (!own.value.authorized) return denied()
                fields["name"] = change.name
            }
            GroupOperation.LEAVE -> {
                // Any member but the owner leaves (`group.leave`); the owner is refused with owner_must_transfer.
                val current = detail(account, change.group)
                if (current !is ClientResult.Ready) return current.failure()
                if (!current.value.canLeave) return denied()
                fields["group_id"] = change.group
            }
            GroupOperation.ROLE, GroupOperation.REMOVE -> {
                val current = detail(account, change.group)
                if (current !is ClientResult.Ready) return current.failure()
                val detail = current.value
                if (!detail.canManage) return denied()
                val member = change.member ?: return invalid()
                if (member !in detail.roster || !detail.canChange(member)) return denied()
                fields["group_id"] = change.group
                fields["anchor"] = requireNotNull(member.root)
                if (change.operation == GroupOperation.ROLE) {
                    if (change.role !in setOf(GroupRole.ADMIN, GroupRole.MEMBER)) return invalid()
                    fields["role"] = if (change.role == GroupRole.ADMIN) "admin" else "member"
                    // `group.role.set` needs an absolute deadline within 30 seconds of the first submission.
                    deadline = System.currentTimeMillis() + ROLE_DEADLINE_MS
                }
            }
            else -> return invalid()
        }
        val attempt = Attempt(operationId, change, null)
        val reserved = synchronized(journal) {
            if (pending(account) != null) false else if (journal.size >= 32 && account !in journal) false
            else { journal[account] = attempt; true }
        }
        if (!reserved) return unknown()
        try {
            val body = SecretBody.fields {
                fields.forEach { (key, value) -> publicText(key, value) }
                if (change.operation == GroupOperation.CREATE) { publicUnsigned("tier", 1000u); publicFlag("approval", false) }
            }
            val context = RepositoryContext(account, operationId, deadline)
            val result = when(change.operation) {
                GroupOperation.CREATE -> decoded(source.create(context, body), GroupMetadataReader::created) {
                    // The chat of an MLS group is the group itself.
                    GroupOutcome(it.group, false, false, null, it.group)
                }
                else -> {
                    val reply = when(change.operation) {
                        GroupOperation.REMOVE -> source.memberRemove(context, body)
                        GroupOperation.ROLE -> source.roleSet(context, body)
                        else -> source.leave(context, body)
                    }
                    decoded(reply, { GroupMetadataReader.outcome(it, change.group) }) { GroupOutcome(it.group, it.waiting, false, null) }
                }
            }
            synchronized(journal) { attempt.result = result }
            return result
        } catch (cancelled: CancellationException) {
            synchronized(journal) { attempt.result = unknown() }
            throw cancelled
        } catch (_: Exception) {
            val result = unknown(); synchronized(journal) { attempt.result = result }; return result
        }
    }
    private fun GroupDisplay.appGroup() = GroupSummary(id, name, logSeq, members)
    private fun String.appRole() = when(this) { "owner" -> GroupRole.OWNER; "admin" -> GroupRole.ADMIN; "member" -> GroupRole.MEMBER; "bot" -> GroupRole.BOT; else -> GroupRole.UNKNOWN }
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    private fun denied() = ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
    private fun unknown() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
    private fun <T> ClientResult<T>.failure(): ClientResult<Nothing> = when(this) {
        is ClientResult.Failed -> this; is ClientResult.Unavailable -> this; is ClientResult.Ready -> invalid()
    }
    private suspend fun <T,R> decoded(reply: CoreResult<SecretReply>, reader: suspend (SecretReply) -> CoreResult<T>, map: (T) -> R): ClientResult<R> = when(reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
        is CoreResult.Success -> when(val result = reader(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            // Projection of a several-thousand-row snapshot stays off the caller's (main) thread.
            is CoreResult.Success -> try { ClientResult.Ready(withContext(decoding) { map(result.value) }) } catch (_: Exception) { invalid() }
        }
    }
}

private const val PAGE = 100
private const val MAX_QUERY = 256

/** Rows per SDK page request (the SDK default is 50 and its maximum 200). */
private const val SDK_PAGE = 200
private const val ROLE_DEADLINE_MS = 25_000L
private val UNAVAILABLE_OPERATIONS = setOf(GroupOperation.RENAME, GroupOperation.ADD, GroupOperation.ACCEPT, GroupOperation.DECLINE)

/** `group.event` (MLS core) carries every group change; it is delivered whether or not it is listed. */
internal val GROUP_TOPICS = listOf("group.event", "conversation.changed")
