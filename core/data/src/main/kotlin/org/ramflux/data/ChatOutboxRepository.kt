// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

/**
 * One staged attachment of a queued send: its outbox file, what recipients see and the finish metadata (size, length,
 * animation, thumbnail made on this device), so a send prepared again after a restart carries the same metadata.
 */
data class QueuedMedia(
    val path: String,
    val fileName: String,
    val mime: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val animated: Boolean? = null,
    val thumbnail: MediaThumbnail? = null,
    /** Bytes of the staged file, kept for the row after the file itself is erased (a delete for everyone). */
    val size: Long? = null,
    val voiceNote: Boolean = false,
    val waveform: List<Int>? = null,
) {
    override fun toString() = "QueuedMedia(<redacted>)"
}

/**
 * One send the SDK has not admitted yet. [operation] is its idempotency key: a resumed send reuses it, so the SDK
 * reconciles a send that was in flight when the app was locked or stopped instead of sending it twice.
 */
data class QueuedSend(
    val id: String,
    val operation: String,
    val text: String,
    val sentAt: Long,
    val definite: Boolean = false,
    val media: List<QueuedMedia> = emptyList(),
    /** The person paused the upload; it stays paused after a restart until they resume it. */
    val paused: Boolean = false,
    /** The last upload fraction shown, so a paused send keeps its percent after a restart. */
    val fraction: Float? = null,
    /**
     * The SDK prepares of this send in item order, stored at its commit point before its request goes, so a delete can
     * find them after a restart. A send with stored prepares or [body] is issued.
     */
    val prepares: List<String> = emptyList(),
    /**
     * The person confirmed "Delete for everyone" while it uploaded. The entry is never sent again; the delete is finished
     * after a lock or restart.
     */
    val deleting: Boolean = false,
    /** The send was stopped by this device without a proof that it never left: shown as "Sending stopped." */
    val stopped: Boolean = false,
    /** The exact `conversation.send` request of a media send, recorded with [prepares]; a delete replays it unchanged. */
    val body: String? = null,
    /**
     * The person cancelled it before its request left. Stored before the row says so; a cancelled send is never sent by
     * any automatic path, and "Send again" gives it a new key.
     */
    val cancelled: Boolean = false,
    /** The generation of each of [prepares], stored with them; the sign-out purge cancels with it. */
    val generations: List<Long> = emptyList(),
    /**
     * True for a send the SDK refused until a changed identity or the membership is reviewed. Stored before the row says so;
     * it comes back as a failed bubble and no automatic path (restore, resend, media resume, commit, retry) sends it. Only the
     * person's resend after the review sends it, under a new key; a whole-list save never clears it.
     */
    val blocked: Boolean = false,
    /** Sub-second creation timestamp (epoch milliseconds) for exact chronological timeline merging. */
    val sentAtMs: Long? = null,
) {
    /** Its request may have been issued: a body or a prepare id is stored. */
    val issued: Boolean get() = prepares.isNotEmpty() || body != null

    override fun toString() = "QueuedSend(<redacted>)"
}

/**
 * The chat outbox per conversation: sends that were not admitted by the SDK survive locking and process death, as
 * ciphertext in app-private no-backup storage under a non-exportable Keystore key, and are resumed with their
 * original operation ids on the next open. Admitted and discarded sends leave it.
 */
interface ChatOutboxRepository : MediaDeleteJournal {
    suspend fun load(account: String, conversation: String): List<QueuedSend>
    suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit>
    /** Removes every queued send of [account], for logout and account removal. */
    suspend fun clearAccount(account: String)

    /** Conversation ids of [account] that currently have queued sends stored in this outbox. */
    suspend fun pendingConversations(account: String): Set<String> = emptySet()

    /** Changes the stored sends of one conversation in one step, whether or not its chat is open. */
    suspend fun update(account: String, conversation: String, change: (List<QueuedSend>) -> List<QueuedSend>): ClientResult<Unit> =
        when (val edited = edit(account, conversation) { change(it) }) {
            is ClientResult.Ready -> ClientResult.Ready(Unit)
            is ClientResult.Failed -> edited
            is ClientResult.Unavailable -> edited
        }

