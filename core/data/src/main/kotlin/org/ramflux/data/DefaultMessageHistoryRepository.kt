// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ramflux.sdk.AgentProgress
import org.ramflux.sdk.CallHistoryEntry
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.HistoryErase
import org.ramflux.sdk.MessageDelivery
import org.ramflux.sdk.MessageHistoryEntry
import org.ramflux.sdk.MessageHistoryMetadataReader
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SendChanged
import org.ramflux.sdk.SendStatusMetadataReader
import org.ramflux.sdk.SubscriptionFilter
import org.ramflux.sdk.TimelineAttachment
import org.ramflux.sdk.VoiceTranscriptUpdated

/** Directory pages read at most to resolve titles for the storage screen. */
private const val TITLE_PAGES = 50

class DefaultMessageHistoryRepository internal constructor(
    private val transport: RepositoryTransport,
    private val retryScope: CoroutineScope?,
    private val directory: PeerDirectory,
    private val onReadCommitted: ((String) -> Unit)?,
    private val voicePlayedStore: LocalVoicePlayedStore,
    private val hasMethod: (String) -> Boolean
) : MessageHistoryRepository, AttachmentHost, AccountScopedStore, AccountActivityListener {
    constructor(
        transport: RepositoryTransport,
        retryScope: CoroutineScope? = null,
        contacts: ContactDirectoryRepository = DefaultContactDirectoryRepository(transport),
        agents: AgentDirectoryRepository? = null,
        identities: IdentityDirectoryRepository? = null,
        onReadCommitted: ((String) -> Unit)? = null,
        voicePlayedStore: LocalVoicePlayedStore = LocalVoicePlayedStore(),
        hasMethod: (String) -> Boolean = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
    ) : this(
        transport = transport,
        retryScope = retryScope,
        directory = PeerDirectory(contacts, agents = agents, identities = identities),
        onReadCommitted = onReadCommitted,
        voicePlayedStore = voicePlayedStore,
        hasMethod = hasMethod
    )

    constructor(client: org.ramflux.sdk.CoreClient) : this(SdkRepositoryTransport { client })
    private val source = DefaultConversationsRepository(transport)
    private val sends = linkedMapOf<String, Attempt<SendReceipt>>()
    private val recentSendChanges = linkedMapOf<String, SendChanged>()
    private val mutations = linkedMapOf<String, Attempt<Unit>>()
    private val devices = DefaultDeviceDirectoryRepository(transport)
    private val readers = HashMap<String, String>()
    private data class CachedHeader(val header: ConversationHeader, val cachedAtMs: Long)
    private val headerCache = LinkedHashMap<Pair<String, String>, CachedHeader>(64, 0.75f, true)
    private val pageCache = LinkedHashMap<Pair<String, String>, TimelinePage>(16, 0.75f, true)
    private data class PendingReadTarget(val message: String, val reader: String?)
    private val pendingReadTargets = LinkedHashMap<Pair<String, String>, PendingReadTarget>(64, 0.75f, true)
    private val pendingReadJobs = HashMap<Pair<String, String>, Job>()
    internal var clock: () -> Long = System::currentTimeMillis

    override fun repositoryTransport(): RepositoryTransport = transport

    override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> =
        when (val result = page(account, conversation, null)) {
            is ClientResult.Ready -> ClientResult.Ready(result.value.rows)
            is ClientResult.Failed -> result
            is ClientResult.Unavailable -> result
        }

    override suspend fun page(account: String, conversation: String, before: String?): ClientResult<TimelinePage> {
        if (!identity(account) || !identity(conversation)) return invalid()
        val cursor = before?.let {
            if (it.length > 8192) return invalid()
            try {
                Json.parseToJsonElement(it) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return invalid()
        }
        val body = buildJsonObject {
            put("conversation_id", conversation)
            put("read_model", true)
            put("limit", PAGE)
            cursor?.let { put("before_order_key", it) }
        }
        val reply = when (val result = source.messageRead(RepositoryContext(account), body)) {
            is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> result.value
        }
        return when (val decoded = MessageHistoryMetadataReader.page(reply)) {
            is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
            is CoreResult.Success -> {
                val page = decoded.value
                if (page.rows.any { it.conversationId != conversation }) {
                    invalid()
                } else {
                    // Authors of other people's messages are named from the contact list (one read per page).
                    val roots = page.rows.mapNotNullTo(HashSet()) { (it as? MessageHistoryEntry)?.takeIf { row -> !row.own }?.senderRoot }
                    val peers = directory.peers(account, roots)
                    val timelinePage = TimelinePage(
                        page.rows.asReversed().map { summary(account, it, peers) },
                        page.nextBefore,
                        page.trailingPeerReadId,
                        page.allVisibleIncomingRead,
                        surfaceReactions = page.surfaceReactions.mapValues { (_, list) ->
                            list.map { MessageReaction(it.token, it.count, it.mine, it.actors) }
                        },
                        surfaceOwn = page.surfaceOwn,
                        tombstonedSurfaceMessageIds = page.tombstonedSurfaceMessageIds,
                    )
                    if (before == null) {
                        putCachedPage(account to conversation, timelinePage)
                    }
                    ClientResult.Ready(timelinePage)
                }
            }
        }
    }

    override suspend fun markRead(account: String, conversation: String, message: String): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation) || !identity(message)) return invalid()
        val reader = when (val device = localDevice(account)) {
            is ClientResult.Ready -> device.value
            is ClientResult.Failed -> {
                if (isTransientMarkReadProblem(device.problem)) {
                    scheduleBackgroundMarkReadRetry(account, conversation, message, reader = null)
                }
                return device
            }
            is ClientResult.Unavailable -> return device
        }
        return when (val result = dispatchReadReceipt(account, conversation, message, reader)) {
            is ClientResult.Failed -> {
                if (isTransientMarkReadProblem(result.problem)) {
                    scheduleBackgroundMarkReadRetry(account, conversation, message, reader)
                }
                result
            }
            is ClientResult.Ready -> {
                cancelPendingMarkRead(account to conversation)
                markCachedHeaderRead(account, conversation)
                onReadCommitted?.invoke(account)
                result
            }
            is ClientResult.Unavailable -> result
        }
    }

    override suspend fun markVoicePlayed(account: String, conversation: String, message: String): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation) || !identity(message)) return invalid()
        voicePlayedStore.markPlayed(account, conversation, message)
        val body = buildJsonObject {
            put("conversation_id", conversation)
            put("message_id", message)
        }
        val rpc = source.executeOptionalClassified(
            method = VOICE_PLAYED_METHOD,
            sdkApi = "account",
            context = RepositoryContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null, is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> if (rpc.error is CoreError.UnsupportedVersion) {
                ClientResult.Ready(Unit)
            } else {
                ClientResult.Failed(rpc.error.appProblem())
            }
        }
    }

    override suspend fun transcribeVoiceNote(
        account: String,
        conversation: String,
        message: String,
        uiLocale: String,
        languageHint: String,
        force: Boolean,
        operationId: String,
    ): ClientResult<VoiceTranscriptRecord> =
        transcribeVoiceNote(account, conversation, message, uiLocale, languageHint, force, operationId, null)

    override suspend fun transcribeVoiceNote(
        account: String,
        conversation: String,
        message: String,
        uiLocale: String,
        languageHint: String,
        force: Boolean,
        operationId: String,
        localAudioPath: String?,
    ): ClientResult<VoiceTranscriptRecord> {
        if (!identity(account) || !identity(conversation) || !identity(message) || !identity(operationId)) return invalid()
        val cleanHint = languageHint.trim().ifEmpty { "auto" }.take(32)
        val cleanLocale = uiLocale.trim().ifEmpty { "en" }.take(64)
        val safeAudioPath = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            VoiceCacheIntegrity.canonicalLocalAudioPath(localAudioPath)
        }
        val body = buildJsonObject {
            put("conversation_id", conversation)
            put("message_id", message)
            put("language_hint", cleanHint)
            put("ui_locale", cleanLocale)
            put("force", force)
            if (safeAudioPath != null) {
                put("local_audio_path", safeAudioPath)
            }
        }
        val rpc = source.executeOptionalClassifiedReply(
            method = CONVERSATION_TRANSCRIBE_VOICE_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account, operationId, deadlineUnixMs = clock() + TRANSCRIBE_DEADLINE_MS),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Failure -> if (rpc.error is CoreError.UnsupportedVersion) {
                ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            } else {
                ClientResult.Failed(rpc.error.appProblem())
            }
            is CoreResult.Success -> when (val decoded = MessageHistoryMetadataReader.voiceTranscript(rpc.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(decoded.value.toRecord())
            }
        }
    }

    fun clearPendingReads(account: String) {
        val jobsToCancel = ArrayList<Job>()
        synchronized(pendingReadTargets) {
            val keys = pendingReadTargets.keys.filter { it.first == account }
            for (key in keys) {
                pendingReadTargets.remove(key)
                pendingReadJobs.remove(key)?.let(jobsToCancel::add)
            }
            val orphanJobs = pendingReadJobs.keys.filter { it.first == account }
            for (key in orphanJobs) {
                pendingReadJobs.remove(key)?.let(jobsToCancel::add)
            }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private suspend fun dispatchReadReceipt(
        account: String,
        conversation: String,
        message: String,
        reader: String
    ): ClientResult<Unit> {
        val body = SecretBody.fields {
            publicText("conversation_id", conversation)
            publicText("message_id", message)
            publicText("reader_id", reader)
        }
        return when (val result = source.messageReceiptRead(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> {
                result.value.close()
                ClientResult.Ready(Unit)
            }
        }
    }

    private fun isTransientMarkReadProblem(problem: ClientProblem): Boolean = problem.isAccountCommandBackpressure ||
        problem.statusName == SendRefusals.NETWORKING_PENDING ||
        problem.check == SendRefusals.NETWORKING_PENDING ||
        problem.statusName == "Unavailable" ||
        problem.check == "Unavailable"

    private fun cancelPendingMarkRead(key: Pair<String, String>) {
        val job = synchronized(pendingReadTargets) {
            pendingReadTargets.remove(key)
            pendingReadJobs.remove(key)
        }
        job?.cancel()
    }

    private fun scheduleBackgroundMarkReadRetry(account: String, conversation: String, message: String, reader: String?) {
        val scope = retryScope ?: return
        val key = account to conversation
        synchronized(pendingReadTargets) {
            if (pendingReadTargets.size >= 64 && key !in pendingReadTargets) {
                val eldest = pendingReadTargets.keys.firstOrNull()
                if (eldest != null) {
                    pendingReadTargets.remove(eldest)
                    pendingReadJobs.remove(eldest)?.cancel()
                }
            }
            val effectiveReader = reader ?: pendingReadTargets[key]?.reader
            pendingReadTargets[key] = PendingReadTarget(message, effectiveReader)
            if (pendingReadJobs[key]?.isActive == true) return
            pendingReadJobs[key] = scope.launch {
                try {
                    for (delayMs in MARK_READ_REPO_RETRY_DELAYS_MS) {
                        delay(delayMs)
                        val target = synchronized(pendingReadTargets) { pendingReadTargets[key] } ?: return@launch
                        val resolvedReader = target.reader ?: when (val dev = localDevice(account)) {
                            is ClientResult.Ready -> dev.value.also { r ->
                                synchronized(pendingReadTargets) {
                                    val cur = pendingReadTargets[key]
                                    if (cur != null && cur.reader == null) {
                                        pendingReadTargets[key] = cur.copy(reader = r)
                                    }
                                }
                            }
                            is ClientResult.Failed -> if (isTransientMarkReadProblem(dev.problem)) continue else {
                                synchronized(pendingReadTargets) { pendingReadTargets.remove(key) }
                                return@launch
                            }
                            is ClientResult.Unavailable -> {
                                synchronized(pendingReadTargets) { pendingReadTargets.remove(key) }
                                return@launch
                            }
                        }
                        when (val retry = dispatchReadReceipt(account, conversation, target.message, resolvedReader)) {
                            is ClientResult.Ready -> {
                                val settled = synchronized(pendingReadTargets) {
                                    if (pendingReadTargets[key]?.message == target.message) {
                                        pendingReadTargets.remove(key)
                                        true
                                    } else {
                                        false
                                    }
                                }
                                markCachedHeaderRead(account, conversation)
                                onReadCommitted?.invoke(account)
                                if (settled) return@launch
                            }
                            is ClientResult.Failed -> {
                                if (!isTransientMarkReadProblem(retry.problem)) {
                                    synchronized(pendingReadTargets) {
                                        if (pendingReadTargets[key]?.message == target.message) {
                                            pendingReadTargets.remove(key)
                                        }
                                    }
                                    return@launch
                                }
                            }
                            is ClientResult.Unavailable -> {
                                synchronized(pendingReadTargets) { pendingReadTargets.remove(key) }
                                return@launch
                            }
                        }
                    }
                } finally {
                    synchronized(pendingReadTargets) { pendingReadJobs.remove(key) }
                }
            }
        }
    }

    private suspend fun localDevice(account: String): ClientResult<String> {
        synchronized(readers) { readers[account] }?.let { return ClientResult.Ready(it) }
        return when (val listed = devices.list(account)) {
            is ClientResult.Ready -> listed.value.firstOrNull { it.local }?.id?.let { id ->
                synchronized(readers) {
                    if (readers.size >= 8) readers.clear()
                    readers[account] = id
                }
                ClientResult.Ready(id)
            } ?: ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            is ClientResult.Failed -> listed
            is ClientResult.Unavailable -> listed
        }
    }

    private fun summary(
        account: String,
        row: org.ramflux.sdk.TimelineMetadata,
        peers: Map<String, Peer> = emptyMap(),
    ): TimelineSummary = when (row) {
        is MessageHistoryEntry -> {
            val isNotepad = NotepadSpec.isNotepadId(row.conversationId)
            val effectiveOwn = row.own || isNotepad
            val author = row.senderRoot?.takeIf { !effectiveOwn }?.let { peers[it] }
            val played = effectiveOwn || row.voicePlayed || voicePlayedStore.isPlayed(account, row.conversationId, row.id)
            val hydratedTranscript = if (row.deleted) null else row.voiceTranscript?.toRecord()
            MessageSummary(
                row.id, row.sender, effectiveOwn, row.deleted, row.text, row.createdAt, row.revision, row.edited,
                row.reactions.map { MessageReaction(it.token, it.count, it.mine, it.actors) },
                row.receipts.map { MessageReceipt(it.deviceId, it.state) },
                row.replyPreview, row.placeholder, row.service,
                if (row.deleted) emptyList() else row.attachments.map { attachment(row, it, played, hydratedTranscript) },
                senderName = author?.name, senderAi = author?.ai == true, serviceAction = row.serviceAction,
                hlcMs = row.hlcMs,
                voicePlayed = played,
                voiceTranscript = hydratedTranscript,
                sourceLabel = if (row.deleted) null else row.sourceLabel,
            )
        }
        is CallHistoryEntry -> CallSummary(row.id, row.createdAt, row.own, row.hlcMs)
    }

    /** The SDK reader's attachment reference as the media layer's model; key material never reaches either. */
    private fun attachment(
        row: MessageHistoryEntry,
        item: TimelineAttachment,
        played: Boolean,
        rowTranscript: VoiceTranscriptRecord? = null,
    ) = MediaAttachment(
        row.id, item.index, MediaAttachment.kindOf(item.mimeType, item.fileName), item.mimeType, item.fileName, item.size,
        item.thumbnail?.let { MediaThumbnail(it.mimeType, it.width, it.height, it.bytes) }, item.expiresAt,
        conversation = row.conversationId,
        width = item.width,
        height = item.height,
        durationMs = item.durationMs,
        animated = item.animated,
        voiceNote = item.voiceNote,
        voicePlayed = if (item.voiceNote) played else false,
        waveform = item.waveform,
        voiceTranscript = if (item.voiceNote) (item.voiceTranscript?.toRecord() ?: rowTranscript) else null,
    )

    override fun cachedHeader(account: String, conversation: String): ConversationHeader? {
        if (!identity(account) || !identity(conversation)) return null
        val now = clock()
        return synchronized(headerCache) {
            headerCache[account to conversation]?.takeIf { now - it.cachedAtMs < HEADER_CACHE_TTL_MS }?.header
        }
    }

    override fun cachedPage(account: String, conversation: String): TimelinePage? {
        if (!identity(account) || !identity(conversation)) return null
        return synchronized(pageCache) { pageCache[account to conversation] }
    }

    override fun cacheHeaderHint(account: String, conversation: String, title: String?, ai: Boolean?) {
        if (!identity(account) || !identity(conversation)) return
        val key = account to conversation
        synchronized(headerCache) {
            val cached = headerCache[key] ?: return
            val h = cached.header
            if (h.isNotepad) return
            val nextTitle = if (h.title.isNullOrBlank() && !title.isNullOrBlank()) title else h.title
            val nextAi = if (ai == true) true else h.ai
            if (nextTitle != h.title || nextAi != h.ai) {
                headerCache[key] = CachedHeader(h.copy(title = nextTitle, ai = nextAi), clock())
            }
        }
    }

    internal fun seedHeaders(account: String, headers: Map<String, ConversationHeader>) {
        if (!identity(account) || headers.isEmpty()) return
        val now = clock()
        synchronized(headerCache) {
            for ((conversation, header) in headers) {
                if (!identity(conversation)) continue
                headerCache[account to conversation] = CachedHeader(header, now)
            }
            while (headerCache.size > HEADER_CACHE_LIMIT) {
                headerCache.remove(headerCache.keys.first())
            }
        }
    }

    override suspend fun purgeAccount(account: String) {
        clearPendingReads(account)
        clearAccountMemory(account)
    }

    override suspend fun appLocked(account: String?) {
        if (account == null) {
            synchronized(headerCache) { headerCache.clear() }
            synchronized(pageCache) { pageCache.clear() }
        } else {
            clearAccountMemory(account)
        }
    }

    override suspend fun appUnlocked() = Unit

    override suspend fun accountLocked(account: String) {
        clearAccountMemory(account)
    }

    override suspend fun switched(active: String?) {
        synchronized(headerCache) { headerCache.keys.removeAll { it.first != active } }
        synchronized(pageCache) { pageCache.keys.removeAll { it.first != active } }
    }

    private fun clearAccountMemory(account: String) {
        synchronized(headerCache) { headerCache.keys.removeAll { it.first == account } }
        synchronized(pageCache) { pageCache.keys.removeAll { it.first == account } }
        synchronized(readers) { readers.remove(account) }
    }

    private fun markCachedHeaderRead(account: String, conversation: String) {
        val key = account to conversation
        synchronized(headerCache) {
            val cached = headerCache[key] ?: return
            headerCache[key] = CachedHeader(cached.header.copy(unread = 0L), clock())
        }
    }

    private fun putCachedPage(key: Pair<String, String>, page: TimelinePage) {
        synchronized(pageCache) {
            pageCache[key] = page
            while (pageCache.size > PAGE_CACHE_LIMIT) {
                pageCache.remove(pageCache.keys.first())
            }
        }
    }

    private fun invalidatePage(account: String, conversation: String?) {
        synchronized(pageCache) {
            if (conversation == null) {
                pageCache.keys.removeAll { it.first == account }
            } else {
                pageCache.remove(account to conversation)
            }
        }
    }

    override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> {
        if (!identity(account) || !identity(conversation)) return invalid()
        val cacheKey = account to conversation
        val now = clock()
        synchronized(headerCache) {
            val cached = headerCache[cacheKey]
            if (cached != null && now - cached.cachedAtMs < HEADER_CACHE_TTL_MS) {
                return ClientResult.Ready(cached.header)
            }
        }
        if (NotepadSpec.isNotepadId(conversation)) {
            return resolveNotepadHeader(account, conversation, cacheKey)
        }
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        for (pageIndex in 0 until 10) {
            val body = buildJsonObject { put("limit", 100); cursor?.let { put("cursor", it) } }
            val reply = when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            val page = when (val result = org.ramflux.sdk.ConversationDirectoryMetadataReader.read(reply)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            page.rows.firstOrNull { it.id == conversation }?.let {
                val notepad = it.isNotepad || NotepadSpec.isNotepadId(it.id) || it.kind == "notepad"
                val wasHidden = it.hidden
                if (wasHidden && !notepad) {
                    unhideDirectConversation(account, conversation)
                }
                val unread = if (notepad) 0L else it.unread.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
                val keys = if (notepad) emptyList() else it.directPeerKeys(account)
                val peers = directory.peers(account, keys.toSet())
                val known = keys.firstNotNullOfOrNull { key -> peers[key] }
                val resolved = ConversationHeader(
                    if (notepad) null else (it.title ?: it.peerName ?: known?.name),
                    unread = unread,
                    peer = if (notepad) null else (it.peer ?: it.peerPrincipalId),
                    muted = it.muted,
                    ai = if (notepad) false else known?.ai == true,
                    voiceCallCapable = if (notepad) false else (it.peerVoiceCallCapable || known?.voiceCallCapable == true),
                    peerPrincipalId = if (notepad) null else it.peerPrincipalId,
                    archived = if (notepad) false else it.archived,
                    hidden = if (notepad) it.hidden else false,
                    isNotepad = notepad,
                    pinned = it.pinned,
                    pinOrder = it.pinOrder
                )
                putCachedHeader(cacheKey, resolved)
                return ClientResult.Ready(resolved)
            }
            val next = page.nextCursor ?: return ClientResult.Ready(ConversationHeader(null))
            if (next.length > 8192 || !seen.add(next)) return invalid()
            cursor = next
        }
        return invalid()
    }

    private suspend fun resolveNotepadHeader(
        account: String,
        conversation: String,
        cacheKey: Pair<String, String>,
    ): ClientResult<ConversationHeader> {
        val rpc = source.executeOptionalClassifiedReply(
            method = CONVERSATION_NOTEPAD_GET_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account),
            body = buildJsonObject {},
            hasMethod = hasMethod,
        )
        if (rpc is CoreResult.Success) {
            when (val decoded = org.ramflux.sdk.ConversationDirectoryMetadataReader.notepad(rpc.value)) {
                is CoreResult.Success -> {
                    val row = decoded.value.row
                    val resolved = ConversationHeader(
                        title = null,
                        unread = 0L,
                        peer = null,
                        muted = row?.muted ?: false,
                        ai = false,
                        voiceCallCapable = false,
                        peerPrincipalId = null,
                        archived = false,
                        hidden = row?.hidden ?: false,
                        isNotepad = true,
                        pinned = row?.pinned ?: false,
                        pinOrder = row?.pinOrder
                    )
                    putCachedHeader(cacheKey, resolved)
                    return ClientResult.Ready(resolved)
                }
                is CoreResult.Failure -> return ClientResult.Failed(decoded.error.appProblem())
            }
        } else if (rpc is CoreResult.Failure && rpc.error !is CoreError.UnsupportedVersion) {
            return ClientResult.Failed(rpc.error.appProblem())
        }
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        for (pageIndex in 0 until 10) {
            val body = buildJsonObject { put("limit", 100); cursor?.let { put("cursor", it) } }
            val reply = when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            val page = when (val result = org.ramflux.sdk.ConversationDirectoryMetadataReader.read(reply)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            page.rows.firstOrNull { it.id == conversation || it.isNotepad || NotepadSpec.isNotepadId(it.id) }?.let { row ->
                val resolved = ConversationHeader(
                    title = null,
                    unread = 0L,
                    peer = null,
                    muted = row.muted,
                    ai = false,
                    voiceCallCapable = false,
                    peerPrincipalId = null,
                    archived = false,
                    hidden = row.hidden,
                    isNotepad = true,
                    pinned = row.pinned,
                    pinOrder = row.pinOrder
                )
                putCachedHeader(cacheKey, resolved)
                return ClientResult.Ready(resolved)
            }
            val next = page.nextCursor ?: break
            if (next.length > 8192 || !seen.add(next)) break
            cursor = next
        }
        val fallback = ConversationHeader(
            title = null,
            unread = 0L,
            peer = null,
            muted = false,
            ai = false,
            voiceCallCapable = false,
            isNotepad = true
        )
        putCachedHeader(cacheKey, fallback)
        return ClientResult.Ready(fallback)
    }

    private fun putCachedHeader(key: Pair<String, String>, header: ConversationHeader) {
        synchronized(headerCache) {
            headerCache[key] = CachedHeader(header, clock())
            while (headerCache.size > HEADER_CACHE_LIMIT) {
                headerCache.remove(headerCache.keys.first())
            }
        }
    }

    override suspend fun refreshHeader(account: String, conversation: String): ClientResult<ConversationHeader> {
        invalidateHeader(account, conversation, refreshPeers = true)
        return header(account, conversation)
    }

    override suspend fun ensureUnhidden(account: String, conversation: String): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation)) return invalid()
        return unhideDirectConversation(account, conversation)
    }

    private suspend fun unhideDirectConversation(account: String, conversation: String): ClientResult<Unit> {
        val body = buildJsonObject {
            put("conversation_id", conversation)
            put("hidden", false)
        }
        val rpc = source.executeOptionalClassified(
            method = CONVERSATION_HIDE_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account, UUID.randomUUID().toString()),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Ready(Unit)
            is CoreResult.Success -> {
                invalidateHeader(account, conversation)
                onReadCommitted?.invoke(account)
                ClientResult.Ready(Unit)
            }
            is CoreResult.Failure -> if (rpc.error is CoreError.UnsupportedVersion) {
                ClientResult.Ready(Unit)
            } else {
                ClientResult.Failed(rpc.error.appProblem())
            }
        }
    }

    internal fun clearCachedHeader(account: String, conversation: String) {
        invalidateHeader(account, conversation)
    }

    private fun invalidateHeader(account: String, conversation: String?, refreshPeers: Boolean = false) {
        if (refreshPeers) {
            directory.invalidate()
        }
        synchronized(headerCache) {
            if (conversation == null) {
                headerCache.keys.removeAll { it.first == account }
            } else {
                headerCache.remove(account to conversation)
            }
        }
        invalidatePage(account, conversation)
    }

    override suspend fun setMuted(account: String, conversation: String, muted: Boolean): ClientResult<Boolean> {
        if (!identity(account) || !identity(conversation)) return invalid()
        val body = SecretBody.fields {
            publicText("conversation_id", conversation)
            publicFlag("unmute", !muted)
        }
        return when (val reply = source.conversationMute(RepositoryContext(account, UUID.randomUUID().toString()), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> {
                reply.value.close()
                synchronized(headerCache) {
                    val key = account to conversation
                    val cached = headerCache[key]
                    if (cached != null) {
                        headerCache[key] = CachedHeader(cached.header.copy(muted = muted), clock())
                    }
                }
                ClientResult.Ready(muted)
            }
        }
    }

    override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

    override suspend fun conversationTitles(account: String, conversations: Set<String>): ClientResult<Map<String, String>> {
        if (!identity(account)) return invalid()
        val found = HashMap<String, String>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(TITLE_PAGES) {
            if (found.size == conversations.size) return ClientResult.Ready(found)
            val body = buildJsonObject { put("limit", 100); cursor?.let { put("cursor", it) } }
            val reply = when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            val page = when (val result = org.ramflux.sdk.ConversationDirectoryMetadataReader.read(reply)) {
                is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> result.value
            }
            page.rows.forEach { row -> if (row.id in conversations && !row.hidden) found[row.id] = row.title.orEmpty() }
            val next = page.nextCursor ?: return ClientResult.Ready(found)
            if (next.length > 8192 || !seen.add(next)) return ClientResult.Ready(found)
            cursor = next
        }
        return ClientResult.Ready(found)
    }

    /** Direct conversations, and group conversations whose row carries the group id `attachment.prepare.begin` needs. */
    override suspend fun forwardTargets(account: String, cursor: String?): ClientResult<ForwardTargetPage> {
        if (!identity(account) || (cursor?.length ?: 0) > 8192) return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        val body = buildJsonObject { put("limit", 100); cursor?.let { put("cursor", it) } }
        val reply = when (val result = source.conversationDirectory(RepositoryContext(account), body)) {
            is CoreResult.Failure -> return ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> result.value
        }
        return when (val page = org.ramflux.sdk.ConversationDirectoryMetadataReader.read(reply)) {
            is CoreResult.Failure -> ClientResult.Failed(page.error.appProblem())
            is CoreResult.Success -> ClientResult.Ready(
                ForwardTargetPage(
                    page.value.rows.filter { !it.hidden && (it.kind == "direct" || (it.kind == "group" && it.groupId != null)) }
                        .map { ForwardTarget(it.id, it.title ?: "", it.groupId.takeIf { _ -> it.kind == "group" }) },
                    page.value.nextCursor?.takeIf { it.length <= 8192 }
                )
            )
        }
    }

    override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
        if (!identity(account) || !identity(conversation) || !usable(text) || !identity(operationId)) return invalid()
        return retain(sendScope(account, conversation), text, operationId, sends) { id ->
            val body = SecretBody.fields {
                publicText("conversation_id", conversation)
                chars("text", text.toCharArray())
            }
            val key = changeKey(account, id)
            synchronized(recentSendChanges) { recentSendChanges.remove(key) }
            when (val result = source.conversationSend(RepositoryContext(account, id), body)) {
                is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> when (val delivery = MessageHistoryMetadataReader.delivery(result.value, conversation, null)) {
                    is CoreResult.Failure -> unknown()
                    is CoreResult.Success -> resolvePendingSend(key, acceptSend(delivery.value))
                }
            }
        }
    }

    override suspend fun edit(
        account: String, conversation: String, message: String, text: String, expectedRevision: Long, operationId: String,
    ): ClientResult<Unit> {
        if (expectedRevision < 0) return invalid()
        val fingerprint = listOf("edit", message, text, expectedRevision.toString()).joinToString("\u0000")
        return mutate(account, conversation, message, text, operationId, fingerprint, setOf("submitted")) {
            SecretBody.fields {
                publicText("conversation_id", conversation)
                publicText("message_id", message)
                chars("text", text.toCharArray())
                publicUnsigned("expected_revision", expectedRevision.toULong())
            }.let { body -> source.conversationEdit(RepositoryContext(account, it), body) }
        }
    }

    override suspend fun reply(
        account: String, conversation: String, message: String, text: String, operationId: String,
    ): ClientResult<Unit> {
        val fingerprint = listOf("reply", message, text).joinToString("\u0000")
        return mutate(account, conversation, message, text, operationId, fingerprint, setOf("submitted")) {
            SecretBody.fields {
                publicText("conversation_id", conversation)
                publicText("message_id", message)
                chars("text", text.toCharArray())
            }.let { body -> source.conversationReply(RepositoryContext(account, it), body) }
        }
    }

    override suspend fun react(
        account: String, conversation: String, message: String, token: String, remove: Boolean, operationId: String,
    ): ClientResult<Unit> {
        if (!ChatReaction.accepts(token)) return invalid()
        val fingerprint = listOf("react", message, token, remove.toString()).joinToString("\u0000")
        return mutate(account, conversation, message, null, operationId, fingerprint, setOf("submitted")) {
            SecretBody.fields {
                publicText("conversation_id", conversation)
                publicText("message_id", message)
                publicText("token", token)
                if (remove) publicFlag("remove", true)
            }.let { body -> source.conversationReact(RepositoryContext(account, it), body) }
        }
    }

    override suspend fun delete(
        account: String, conversation: String, message: String, scope: MessageDeleteScope, operationId: String,
    ): ClientResult<Unit> {
        val scopeName = if (scope == MessageDeleteScope.LOCAL) "local" else "everyone"
        val fingerprint = listOf("delete", message, scopeName).joinToString("\u0000")
        return mutate(account, conversation, message, null, operationId, fingerprint, setOf("submitted", "local")) {
            SecretBody.fields {
                publicText("conversation_id", conversation)
                publicText("message_id", message)
                publicText("scope", scopeName)
            }.let { body -> source.conversationDelete(RepositoryContext(account, it), body) }
        }
    }

    override suspend fun setTyping(account: String, conversation: String, active: Boolean): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation)) return invalid()
        val operation = UUID.randomUUID().toString().replace("-", "")
        if (active) {
            val focused = focus(account, conversation)
            if (focused !is ClientResult.Ready) return focused
        }
        val submitted = submitTyping(account, conversation, operation, active)
        if (active) return submitted
        val blurred = focus(account, null)
        return if (submitted is ClientResult.Ready) blurred else submitted
    }

    override fun updates(account: String): Flow<ClientResult<ChatSignal>> = flow {
        if (!identity(account)) {
            emit(invalid())
            return@flow
        }
        val filter = SubscriptionFilter(account, buildJsonObject {
            // Named topics only (scale rule 7): inserts, edits/receipts/tombstones, directory changes, typing.
            put("topics", buildJsonArray { TOPICS.forEach { add(JsonPrimitive(it)) } })
        })
        source.updates(filter).collect { update ->
            when (update) {
                is CoreUpdate.Events -> {
                    val signal = MessageHistoryMetadataReader.signal(update.body, clock())
                    val typing = signal.typing
                    val erase = signal.erase
                    val sendChanged = signal.sendChanged
                    val agentProgress = signal.agentProgress
                    val voiceTranscript = signal.voiceTranscript
                    val conversationId = signal.conversationId
                        ?: typing?.conversationId
                        ?: erase?.conversationId
                        ?: sendChanged?.conversationId
                        ?: agentProgress?.conversationId
                        ?: voiceTranscript?.conversationId
                    if (sendChanged != null) {
                        recordSendChanged(account, sendChanged)
                        if (sendChanged.deliveryState == SendChanged.SUBMITTED) {
                            invalidateHeader(account, conversationId)
                        }
                    }
                    val shouldRefresh = !signal.transient &&
                        typing == null &&
                        erase == null &&
                        sendChanged == null &&
                        agentProgress == null &&
                        voiceTranscript == null
                    if (shouldRefresh) {
                        invalidateHeader(account, conversationId, refreshPeers = true)
                    }
                    emit(
                        ClientResult.Ready(
                            ChatSignal(
                                refresh = shouldRefresh,
                                peerTyping = typing?.let { PeerTyping(it.conversationId, it.active, it.expiresAtMs) },
                                erase = erase?.let {
                                    HistoryEraseStep(it.conversationId, it.agentId, it.attempt, HistoryEraseState.of(it.state))
                                },
                                sendChanged = sendChanged?.let {
                                    SendChangedSignal(
                                        operationId = it.operationId,
                                        clientMessageId = it.clientMessageId,
                                        conversationId = it.conversationId,
                                        deliveryState = SendDeliveryState.of(it.deliveryState),
                                        messageId = it.messageId,
                                        reason = it.reason,
                                        errorCode = it.errorCode ?: it.deliveries.firstNotNullOfOrNull { row -> row.errorCode },
                                        partial = it.partial
                                    )
                                },
                                agentProgress = agentProgress?.let {
                                    AgentProgressSignal(
                                        conversationId = it.conversationId,
                                        runId = it.runId,
                                        kind = it.kind,
                                        state = it.state,
                                        tool = it.tool,
                                        taskId = it.taskId,
                                        turnId = it.turnId,
                                        agent = it.agent
                                    )
                                },
                                voiceTranscript = voiceTranscript?.toSignal(),
                                conversationId = conversationId
                            )
                        )
                    )
                }
                is CoreUpdate.Failure -> emit(ClientResult.Failed(update.error.appProblem()))
                is CoreUpdate.Terminal -> {
                    invalidateHeader(account, null, refreshPeers = true)
                    if (update.kind == "resync_required") {
                        transport.resetEvents(update.subscriptionGeneration)
                        emit(ClientResult.Ready(ChatSignal(refresh = true, resubscribe = true)))
                    } else {
                        emit(ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE)))
                    }
                }
            }
        }
    }

    override suspend fun saveToNotepad(
        account: String,
        sourceConversationId: String?,
        sourceMessageId: String?,
        groupId: String?,
        postId: String?,
        sourceLabel: String?,
        operationId: String,
    ): ClientResult<SavedNoteReceipt> {
        if (!identity(account) || !identity(operationId)) return invalid()
        val cleanGroup = groupId?.trim()?.removePrefix("mls:")?.takeIf { it.isNotEmpty() }
        val cleanPost = postId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSourceConv = sourceConversationId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSourceMsg = sourceMessageId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanGroup != null) {
            if (!identity(cleanGroup) || cleanPost == null || !identity(cleanPost) || NotepadSpec.isNotepadId(cleanGroup)) {
                return invalid()
            }
        } else {
            if (cleanSourceConv == null || !identity(cleanSourceConv) || NotepadSpec.isNotepadId(cleanSourceConv) ||
                cleanSourceMsg == null || !identity(cleanSourceMsg)
            ) {
                return invalid()
            }
        }
        val cleanLabel = NotepadSpec.sanitizeSourceLabel(sourceLabel)
        // Strict request keys only (account_id is carried in the frame context; DO NOT emit unknown fields).
        val body = buildJsonObject {
            if (cleanGroup != null && cleanPost != null) {
                put("source_conversation_id", "mls:$cleanGroup")
                put("group_id", cleanGroup)
                put("post_id", cleanPost)
            } else {
                put("source_conversation_id", requireNotNull(cleanSourceConv))
                put("source_message_id", requireNotNull(cleanSourceMsg))
            }
            cleanLabel?.let { put("source_label", it) }
        }
        val rpc = source.executeOptionalClassifiedReply(
            method = CONVERSATION_SAVE_TO_NOTEPAD_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account, operationId),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Failure -> ClientResult.Failed(rpc.error.appProblem())
            is CoreResult.Success -> when (val decoded = MessageHistoryMetadataReader.savedToNotepad(rpc.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> {
                    invalidateHeader(account, decoded.value.conversationId)
                    onReadCommitted?.invoke(account)
                    ClientResult.Ready(
                        SavedNoteReceipt(
                            conversationId = decoded.value.conversationId,
                            messageId = decoded.value.messageId,
                            mediaCount = decoded.value.mediaCount,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun clearNotepad(
        account: String,
        conversation: String,
        operationId: String,
    ): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation) || !NotepadSpec.isNotepadId(conversation) || !identity(operationId)) {
            return invalid()
        }
        val body = buildJsonObject {
            put("conversation_id", conversation)
        }
        val rpc = source.executeOptionalClassified(
            method = CONVERSATION_PURGE_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account, operationId),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Failure -> ClientResult.Failed(rpc.error.appProblem())
            is CoreResult.Success -> {
                invalidateHeader(account, conversation)
                onReadCommitted?.invoke(account)
                ClientResult.Ready(Unit)
            }
        }
    }

    private suspend fun mutate(
        account: String,
        conversation: String,
        message: String,
        text: String?,
        operationId: String,
        fingerprint: String,
        states: Set<String>,
        call: suspend (String) -> CoreResult<org.ramflux.sdk.SecretReply>,
    ): ClientResult<Unit> {
        if (!identity(account) || !identity(conversation) || !identity(message) || !identity(operationId)) return invalid()
        if (text != null && !usable(text)) return invalid()
        return retain(mutationScope(account, conversation), fingerprint, operationId, mutations) { id ->
            when (val result = call(id)) {
                is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
                is CoreResult.Success -> when (val delivery = MessageHistoryMetadataReader.delivery(result.value, conversation, message)) {
                    is CoreResult.Failure -> unknown()
                    is CoreResult.Success -> acceptMutation(delivery.value, states)
                }
            }
        }
    }

    private suspend fun focus(account: String, conversation: String?): ClientResult<Unit> {
        val body = SecretBody.takeJson(buildJsonObject {
            put("conversation_id", conversation?.let { JsonPrimitive(it) } ?: JsonNull)
        }.toString().toByteArray())
        return when (val result = source.messageFocus(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> {
                result.value.close()
                ClientResult.Ready(Unit)
            }
        }
    }

    private suspend fun submitTyping(account: String, conversation: String, operation: String, active: Boolean): ClientResult<Unit> {
        val encoded = Base64.getEncoder().encodeToString(operation.toByteArray(Charsets.UTF_8))
        val typing = buildJsonObject { put("active", active) }
        val content = buildJsonObject { put("typing", typing) }
        val send = buildJsonObject {
            put("conversationId", conversation)
            put("operationId", encoded)
            put("content", content)
        }
        val body = SecretBody.takeJson(buildJsonObject {
            put("requestId", operation)
            put("accountId", account)
            put("send", send)
        }.toString().toByteArray())
        return when (val result = source.messageSubmit(RepositoryContext(account, operation), body)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> {
                result.value.close()
                ClientResult.Ready(Unit)
            }
        }
    }

    override suspend fun pendingSends(account: String, cursor: String?, limit: Int): ClientResult<PendingSendPage> {
        if (!identity(account) || limit !in 1..64 || (cursor != null && cursor.length > 512)) return invalid()
        val body = buildJsonObject {
            put("limit", limit)
            cursor?.let { put("cursor", it) }
        }
        return when (val reply = source.conversationSendPending(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val decoded = SendStatusMetadataReader.pending(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(
                    PendingSendPage(
                        decoded.value.sends.map { row ->
                            PendingSendSummary(
                                row.operationId, row.clientMessageId, row.phase, row.drainPaused,
                                row.live, row.expiresAt, row.conversationId, row.prepareIds
                            )
                        },
                        decoded.value.nextCursor
                    )
                )
            }
        }
    }

    override suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> {
        if (!identity(account) || !identity(operationId)) return invalid()
        val body = buildJsonObject { put("operation_id", operationId) }
        return when (val reply = source.conversationSendStatus(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val decoded = SendStatusMetadataReader.status(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(
                    SendStatusSummary(
                        decoded.value.phase,
                        decoded.value.delivered,
                        decoded.value.effects,
                        decoded.value.cancelled,
                        decoded.value.messageId,
                        decoded.value.errorCode,
                    )
                )
            }
        }
    }

    private fun acceptSend(delivery: MessageDelivery): ClientResult<SendReceipt> = when {
        delivery.partial -> unknown()
        delivery.state == "submitted" && !delivery.messageId.isNullOrEmpty() ->
            ClientResult.Ready(SendReceipt(delivery.messageId, pending = false, clientMessageId = delivery.clientMessageId))
        delivery.state == "pending" ->
            ClientResult.Ready(
                SendReceipt(
                    messageId = delivery.messageId,
                    pending = true,
                    clientMessageId = delivery.clientMessageId,
                    reason = delivery.reason,
                ),
            )
        delivery.state == "failed" -> ClientResult.Failed(
            ClientProblem(
                ClientFailureKind.FAILED,
                if (delivery.errorCode == SendBlock.IDENTITY_CHANGE_PENDING) 4 else 16,
                if (delivery.errorCode == SendBlock.IDENTITY_CHANGE_PENDING) ClientOutcome.REFUSED else ClientOutcome.NONE,
                statusName = delivery.errorCode,
                check = delivery.errorCode,
            ),
        )
        else -> unknown()
    }

    private fun recordSendChanged(account: String, change: SendChanged) {
        if (change.deliveryState != SendChanged.SUBMITTED && change.deliveryState != SendChanged.FAILED) return
        val key = changeKey(account, change.operationId)
        synchronized(recentSendChanges) {
            recentSendChanges.remove(key)
            recentSendChanges[key] = change
            while (recentSendChanges.size > 64) {
                recentSendChanges.remove(recentSendChanges.keys.first())
            }
        }
    }

    private fun resolvePendingSend(key: String, initial: ClientResult<SendReceipt>): ClientResult<SendReceipt> {
        if (initial !is ClientResult.Ready || !initial.value.pending) return initial
        val early = synchronized(recentSendChanges) { recentSendChanges.remove(key) } ?: return initial
        return when {
            early.partial -> unknown()
            early.deliveryState == SendChanged.SUBMITTED && !early.messageId.isNullOrEmpty() ->
                ClientResult.Ready(
                    SendReceipt(
                        messageId = early.messageId,
                        pending = false,
                        clientMessageId = early.clientMessageId ?: initial.value.clientMessageId,
                    ),
                )
            early.deliveryState == SendChanged.FAILED -> {
                val code = early.errorCode ?: early.deliveries.firstNotNullOfOrNull { it.errorCode }
                ClientResult.Failed(
                    ClientProblem(
                        ClientFailureKind.FAILED,
                        if (code == SendBlock.IDENTITY_CHANGE_PENDING) 4 else 16,
                        if (code == SendBlock.IDENTITY_CHANGE_PENDING) ClientOutcome.REFUSED else ClientOutcome.NONE,
                        statusName = code,
                        check = code,
                    ),
                )
            }
            else -> initial
        }
    }

    private fun changeKey(account: String, operationId: String) = account + "\u0000" + operationId

    private fun acceptMutation(delivery: MessageDelivery, states: Set<String>): ClientResult<Unit> = when {
        delivery.partial -> unknown()
        delivery.state == "failed" -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE))
        delivery.state in states -> ClientResult.Ready(Unit)
        else -> unknown()
    }

    private suspend fun <T> retain(
        scope: String,
        fingerprint: String,
        operationId: String,
        store: MutableMap<String, Attempt<T>>,
        call: suspend (String) -> ClientResult<T>,
    ): ClientResult<T> {
        val key = scope + "\u0000" + operationId
        val existing = synchronized(store) { store[key] }
        if (existing != null) {
            if (existing.fingerprint != fingerprint) return invalid()
            val stored = existing.result
            if (stored == null) return unknown()
            val pending = ((stored as? ClientResult.Ready)?.value as? SendReceipt)?.pending == true
            if (stored is ClientResult.Ready && !pending) return stored
            if (pending || (stored is ClientResult.Failed && isTransientRetryable(stored.problem))) {
                val again = call(existing.operationId)
                val againPending = ((again as? ClientResult.Ready)?.value as? SendReceipt)?.pending == true
                if (!againPending && (again !is ClientResult.Failed || !isTransientRetryable(again.problem))) {
                    synchronized(store) { existing.result = again }
                }
                return again
            }
            return stored
        }
        val attempt = Attempt<T>(operationId, fingerprint, null)
        synchronized(store) {
            if (store.containsKey(key)) return unknown()
            store[key] = attempt
            prune(store)
        }
        return try {
            val result = call(operationId)
            synchronized(store) { attempt.result = result }
            result
        } catch (cancelled: CancellationException) {
            synchronized(store) { if (store[key] === attempt) store.remove(key) }
            throw cancelled
        }
    }

    private fun <T> prune(store: MutableMap<String, Attempt<T>>) {
        while (store.size > 64) {
            val drop = store.entries.firstOrNull { entry ->
                val result = entry.value.result
                val pending = ((result as? ClientResult.Ready)?.value as? SendReceipt)?.pending == true
                (result is ClientResult.Ready && !pending) ||
                    (result is ClientResult.Failed && !isTransientRetryable(result.problem))
            }?.key ?: return
            store.remove(drop)
        }
    }

    private fun isTransientRetryable(problem: ClientProblem): Boolean =
        problem.outcome == ClientOutcome.UNKNOWN ||
            problem.retryable ||
            problem.code in TRANSIENT_RETRY_CODES

    private fun sendScope(account: String, conversation: String) = account + "\u0000" + conversation
    private fun mutationScope(account: String, conversation: String) = account + "\u0000" + conversation + "\u0000mutation"
    private fun identity(value: String) = value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 256
    private fun usable(text: String) = text.trim().isNotEmpty() && text.toByteArray(Charsets.UTF_8).size <= 65536
    private fun invalid(): ClientResult<Nothing> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    private fun unknown(): ClientResult<Nothing> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))

    internal companion object {
        private const val PAGE = 100
        private const val HEADER_CACHE_LIMIT = 128
        private const val HEADER_CACHE_TTL_MS = 60_000L
        private const val PAGE_CACHE_LIMIT = 8
        private const val VOICE_PLAYED_METHOD = "message.voice_played"
        private const val CONVERSATION_TRANSCRIBE_VOICE_METHOD = "conversation.transcribe_voice"
        private const val TRANSCRIBE_DEADLINE_MS = 180_000L
        private const val CONVERSATION_HIDE_METHOD = "conversation.hide"
        private const val CONVERSATION_PURGE_METHOD = "conversation.purge"
        private const val CONVERSATION_NOTEPAD_GET_METHOD = "conversation.notepad.get"
        private const val CONVERSATION_SAVE_TO_NOTEPAD_METHOD = "conversation.save_to_notepad"
        private val MARK_READ_REPO_RETRY_DELAYS_MS = listOf(800L, 1_600L, 3_200L, 6_000L, 10_000L, 15_000L, 20_000L)

        /**
         * Transport/lifecycle codes (`TransportUnavailable`, `Timeout`, `RateLimited`, `AccountBusy`, `Closed`, `Suspended`)
         * that may carry `ClientOutcome.NONE` when the client was suspended or reconnecting, and must remain retryable under
         * the same operation id once the session reconnects.
         */
        private val TRANSIENT_RETRY_CODES = setOf(9, 10, 15, 18, 26, 30)
        fun subscriptionTopics(): List<String> = TOPICS

        /** `group.event` (MLS group posts and changes) is delivered on every account subscription even when not listed. */
        private val TOPICS = listOf(
            "message.received",
            "group.event",
            "message.updated",
            "conversation.changed",
            "contact.changed",
            "agent.changed",
            "identity.changed",
            "message.transient",
            HistoryErase.TOPIC,
            SendChanged.TOPIC,
            AgentProgress.TOPIC,
            VoiceTranscriptUpdated.TOPIC,
        )
    }

    private class Attempt<T>(val operationId: String, val fingerprint: String, var result: ClientResult<T>?)
}
