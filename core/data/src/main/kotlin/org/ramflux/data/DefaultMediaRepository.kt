// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.MessageHistoryMetadataReader
import org.ramflux.sdk.SdkMethodPolicy
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SubscriptionFilter

/**
 * [root] is the app's no-backup files directory (credential-encrypted storage, the SDK's own root).
 * [digest] creates the BLAKE3 digester the SDK expects in `attachment.prepare.finish`. [cipher] seals the small marker
 * files kept beside stored media (the download marker and the conversation marker), so no message or conversation id is
 * on disk in clear. [hasMethod] answers whether the pinned SDK offers a method; methods added after the first media
 * release are used only when it does. [transferEvents] replaces the SDK's transfer snapshots in tests; [checkWaits] are
 * the waits before each look at `attachment.transfer.list` for an upload the SDK started paused. [gate] decides which
 * accounts may be acted for; every SDK call here asks it before the call and again after the answer arrives.
 */
class DefaultMediaRepository(
    transport: RepositoryTransport,
    private val root: File,
    private val digest: () -> PlaintextDigest,
    private val cipher: DraftCipher,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val hasMethod: (String) -> Boolean = { SdkMethodPolicy.methods.containsKey(it) },
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val transferEvents: ((String) -> Flow<TransferEvent>)? = null,
    private val checkWaits: List<Long> = listOf(1_000L, 3_000L, 8_000L, 20_000L),
    override val gate: MediaGate = MediaGate(),
    private val reconcileWaits: List<Long> = listOf(2_000L, 4_000L, 8_000L),
) : MediaRepository {
    private val attachments = DefaultAttachmentsRepository(transport)
    private val conversations = DefaultConversationsRepository(transport)
    private val enabled = HashSet<String>()
    private val limitCache = HashMap<String, MediaLimits>()
    private data class CachedStorage(val storage: MediaStorage, val cachedAtMs: Long)
    private val storageCache = HashMap<String, CachedStorage>()
    internal var storageClockMs: () -> Long = System::currentTimeMillis

    /** Sends whose prepares exist in this process, by account and operation id. */
    private val uploads = HashMap<String, UploadHandle>()

    /** Accounts whose media folder is being erased: no file or folder of theirs is created until they are admitted again. */
    private val purging = HashSet<String>()

    /** Running sends the person paused (`account|operation`). Any other pause the SDK reports is its own and is resumed. */
    private val userPaused = HashSet<String>()

    /** Imports whose handle is live in this process, by account and attachment key. */
    private val imports = HashMap<String, ImportHandle>()

    private class Prepared(val id: String, val generation: Long, val size: Long)

    /**
     * One send running here. [prepares] holds every prepare whose begin answered, recorded at once (before the first
     * chunk), so a stop finds a prepare whose upload has not ended. [stopping] is the stop asked for; [quiet] completes
     * when the send will begin, upload and finish nothing more (at the commit point or when it ends).
     */
    private class UploadHandle {
        val prepares = ArrayList<Prepared>()

        @Volatile var stopping = false
        val quiet = CompletableDeferred<Unit>()

        fun record(prepared: Prepared) = synchronized(this) {
            if (prepares.none { it.id == prepared.id }) prepares += prepared
        }
    }

    private class ImportHandle(val id: String, val generation: Long, val length: Long, @Volatile var paused: Boolean)

    override fun localFile(account: String, attachment: MediaAttachment): File? =
        stored(account, attachment)?.let { target ->
            verifyCachedFile(
                account = account,
                file = target,
                expectedSize = attachment.size,
                requireAudioHeader = attachment.voiceNote || VoiceNoteSpec.isVoiceNoteMime(attachment.declaredMime),
            )
        }

    override suspend fun locate(account: String, attachments: List<MediaAttachment>): List<File?> =
        withContext(Dispatchers.IO) { attachments.map { localFile(account, it) } }

    /**
     * Imports one attachment. The import keeps its durable SDK record across lock and process
     * death: a cancelled coroutine leaves it for the next start under the same operation id, and only the person's
     * cancel (or a terminal refusal) ends it. A ready import is written into the store by `attachment.import.export`.
     */
    override suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit): TransferState {
        localFile(account, attachment)?.let { return TransferState.Ready(it) }
        val target = stored(account, attachment) ?: return TransferState.Failed(1, retryable = false)
        val epoch = gate.epoch(account) ?: return TransferState.Failed(LOCKED.code, retryable = true, reason = "locked")
        val enableProblem = enable(account, epoch)
        if (enableProblem != null && !VoiceCacheIntegrity.isOfflineOrTransientEnableProblem(enableProblem)) {
            return MediaRefusals.stateFor(enableProblem)
        }
        val marker = withContext(Dispatchers.IO) { readPending(account, attachment) ?: Pending(attachment, null, false, 0) }
        writePending(account, marker)
        var attempt = marker.attempt
        var result = importOnce(account, epoch, attachment, target, attempt, marker.paused, progress)
        val windowOpen = attachment.availableUntil?.let { now() < it } == true
        if (result == TransferState.Expired && windowOpen) {
            // The one-hour import lease ran out, not the attachment: start once more from zero under a new operation.
            attempt++
            writePending(account, marker.copy(importId = null, attempt = attempt))
            progress(TransferState.Downloading(null))
            result = importOnce(account, epoch, attachment, target, attempt, marker.paused, progress)
            if (result == TransferState.Expired) result = TransferState.Failed(16, retryable = true, reason = "expired")
        }
        when {
            result is TransferState.Ready || result == TransferState.Expired || result == TransferState.Revoked ||
                result == TransferState.NotGrantee || result == TransferState.Cancelled -> clearPending(account, attachment)
            // A failed record never restarts; a retry needs a fresh operation. A lost connection keeps the record.
            result is TransferState.Failed && result.reason in RECORD_FAILED ->
                writePending(account, marker.copy(importId = null, attempt = attempt + 1, paused = false))
        }
        return result
    }

    private suspend fun importOnce(
        account: String,
        epoch: Long,
        attachment: MediaAttachment,
        target: File,
        attempt: Int,
        paused: Boolean,
        progress: (TransferState) -> Unit,
    ): TransferState {
        val key = handleKey(account, attachment)
        val begun = ask(account, epoch) {
            attachments.importBegin(
                RepositoryContext(account),
                SecretBody.fields {
                    publicText("message_id", attachment.messageId)
                    publicUnsigned("index", attachment.index.toULong())
                    publicText("operation_id", operation(attachment, attempt))
                },
            )
        }
        val start = when (begun) {
            is Reply.Problem -> return MediaRefusals.stateFor(begun.problem)
            is Reply.Body -> begun.json
        }
        val importId = start.text("import_id") ?: return TransferState.Failed(16, retryable = true)
        val generation = start.number("generation") ?: 1L
        val length = start.number("plaintext_length") ?: attachment.size
        val handle = ImportHandle(importId, generation, length, paused)
        synchronized(imports) { imports[key] = handle }
        readPending(account, attachment)?.let { writePending(account, it.copy(importId = importId)) }
        if (paused) {
            // A download the person paused before the process stopped stays paused after the record resumes.
            askJson(account, epoch) { attachments.transferPause(RepositoryContext(account), importBody(handle)) }
        }
        val meter = TransferMeter()
        fun report() {
            val fraction = meter.fraction
            progress(
                when {
                    handle.paused -> TransferState.Paused(fraction)
                    attachment.kind == MediaKind.VIDEO -> TransferState.Playable(fraction)
                    else -> TransferState.Downloading(fraction)
                },
            )
        }
        try {
            report()
            val outcome: TransferState? = coroutineScope {
                val ready = CompletableDeferred<Unit>()
                val watcher = launch {
                    events(account).collect { event ->
                        if (event.upload || event.importId != importId || event.generation != generation) return@collect
                        meter.update(event.generation, event.done, event.total)
                        if (event.phase == "ready") ready.complete(Unit)
                        report()
                    }
                }
                try {
                    var state = start.text("state")
                    var wait = 250L
                    while (state != "ready") {
                        // Events carry the byte counts; the status poll decides readiness, so a missed snapshot costs nothing.
                        if (!ready.isCompleted) pause(wait)
                        wait = (wait * 2).coerceAtMost(2_000L)
                        val status = ask(account, epoch) { attachments.importStatus(RepositoryContext(account), buildJsonObject { put("import_id", importId) }) }
                        state = when (status) {
                            is Reply.Problem -> return@coroutineScope MediaRefusals.stateFor(status.problem)
                            is Reply.Body -> status.json.text("state")
                        }
                    }
                    null
                } finally {
                    watcher.cancel()
                }
            }
            if (outcome != null) return outcome
            val written = store(account, epoch, handle, target, attachment) ?: return TransferState.Failed(16, retryable = true)
            if (written is TransferState.Ready) {
                ask(account, epoch) { attachments.importFinish(RepositoryContext(account), SecretBody.fields { publicText("import_id", importId) }) }
            }
            return written
        } finally {
            synchronized(imports) { if (imports[key] === handle) imports.remove(key) }
        }
    }

    /**
     * `attachment.import.export` straight into the store path; the read-out loop only for a pin without it. The SDK
     * refuses a destination with a symlinked ancestor, and Android's data directory is one (`/data/user/0` links to
     * `/data/data`), so the path it gets is the canonical one.
     */
    private suspend fun store(
        account: String,
        epoch: Long,
        handle: ImportHandle,
        target: File,
        attachment: MediaAttachment,
    ): TransferState? {
        val conversation = attachment.conversation
        if (!hasMethod(EXPORT)) return readOut(account, epoch, handle.id, handle.generation, target, attachment)
        val path = withContext(Dispatchers.IO) {
            if (prepareFolder(account, target.parentFile, conversation)) runCatching { target.canonicalPath }.getOrNull() else null
        } ?: return null
        val body = SecretBody.fields {
            publicText("import_id", handle.id)
            publicUnsigned("generation", handle.generation.toULong())
            chars("path", path.toCharArray())
        }
        return when (val exported = ask(account, epoch) { attachments.importExport(RepositoryContext(account), body) }) {
            is Reply.Problem -> MediaRefusals.stateFor(exported.problem)
            is Reply.Body -> withContext(Dispatchers.IO) { sealImportedFile(account, target, attachment) }
        }
    }

    private suspend fun readOut(
        account: String,
        epoch: Long,
        importId: String,
        generation: Long,
        target: File,
        attachment: MediaAttachment,
    ): TransferState? =
        withContext(Dispatchers.IO) {
            if (!prepareFolder(account, target.parentFile, attachment.conversation)) return@withContext null
            val staging = File(target.parentFile, target.name + ".part")
            try {
                FileOutputStream(staging).use { out ->
                    var offset = 0L
                    while (true) {
                        val body = SecretBody.fields {
                            publicText("import_id", importId)
                            publicUnsigned("generation", generation.toULong())
                            publicUnsigned("offset", offset.toULong())
                            publicUnsigned("max_bytes", CHUNK.toULong())
                        }
                        val reply = when (val read = ask(account, epoch) { attachments.importRead(RepositoryContext(account), body) }) {
                            is Reply.Problem -> return@withContext MediaRefusals.stateFor(read.problem)
                            is Reply.Body -> read.json
                        }
                        val encoded = reply.text("bytes").orEmpty()
                        val bytes = Base64.getUrlDecoder().decode(encoded)
                        try {
                            out.write(bytes)
                            offset += bytes.size
                        } finally {
                            bytes.fill(0)
                        }
                        if (reply.flag("eof") == true) break
                        if (bytes.isEmpty()) return@withContext null
                    }
                    out.fd.sync()
                }
                if (!staging.renameTo(target)) return@withContext null
                sealImportedFile(account, target, attachment)
            } finally {
                staging.delete()
            }
        }

    override suspend fun send(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
        prepared: suspend (PreparedSend) -> ClientResult<Unit>,
        delivered: (String) -> Unit,
        progress: (TransferState) -> Unit,
    ): ClientResult<SendReceipt> {
        if (items.isEmpty() || items.size > MediaAttachment.MAX_PER_MESSAGE || !usable(account) || !usable(operationId)) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        // A locked account sends nothing; the send waits in the outbox for the next unlock.
        val epoch = gate.epoch(account) ?: return ClientResult.Failed(LOCKED)
        val isNotepadTarget = NotepadSpec.isNotepadId(destination.conversation)
        val enableProblem = enable(account, epoch)
        if (enableProblem != null && !isNotepadTarget) {
            return ClientResult.Failed(enableProblem)
        }
        val budget = ThumbnailBudget.of(limits(account), caption, items.size)
        val thumbnails = ThumbnailBudget.keep(items.map { it.thumbnail?.bytes?.size }, budget)
        val handle = UploadHandle()
        val key = "$account|$operationId"
        synchronized(uploads) { uploads[key] = handle }
        try {
            items.forEachIndexed { index, item ->
                // A stop asked for while the previous item finished: no begin for this one.
                if (handle.stopping) return ClientResult.Failed(STOPPED)
                var one = prepare(account, epoch, destination, item, "$operationId:$index", index in thumbnails, handle) { fraction ->
                    progress(TransferState.Preparing((index + fraction) / items.size))
                }
                if (one is PrepareResult.Refused && MediaRefusals.code(one.problem) == "large_attachments") {
                    // Attachments were switched off for this account since the last enable: enable once and try again.
                    synchronized(enabled) { enabled -= account }
                    enable(account, epoch)?.let { return ClientResult.Failed(it) }
                    if (handle.stopping) return ClientResult.Failed(STOPPED)
                    one = prepare(account, epoch, destination, item, "$operationId:$index", index in thumbnails, handle) { fraction ->
                        progress(TransferState.Preparing((index + fraction) / items.size))
                    }
                }
                when (one) {
                    is PrepareResult.Done -> Unit
                    is PrepareResult.Refused -> return ClientResult.Failed(one.problem)
                }
            }
            val recorded = synchronized(handle) { handle.prepares.toList() }
            val ids = recorded.map { it.id }
            val body = sendBodyText(destination, caption, ids)
            // Nothing is begun, uploaded or finished after this point: a stop asked for now has every id it needs.
            handle.quiet.complete(Unit)
            // A lock that landed during the last prepare step: nothing is recorded or sent; the send waits for the unlock.
            if (!gate.isOpen(account, epoch)) return ClientResult.Failed(LOCKED)
            if (handle.stopping) return ClientResult.Failed(STOPPED)
            // The commit point: the prepares and the exact request are stored before anything can reach the peer, so a
            // delete for everyone can find them, and replay the identical request, after a restart. Without a stored
            // copy nothing is sent; the prepares stay for a retry under the same key.
            when (val committed = prepared(PreparedSend(ids, recorded.map { it.generation }, body))) {
                is ClientResult.Ready -> Unit
                is ClientResult.Failed -> return committed
                is ClientResult.Unavailable -> return ClientResult.Failed(NOT_STORED)
            }
            if (!gate.isOpen(account, epoch)) return ClientResult.Failed(LOCKED)
            progress(TransferState.Uploading(null))
            // Upload, key wrapping and grants all happen inside this one call; the transfer events report its bytes.
            val result = coroutineScope {
                val watcher = launch { watchUpload(account, epoch, key, handle, progress) }
                val checker = launch { checkPauses(account, epoch, key, handle) }
                try {
                    ask(account, epoch) { conversations.conversationSend(RepositoryContext(account, operationId), SecretBody.takeJson(body.toByteArray())) }
                } finally {
                    watcher.cancel()
                    checker.cancel()
                }
            }
            return when (result) {
                is Reply.Problem -> ClientResult.Failed(result.problem)
                is Reply.Body -> {
                    // The delivered id is learned whatever the delivery state: a delete for everyone needs it.
                    result.json.text("message_id")?.takeIf { usable(it) }?.let(delivered)
                    receipt(result.json, destination).also {
                        if (it is ClientResult.Ready && !it.value.pending) {
                            it.value.messageId?.let { settledId ->
                                persistOutbound(account, destination.conversation, settledId, items)
                            }
                            items.forEach { item -> item.file.delete() }
                            invalidateStorageCache(account)
                        }
                    }
                }
            }
        } finally {
            handle.quiet.complete(Unit)
            // An older send of the same key that ends late leaves the newer one's handle and the person's pause alone.
            val mine = synchronized(uploads) { (uploads[key] === handle).also { if (it) uploads.remove(key) } }
            if (mine) synchronized(userPaused) { userPaused -= key }
        }
    }

    /** The `conversation.send` request of a media send; an absent group stays absent, never null. */
    private fun sendBodyText(destination: MediaDestination, caption: String, prepares: List<String>): String = buildJsonObject {
        put("conversation_id", destination.conversation)
        put("text", caption)
        destination.group?.let { put("group_id", it) }
        put("prepares", buildJsonArray { prepares.forEach { add(buildJsonObject { put("prepare_id", it) }) } })
    }.toString()

    /** The send's answer: sent when every device got it, pending when async-queued, failed/unknown otherwise. */
    private fun receipt(body: JsonObject, destination: MediaDestination): ClientResult<SendReceipt> {
        val unknown = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        if (body.text("conversation_id") != destination.conversation) return unknown
        val deliveryObjects = (body["deliveries"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val deliveries = deliveryObjects.mapNotNull { it.text("state") }
        val partial = "submitted" in deliveries && "failed" in deliveries
        val message = body.text("message_id")?.takeIf { usable(it) }
        val clientMessageId = body.text("client_message_id")?.takeIf { usable(it) }
        val reason = body.text("reason")?.takeIf { usable(it) }
        val errorCode = body.text("error_code")?.takeIf { usable(it) }
            ?: deliveryObjects.firstNotNullOfOrNull { it.text("error_code")?.takeIf { code -> usable(code) } }
        return when (body.text("delivery_state")) {
            "submitted" -> if (message != null && !partial) {
                ClientResult.Ready(SendReceipt(message, pending = false, clientMessageId = clientMessageId))
            } else {
                unknown
            }
            "pending" -> if (!partial) {
                ClientResult.Ready(
                    SendReceipt(
                        messageId = message,
                        pending = true,
                        clientMessageId = clientMessageId,
                        reason = reason,
                    ),
                )
            } else {
                unknown
            }
            "failed" -> ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    if (errorCode == SendBlock.IDENTITY_CHANGE_PENDING) 4 else 16,
                    if (errorCode == SendBlock.IDENTITY_CHANGE_PENDING) ClientOutcome.REFUSED else ClientOutcome.NONE,
                    statusName = errorCode,
                    check = errorCode,
                ),
            )
            else -> unknown
        }
    }

    /**
     * Determinate upload progress of one send from its prepares' snapshots, weighted by plaintext size. A paused snapshot
     * of a send the person did not pause is the SDK's own (a lock drained the upload and the replay started paused): it
     * is resumed at once and shown as uploading, unless the account is locked.
     */
    private suspend fun watchUpload(account: String, epoch: Long, key: String, handle: UploadHandle, progress: (TransferState) -> Unit) {
        val prepares = synchronized(handle) { handle.prepares.toList() }
        val byId = prepares.associateBy { it.id }
        val weight = prepares.sumOf { it.size }.coerceAtLeast(1L)
        val meters = HashMap<String, Pair<Long, Float>>()
        val overall = TransferMeter()
        events(account).collect { event ->
            if (!event.upload) return@collect
            val prepared = byId[event.prepareId] ?: return@collect
            if (event.total > 0) meters[prepared.id] = event.generation to (event.done.toFloat() / event.total).coerceIn(0f, 1f)
            val done = prepares.sumOf { ((meters[it.id]?.second ?: 0f) * it.size).toLong() }
            val generations = meters.values.sumOf { it.first }
            val fraction = overall.update(generations, done, weight)
            val held = synchronized(userPaused) { key in userPaused }
            when (event.phase) {
                "uploading", "uploaded" -> progress(if (held) TransferState.Paused(fraction) else TransferState.Uploading(fraction))
                "paused" -> if (held) {
                    progress(TransferState.Paused(fraction))
                } else if (gate.isOpen(account, epoch)) {
                    resumeSystemPause(account, epoch, key, listOf(prepared.id))
                    progress(TransferState.Uploading(fraction))
                }
            }
        }
    }

    /**
     * A few looks at `attachment.transfer.list` after the send started, in case the one paused snapshot of an upload the
     * SDK started paused was missed. Nothing for a locked account or a send the person paused.
     */
    private suspend fun checkPauses(account: String, epoch: Long, key: String, handle: UploadHandle) {
        val mine = synchronized(handle) { handle.prepares.mapTo(HashSet()) { it.id } }
        for (wait in checkWaits) {
            pause(wait)
            if (!gate.isOpen(account, epoch)) return
            if (synchronized(userPaused) { key in userPaused }) continue
            val paused = listedPaused(account, epoch)?.filter { it in mine } ?: return
            resumeSystemPause(account, epoch, key, paused)
        }
    }

    /**
     * Upload prepares `attachment.transfer.list` reports paused for [account], read in [epoch]; null when the account
     * closed before or while it was read, so a list that answers after a lock is never acted on.
     */
    override suspend fun refreshListed(account: String, epoch: Long): Set<String>? {
        return listedPaused(account, epoch)?.toSet()
    }

    private suspend fun listedPaused(account: String, epoch: Long): List<String>? {
        val reply = askJson(account, epoch) { attachments.transferList(RepositoryContext(account), buildJsonObject { put("limit", 128) }) }
            ?: return null
        val listed = (reply as? CoreResult.Success)?.value?.get("body") as? JsonObject ?: return emptyList()
        return (listed["transfers"] as? JsonArray).orEmpty().mapNotNull { row ->
            val item = row as? JsonObject ?: return@mapNotNull null
            item.text("prepare_id")?.takeIf { item.text("direction") != "download" && item.flag("paused") == true }
        }
    }

    private suspend fun resumeSystemPause(account: String, epoch: Long, key: String, prepares: List<String>) {
        resumeListed(account, epoch, prepares) { synchronized(userPaused) { key in userPaused } }
    }

    /**
     * Resumes uploads the SDK paused on its own (a lock drained them). [held] says whether the person paused the send
     * meanwhile: then that prepare is skipped (one resumed just before is paused again) and the pass goes on with the
     * next, so one held upload never leaves the SDK-paused ones listed after it stuck.
     */
    override suspend fun resumeListed(account: String, epoch: Long, prepares: Collection<String>, held: (String) -> Boolean) {
        for (prepare in prepares) {
            if (held(prepare)) continue
            val body = buildJsonObject { put("prepare_id", prepare) }
            askJson(account, epoch) { attachments.transferResume(RepositoryContext(account), body) } ?: return
            // The person paused while the resume ran: their pause wins.
            if (held(prepare)) {
                askJson(account, epoch) { attachments.transferPause(RepositoryContext(account), body) }
                continue
            }
        }
    }

    private sealed interface PrepareResult {
        class Done(val prepared: Prepared) : PrepareResult
        class Refused(val problem: ClientProblem) : PrepareResult
    }

    private fun stopped() = PrepareResult.Refused(STOPPED)

    private suspend fun prepare(
        account: String,
        epoch: Long,
        destination: MediaDestination,
        item: StagedMedia,
        operation: String,
        withThumbnail: Boolean,
        handle: UploadHandle,
        progress: (Float) -> Unit,
    ): PrepareResult {
        val length = item.file.length()
        // A begin is never torn down while in flight: its answer carries the id a stop has to cancel. It is recorded at
        // once, before the first chunk.
        val begun = withContext(NonCancellable) {
            val reply = ask(account, epoch) {
                attachments.prepareBegin(
                    RepositoryContext(account),
                    SecretBody.fields {
                        publicText("operation_id", operation)
                        if (destination.group != null) {
                            publicText("kind", "group")
                            publicText("group_id", destination.group)
                        } else {
                            // As the reference CLI does, a direct conversation addresses its peer by the conversation id.
                            publicText("kind", "dm")
                            publicText("peer", destination.conversation)
                        }
                        chars("file_name", item.fileName.toCharArray())
                        publicText("mime", item.mime)
                    },
                )
            }
            if (reply is Reply.Body) {
                reply.json.text("prepare_id")?.let { id -> handle.record(Prepared(id, reply.json.number("generation") ?: 1L, length)) }
            }
            reply
        }
        val start = when (begun) {
            is Reply.Problem -> return PrepareResult.Refused(begun.problem)
            is Reply.Body -> begun.json
        }
        val prepareId = start.text("prepare_id") ?: return PrepareResult.Refused(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        val generation = start.number("generation") ?: 1L
        val prepared = Prepared(prepareId, generation, length)
        // Checkpoint after the begin: a stop asked for meanwhile ends here, and the stop cancels this prepare.
        if (handle.stopping) return stopped()
        // A repeated begin with the same operation returns the existing prepare; an accepted one is reused.
        if (start.text("state") != "accepting") return PrepareResult.Done(prepared)
        val hasher = digest()
        val failed = withContext(Dispatchers.IO) {
            item.file.inputStream().use { input ->
                val buffer = ByteArray(CHUNK)
                var offset = 0L
                while (true) {
                    val read = input.fill(buffer)
                    if (read <= 0) break
                    hasher.update(buffer, 0, read)
                    val encoded = Base64.getUrlEncoder().withoutPadding().encode(buffer.copyOf(read))
                    val chars = CharArray(encoded.size) { encoded[it].toInt().toChar() }
                    encoded.fill(0)
                    val body = SecretBody.fields {
                        publicText("prepare_id", prepareId)
                        publicUnsigned("generation", generation.toULong())
                        publicUnsigned("offset", offset.toULong())
                        chars("data_base64", chars)
                    }
                    when (val chunk = ask(account, epoch) { attachments.prepareChunk(RepositoryContext(account), body) }) {
                        is Reply.Problem -> return@withContext chunk.problem
                        is Reply.Body -> Unit
                    }
                    offset += read
                    if (length > 0) progress(offset.toFloat() / length)
                    // Checkpoint after each chunk.
                    if (handle.stopping) return@withContext STOPPED
                }
                buffer.fill(0)
                null
            }
        }
        if (failed != null) return PrepareResult.Refused(failed)
        // Checkpoint before the finish.
        if (handle.stopping) return stopped()
        val finish = ask(account, epoch) { attachments.prepareFinish(RepositoryContext(account), finishBody(prepared, hasher.hex(), item, withThumbnail)) }
        return when (finish) {
            is Reply.Problem -> PrepareResult.Refused(finish.problem)
            is Reply.Body -> PrepareResult.Done(prepared)
        }
    }

    /**
     * The finish body with the sent metadata (pixel size, length, animation, thumbnail, or canonical voice-note fields);
     * it holds no secret, so it is plain JSON. Contract rules:
     * - `"voice_note": true` is sent ONLY for voice notes (`false` is never emitted).
     * - Voice notes carry integer `duration_ms` (`1..=86_400_000`) and 64-bar `0..=100` `waveform`, and omit
     *   `width`, `height`, `animated`, and `thumbnail`.
     */
    private fun finishBody(prepared: Prepared, digestHex: String, item: StagedMedia, withThumbnail: Boolean): SecretBody {
        val json = buildJsonObject {
            put("prepare_id", prepared.id)
            put("generation", prepared.generation)
            put("plaintext_length", prepared.size)
            put("plaintext_digest", digestHex)
            if (item.voiceNote) {
                put("voice_note", true)
                val validDuration = (item.durationMs ?: VoiceNoteSpec.MIN_DURATION_MS)
                    .coerceIn(1L, VoiceNoteSpec.MAX_WIRE_DURATION_MS)
                put("duration_ms", validDuration)
                val bars = VoiceNoteSpec.sanitizeWireWaveform(item.waveform)
                put("waveform", buildJsonArray { bars.forEach { add(JsonPrimitive(it)) } })
            } else {
                val width = item.width
                val height = item.height
                if (width != null && height != null && width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION) {
                    put("width", width)
                    put("height", height)
                }
                item.durationMs?.takeIf { it > 0 }?.let { put("duration_ms", it.toString()) }
                item.animated?.let { put("animated", it) }
                item.thumbnail?.takeIf { withThumbnail && it.usable() }?.let { thumb ->
                    put(
                        "thumbnail",
                        buildJsonObject {
                            put("mime_type", thumb.mime)
                            put("width", thumb.width)
                            put("height", thumb.height)
                            put("encoded_image_base64", Base64.getUrlEncoder().withoutPadding().encodeToString(thumb.bytes))
                        },
                    )
                }
            }
        }
        return SecretBody.takeJson(json.toString().toByteArray())
    }

    private fun MediaThumbnail.usable() = (mime == "image/jpeg" || mime == "image/webp") &&
        width in 1..THUMBNAIL_EDGE && height in 1..THUMBNAIL_EDGE && bytes.isNotEmpty() && bytes.size <= THUMBNAIL_BYTES

    override suspend fun pauseUpload(account: String, operationId: String, paused: Boolean): ClientResult<Unit> {
        val key = "$account|$operationId"
        val handle = synchronized(uploads) { uploads[key] }
            ?: return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_ready"))
        // Recorded before the call, so the paused snapshot it causes is known as the person's own.
        synchronized(userPaused) { if (paused) userPaused += key else userPaused -= key }
        val epoch = gate.epoch(account) ?: return ClientResult.Failed(LOCKED)
        val prepares = synchronized(handle) { handle.prepares.toList() }
        for (prepared in prepares) {
            val body = buildJsonObject { put("prepare_id", prepared.id) }
            val result = askJson(account, epoch) {
                if (paused) attachments.transferPause(RepositoryContext(account), body) else attachments.transferResume(RepositoryContext(account), body)
            } ?: return ClientResult.Failed(LOCKED)
            if (result is CoreResult.Failure) return ClientResult.Failed(result.error.appProblem())
        }
        return ClientResult.Ready(Unit)
    }

    override fun requestStop(account: String, operationId: String): SendStop? {
        val handle = synchronized(uploads) { uploads["$account|$operationId"] } ?: return null
        handle.stopping = true
        return object : SendStop {
            override suspend fun settle(): Boolean {
                // The send stops at its next checkpoint; only then is the list of prepares it began final.
                handle.quiet.await()
                val epoch = gate.epoch(account) ?: return false
                val prepares = synchronized(handle) { handle.prepares.toList() }
                // Read first, like every cancel here: a prepare already `cleaning` or `fenced` is never cancelled again.
                // Stopped only when every prepare it began is now `fenced` or unknown to the SDK.
                var stopped = true
                for (prepared in prepares) {
                    val state = settle(account, epoch, prepared.id)
                    if (state != "fenced" && state != NOT_OWNER) stopped = false
                }
                return stopped
            }
        }
    }

    override fun stopRequested(account: String, operationId: String): Boolean =
        synchronized(uploads) { uploads["$account|$operationId"] }?.stopping == true

    /**
     * Whether a send whose request may have been issued can start again under a new key: each of its [prepares] is read
     * and, unless already `cleaning` or `fenced`, cancelled. [NewKey.ALLOWED] only when at least one reads `fenced`
     * afterwards, which proves the old key never delivered; [NewKey.STAY] when all read `cleaning`, one is unknown to the
     * SDK, or there are none; [NewKey.UNKNOWN] when a state could not be obtained.
     */
    override suspend fun retireForNewKey(account: String, prepares: List<String>): NewKey {
        val epoch = gate.epoch(account) ?: return NewKey.UNKNOWN
        val after = ArrayList<String>()
        for (prepare in prepares) after += settle(account, epoch, prepare) ?: return NewKey.UNKNOWN
        return when {
            after.isEmpty() || after.any { it == NOT_OWNER } -> NewKey.STAY
            after.any { it == "fenced" } -> NewKey.ALLOWED
            else -> NewKey.STAY
        }
    }

    /**
     * The delete procedure for a send that may have left this device. Nothing is decided from a state read before this
     * device's own cancel, nor from the refusal of the send's own call:
     *
     * 1. A message id already known ([known]: the send's own success, or an earlier run) goes straight to the delete.
     * 2. Each prepare is read; a `cleaning` or `fenced` one is never cancelled again (a second cancel would turn
     *    `cleaning` into `fenced` and forge the proof). The others are cancelled; the cancel's answer is the state after it.
     * 3. A state that could not be obtained stops the run (it continues at the next open). A prepare the SDK no longer
     *    knows leaves it undecided. A `fenced` prepare proves nothing was delivered. Only when every prepare is `cleaning`:
     * 4. The send is replayed under its key with the identical body. It cannot deliver: a completed send answers from
     *    the SDK's journal with its stored message id, anything else is refused `cancelled` before any upload.
     * 5. With the id: delete for everyone under `delete:<operation>`, then revoke. [learn] keeps the id first, so a
     *    retry deletes it without a new cancel.
     */
    override suspend fun runDelete(job: DeleteJob, epoch: Long, known: () -> String?, learn: suspend (String) -> Unit): DeleteEnd {
        val account = job.account
        if (!gate.isOpen(account, epoch)) return DeleteEnd.STOPPED
        known()?.let { return erase(job, epoch, it) }
        // No prepare ids recorded although the send may have gone: nothing proves anything.
        if (job.prepares.isEmpty()) return DeleteEnd.UNDECIDED
        val after = ArrayList<String?>()
        for (prepare in job.prepares) {
            val state = settle(account, epoch, prepare) ?: return DeleteEnd.STOPPED
            known()?.let { return erase(job, epoch, it) }
            after += state.takeIf { it != NOT_OWNER }
        }
        return when {
            after.any { it == null } -> DeleteEnd.UNDECIDED
            after.any { it == "fenced" } -> DeleteEnd.NEVER_DELIVERED
            // Without the exact request held, the stored answer cannot be asked for: undecided, never "never sent".
            after.all { it == "cleaning" } && job.body == null -> DeleteEnd.UNDECIDED
            after.all { it == "cleaning" } -> when (val answer = storedAnswer(job, epoch, known)) {
                is ReplayAnswer.Delivered -> {
                    learn(answer.messageId)
                    if (!gate.isOpen(account, epoch)) DeleteEnd.STOPPED else erase(job, epoch, answer.messageId)
                }
                ReplayAnswer.NoAnswer -> DeleteEnd.STOPPED
                ReplayAnswer.NoId, ReplayAnswer.Refused, ReplayAnswer.Busy, ReplayAnswer.Other -> DeleteEnd.UNDECIDED
            }
            // A state name this client does not know.
            else -> DeleteEnd.UNDECIDED
        }
    }

    /**
     * The state of [prepare] after this device's cancel: the cancel's own answer, or the read state when it was already
     * `cleaning` or `fenced`. [NOT_OWNER] when the SDK does not know it; null when no state could be obtained.
     */
    private suspend fun settle(account: String, epoch: Long, prepare: String): String? {
        var read = status(account, epoch, prepare) ?: return null
        repeat(2) { attempt ->
            if (read.state == NOT_OWNER || read.state in CANCELLED) return read.state
            when (val cancelled = cancel(account, epoch, prepare, read.generation)) {
                null -> return null
                STALE -> {
                    if (attempt == 1) return null
                    read = status(account, epoch, prepare) ?: return null
                }
                else -> return cancelled
            }
        }
        return null
    }

    private class PrepareRead(val state: String, val generation: Long)

    private suspend fun status(account: String, epoch: Long, prepare: String): PrepareRead? =
        when (val status = ask(account, epoch) { attachments.prepareStatus(RepositoryContext(account), buildJsonObject { put("prepare_id", prepare) }) }) {
            is Reply.Problem -> if (MediaRefusals.code(status.problem) == NOT_OWNER) PrepareRead(NOT_OWNER, 0) else null
            is Reply.Body -> status.json.text("state")?.let { PrepareRead(it, status.json.number("generation") ?: 1L) }
        }

    /** `attachment.prepare.cancel`: the state after the cancel, [STALE], [NOT_OWNER], or null without an answer. */
    private suspend fun cancel(account: String, epoch: Long, prepare: String, generation: Long): String? {
        val reply = ask(account, epoch) {
            attachments.prepareCancel(
                RepositoryContext(account),
                SecretBody.fields {
                    publicText("prepare_id", prepare)
                    publicUnsigned("generation", generation.toULong())
                },
            )
        }
        return when (reply) {
            is Reply.Problem -> when (MediaRefusals.code(reply.problem)) {
                STALE -> STALE
                NOT_OWNER -> NOT_OWNER
                else -> null
            }
            is Reply.Body -> reply.json.text("state")
        }
    }

    /** Step 4: the SDK's stored answer for the key; every prepare already reads `cleaning`, so it cannot deliver. */
    private suspend fun storedAnswer(job: DeleteJob, epoch: Long, known: () -> String?): ReplayAnswer {
        val account = job.account
        val body = job.body ?: return ReplayAnswer.Other
        var waits = 0
        while (true) {
            known()?.let { return ReplayAnswer.Delivered(it) }
            val reply = ask(account, epoch) {
                // The stored request object itself, never one rebuilt from what the screen shows.
                conversations.conversationSend(RepositoryContext(account, job.operation), SecretBody.takeJson(body.toByteArray()))
            }
            val answer = when (reply) {
                is Reply.Body -> reply.json.text("message_id")?.takeIf { usable(it) }?.let { ReplayAnswer.Delivered(it) }
                    ?: if (reply.json.text("delivery_state") == "pending") {
                        statusAnswer(account, epoch, job.operation)
                    } else {
                        ReplayAnswer.NoId
                    }
                is Reply.Problem -> when {
                    SendRefusals.reconcile(reply.problem) -> ReplayAnswer.Busy
                    MediaRefusals.code(reply.problem) == "cancelled" -> ReplayAnswer.Refused
                    SendRefusals.noAnswer(reply.problem) -> ReplayAnswer.NoAnswer
                    else -> ReplayAnswer.Other
                }
            }
            if (answer != ReplayAnswer.Busy || waits >= reconcileWaits.size) return answer
            pause(reconcileWaits[waits++])
            if (!gate.isOpen(account, epoch)) return ReplayAnswer.NoAnswer
        }
    }

    /** Resolves a `delivery_state: "pending"` replay via `conversation.send.status` before concluding `NoId`. */
    private suspend fun statusAnswer(account: String, epoch: Long, operation: String): ReplayAnswer {
        val reply = ask(account, epoch) {
            conversations.conversationSendStatus(
                RepositoryContext(account),
                buildJsonObject { put("operation_id", operation) },
            )
        }
        return when (reply) {
            is Reply.Body -> {
                reply.json.text("message_id")?.takeIf { usable(it) }?.let { return ReplayAnswer.Delivered(it) }
                if (reply.json.flag("cancelled") == true) return ReplayAnswer.Refused
                when (reply.json.text("phase")) {
                    "completed", "failed" -> ReplayAnswer.NoId
                    else -> ReplayAnswer.Busy
                }
            }
            is Reply.Problem -> if (SendRefusals.noAnswer(reply.problem)) ReplayAnswer.NoAnswer else ReplayAnswer.Busy
        }
    }

    /** Step 5: delete for everyone with the SDK's id, then revoke its grants; a message already gone counts as deleted. */
    private suspend fun erase(job: DeleteJob, epoch: Long, message: String): DeleteEnd {
        val account = job.account
        val body = SecretBody.fields {
            publicText("conversation_id", job.conversation)
            publicText("message_id", message)
            publicText("scope", "everyone")
        }
        val deleted = ask(account, epoch) { conversations.conversationDelete(RepositoryContext(account, DELETE_KEY + job.operation), body) }
        if (deleted is Reply.Problem && MediaRefusals.code(deleted.problem) !in GONE) {
            return if (SendRefusals.noAnswer(deleted.problem)) DeleteEnd.STOPPED else DeleteEnd.NOT_DELETED
        }
        purge(account, message)
        // Idempotent after the delete. A retirement still pending is retried at the next open.
        return if (revokeSettled(account, epoch, message)) DeleteEnd.DELETED else DeleteEnd.REVOKE_PENDING
    }

    /** `attachment.revoke` of a deleted message; false while the SDK reports the retirement still pending or gave no answer. */
    override suspend fun revokeSettled(account: String, epoch: Long, message: String): Boolean =
        when (val revoked = ask(account, epoch) { attachments.revoke(RepositoryContext(account), SecretBody.fields { publicText("message_id", message) }) }) {
            is Reply.Body -> revoked.json.flag("retirement_pending") != true
            is Reply.Problem -> MediaRefusals.code(revoked.problem) != "retirement_pending" && !SendRefusals.noAnswer(revoked.problem)
        }

    /** Hides a message this device knows only locally, the way "Delete from my devices" does; no delete for everyone. */
    override suspend fun deleteLocally(account: String, conversation: String, message: String, operationId: String): Boolean {
        val epoch = gate.epoch(account) ?: return false
        val body = SecretBody.fields {
            publicText("conversation_id", conversation)
            publicText("message_id", message)
            publicText("scope", "local")
        }
        val deleted = ask(account, epoch) { conversations.conversationDelete(RepositoryContext(account, operationId), body) }
        purge(account, message)
        return deleted is Reply.Body || (deleted is Reply.Problem && MediaRefusals.code(deleted.problem) in GONE)
    }

    override suspend fun pauseDownload(account: String, attachment: MediaAttachment, paused: Boolean): ClientResult<Unit> {
        readPending(account, attachment)?.let { writePending(account, it.copy(paused = paused)) }
        val handle = synchronized(imports) { imports[handleKey(account, attachment)] } ?: return ClientResult.Ready(Unit)
        val epoch = gate.epoch(account) ?: return ClientResult.Failed(LOCKED)
        handle.paused = paused
        val body = importBody(handle)
        val result = askJson(account, epoch) {
            if (paused) attachments.transferPause(RepositoryContext(account), body) else attachments.transferResume(RepositoryContext(account), body)
        } ?: return ClientResult.Failed(LOCKED)
        return when (result) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> ClientResult.Ready(Unit)
        }
    }

    override suspend fun cancelDownload(account: String, attachment: MediaAttachment) {
        val epoch = gate.epoch(account) ?: return
        val handle = synchronized(imports) { imports[handleKey(account, attachment)] }
        val importId = handle?.id ?: readPending(account, attachment)?.importId
        if (importId != null) {
            ask(account, epoch) { attachments.importCancel(RepositoryContext(account), SecretBody.fields { publicText("import_id", importId) }) }
        }
        clearPending(account, attachment)
    }

    override suspend fun limits(account: String): MediaLimits {
        synchronized(limitCache) { limitCache[account] }?.let { return it }
        if (!hasMethod(LIMITS) || !usable(account)) return MediaLimits.DEFAULT
        val epoch = gate.epoch(account) ?: return MediaLimits.DEFAULT
        val read = when (val reply = askJson(account, epoch) { attachments.limits(RepositoryContext(account), JsonObject(emptyMap())) }) {
            null, is CoreResult.Failure -> return MediaLimits.DEFAULT
            is CoreResult.Success -> reply.value["body"] as? JsonObject ?: return MediaLimits.DEFAULT
        }
        val devices = (read["max_devices"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..4096 }?.toInt() ?: MediaLimits.DEFAULT.maxDevices
        val ceiling = (read["encoded_ceiling"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        return MediaLimits(devices, ceiling).also { limits -> synchronized(limitCache) { limitCache[account] = limits } }
    }

    override fun reader(account: String, attachment: MediaAttachment): ImportReader? {
        val handle = synchronized(imports) { imports[handleKey(account, attachment)] } ?: return null
        val epoch = gate.epoch(account) ?: return null
        return object : ImportReader {
            override val length: Long = handle.length

            override suspend fun read(offset: Long, max: Int): ByteArray {
                // The SDK refuses the whole file in one span before it is ready; the player asks again for the rest.
                var take = max.coerceIn(1, CHUNK).toLong().coerceAtMost(length - offset)
                if (offset == 0L && take >= length && length > 1) take = length - 1
                if (take <= 0) return ByteArray(0)
                val body = SecretBody.fields {
                    publicText("import_id", handle.id)
                    publicUnsigned("generation", handle.generation.toULong())
                    publicUnsigned("offset", offset.toULong())
                    publicUnsigned("max_bytes", take.toULong())
                }
                return when (val read = ask(account, epoch) { attachments.importRead(RepositoryContext(account), body) }) {
                    is Reply.Problem -> throw IOException(MediaRefusals.code(read.problem) ?: "read_failed")
                    is Reply.Body -> Base64.getUrlDecoder().decode(read.json.text("bytes").orEmpty())
                }
            }

            override suspend fun verified(): Long? =
                when (val status = ask(account, epoch) { attachments.importStatus(RepositoryContext(account), buildJsonObject { put("import_id", handle.id) }) }) {
                    is Reply.Problem -> null
                    is Reply.Body -> status.json.number("accepted_through")
                }
        }
    }

    override suspend fun pendingDownloads(account: String): List<PendingDownload> {
        if (!usable(account)) return emptyList()
        val epoch = gate.epoch(account) ?: return emptyList()
        val markers = withContext(Dispatchers.IO) {
            folder(account)?.listFiles()?.filter { it.isDirectory }?.flatMap { conversation ->
                conversation.listFiles()?.filter { it.isFile && it.name.endsWith(PENDING) }.orEmpty()
            }.orEmpty().mapNotNull { decodePending(account, it) }
        }
        if (markers.isEmpty()) return emptyList()
        val fractions = transferFractions(account, epoch) ?: return emptyList()
        return markers.filter { localFile(account, it.attachment) == null }.map { marker ->
            PendingDownload(marker.attachment, marker.paused, marker.importId?.let { fractions[it] })
        }
    }

    /** Download fractions by import id from `attachment.transfer.list`, following its cursor. */
    private suspend fun transferFractions(account: String, epoch: Long): Map<String, Float>? {
        val found = HashMap<String, Float>()
        var cursor: String? = null
        repeat(LIST_PAGES) {
            val body = buildJsonObject {
                put("limit", 128)
                cursor?.let { put("cursor", it) }
            }
            val page = when (val reply = askJson(account, epoch) { attachments.transferList(RepositoryContext(account), body) }) {
                null -> return null
                is CoreResult.Failure -> return found
                is CoreResult.Success -> reply.value["body"] as? JsonObject ?: return found
            }
            (page["transfers"] as? JsonArray)?.forEach { row ->
                val item = row as? JsonObject ?: return@forEach
                if (item.text("direction") != "download") return@forEach
                val id = item.text("import_id") ?: return@forEach
                val total = item.number("total_bytes") ?: return@forEach
                val done = item.number("verified_bytes") ?: 0L
                if (total > 0) found[id] = ((done.coerceAtMost(total) * 100 / total) / 100f)
            }
            cursor = page.text("next_cursor")?.takeIf { it.length <= 8192 } ?: return found
        }
        return found
    }

    override suspend fun revoke(account: String, message: String): ClientResult<Unit> {
        if (!usable(account) || !usable(message)) return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        val epoch = gate.epoch(account) ?: return ClientResult.Failed(LOCKED)
        return when (val result = ask(account, epoch) { attachments.revoke(RepositoryContext(account), SecretBody.fields { publicText("message_id", message) }) }) {
            is Reply.Problem -> ClientResult.Failed(result.problem)
            is Reply.Body -> ClientResult.Ready(Unit)
        }
    }

    override suspend fun purge(account: String, message: String) {
        withContext(Dispatchers.IO) {
            val folder = folder(account) ?: return@withContext
            val prefix = hash(message) + "-"
            // One folder per conversation: listing folders, never reading files.
            folder.listFiles()?.filter { it.isDirectory }?.forEach { conversation ->
                conversation.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
            }
        }
        invalidateStorageCache(account)
    }

    override suspend fun purgeConversation(account: String, conversation: String) {
        withContext(Dispatchers.IO) {
            if (!usable(conversation)) return@withContext
            folder(account)?.let { File(it, hash(conversation)).deleteRecursively() }
        }
        invalidateStorageCache(account)
    }

    override suspend fun conversationStorageBytes(account: String, conversation: String): Long = withContext(Dispatchers.IO) {
        if (!usable(account) || !usable(conversation)) return@withContext 0L
        val conversationDir = folder(account)?.let { File(it, hash(conversation)) } ?: return@withContext 0L
        if (!conversationDir.isDirectory) return@withContext 0L
        sumCountedFilesFlat(conversationDir)
    }

    override fun cachedStorage(account: String): MediaStorage? {
        if (!usable(account)) return null
        val nowMs = storageClockMs()
        return synchronized(storageCache) {
            storageCache[account]?.takeIf { nowMs - it.cachedAtMs < STORAGE_CACHE_TTL_MS }?.storage
        }
    }

    override suspend fun storage(account: String): MediaStorage = withContext(Dispatchers.IO) {
        if (!usable(account)) return@withContext MediaStorage(0, 0, emptyList())
        cachedStorage(account)?.let { return@withContext it }
        val conversations = folder(account)?.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
            val id = readMarker(account, dir)?.takeIf { usable(it) } ?: return@mapNotNull null
            ConversationUsage(id, sumCountedFilesFlat(dir))
        }.orEmpty().filter { it.bytes > 0 }.sortedByDescending { it.bytes }
        val outboxDir = File(root, ROOT + "/" + hash(account) + "/outbox")
        val outbox = if (outboxDir.isDirectory) sumRegularFilesFlat(outboxDir) else 0L
        MediaStorage(conversations.sumOf { it.bytes } + outbox, outbox, conversations).also { result ->
            synchronized(storageCache) { storageCache[account] = CachedStorage(result, storageClockMs()) }
        }
    }

    override suspend fun evict(account: String, nowMs: Long): Long = withContext(Dispatchers.IO) {
        val outboxDir = File(root, ROOT + "/" + hash(account) + "/outbox")
        if (!usable(account) || isPurging(account) || !outboxDir.isDirectory) return@withContext 0L
        val stale = outboxDir.listFiles()?.filter { it.isFile && nowMs - it.lastModified() > MediaRetention.OUTBOX_MAX_AGE_MS }.orEmpty()
        val removed = stale.sumOf { file -> file.length().also { if (!file.delete()) return@sumOf 0L } }
        if (removed > 0L) invalidateStorageCache(account)
        removed
    }

    private fun invalidateStorageCache(account: String) {
        synchronized(storageCache) { storageCache.remove(account) }
    }

    private fun sumCountedFilesFlat(dir: File): Long {
        val files = dir.listFiles() ?: return 0L
        var sum = 0L
        for (file in files) {
            if (file.isFile && file.counted()) sum += file.length()
        }
        return sum
    }

    private fun sumRegularFilesFlat(dir: File): Long {
        val files = dir.listFiles() ?: return 0L
        var sum = 0L
        for (file in files) {
            if (file.isFile) sum += file.length()
        }
        return sum
    }

    override fun admit(account: String) {
        synchronized(purging) { purging -= account }
    }

    private fun isPurging(account: String) = synchronized(purging) { account in purging }

    /**
     * Sign-out and removal. Every download of the account the SDK still holds is cancelled (live handles, download markers
     * and what `attachment.transfer.list` reports), then the account's media folder (store, markers, outbox) is erased.
     * Until the account is admitted again nothing recreates a folder of it, so a download that finishes during the purge
     * cannot write the account back. The account is closed first; only the purge's own three calls reach the SDK for it
     * (`attachment.import.cancel`, `attachment.prepare.cancel`, `attachment.transfer.list`), and only while the SDK
     * account is still open. [prepares] are the prepares of unsent and deleting sends the queue knows.
     */
    override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) {
        if (!usable(account)) return
        gate.close(account)
        synchronized(purging) { purging += account }
        val cancels = LinkedHashMap<String, Long>()
        synchronized(uploads) {
            uploads.entries.filter { it.key.startsWith("$account|") }.forEach { (_, handle) ->
                synchronized(handle) { handle.prepares.forEach { cancels[it.id] = it.generation } }
            }
        }
        prepares.forEach { (prepare, generation) -> if (prepare !in cancels) cancels[prepare] = generation }
        for ((prepare, generation) in cancels) {
            // The purge reads no status: one cancel with the generation known here, never retried; a stale one expires
            // with its lease.
            call(
                attachments.prepareCancel(
                    RepositoryContext(account),
                    SecretBody.fields {
                        publicText("prepare_id", prepare)
                        publicUnsigned("generation", generation.toULong())
                    },
                ),
            )
        }
        val importIds = LinkedHashSet<String>()
        synchronized(imports) {
            imports.entries.filter { it.key.startsWith("$account|") }.forEach { importIds += it.value.id }
        }
        withContext(Dispatchers.IO) {
            folder(account)?.listFiles()?.filter { it.isDirectory }?.forEach { conversation ->
                conversation.listFiles()?.filter { it.isFile && it.name.endsWith(PENDING) }?.forEach { marker ->
                    decodePending(account, marker)?.importId?.let { importIds += it }
                }
            }
        }
        importIds += listedDownloads(account)
        for (importId in importIds) {
            call(attachments.importCancel(RepositoryContext(account), SecretBody.fields { publicText("import_id", importId) }))
        }
        withContext(Dispatchers.IO) { File(root, ROOT + "/" + hash(account)).deleteRecursively() }
        synchronized(limitCache) { limitCache.remove(account) }
        synchronized(enabled) { enabled -= account }
        invalidateStorageCache(account)
    }

    /** Import ids of the account's downloads `attachment.transfer.list` reports, following its cursor. */
    private suspend fun listedDownloads(account: String): List<String> {
        val found = ArrayList<String>()
        var cursor: String? = null
        repeat(LIST_PAGES) {
            val body = buildJsonObject {
                put("limit", 128)
                cursor?.let { put("cursor", it) }
            }
            val page = when (val reply = attachments.transferList(RepositoryContext(account), body)) {
                is CoreResult.Failure -> return found
                is CoreResult.Success -> reply.value["body"] as? JsonObject ?: return found
            }
            (page["transfers"] as? JsonArray)?.forEach { row ->
                val item = row as? JsonObject ?: return@forEach
                if (item.text("direction") == "download") item.text("import_id")?.let { found += it }
            }
            cursor = page.text("next_cursor")?.takeIf { it.length <= 8192 } ?: return found
        }
        return found
    }

    override suspend fun usage(account: String): Long = withContext(Dispatchers.IO) {
        if (!usable(account)) return@withContext 0L
        var total = 0L
        folder(account)?.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                total += sumCountedFilesFlat(entry)
            } else if (entry.isFile && entry.counted()) {
                total += entry.length()
            }
        }
        val outboxDir = File(root, ROOT + "/" + hash(account) + "/outbox")
        if (outboxDir.isDirectory) total += sumCountedFilesFlat(outboxDir)
        total
    }

    override fun outbox(account: String): File? =
        if (!usable(account) || isPurging(account)) null else File(root, ROOT + "/" + hash(account) + "/outbox").apply { mkdirs() }

    override suspend fun copyToOutbox(account: String, source: File, fileName: String, mime: String): StagedMedia? =
        withContext(Dispatchers.IO) {
            val folder = outbox(account) ?: return@withContext null
            if (!source.isFile || fileName.isEmpty() || mime.isEmpty()) return@withContext null
            val copy = File.createTempFile("forward", ".bin", folder)
            try {
                source.copyTo(copy, overwrite = true)
                invalidateStorageCache(account)
                StagedMedia(copy, fileName, mime)
            } catch (cancelled: CancellationException) {
                copy.delete()
                throw cancelled
            } catch (_: Exception) {
                copy.delete()
                null
            }
        }

    override suspend fun persistOutbound(
        account: String,
        conversation: String,
        messageId: String,
        items: List<StagedMedia>,
    ) {
        if (!usable(account) || !usable(messageId) || items.isEmpty() || isPurging(account)) return
        withContext(Dispatchers.IO) {
            items.forEachIndexed { index, item ->
                if (index !in 0 until MediaAttachment.MAX_PER_MESSAGE || isPurging(account)) return@forEachIndexed
                val source = item.file
                if (!VoiceCacheIntegrity.isRegularFile(source)) return@forEachIndexed
                val sourceLen = source.length()
                if (sourceLen <= 0L) return@forEachIndexed
                val requireAudio = item.voiceNote || VoiceNoteSpec.isVoiceNoteMime(item.mime)
                if (requireAudio && !VoiceCacheIntegrity.hasValidAudioHeader(source)) return@forEachIndexed
                val attachment = MediaAttachment(
                    messageId = messageId,
                    index = index,
                    kind = MediaAttachment.kindOf(item.mime, item.fileName),
                    declaredMime = item.mime,
                    fileName = item.fileName,
                    size = sourceLen,
                    conversation = conversation,
                    width = item.width,
                    height = item.height,
                    durationMs = item.durationMs,
                    animated = item.animated,
                    voiceNote = item.voiceNote,
                    voicePlayed = true,
                    waveform = item.waveform,
                )
                val target = stored(account, attachment) ?: return@forEachIndexed
                if (verifyCachedFile(account, target, sourceLen, requireAudio) != null) return@forEachIndexed
                if (!prepareFolder(account, target.parentFile, conversation)) return@forEachIndexed
                val staging = File(target.parentFile, target.name + ".outbound.tmp")
                try {
                    val digest = org.bouncycastle.crypto.digests.Blake3Digest()
                    var total = 0L
                    source.inputStream().use { input ->
                        FileOutputStream(staging).use { out ->
                            val buf = ByteArray(65_536)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    digest.update(buf, 0, n)
                                    out.write(buf, 0, n)
                                    total += n
                                }
                            }
                            out.flush()
                            out.fd.sync()
                        }
                    }
                    if (total != sourceLen || total <= 0L || isPurging(account)) return@forEachIndexed
                    val hashBytes = ByteArray(digest.digestSize)
                    digest.doFinal(hashBytes, 0)
                    val blake3Hex = hashBytes.joinToString("") { "%02x".format(it) }
                    if (!staging.renameTo(target)) return@forEachIndexed
                    writeDigestSidecar(account, digestFile(target), total, blake3Hex)
                    invalidateStorageCache(account)
                } catch (cancelled: CancellationException) {
                    staging.delete()
                    throw cancelled
                } catch (_: Exception) {
                    staging.delete()
                } finally {
                    if (staging.exists()) staging.delete()
                }
            }
        }
    }

    private fun digestFile(storedFile: File): File = File(storedFile.parentFile, storedFile.name + DIGEST)

    private fun evictCorrupt(file: File, sidecar: File) {
        runCatching { file.delete() }
        runCatching { sidecar.delete() }
    }

    private fun writeDigestSidecar(account: String, sidecar: File, byteLength: Long, blake3Hex: String) {
        if (isPurging(account)) return
        val plain = VoiceCacheIntegrity.encodeSidecarPayload(byteLength, blake3Hex).toByteArray(Charsets.UTF_8)
        try {
            writeSealed(sidecar, cipher.seal(plain, associated(DIGEST_PURPOSE, account)))
        } catch (_: Exception) {
            // If sealing fails, leave no partial sidecar.
        } finally {
            plain.fill(0)
        }
    }

    private fun readDigestSidecar(account: String, sidecar: File): Pair<Long, String>? {
        if (!VoiceCacheIntegrity.isRegularFile(sidecar)) return null
        val plain = try {
            cipher.open(sidecar.readBytes(), associated(DIGEST_PURPOSE, account))
        } catch (_: Exception) {
            return null
        }
        return try {
            VoiceCacheIntegrity.decodeSidecarPayload(String(plain, Charsets.UTF_8))
        } finally {
            plain.fill(0)
        }
    }

    private fun verifyCachedFile(
        account: String,
        file: File,
        expectedSize: Long,
        requireAudioHeader: Boolean,
    ): File? {
        if (!file.exists()) return null
        val sidecar = digestFile(file)
        if (!VoiceCacheIntegrity.isRegularFile(file)) {
            evictCorrupt(file, sidecar)
            return null
        }
        val len = file.length()
        if (len <= 0L || (expectedSize > 0L && len != expectedSize)) {
            evictCorrupt(file, sidecar)
            return null
        }
        if (requireAudioHeader && !VoiceCacheIntegrity.hasValidAudioHeader(file)) {
            evictCorrupt(file, sidecar)
            return null
        }
        if (sidecar.exists()) {
            val recorded = readDigestSidecar(account, sidecar)
            val actual = VoiceCacheIntegrity.blake3File(file)
            if (recorded == null || actual == null || recorded.first != actual.first || recorded.second != actual.second) {
                evictCorrupt(file, sidecar)
                return null
            }
        } else {
            val actual = VoiceCacheIntegrity.blake3File(file)
            if (actual == null || actual.first != len) {
                evictCorrupt(file, sidecar)
                return null
            }
            if (!isPurging(account)) {
                writeDigestSidecar(account, sidecar, actual.first, actual.second)
            }
        }
        return file
    }

    private fun sealImportedFile(account: String, target: File, attachment: MediaAttachment): TransferState {
        val sidecar = digestFile(target)
        val requireAudio = attachment.voiceNote || VoiceNoteSpec.isVoiceNoteMime(attachment.declaredMime)
        if (!VoiceCacheIntegrity.isRegularFile(target)) {
            evictCorrupt(target, sidecar)
            return TransferState.Failed(16, retryable = true, reason = "integrity_failed")
        }
        val len = target.length()
        if (len <= 0L || (attachment.size > 0L && len != attachment.size) ||
            (requireAudio && !VoiceCacheIntegrity.hasValidAudioHeader(target))
        ) {
            evictCorrupt(target, sidecar)
            return TransferState.Failed(16, retryable = true, reason = "integrity_failed")
        }
        val actual = VoiceCacheIntegrity.blake3File(target)
        if (actual == null || actual.first != len) {
            evictCorrupt(target, sidecar)
            return TransferState.Failed(16, retryable = true, reason = "integrity_failed")
        }
        if (!isPurging(account)) {
            writeDigestSidecar(account, sidecar, actual.first, actual.second)
        }
        invalidateStorageCache(account)
        return TransferState.Ready(target)
    }

    /** `attachment.enable` once per account and process; a repeat with the same pin is harmless. */
    private suspend fun enable(account: String, epoch: Long): ClientProblem? {
        if (synchronized(enabled) { account in enabled }) return null
        val result = ask(account, epoch) { attachments.enable(RepositoryContext(account), SecretBody.fields { publicFlag("from_node", true) }) }
        if (result is Reply.Problem && result.problem.statusName != "duplicate_operation" && result.problem.check != "duplicate_operation") {
            return result.problem
        }
        synchronized(enabled) { enabled += account }
        return null
    }

    /** Transfer snapshots of [account]; the shared event hub keeps one native subscription for every collector. */
    private fun events(account: String): Flow<TransferEvent> = transferEvents?.invoke(account) ?:
        attachments.updates(SubscriptionFilter(account, buildJsonObject { put("topics", buildJsonArray { add(JsonPrimitive(TransferEvent.TOPIC)) }) }))
            .mapNotNull { update -> (update as? CoreUpdate.Events)?.let { parseEvent(it.body) } }

    @OptIn(ExperimentalSerializationApi::class)
    private fun parseEvent(reply: SecretReply): TransferEvent? = try {
        reply.useOnce { raw ->
            (json.decodeFromStream(JsonElement.serializer(), ByteArrayInputStream(raw)) as? JsonObject)?.let { TransferEvent.parse(it) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } finally {
        reply.close()
    }

    private fun importBody(handle: ImportHandle) = buildJsonObject {
        put("import_id", handle.id)
        put("generation", handle.generation)
    }

    /** A download that may need resuming: its attachment, the SDK import id once known, the pause and the attempt. */
    private data class Pending(val attachment: MediaAttachment, val importId: String?, val paused: Boolean, val attempt: Int)

    /** Pending downloads live beside the store file, under the same hashed name, inside protected storage. */
    private fun pendingFile(account: String, attachment: MediaAttachment): File? =
        stored(account, attachment)?.let { File(it.parentFile, it.name + PENDING) }

    private suspend fun readPending(account: String, attachment: MediaAttachment): Pending? = withContext(Dispatchers.IO) {
        pendingFile(account, attachment)?.takeIf { it.isFile }?.let { decodePending(account, it) }
    }

    private suspend fun writePending(account: String, pending: Pending) {
        withContext(Dispatchers.IO) {
            val file = pendingFile(account, pending.attachment) ?: return@withContext
            if (!prepareFolder(account, file.parentFile, pending.attachment.conversation)) return@withContext
            val a = pending.attachment
            val plain = buildJsonObject {
                put("message_id", a.messageId)
                put("index", a.index)
                put("conversation", a.conversation)
                put("mime", a.declaredMime)
                put("size", a.size)
                a.availableUntil?.let { put("expires_at", it) }
                a.width?.let { put("width", it) }
                a.height?.let { put("height", it) }
                a.durationMs?.let { put("duration_ms", it) }
                if (a.voiceNote) put("voice_note", true)
                a.waveform?.takeIf { it.isNotEmpty() }?.let { bars ->
                    put("waveform", buildJsonArray { bars.forEach { add(JsonPrimitive(it.coerceIn(0, 100))) } })
                }
                pending.importId?.let { put("import_id", it) }
                put("paused", pending.paused)
                put("attempt", pending.attempt.coerceIn(0, MAX_ATTEMPTS))
            }.toString().toByteArray(Charsets.UTF_8)
            try {
                writeSealed(file, cipher.seal(plain, associated(PENDING_PURPOSE, account)))
            } catch (_: Exception) {
                // A marker that cannot be sealed is not written; the download still runs, it only does not resume.
            } finally {
                plain.fill(0)
            }
        }
    }

    private suspend fun clearPending(account: String, attachment: MediaAttachment) {
        withContext(Dispatchers.IO) { pendingFile(account, attachment)?.delete() }
    }

    /** A marker that no longer opens (key replaced, file damaged) is removed, never guessed at. */
    private fun decodePending(account: String, file: File): Pending? {
        val plain = try {
            cipher.open(file.readBytes(), associated(PENDING_PURPOSE, account))
        } catch (_: Exception) {
            file.delete()
            return null
        }
        return try {
            val row = json.parseToJsonElement(String(plain, Charsets.UTF_8)) as JsonObject
            val message = requireNotNull(row.text("message_id")).takeIf { usable(it) } ?: return null
            val index = requireNotNull(row.number("index")).toInt().takeIf { it in 0 until MediaAttachment.MAX_PER_MESSAGE } ?: return null
            val mime = row.text("mime").orEmpty()
            val voiceNote = row.flag("voice_note") == true
            val waveform = (row["waveform"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.longOrNull?.coerceIn(0L, 100L)?.toInt() }
                ?.takeIf { it.isNotEmpty() }
            val attachment = MediaAttachment(
                message, index, MediaAttachment.kindOf(mime), mime, "", row.number("size") ?: 0L,
                availableUntil = row.number("expires_at"), conversation = row.text("conversation").orEmpty(),
                width = row.number("width")?.toInt(), height = row.number("height")?.toInt(), durationMs = row.number("duration_ms"),
                voiceNote = voiceNote, waveform = waveform,
            )
            Pending(attachment, row.text("import_id"), row.flag("paused") == true, row.number("attempt")?.toInt()?.coerceIn(0, MAX_ATTEMPTS) ?: 0)
        } catch (_: Exception) {
            null
        } finally {
            plain.fill(0)
        }
    }

    /** Creates the folder of a conversation with its sealed marker; false while the account is being erased. */
    private fun prepareFolder(account: String, folder: File?, conversation: String): Boolean {
        folder ?: return false
        if (isPurging(account)) return false
        folder.mkdirs()
        mark(account, folder, conversation)
        return !isPurging(account)
    }

    /** Records which conversation a folder belongs to, sealed, for the storage screen. */
    private fun mark(account: String, folder: File, conversation: String) {
        val marker = File(folder, MARKER)
        if (marker.isFile || !usable(conversation)) return
        val plain = conversation.toByteArray(Charsets.UTF_8)
        try {
            writeSealed(marker, cipher.seal(plain, associated(MARKER_PURPOSE, account)))
        } catch (_: Exception) {
            // Without a marker the folder only does not appear by name on the storage screen.
        } finally {
            plain.fill(0)
        }
    }

    private fun readMarker(account: String, folder: File): String? {
        val marker = File(folder, MARKER).takeIf { it.isFile } ?: return null
        val plain = try {
            cipher.open(marker.readBytes(), associated(MARKER_PURPOSE, account))
        } catch (_: Exception) {
            return null
        }
        return try {
            String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    private fun writeSealed(file: File, sealed: ByteArray) {
        val staging = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(staging).use { out ->
            out.write(sealed)
            out.flush()
            out.fd.sync()
        }
        if (!staging.renameTo(file)) staging.delete()
    }

    private fun associated(purpose: String, account: String) = (purpose + "\u0000" + account).toByteArray(Charsets.UTF_8)

    private fun File.counted() =
        name != MARKER && !name.endsWith(PENDING) && !name.endsWith(DIGEST) && !name.endsWith(".tmp") && !name.endsWith(".part")

    private fun handleKey(account: String, attachment: MediaAttachment) = account + "|" + attachment.messageId + "/" + attachment.index

    private fun folder(account: String): File? = if (!usable(account)) null else File(root, ROOT + "/" + hash(account) + "/media")

    /** `<account>/media/<conversation>/<message>-<index>`, every part hashed; never the sender's file name. */
    private fun stored(account: String, attachment: MediaAttachment): File? {
        val message = attachment.messageId
        if (!usable(message) || attachment.index !in 0 until MediaAttachment.MAX_PER_MESSAGE) return null
        val conversation = attachment.conversation.takeIf { usable(it) } ?: UNSORTED
        return folder(account)?.let { File(File(it, hash(conversation)), hash(message) + "-" + attachment.index).absoluteFile }
    }

    /** `import:<message hash>:<index>`, then `:<n>` for each fresh start after a lease expiry or a failed record. */
    private fun operation(attachment: MediaAttachment, attempt: Int = 0) =
        "import:" + hash(attachment.messageId).take(32) + ":" + attachment.index + if (attempt > 0) ":$attempt" else ""

    private fun usable(value: String) = value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 256

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private sealed interface Reply {
        data class Body(val json: JsonObject) : Reply
        data class Problem(val problem: ClientProblem) : Reply
    }

    /** One SDK call for [account], made only while it is open in [epoch]; an answer that arrives after it closed is dropped. */
    private suspend fun ask(account: String, epoch: Long, request: suspend () -> CoreResult<SecretReply>): Reply {
        if (!gate.isOpen(account, epoch)) return Reply.Problem(LOCKED)
        val result = request()
        if (!gate.isOpen(account, epoch)) {
            (result as? CoreResult.Success)?.value?.close()
            return Reply.Problem(LOCKED)
        }
        return call(result)
    }

    /** As [ask] for the plain JSON methods; null when the account was closed before or after the call. */
    private suspend fun askJson(account: String, epoch: Long, request: suspend () -> CoreResult<JsonObject>): CoreResult<JsonObject>? {
        if (!gate.isOpen(account, epoch)) return null
        val result = request()
        return result.takeIf { gate.isOpen(account, epoch) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun call(result: CoreResult<SecretReply>): Reply = when (result) {
        is CoreResult.Failure -> Reply.Problem(result.error.appProblem())
        is CoreResult.Success -> try {
            result.value.useOnce { raw ->
                val parsed = json.decodeFromStream(JsonElement.serializer(), ByteArrayInputStream(raw))
                Reply.Body(parsed as? JsonObject ?: JsonObject(emptyMap()))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Reply.Problem(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        } finally {
            result.value.close()
        }
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.number(name: String): Long? {
        val value = this[name] as? JsonPrimitive ?: return null
        return if (value.isString) value.content.toLongOrNull() else value.longOrNull
    }

    private fun JsonObject.flag(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull

    private companion object {
        const val CHUNK = 524_288
        const val ROOT = "media"
        const val MARKER = ".conversation"
        const val PENDING = ".pending"
        const val DIGEST = VoiceCacheIntegrity.DIGEST_SUFFIX
        const val PENDING_PURPOSE = "media-pending"
        const val MARKER_PURPOSE = "media-conversation"
        const val DIGEST_PURPOSE = "media-digest"
        const val UNSORTED = "unsorted"
        const val EXPORT = "attachment.import.export"
        const val LIMITS = "attachment.limits"
        const val MAX_DIMENSION = 32_768
        const val THUMBNAIL_EDGE = 320
        const val THUMBNAIL_BYTES = 16_384
        const val LIST_PAGES = 16
        const val STORAGE_CACHE_TTL_MS = 15_000L
        const val MAX_ATTEMPTS = 64
        const val NOT_OWNER = "not_owner"

        const val STALE = "stale_generation"
        const val DELETE_KEY = "delete:"
        val CANCELLED = setOf("cleaning", "fenced")

        /** Refusals of a delete that mean the message is already gone. */
        val GONE = setOf("target_deleted", "target_not_found")

        /** Codes an import record keeps once it failed; the same operation would answer them again. */
        val RECORD_FAILED = setOf("seal_failed", "layout_invalid", "disk_full", "integrity_failed", "digest_mismatch")
        val json = Json { ignoreUnknownKeys = true }

        /** A locked or leaving account: the call waits for the next unlock. */
        val LOCKED = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "locked")

        /** The person's stop ended the send at a checkpoint; nothing was sent. The sequence that asked owns the row. */
        val STOPPED = ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = MediaTransfers.STOPPED_HERE)

        /** The commit point could not store the prepares and the request: nothing was sent, a retry keeps the key. */
        val NOT_STORED = ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)
    }
}

/** Reads until [buffer] is full or the stream ends; returns the bytes read (InputStream.readNBytes needs API 33). */
private fun java.io.InputStream.fill(buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read < 0) break
        total += read
    }
    return total
}
