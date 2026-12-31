// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.ramflux.data.*
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.UnavailableCardSessionRepository
class FakeChatHistory : MessageHistoryRepository {
    /** When set, `groupHeader` confirms the group with this header (an MLS group chat is the group id itself). */
    var groupHeading: ClientResult<ConversationHeader>? = null
    override suspend fun groupHeader(account: String, group: String, conversation: String): ClientResult<ConversationHeader> =
        groupHeading ?: super.groupHeader(account, group, conversation)
    var reads = 0
    var sends = 0
    var reading: suspend (String) -> ClientResult<List<TimelineSummary>> = { ClientResult.Ready(emptyList()) }
    override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> {
        reads++
        return reading(conversation)
    }
    var paging: (suspend (String?) -> ClientResult<TimelinePage>)? = null
    val pageCursors = mutableListOf<String?>()
    override suspend fun page(account: String, conversation: String, before: String?): ClientResult<TimelinePage> {
        val source = paging ?: return super.page(account, conversation, before)
        reads++
        pageCursors.add(before)
        return source(before)
    }
    val marked = mutableListOf<String>()
    var markResult: ClientResult<Unit> = ClientResult.Ready(Unit)
    var marking: (suspend (String) -> ClientResult<Unit>)? = null
    override suspend fun markRead(account: String, conversation: String, message: String): ClientResult<Unit> {
        marked.add(message)
        return marking?.invoke(message) ?: markResult
    }
    val markedVoicePlayed = mutableListOf<String>()
    override suspend fun markVoicePlayed(account: String, conversation: String, message: String): ClientResult<Unit> {
        markedVoicePlayed.add(message)
        return ClientResult.Ready(Unit)
    }

    data class TranscribeCall(
        val account: String,
        val conversation: String,
        val message: String,
        val uiLocale: String,
        val languageHint: String,
        val force: Boolean
    )

    val transcribeCalls = mutableListOf<TranscribeCall>()
    var transcribeHandler: (suspend (TranscribeCall) -> ClientResult<VoiceTranscriptRecord>)? = null
    override suspend fun transcribeVoiceNote(
        account: String,
        conversation: String,
        message: String,
        uiLocale: String,
        languageHint: String,
        force: Boolean,
        operationId: String
    ): ClientResult<VoiceTranscriptRecord> {
        val call = TranscribeCall(account, conversation, message, uiLocale, languageHint, force)
        transcribeCalls += call
        return transcribeHandler?.invoke(call) ?: super.transcribeVoiceNote(
            account,
            conversation,
            message,
            uiLocale,
            languageHint,
            force,
            operationId
        )
    }
    val reactions = mutableListOf<String>()
    override suspend fun react(
        account: String,
        conversation: String,
        message: String,
        token: String,
        remove: Boolean,
        operationId: String
    ): ClientResult<Unit> {
        reactions.add(token)
        return ClientResult.Ready(Unit)
    }
    val deleted = mutableListOf<Pair<String, MessageDeleteScope>>()
    override suspend fun delete(
        account: String,
        conversation: String,
        message: String,
        scope: MessageDeleteScope,
        operationId: String
    ): ClientResult<Unit> {
        deleted.add(message to scope)
        return ClientResult.Ready(Unit)
    }
    var heading: ClientResult<ConversationHeader> = ClientResult.Ready(ConversationHeader(null))
    override suspend fun header(account: String, conversation: String) = heading
    var capability: ClientResult<Unit> = ClientResult.Unavailable(
        ClientFeature.CHAT,
        UnavailableReason.UNSUPPORTED_BY_CORE
    )
    override suspend fun sendAvailability(): ClientResult<Unit> = capability
    var sendResult: ClientResult<SendReceipt>? = null