    /**
     * Reads the stored sends of one conversation and writes what [change] returns, in one step; a null answer writes
     * nothing. Ready(true) only when the store read the current file and completed the write; a store that cannot be read
     * is never written over.
     */
    suspend fun edit(account: String, conversation: String, change: (List<QueuedSend>) -> List<QueuedSend>?): ClientResult<Boolean> {
        val next = change(load(account, conversation)) ?: return ClientResult.Ready(false)
        return when (val saved = save(account, conversation, next)) {
            is ClientResult.Ready -> ClientResult.Ready(true)
            is ClientResult.Failed -> saved
            is ClientResult.Unavailable -> saved
        }
    }
}

/**
 * The sealed record of deletes for everyone, by account, and the prepares of sends the person paused. The media queue
 * reads both when an account opens, whichever chat is on screen.
 */
interface MediaDeleteJournal {
    suspend fun loadDeletes(account: String): List<DeleteJob> = emptyList()

    suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> =
        ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))

    /**
     * Changes the journal of [account] in one step. Fails, writing nothing, when the stored journal cannot be read or the
     * result would exceed the cap: a pending delete is never dropped.
     */
    suspend fun updateDeletes(account: String, change: (List<DeleteJob>) -> List<DeleteJob>): ClientResult<Unit> =
        saveDeletes(account, change(loadDeletes(account)))

    /** Prepares of the account's issued queued sends in every conversation, with their stored generations (the purge). */
    suspend fun queuedPrepares(account: String): Map<String, Long> = emptyMap()

    /**
     * Prepares of the account's sends the person paused, and of sends blocked by a review, in every conversation; never
     * resumed automatically.
     */
    suspend fun heldPrepares(account: String): Set<String> = emptySet()

    /** [account] closed (lock, sign-out): its stored sends are neither read nor written until [admit]. */
    fun seal(account: String) = Unit

    /** [account] opened again (its unlock). */
    fun admit(account: String) = Unit

    /** False while [account] is sealed: a load would be refused, so nothing may be taken from an empty answer. */
    fun readable(account: String): Boolean = true
}

/** A journal in memory only, for hosts and tests without sealed storage. */
class MemoryDeleteJournal : MediaDeleteJournal {
    private val jobs = HashMap<String, List<DeleteJob>>()
    val held = HashMap<String, Set<String>>()

    override suspend fun loadDeletes(account: String): List<DeleteJob> = synchronized(jobs) { jobs[account].orEmpty() }

    override suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> {
        synchronized(this.jobs) { if (jobs.isEmpty()) this.jobs.remove(account) else this.jobs[account] = jobs }
        return ClientResult.Ready(Unit)
    }

    override suspend fun heldPrepares(account: String): Set<String> = synchronized(jobs) { held[account].orEmpty() }

    /** Prepares of queued issued sends with their generations, by account. */
    val queued = HashMap<String, Map<String, Long>>()

    override suspend fun queuedPrepares(account: String): Map<String, Long> = synchronized(jobs) { queued[account].orEmpty() }

    /** Accounts sealed now. */
    val sealed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun seal(account: String) {
        sealed += account
    }

    override fun admit(account: String) {
        sealed -= account
    }

    override fun readable(account: String): Boolean = account !in sealed
}

