// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.*
import org.ramflux.sdk.*

internal class DefaultConversationDirectoryRepository(
    private val transport: RepositoryTransport,
    private val contacts: ContactDirectoryRepository = DefaultContactDirectoryRepository(transport),
    agents: AgentDirectoryRepository? = null,
    identities: IdentityDirectoryRepository? = null,
    private val directory: PeerDirectory = PeerDirectory(contacts, agents = agents, identities = identities),
    private val mlsRepository: MlsGroupRepository? = null,
    private val hasMethod: (String) -> Boolean = { SdkMethodPolicy.methods.containsKey(it) },
) : ConversationDirectoryRepository {
    private val source = DefaultConversationsRepository(transport)
    private val groups = DefaultGroupsRepository(transport)
    private val localReloads = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 32)
    internal var onConversationMutated: ((account: String, conversation: String) -> Unit)? = null

    fun notifyLocalReadCommitted(account: String) {
        if (account.isNotBlank()) {
            localReloads.tryEmit(account)
        }
    }
    override suspend fun page(account: String, cursor: String?): ClientResult<ConversationPage> {
        if (account.isBlank() || account.length > 4096 || (cursor?.length ?: 0) > 8192) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val body = buildJsonObject { put("limit", PAGE); cursor?.let { put("cursor", it) } }
        return when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> when (val decoded = ConversationDirectoryMetadataReader.read(result.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> {
                    val visible = decoded.value.rows.filter { !it.archived && !it.hidden }
                    // Names come from the SDK; the AI marker of direct peers from one contact lookup per page.
                    val wanted = visible.filter { it.isDirect() }.flatMapTo(HashSet()) { it.directPeerKeys(account) }
                    val peers = directory.peers(account, wanted)
                    val dmRows = visible.map { it.summary(peers, account) }
                    val merged = if (cursor == null) mergeMlsGroups(account, dmRows, archivedWanted = false) else dmRows
                    ClientResult.Ready(ConversationPage(merged, decoded.value.nextCursor))
                }
            }
        }
    }

    override suspend fun archivedPage(account: String, cursor: String?): ClientResult<ConversationPage> {
        if (account.isBlank() || account.length > 4096 || (cursor?.length ?: 0) > 8192) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val archivedEntries = ArrayList<ConversationDirectoryEntry>()
        var nextCursor = cursor
        val seenCursors = HashSet<String>()
        var pagesScanned = 0
        while (pagesScanned < MAX_ARCHIVED_SCAN_PAGES) {
            pagesScanned++
            val body = buildJsonObject { put("limit", PAGE); nextCursor?.let { put("cursor", it) } }
            val page = when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> when (val decoded = ConversationDirectoryMetadataReader.read(result.value)) {
                    is CoreResult.Failure -> return ClientResult.Failed(decoded.error.appProblem())
                    is CoreResult.Success -> decoded.value
                }
            }
            archivedEntries += page.rows.filter { it.archived && !it.hidden }
            val candidate = page.nextCursor
            if (candidate == null || candidate.length > 8192 || !seenCursors.add(candidate) || archivedEntries.isNotEmpty()) {
                nextCursor = candidate?.takeIf { candidate.length <= 8192 }
                break
            }
            nextCursor = candidate
        }
        val wanted = archivedEntries.filter { it.isDirect() }.flatMapTo(HashSet()) { it.directPeerKeys(account) }
        val peers = directory.peers(account, wanted)
        val dmRows = archivedEntries.map { it.summary(peers, account) }
        val merged = if (cursor == null) mergeMlsGroups(account, dmRows, archivedWanted = true) else dmRows
        return ClientResult.Ready(ConversationPage(merged, nextCursor))
    }

    override suspend fun setArchived(
        account: String,
        conversation: String,
        archived: Boolean,
        groupId: String?,
    ): ClientResult<Unit> {
        if (account.isBlank() || account.length > 4096 || conversation.isBlank() || conversation.length > 4096) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val resolvedGroup = resolveGroupId(conversation, groupId)
        val res = if (resolvedGroup != null) {
            val mls = mlsRepository
            if (mls != null) {
                mls.setArchived(account, resolvedGroup, archived)
            } else {
                val body = buildJsonObject {
                    put("group_id", resolvedGroup)
                    put("archived", archived)
                }
                dispatchOptional(groups, GROUP_ARCHIVE_METHOD, "group", account, body)
            }
        } else {
            val body = buildJsonObject {
                put("conversation_id", conversation)
                put("archived", archived)
            }
            dispatchOptional(source, CONVERSATION_ARCHIVE_METHOD, "conversation", account, body)
        }
        if (res is ClientResult.Ready) {
            onConversationMutated?.invoke(account, conversation)
            notifyLocalReadCommitted(account)
        }
        return res
    }

    override suspend fun setHidden(
        account: String,
        conversation: String,
        hidden: Boolean,
        groupId: String?,
    ): ClientResult<Unit> {
        if (account.isBlank() || account.length > 4096 || conversation.isBlank() || conversation.length > 4096) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val resolvedGroup = resolveGroupId(conversation, groupId)
        val res = if (resolvedGroup != null) {
            val mls = mlsRepository
            if (mls != null) {
                mls.setHidden(account, resolvedGroup, hidden)
            } else {
                val body = buildJsonObject {
                    put("group_id", resolvedGroup)
                    put("hidden", hidden)
                }
                dispatchOptional(groups, GROUP_HIDE_METHOD, "group", account, body)
            }
        } else {
            val body = buildJsonObject {
                put("conversation_id", conversation)
                put("hidden", hidden)
            }
            dispatchOptional(source, CONVERSATION_HIDE_METHOD, "conversation", account, body)
        }
        if (res is ClientResult.Ready) {
            onConversationMutated?.invoke(account, conversation)
            notifyLocalReadCommitted(account)
        }
        return res
    }

    override suspend fun purge(
        account: String,
        conversation: String,
        groupId: String?,
    ): ClientResult<Unit> {
        if (account.isBlank() || account.length > 4096 || conversation.isBlank() || conversation.length > 4096) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val resolvedGroup = resolveGroupId(conversation, groupId)
        val res = if (resolvedGroup != null) {
            val mls = mlsRepository
            if (mls != null) {
                mls.purgeGroup(account, resolvedGroup)
            } else {
                val body = buildJsonObject { put("group_id", resolvedGroup) }
                dispatchOptional(groups, GROUP_PURGE_METHOD, "group", account, body)
            }
        } else {
            val body = buildJsonObject { put("conversation_id", conversation) }
            dispatchOptional(source, CONVERSATION_PURGE_METHOD, "conversation", account, body)
        }
        if (res is ClientResult.Ready) {
            onConversationMutated?.invoke(account, conversation)
            notifyLocalReadCommitted(account)
        }
        return res
    }

    private suspend fun dispatchOptional(
        repo: SdkRepository,
        method: String,
        sdkApi: String,
        account: String,
        body: JsonObject,
    ): ClientResult<Unit> {
        val rpc = repo.executeOptionalClassified(
            method = method,
            sdkApi = sdkApi,
            context = RepositoryContext(account, UUID.randomUUID().toString()),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> ClientResult.Failed(rpc.error.appProblem())
        }
    }

    private fun resolveGroupId(conversation: String, groupId: String?): String? = when {
        !groupId.isNullOrBlank() -> groupId.removePrefix(MLS_PREFIX)
        conversation.startsWith(MLS_PREFIX) -> conversation.removePrefix(MLS_PREFIX).takeIf { it.isNotBlank() }
        else -> null
    }

    /**
     * Merges MLS groups (`group.list`) into the first page of the conversation list (or archived list), sorted by `last_activity_at` desc.
     * MLS groups do not appear in `conversation.directory` (A4). A failed/unavailable group read leaves DM rows intact.
     */
    private suspend fun mergeMlsGroups(
        account: String,
        dmRows: List<ConversationSummary>,
        archivedWanted: Boolean,
    ): List<ConversationSummary> {
        val reply = groups.list(RepositoryContext(account), buildJsonObject { put("limit", MLS_GROUP_LIMIT) }) as? CoreResult.Success
            ?: return dmRows
        val page = (MlsGroupMetadataReader.list(reply.value) as? CoreResult.Success)?.value ?: return dmRows
        if (page.groups.isEmpty()) return dmRows
        val existing = dmRows.mapTo(HashSet()) { it.id }
        val groupRows = page.groups
            .filter { !it.hidden && it.archived == archivedWanted && it.groupId !in existing }
            .map { g ->
                ConversationSummary(
                    id = g.groupId,
                    title = g.name.ifBlank { g.groupId },
                    unread = g.unread.toULong(),
                    archived = g.archived,
                    isUnread = g.unread > 0L,
                    lastActivity = g.lastActivityAt?.takeIf { it > 0L }?.let(::normalizeEpochSeconds)?.takeIf { it > 0L },
                    muted = g.push == MlsPush.NONE,
                    group = true,
                    groupId = g.groupId,
                    preview = g.groupPreview(),
                    unreadMentions = g.unreadMentions,
                    dissolved = g.state == "dissolved",
                    readLogSeq = g.readLogSeq,
                    lastLogSeq = g.lastLogSeq,
                    hidden = g.hidden
                )
            }
        return (dmRows + groupRows).sortedWith(compareByDescending<ConversationSummary> { it.lastActivity ?: Long.MIN_VALUE }.thenBy { it.id })
    }

    private fun MlsGroupInfoMetadata.groupPreview(): ConversationPreview {
        val last = lastPost ?: return ConversationPreview.None
        val author = last.author?.display?.takeIf { it.isNotBlank() }
        if (last.voiceNote) {
            val dur = VoiceNoteSpec.resolvePreviewDuration(last.durationMs, last.durationText)
            return ConversationPreview.VoiceNote(durationText = dur, durationMs = last.durationMs, author = author)
        }
        val snippet = last.snippet?.takeIf { it.isNotBlank() && !MlsGroupDeepLink.startsWithJoinLink(it) }
        if (snippet == null) {
            return if (last.kind == MlsPostKind.ATTACHMENT) ConversationPreview.Attachment else ConversationPreview.None
        }
        return ConversationPreview.Text(if (author != null) "$author: $snippet" else snippet)
    }

    override suspend fun pendingRequests(account: String): ClientResult<Int> = when (val listed = contacts.requests(account)) {
        is ClientResult.Ready -> ClientResult.Ready(
            listed.value.count { it.direction == RequestDirection.INBOUND && it.status == ContactRequestStatus.PENDING }
        )
        is ClientResult.Failed -> listed
        is ClientResult.Unavailable -> listed
    }

    override fun changes(account: String): Flow<ClientResult<ConversationChange>> {
        if (account.isBlank() || account.length > 4096) {
            return flow {
                emit(ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE)))
            }
        }
        val filter = SubscriptionFilter(account, buildJsonObject { put("topics", buildJsonArray { TOPICS.forEach { add(it) } }) })
        val busUpdates = flow {
            transport.updates(filter).collect { update ->
                when (update) {
                    is CoreUpdate.Events -> emit(
                        ClientResult.Ready(named(account, change(ConversationDirectoryMetadataReader.change(update.body), account)))
                    )
                    is CoreUpdate.Failure -> emit(ClientResult.Failed(update.error.appProblem()))
                    // The shared event hub has already reset the native queue: reload the window.
                    is CoreUpdate.Terminal -> emit(
                        if (update.kind == "resync_required") {
                            ClientResult.Ready(ConversationChange.Reload)
                        } else {
                            ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE))
                        }
                    )
                }
            }
        }
        val localReadUpdates = flow {
            localReloads.collect { targetAccount ->
                if (targetAccount == account) {
                    emit(ClientResult.Ready(ConversationChange.Reload))
                }
            }
        }
        return merge(busUpdates, localReadUpdates)
    }

    /** The topic decides the change; the row is read by the bounded SDK reader, never as a JSON tree. */
    internal fun change(event: ConversationDirectoryEvent, account: String? = null): ConversationChange {
        if (event.topic in REQUEST_TOPICS) return ConversationChange.Requests
        val row = event.row ?: return ConversationChange.Reload
        if (row.hidden) return ConversationChange.Remove(row.id)
        synchronized(pendingPeers) {
            pendingPeers.remove(row.id)
            if (row.isDirect()) pendingPeers[row.id] = row.directPeerKeys(account)
        }
        return ConversationChange.Upsert(row.summary(emptyMap(), account), row.title != null || row.peerName != null)
    }

    /** Peer keys of the direct rows of recent events, read by [named]; bounded. */
    private val pendingPeers = object : LinkedHashMap<String, List<String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 64
    }

    /** A direct row from an event takes its peer's AI marker (and, without an SDK name, the contact name). */
    private suspend fun named(account: String, change: ConversationChange): ConversationChange {
        if (change is ConversationChange.Reload) {
            directory.invalidate()
            return change
        }
        val pending = change as? ConversationChange.Upsert ?: return change
        directory.invalidate()
        val keys = synchronized(pendingPeers) { pendingPeers[pending.row.id] } ?: return change
        val peers = directory.peers(account, keys.toSet())
        val peer = keys.firstNotNullOfOrNull { peers[it] } ?: return change
        val name = peer.name?.takeIf { pending.row.titleIsIdentifier }
        return ConversationChange.Upsert(
            pending.row.copy(
                title = name ?: pending.row.title,
                titleIsIdentifier = pending.row.titleIsIdentifier && name == null,
                ai = peer.ai,
                voiceCallCapable = pending.row.voiceCallCapable || peer.voiceCallCapable
            ),
            titled = pending.titled || name != null
        )
    }

    override suspend fun searchAvailability(): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit> =
        if (account.isNotBlank() && conversation.isNotBlank()) ClientResult.Ready(Unit)
        else ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))

    /** The SDK's title, else its name of the direct peer; a contact name only when the SDK has none; else a short id. */
    private fun ConversationDirectoryEntry.summary(peers: Map<String, Peer>, account: String? = null): ConversationSummary {
        val group = kind == "group"
        val known = directPeerKeys(account).firstNotNullOfOrNull { peers[it] }
        val sdkTitle = title?.takeIf { it.isNotBlank() } ?: peerName.takeIf { isDirect() }
        val named = if (sdkTitle == null) known?.name else null
        val identifier = sdkTitle == null && named == null && !group
        val shown = sdkTitle ?: named ?: if (identifier) PeerDirectory.shortIdentifier(peer, id) else id
        return ConversationSummary(
            id,
            shown,
            unread,
            archived,
            isUnread = unread > 0uL,
            lastActivity?.takeIf { it > 0L }?.let(::normalizeEpochSeconds)?.takeIf { it > 0L },
            muted,
            group,
            groupId.takeIf { group },
            titleIsIdentifier = identifier,
            ai = known?.ai == true,
            voiceCallCapable = peerVoiceCallCapable || known?.voiceCallCapable == true,
            peer = peer.takeIf { isDirect() },
            preview = preview(),
            hidden = hidden
        )
    }

    /** Text rows show their text, voice-note and attachment rows say so; system, unsupported, invite-link and empty rows have no preview line. */
    private fun ConversationDirectoryEntry.preview(): ConversationPreview {
        if (previewVoiceNote || previewKind == "voice_note") {
            val dur = VoiceNoteSpec.resolvePreviewDuration(previewDurationMs, previewDurationText)
            return ConversationPreview.VoiceNote(durationText = dur, durationMs = previewDurationMs)
        }
        return when (previewKind) {
            "text" -> previewText?.takeIf { it.isNotBlank() && !MlsGroupDeepLink.startsWithJoinLink(it) }
                ?.let { ConversationPreview.Text(it) } ?: ConversationPreview.None
            "attachment" -> ConversationPreview.Attachment
            else -> ConversationPreview.None
        }
    }

    companion object {
        const val PAGE = 100
        private const val MAX_ARCHIVED_SCAN_PAGES = 10
        private const val MLS_GROUP_LIMIT = 200
        private const val MLS_PREFIX = "mls:"
        private const val CONVERSATION_ARCHIVE_METHOD = "conversation.archive"
        private const val CONVERSATION_HIDE_METHOD = "conversation.hide"
        private const val CONVERSATION_PURGE_METHOD = "conversation.purge"
        private const val GROUP_ARCHIVE_METHOD = "group.archive"
        private const val GROUP_HIDE_METHOD = "group.hide"
        private const val GROUP_PURGE_METHOD = "group.purge"
        private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
        private const val MILLIS_PER_SECOND = 1_000L

        private fun normalizeEpochSeconds(value: Long): Long =
            if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

        /** Journal topics of the pinned SDK (`bus/journal/project.rs`): rows, new messages, MLS group events, peer/agent facts, and inbound requests. */
        private val REQUEST_TOPICS = setOf("contact.requested", "contact.accepted", "contact.declined", "contact.blocked", "contact.request.expired")
        val TOPICS = listOf(
            "conversation.changed",
            "contact.changed",
            "agent.changed",
            "identity.changed",
            "message.received",
            SendChanged.TOPIC,
            "group.event"
        ) + REQUEST_TOPICS
    }
}