    /** When set, a send suspends until it completes. */
    var sendGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var sentOperation: String? = null
    val sentOperations = mutableListOf<String>()
    var editedRevision: Long? = null
    override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
        sends++
        sentOperation = operationId
        sentOperations.add(operationId)
        sendGate?.await()
        sendResult?.let { return it }
        return when (val availability = sendAvailability()) {
            is ClientResult.Ready -> ClientResult.Ready(SendReceipt("sent"))
            is ClientResult.Failed -> availability
            is ClientResult.Unavailable -> availability
        }
    }
    override suspend fun edit(
        account: String,
        conversation: String,
        message: String,
        text: String,
        expectedRevision: Long,
        operationId: String
    ): ClientResult<Unit> {
        editedRevision = expectedRevision
        return ClientResult.Ready(Unit)
    }
    private val signals = MutableSharedFlow<ClientResult<ChatSignal>>(extraBufferCapacity = 4)
    override fun updates(account: String) = signals
    fun signal(value: ChatSignal) {
        signals.tryEmit(ClientResult.Ready(value))
    }
    fun peer(conversation: String, active: Boolean, expiresAtMs: Long) = PeerTyping(conversation, active, expiresAtMs)
    var targets: suspend (String?) -> ClientResult<ForwardTargetPage> = {
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    }
    val targetCursors = mutableListOf<String?>()
    override suspend fun forwardTargets(account: String, cursor: String?): ClientResult<ForwardTargetPage> {
        targetCursors.add(cursor)
        return targets(cursor)
    }
    var typingCalls = 0
    val typingEvents = mutableListOf<Boolean>()
    var typingResult: ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun setTyping(account: String, conversation: String, active: Boolean): ClientResult<Unit> {
        typingCalls++
        typingEvents.add(active)
        return typingResult
    }
    var pendingSendsResult: ClientResult<PendingSendPage>? = null
    override suspend fun pendingSends(account: String, cursor: String?, limit: Int): ClientResult<PendingSendPage> =
        pendingSendsResult ?: super.pendingSends(account, cursor, limit)
    var sendStatusFor: ((String) -> ClientResult<SendStatusSummary>)? = null
    override suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> =
        sendStatusFor?.invoke(operationId) ?: super.sendStatus(account, operationId)
}
class FakeChatAccounts : AccountAccessRepository {
    var active = "a"
    var unlocked = true
    var followActive = true
    var reportedActive: String? = null
    var failure: ClientResult<AccountCatalog>? = null
    override suspend fun list(): ClientResult<AccountCatalog> = failure ?: ClientResult.Ready(
        AccountCatalog(
            listOf(AccountSummary(active, "Work", unlocked, if (unlocked) "unlocked" else "locked")),
            if (followActive) active else reportedActive
        )
    )
    override suspend fun select(id: String): ClientResult<Unit> {
        active = id
        return ClientResult.Ready(Unit)
    }
    override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
}
class FakeChatSession : ClientSessionRepository {
    /** Account "a" is shown and its app lock reads open, so media work may act for it. */
    override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.OPEN, shownAccount = "a"))
    override suspend fun foreground() {}
    override suspend fun background() {
        status.value = status.value.copy(phase = ClientPhase.CLOSED)
    }
    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
}

class FakeChatDrafts : ChatDraftRepository {
    val stored = mutableMapOf<String, String>()
    override suspend fun load(account: String, conversation: String): String? = stored["$account/$conversation"]
    override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> {
        if (text.isBlank()) stored.remove("$account/$conversation") else stored["$account/$conversation"] = text
        return ClientResult.Ready(Unit)
    }
    override suspend fun clear(account: String, conversation: String) {
        stored.remove("$account/$conversation")
    }
    override suspend fun clearAccount(account: String) {
        stored.keys.removeAll { it.startsWith("$account/") }
    }
}

class FakeChatOutbox : ChatOutboxRepository {
    val stored = mutableMapOf<String, List<QueuedSend>>()

    /** When set, a save suspends until it completes (a slow store). */
    var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** When set, held prepares come from the stored rows (paused or blocked, not deleting), as the sealed store indexes them. */
    var heldFromRows = false
    override suspend fun heldPrepares(account: String): Set<String> = if (!heldFromRows) {
        emptySet()
    } else {
        stored.filterKeys { it.startsWith("$account/") }.values.flatten()
            .filter { (it.paused || it.blocked) && !it.deleting }.flatMap { it.prepares }.toSet()
    }
    val deletes = mutableMapOf<String, List<DeleteJob>>()

    /** When it answers true for the list a write would store, that write is refused with a storage failure. */
    var refuseWhen: (List<QueuedSend>) -> Boolean = { false }

    /** Runs before each load, by its number (from 1); a test can hold one there. */
    var beforeLoad: suspend (Int) -> Unit = {}
    var loads = 0

    /** Every store write in order, for tests that check what was stored before the screen changed. */
    val log = mutableListOf<String>()

    /** Runs before each one-step edit, by its number (from 1); a test can hold one there. */
    var beforeEdit: suspend (Int) -> Unit = {}
    var edits = 0
    override suspend fun edit(
        account: String,
        conversation: String,
        change: (List<QueuedSend>) -> List<QueuedSend>?
    ): ClientResult<Boolean> {
        beforeEdit(++edits)
        return super.edit(account, conversation, change)
    }
    override suspend fun loadDeletes(account: String): List<DeleteJob> = deletes[account].orEmpty()