/** Files are named by a digest of the account and conversation ids, so no id appears on disk. */
class EncryptedChatOutboxRepository(private val root: File, private val cipher: DraftCipher) : ChatOutboxRepository {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "chat-outbox"), AesGcmDraftCipher.keystore(OUTBOX_ALIAS))

    private val guard = Mutex()

    /** Accounts closed by a lock or sign-out: nothing of theirs is decrypted or written until their unlock. */
    private val sealed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun seal(account: String) {
        sealed += account
    }

    override fun admit(account: String) {
        sealed -= account
    }

    override fun readable(account: String): Boolean = account !in sealed

    /** What a read of one sealed file found: its text, nothing stored, or a file that cannot be opened (never guessed at). */
    private sealed interface Opened {
        data class Text(val text: String) : Opened
        data object Absent : Opened
        data object Unreadable : Opened
    }

    /** The stored sends, or null when the file cannot be decrypted or decoded (or the account is sealed). */
    private fun readChecked(account: String, conversation: String): List<QueuedSend>? {
        if (account in sealed) return null
        val file = file(account, conversation) ?: return emptyList()
        return when (val opened = openSealed(file, associated(account, conversation))) {
            Opened.Absent -> emptyList()
            Opened.Unreadable -> null
            is Opened.Text -> try {
                decode(opened.text)
            } catch (_: Exception) {
                null
            }
        }
    }

    /** An unreadable file reads as empty here but stays on disk: nothing is written over it. */
    override suspend fun load(account: String, conversation: String): List<QueuedSend> = io { readChecked(account, conversation).orEmpty() }

    /**
     * A whole-list write. It never clears the monotonic fields of a send it still contains (prepares and their
     * generations, the request, cancelled, deleting, stopped, blocked): those are merged from the stored copy, so a stale snapshot
     * of a reopened chat cannot erase what a commit stored meanwhile. Only removing the send, or a change of its key,
     * clears them.
     */
    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> = io {
        val stored = readChecked(account, conversation) ?: return@io unreadable(account)
        write(account, conversation, merged(stored, sends))
    }

    override suspend fun update(
        account: String,
        conversation: String,
        change: (List<QueuedSend>) -> List<QueuedSend>,
    ): ClientResult<Unit> = io {
        val stored = readChecked(account, conversation) ?: return@io unreadable(account)
        write(account, conversation, change(stored))
    }

    override suspend fun edit(
        account: String,
        conversation: String,
        change: (List<QueuedSend>) -> List<QueuedSend>?,
    ): ClientResult<Boolean> = io {
        val stored = readChecked(account, conversation) ?: return@io unreadable(account)
        val next = change(stored) ?: return@io ClientResult.Ready(false)
        when (val written = write(account, conversation, next)) {
            is ClientResult.Ready -> ClientResult.Ready(true)
            is ClientResult.Failed -> written
            is ClientResult.Unavailable -> written
        }
    }

    private fun unreadable(account: String): ClientResult.Failed = if (account in sealed) {
        ClientResult.Failed(LOCKED)
    } else {
        ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE, statusName = "unreadable"))
    }

    private fun merged(stored: List<QueuedSend>, next: List<QueuedSend>): List<QueuedSend> = next.map { send ->
        val before = stored.firstOrNull { it.id == send.id && it.operation == send.operation } ?: return@map send
        val keepPrepares = send.prepares.isEmpty() && before.prepares.isNotEmpty()
        send.copy(
            prepares = if (keepPrepares) before.prepares else send.prepares,
            generations = if (keepPrepares) before.generations else send.generations,
            body = send.body ?: before.body,
            cancelled = send.cancelled || before.cancelled,
            deleting = send.deleting || before.deleting,
            stopped = send.stopped || before.stopped,
            blocked = send.blocked || before.blocked,
        )
    }

    private fun readDeletes(account: String): List<DeleteJob>? {
        if (account in sealed) return null
        val file = deletesFile(account) ?: return emptyList()
        return when (val opened = openSealed(file, deletesAssociated(account))) {
            Opened.Absent -> emptyList()
            Opened.Unreadable -> null
            is Opened.Text -> try {
                decodeDeletes(account, opened.text)
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun loadDeletes(account: String): List<DeleteJob> = io { readDeletes(account).orEmpty() }

    override suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> = io { writeDeletes(account, jobs) }

    override suspend fun updateDeletes(account: String, change: (List<DeleteJob>) -> List<DeleteJob>): ClientResult<Unit> = io {
        val stored = readDeletes(account) ?: return@io unreadable(account)
        writeDeletes(account, change(stored))
    }

    private fun writeDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> {
        if (account in sealed) return ClientResult.Failed(LOCKED)
        val file = deletesFile(account) ?: return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        // A full journal refuses: a pending delete for everyone is never dropped to make room.
        if (jobs.size > MAX_SENDS) return ClientResult.Failed(FULL)
        if (jobs.isEmpty()) {
            file.delete()
            return ClientResult.Ready(Unit)
        }
        return writeSealed(file, encodeDeletes(jobs), deletesAssociated(account))
    }

    override suspend fun heldPrepares(account: String): Set<String> = io {
        if (account in sealed) return@io emptySet()
        indexFile(account, HELD)?.let { readIndex(it, indexAssociated(account, HELD)) }?.values?.flatMap { it.keys }?.toSet().orEmpty()
    }

    override suspend fun queuedPrepares(account: String): Map<String, Long> = io {
        if (account in sealed) return@io emptyMap()
        val index = indexFile(account, ISSUED)?.let { readIndex(it, indexAssociated(account, ISSUED)) }.orEmpty()
        index.values.fold(HashMap<String, Long>()) { all, prepares -> all.apply { putAll(prepares) } }
    }

    override suspend fun pendingConversations(account: String): Set<String> = emptySet()

    private fun write(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
        if (account in sealed) return ClientResult.Failed(LOCKED)
        val file = file(account, conversation) ?: return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        // Over the cap the write is refused; no send is dropped to make room.
        if (sends.size > MAX_SENDS) return ClientResult.Failed(FULL)
        val written = if (sends.isEmpty()) {
            file.delete()
            ClientResult.Ready(Unit)
        } else {
            writeSealed(file, encode(sends), associated(account, conversation))
        }
        if (written is ClientResult.Ready) {
            val key = digest(account + "\u0000" + conversation)
            // A send blocked by an identity or membership review is held like a paused one: no automatic resume takes it.
            writeIndex(account, HELD, key, sends.filter { (it.paused || it.blocked) && !it.deleting }.flatMap { it.prepares }.associateWith { 0L })
            writeIndex(account, ISSUED, key, sends.flatMap { send -> send.prepares.mapIndexed { i, p -> p to (send.generations.getOrNull(i) ?: 1L) } }.toMap())
        }
        return written
    }

    /** Keeps one per-account index (paused prepares, or every stored prepare with its generation) in step with one conversation. */
    private fun writeIndex(account: String, kind: String, key: String, prepares: Map<String, Long>) {
        val file = indexFile(account, kind) ?: return
        val associated = indexAssociated(account, kind)
        val current = readIndex(file, associated) ?: emptyMap()
        val next = if (prepares.isEmpty()) current - key else current + (key to prepares)
        if (next == current) return
        if (next.isEmpty()) {
            file.delete()
        } else {
            val json = buildJsonObject {
                next.forEach { (conversation, ids) ->
                    put(conversation, buildJsonObject { ids.forEach { (id, generation) -> put(id, JsonPrimitive(generation)) } })
                }
            }
            writeSealed(file, json.toString(), associated)
        }
    }

    /** An index; null when it cannot be read. Older paused-index files listed ids only; they read with generation 0. */
    private fun readIndex(file: File, associated: ByteArray): Map<String, Map<String, Long>>? = when (val opened = openSealed(file, associated)) {
        Opened.Absent -> emptyMap()
        Opened.Unreadable -> null
        is Opened.Text -> try {
            (Json.parseToJsonElement(opened.text) as JsonObject).mapValues { (_, value) ->
                when (value) {
                    is JsonObject -> value.mapValues { (it.value as? JsonPrimitive)?.longOrNull ?: 1L }
                    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.associateWith { 0L }
                    else -> emptyMap()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** A file that no longer opens (key replaced, file damaged) is reported, never deleted and never guessed at. */
    private fun openSealed(file: File, associated: ByteArray): Opened {
        if (!file.isFile) return Opened.Absent
        val plain = try {
            cipher.open(file.readBytes(), associated)
        } catch (_: Exception) {
            return Opened.Unreadable
        }
        return try {
            Opened.Text(String(plain, Charsets.UTF_8))
        } finally {
            plain.fill(0)
        }
    }

    /** Encrypt, write a temporary file, fsync, rename; success only after the rename. */
    private fun writeSealed(file: File, text: String, associated: ByteArray): ClientResult<Unit> {
        val plain = text.toByteArray(Charsets.UTF_8)
        return try {
            val sealed = cipher.seal(plain, associated)
            file.parentFile?.mkdirs()
            val staging = File(file.parentFile, file.name + ".tmp")
            java.io.FileOutputStream(staging).use { out ->
                out.write(sealed)
                out.fd.sync()
            }
            if (!staging.renameTo(file)) {
                staging.delete()
                return ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
            }
            ClientResult.Ready(Unit)
        } catch (_: Exception) {
            ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun clearAccount(account: String) {
        io { directory(account)?.deleteRecursively() }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { guard.withLock { block() } }

    private fun directory(account: String): File? = if (!usable(account)) null else File(root, digest(account))

    private fun file(account: String, conversation: String): File? {
        if (!usable(conversation)) return null
        val folder = directory(account) ?: return null
        return File(folder, digest(account + "\u0000" + conversation))
    }

    private fun associated(account: String, conversation: String) = ("outbox\u0000" + account + "\u0000" + conversation).toByteArray(Charsets.UTF_8)

    private fun deletesFile(account: String): File? = directory(account)?.let { File(it, digest("deletes\u0000" + account)) }

    private fun indexFile(account: String, kind: String): File? = directory(account)?.let { File(it, digest(kind + "\u0000" + account)) }

    private fun deletesAssociated(account: String) = ("deletes\u0000" + account).toByteArray(Charsets.UTF_8)

    private fun indexAssociated(account: String, kind: String) = (kind + "\u0000" + account).toByteArray(Charsets.UTF_8)

    private fun usable(value: String) = value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 256

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun encode(sends: List<QueuedSend>): String = buildJsonArray {
        for (send in sends) {
            add(
                buildJsonObject {
                    put("id", JsonPrimitive(send.id))
                    put("operation", JsonPrimitive(send.operation))
                    put("text", JsonPrimitive(send.text))
                    put("sent_at", JsonPrimitive(send.sentAt))
                    send.sentAtMs?.let { put("sent_at_ms", JsonPrimitive(it)) }
                    put("definite", JsonPrimitive(send.definite))
                    if (send.blocked) put("blocked", JsonPrimitive(true))
                    if (send.paused) put("paused", JsonPrimitive(true))
                    send.fraction?.let { put("fraction", JsonPrimitive(it)) }
                    if (send.prepares.isNotEmpty()) put("prepares", strings(send.prepares))
                    if (send.deleting) put("deleting", JsonPrimitive(true))
                    if (send.stopped) put("stopped", JsonPrimitive(true))
                    send.body?.let { put("body", JsonPrimitive(it)) }
                    if (send.cancelled) put("cancelled", JsonPrimitive(true))
                    if (send.generations.isNotEmpty()) put("generations", buildJsonArray { send.generations.forEach { add(JsonPrimitive(it)) } })
                    put("media", encodeMedia(send.media))
                }
            )
        }
    }.toString()

    private fun strings(values: List<String>) = buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }

    private fun encodeMedia(media: List<QueuedMedia>) = buildJsonArray {
        media.forEach { item ->
            add(
                buildJsonObject {
                    put("path", JsonPrimitive(item.path))
                    put("file_name", JsonPrimitive(item.fileName))
                    put("mime", JsonPrimitive(item.mime))
                    item.width?.let { put("width", JsonPrimitive(it)) }
                    item.height?.let { put("height", JsonPrimitive(it)) }
                    item.durationMs?.let { put("duration_ms", JsonPrimitive(it)) }
                    item.animated?.let { put("animated", JsonPrimitive(it)) }
                    item.size?.let { put("size", JsonPrimitive(it)) }
                    if (item.voiceNote) put("voice_note", JsonPrimitive(true))
                    item.waveform?.takeIf { it.isNotEmpty() }?.let { bars ->
                        put("waveform", buildJsonArray { bars.forEach { add(JsonPrimitive(it.coerceIn(0, 100))) } })
                    }
                    item.thumbnail?.let { thumb ->
                        put(
                            "thumbnail",
                            buildJsonObject {
                                put("mime", JsonPrimitive(thumb.mime))
                                put("width", JsonPrimitive(thumb.width))
                                put("height", JsonPrimitive(thumb.height))
                                put("bytes", JsonPrimitive(java.util.Base64.getEncoder().encodeToString(thumb.bytes)))
                            }
                        )
                    }
                }
            )
        }
    }

    private fun string(value: JsonObject, key: String) = requireNotNull((value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content)

    private fun optional(value: JsonObject, key: String) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun decodeMedia(array: JsonArray?): List<QueuedMedia> = (array ?: JsonArray(emptyList())).map { media ->
        val item = media as JsonObject
        fun number(key: String) = (item[key] as? JsonPrimitive)?.longOrNull
        QueuedMedia(
            string(item, "path"),
            string(item, "file_name"),
            string(item, "mime"),
            number("width")?.toInt(),
            number("height")?.toInt(),
            number("duration_ms"),
            (item["animated"] as? JsonPrimitive)?.booleanOrNull,
            (item["thumbnail"] as? JsonObject)?.let { thumb ->
                MediaThumbnail(
                    string(thumb, "mime"),
                    requireNotNull((thumb["width"] as? JsonPrimitive)?.longOrNull).toInt(),
                    requireNotNull((thumb["height"] as? JsonPrimitive)?.longOrNull).toInt(),
                    java.util.Base64.getDecoder().decode(string(thumb, "bytes"))
                )
            },
            number("size")?.takeIf { it >= 0 },
            (item["voice_note"] as? JsonPrimitive)?.booleanOrNull == true,
            (item["waveform"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull?.coerceIn(0L, 100L)?.toInt() }
                ?.takeIf { it.isNotEmpty() }
        )
    }

    private fun prepares(array: JsonArray?): List<String> = (array ?: JsonArray(emptyList())).mapNotNull { prepare ->
        (prepare as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= 256 }
    }.take(MAX_PREPARES)

    private fun decode(text: String): List<QueuedSend> = (Json.parseToJsonElement(text) as JsonArray).map { element ->
        val row = element as JsonObject
        QueuedSend(
            string(row, "id"),
            string(row, "operation"),
            string(row, "text"),
            requireNotNull((row["sent_at"] as? JsonPrimitive)?.longOrNull),
            (row["definite"] as? JsonPrimitive)?.booleanOrNull ?: false,
            decodeMedia(row["media"] as? JsonArray),
            (row["paused"] as? JsonPrimitive)?.booleanOrNull ?: false,
            (row["fraction"] as? JsonPrimitive)?.content?.toFloatOrNull()?.takeIf { it in 0f..1f },
            prepares(row["prepares"] as? JsonArray),
            (row["deleting"] as? JsonPrimitive)?.booleanOrNull ?: false,
            (row["stopped"] as? JsonPrimitive)?.booleanOrNull ?: false,
            optional(row, "body"),
            (row["cancelled"] as? JsonPrimitive)?.booleanOrNull ?: false,
            (row["generations"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.take(MAX_PREPARES),
            (row["blocked"] as? JsonPrimitive)?.booleanOrNull ?: false,
            (row["sent_at_ms"] as? JsonPrimitive)?.longOrNull
        )
    }

    private fun encodeDeletes(jobs: List<DeleteJob>): String = buildJsonArray {
        for (job in jobs) {
            add(
                buildJsonObject {
                    put("id", JsonPrimitive(job.id))
                    put("operation", JsonPrimitive(job.operation))
                    put("conversation", JsonPrimitive(job.conversation))
                    job.group?.let { put("group", JsonPrimitive(it)) }
                    put("text", JsonPrimitive(job.text))
                    put("sent_at", JsonPrimitive(job.sentAt))
                    put("prepares", strings(job.prepares))
                    put("media", encodeMedia(job.media))
                    job.messageId?.let { put("message_id", JsonPrimitive(it)) }
                    put("outcome", JsonPrimitive(job.outcome.name.lowercase()))
                    job.body?.let { put("body", JsonPrimitive(it)) }
                }
            )
        }
    }.toString()

    private fun decodeDeletes(account: String, text: String): List<DeleteJob> = (Json.parseToJsonElement(text) as JsonArray).map { element ->
        val row = element as JsonObject
        DeleteJob(
            account,
            string(row, "id"),
            string(row, "operation"),
            string(row, "conversation"),
            optional(row, "group"),
            string(row, "text"),
            requireNotNull((row["sent_at"] as? JsonPrimitive)?.longOrNull),
            prepares(row["prepares"] as? JsonArray),
            decodeMedia(row["media"] as? JsonArray),
            optional(row, "message_id")?.takeIf { it.isNotEmpty() && it.length <= 256 },
            DeleteOutcome.entries.firstOrNull { it.name.lowercase() == optional(row, "outcome") } ?: DeleteOutcome.WORKING,
            optional(row, "body")
        )
    }

    private companion object {
        const val MAX_SENDS = 64
        const val MAX_PREPARES = 16
        const val OUTBOX_ALIAS = "org.ramflux.chat.outbox.v1"
        const val HELD = "held"
        const val ISSUED = "issued"
        val LOCKED = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "locked")

        /** A store at its cap: the write is refused, nothing is dropped. */
        val FULL = ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE, statusName = "store_full")
    }
}