    /** Runs before each write of the delete journal; a test can hold one there. */
    var beforeSaveDeletes: suspend () -> Unit = {}
    override suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> {
        beforeSaveDeletes()
        if (jobs.isEmpty()) deletes.remove(account) else deletes[account] = jobs
        return ClientResult.Ready(Unit)
    }
    override suspend fun load(account: String, conversation: String): List<QueuedSend> {
        beforeLoad(++loads)
        return stored["$account/$conversation"].orEmpty()
    }
    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
        gate?.await()
        if (refuseWhen(sends)) return ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        log += "stored:" + sends.joinToString(",") { it.id + (if (it.cancelled) "+cancelled" else "") + (if (it.issued) "+issued" else "") }
        if (sends.isEmpty()) stored.remove("$account/$conversation") else stored["$account/$conversation"] = sends
        return ClientResult.Ready(Unit)
    }
    override suspend fun clearAccount(account: String) {
        stored.keys.removeAll { it.startsWith("$account/") }
    }
}

class FakeChatMedia : MediaRepository {
    override val gate = MediaGate()
    val held = mutableMapOf<String, java.io.File>()
    var downloadResult: (MediaAttachment) -> TransferState = { TransferState.Ready(java.io.File("/tmp/" + it.messageId)) }
    val downloads = mutableListOf<String>()
    val revoked = mutableListOf<String>()
    val purged = mutableListOf<String>()
    val sent = mutableListOf<List<StagedMedia>>()
    val destinations = mutableListOf<MediaDestination>()
    val captions = mutableListOf<String>()
    val copied = mutableListOf<String>()
    var sendResult: ClientResult<SendReceipt> = ClientResult.Ready(SendReceipt("media"))

    /** When set, sends report [sendProgress] and wait here; downloads report [downloadProgress] and wait on [downloadGate]. */
    var sendGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var sendProgress: TransferState = TransferState.Uploading(.6f)
    var downloadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var downloadProgress: TransferState = TransferState.Playable(.4f)
    val pauses = mutableListOf<Pair<String, Boolean>>()
    val cancels = mutableListOf<String>()

    /** Prepare ids a send reports once prepared; empty for a send that never reaches `conversation.send`. */
    var prepareIds: (String) -> List<String> = { listOf("p-$it") }

    /** How a run of the delete procedure ends; the procedure itself is tested in the data layer against a core fake. */
    var deleteEnd: (DeleteJob) -> DeleteEnd = { DeleteEnd.NEVER_DELIVERED }
    val ran = mutableListOf<DeleteJob>()
    val hidden = mutableListOf<String>()

    /** The exact request a send reports with its prepares. */
    fun bodyOf(operationId: String) = """{"conversation_id":"c","text":"","prepares":[{"prepare_id":"p-$operationId"}]}"""

    /** When set, a send reports preparing and waits here before its prepares are recorded. */
    var prepareGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    val stream = object : ImportReader {
        override val length = 10L
        override suspend fun read(offset: Long, max: Int) = ByteArray(0)
        override suspend fun verified(): Long? = 4L
    }
    override fun localFile(account: String, attachment: MediaAttachment) = held[attachment.messageId + "/" + attachment.index]
    override suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit): TransferState {
        downloads.add(attachment.messageId)
        downloadGate?.let {
            progress(downloadProgress)
            it.await()
        }
        return downloadResult(attachment)
    }
    override suspend fun pauseUpload(account: String, operationId: String, paused: Boolean): ClientResult<Unit> {
        pauses += operationId to paused
        return ClientResult.Ready(Unit)
    }
    override suspend fun pauseDownload(account: String, attachment: MediaAttachment, paused: Boolean): ClientResult<Unit> {
        pauses += attachment.messageId to paused
        return ClientResult.Ready(Unit)
    }

    /** Whether a stop leaves every prepare `fenced`, and whether a cancel before a new key finds one `fenced`. */
    var stopProof = true
    var retire = NewKey.STAY

    /** Prepares the SDK lists as paused at an unlock pass, and the ones that pass asked to resume. */
    var listed: Set<String> = emptySet()
    val resumedListed = mutableListOf<String>()
    override suspend fun refreshListed(account: String, epoch: Long): Set<String>? = listed
    override suspend fun resumeListed(account: String, epoch: Long, prepares: Collection<String>, held: (String) -> Boolean) {
        resumedListed += prepares.filterNot(held)
    }
    val retired = mutableListOf<List<String>>()

    /** Sends asked to stop; a send waiting at [prepareGate] goes on to its next checkpoint and stops there. */
    val stopping = mutableSetOf<String>()
    private val running = mutableSetOf<String>()
    override fun requestStop(account: String, operationId: String): SendStop? {
        if (operationId !in running) return null
        stopping += operationId
        prepareGate?.complete(Unit)
        return object : SendStop {
            override suspend fun settle(): Boolean {
                cancels += operationId
                return stopProof
            }
        }
    }
    override fun stopRequested(account: String, operationId: String) = operationId in stopping

    /** When set, the new-key decision waits here after it read the prepares, holding the send's lock. */
    var retireGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    override suspend fun retireForNewKey(account: String, prepares: List<String>): NewKey {
        retired += prepares
        retireGate?.await()
        return retire
    }
    override suspend fun runDelete(job: DeleteJob, epoch: Long, known: () -> String?, learn: suspend (String) -> Unit): DeleteEnd {
        if (!gate.isOpen(job.account, epoch)) return DeleteEnd.STOPPED
        ran += job.copy(messageId = known() ?: job.messageId)
        return deleteEnd(job)
    }
    override suspend fun deleteLocally(account: String, conversation: String, message: String, operationId: String): Boolean {
        hidden += message
        return true
    }
    override suspend fun cancelDownload(account: String, attachment: MediaAttachment) {
        cancels += attachment.messageId
    }
    override fun reader(account: String, attachment: MediaAttachment): ImportReader? = stream
    override suspend fun send(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
        prepared: suspend (PreparedSend) -> ClientResult<Unit>,
        delivered: (String) -> Unit,
        progress: (TransferState) -> Unit
    ): ClientResult<SendReceipt> {
        sent.add(items)
        destinations.add(destination)
        captions.add(caption)
        operations.add(operationId)
        running += operationId
        try {
            prepareGate?.let {
                progress(TransferState.Preparing(.3f))
                it.await()
            }
            if (operationId in stopping) {
                return ClientResult.Failed(
                    ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = MediaTransfers.STOPPED_HERE)
                )
            }
            val ids = prepareIds(operationId)
            if (ids.isNotEmpty()) {
                // The request goes only once the commit point stored the prepares and the request.
                when (val stored = prepared(PreparedSend(ids, ids.map { 1L }, bodyOf(operationId)))) {
                    is ClientResult.Ready -> Unit
                    is ClientResult.Failed -> return stored
                    is ClientResult.Unavailable -> return stored
                }
            }
            requests.add(operationId)
            sendGate?.let {
                progress(sendProgress)
                it.await()
            }
            (sendResult as? ClientResult.Ready)?.value?.messageId?.takeIf { it.isNotEmpty() }?.let(delivered)
            return sendResult
        } finally {
            running -= operationId
        }
    }

    /** Operations whose `conversation.send` was issued (after a successful commit). */
    val requests = mutableListOf<String>()
    val operations = mutableListOf<String>()

    /** Every operation a send was started with, in order (the same list as [operations]). */
    val sentOperations: List<String> get() = operations
    override suspend fun revoke(account: String, message: String): ClientResult<Unit> {
        revoked.add(message)
        return ClientResult.Ready(Unit)
    }
    override suspend fun purge(account: String, message: String) {
        purged.add(message)
    }
    val purgedAccounts = mutableListOf<String>()
    override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) {
        purgedAccounts.add(account)
    }
    override suspend fun usage(account: String): Long = 0
    override fun outbox(account: String): java.io.File? = null
    override suspend fun copyToOutbox(account: String, source: java.io.File, fileName: String, mime: String): StagedMedia {
        copied.add(source.path)
        return StagedMedia(java.io.File("/tmp/outbox-" + copied.size), fileName, mime)
    }
}

class FakeChatStager : MediaStager {
    var dropped = 0

    /** A real staged file for camera and image picks, for tests that restore the outbox from its files. */
    var imageFile: (() -> java.io.File)? = null
    val captures = mutableListOf<String>()
    val visuals = mutableListOf<String>()
    var visualResult: (String) -> StageResult = { uri ->
        val mime = if (uri.contains("video")) "video/mp4" else "image/jpeg"
        StageResult.Staged(StagedMedia(java.io.File("/tmp/visual-" + uri.hashCode()), uri.substringAfterLast('/'), mime))
    }
    override suspend fun visual(account: String, uri: String, progress: (Float) -> Unit): StageResult {
        visuals.add(uri)
        progress(.5f)
        return visualResult(uri)
    }
    override suspend fun camera(account: String, uri: String): StagedMedia? {
        captures.add(uri)
        return image(account, uri)
    }

    /** When set, staged images are real files in this directory, so a restored outbox keeps them. */
    var directory: java.io.File? = null
    override suspend fun image(account: String, uri: String): StagedMedia {
        val file = imageFile?.invoke()
            ?: directory?.let { java.io.File(it, "staged-" + uri.hashCode()).also { f -> f.writeText("x") } }
            ?: java.io.File("/tmp/staged-" + uri.hashCode())
        return StagedMedia(file, "IMG_1.jpg", "image/jpeg")
    }
    var fileResult: ((String) -> StagedMedia?)? = null
    override suspend fun file(account: String, uri: String): StagedMedia? = fileResult?.invoke(uri)
    override fun dropMemory() {
        dropped++
    }
}

/** The card runtime is outside these chat tests: every card call is the typed unavailable state. */
class FakeChatCards : CardSessionRepository by UnavailableCardSessionRepository()
