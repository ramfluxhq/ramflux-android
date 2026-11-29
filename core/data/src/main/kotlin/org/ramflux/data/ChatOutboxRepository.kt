// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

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
    /** The SDK prepares of this send in item order, recorded once all were begun, so a delete can find them after a restart. */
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
) {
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

    /** Changes the stored sends of one conversation in one step, whether or not its chat is open. */
    suspend fun update(account: String, conversation: String, change: (List<QueuedSend>) -> List<QueuedSend>): ClientResult<Unit> =
        save(account, conversation, change(load(account, conversation)))
}

/**
 * The sealed record of deletes for everyone, by account, and the prepares of sends the person paused. The media queue
 * reads both when an account opens, whichever chat is on screen.
 */
interface MediaDeleteJournal {
    suspend fun loadDeletes(account: String): List<DeleteJob> = emptyList()

    suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> =
        ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))

    /** Prepares of the account's sends the person paused, in every conversation; never resumed automatically. */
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
    override suspend fun load(account: String, conversation: String): List<QueuedSend> = io { read(account, conversation) }

    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> = io { write(account, conversation, sends) }

    override suspend fun update(
        account: String,
        conversation: String,
        change: (List<QueuedSend>) -> List<QueuedSend>,
    ): ClientResult<Unit> = io { write(account, conversation, change(read(account, conversation))) }

    override suspend fun loadDeletes(account: String): List<DeleteJob> = io {
        if (account in sealed) return@io emptyList()
        val file = deletesFile(account) ?: return@io emptyList()
        openSealed(file, deletesAssociated(account))?.let { text ->
            try {
                decodeDeletes(account, text)
            } catch (_: Exception) {
                file.delete()
                emptyList()
            }
        }.orEmpty()
    }

    override suspend fun saveDeletes(account: String, jobs: List<DeleteJob>): ClientResult<Unit> = io {
        if (account in sealed) return@io ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "locked"))
        val file = deletesFile(account) ?: return@io ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        if (jobs.isEmpty()) {
            file.delete()
            return@io ClientResult.Ready(Unit)
        }
        writeSealed(file, encodeDeletes(jobs.take(MAX_SENDS)), deletesAssociated(account))
    }

    override suspend fun heldPrepares(account: String): Set<String> = io {
        if (account in sealed) return@io emptySet()
        val file = heldFile(account) ?: return@io emptySet()
        openSealed(file, heldAssociated(account))?.let { text ->
            try {
                (Json.parseToJsonElement(text) as JsonObject).values.flatMap { list ->
                    (list as JsonArray).mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                }.toSet()
            } catch (_: Exception) {
                file.delete()
                emptySet()
            }
        }.orEmpty()
    }

    private fun read(account: String, conversation: String): List<QueuedSend> {
        if (account in sealed) return emptyList()
        val file = file(account, conversation) ?: return emptyList()
        val text = openSealed(file, associated(account, conversation)) ?: return emptyList()
        return try {
            decode(text).take(MAX_SENDS)
        } catch (_: Exception) {
            file.delete()
            emptyList()
        }
    }

    private fun write(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
        if (account in sealed) return ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "locked"))
        val file = file(account, conversation) ?: return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        val written = if (sends.isEmpty()) {
            file.delete()
            ClientResult.Ready(Unit)
        } else {
            writeSealed(file, encode(sends.take(MAX_SENDS)), associated(account, conversation))
        }
        if (written is ClientResult.Ready) writeHeld(account, conversation, sends)
        return written
    }

    /** Keeps the per-account index of paused prepares in step with one conversation's sends. */
    private fun writeHeld(account: String, conversation: String, sends: List<QueuedSend>) {
        val file = heldFile(account) ?: return
        val current = openSealed(file, heldAssociated(account))?.let {
            try {
                Json.parseToJsonElement(it) as JsonObject
            } catch (_: Exception) {
                null
            }
        } ?: JsonObject(emptyMap())
        val held = sends.filter { it.paused && !it.deleting }.flatMap { it.prepares }
        val key = digest(account + "\u0000" + conversation)
        val next = JsonObject(
            if (held.isEmpty()) current - key else current + (key to buildJsonArray { held.forEach { add(JsonPrimitive(it)) } }),
        )
        if (next == current) return
        if (next.isEmpty()) file.delete() else writeSealed(file, next.toString(), heldAssociated(account))
    }

    private fun openSealed(file: File, associated: ByteArray): String? {
        if (!file.isFile) return null
        val plain = try {
            cipher.open(file.readBytes(), associated)
        } catch (_: Exception) {
            // A file that no longer opens (key replaced, file damaged) is discarded, never guessed at.
            file.delete()
            return null
        }
        return try {
            String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    private fun writeSealed(file: File, text: String, associated: ByteArray): ClientResult<Unit> {
        val plain = text.toByteArray(Charsets.UTF_8)
        return try {
            val sealed = cipher.seal(plain, associated)
            file.parentFile?.mkdirs()
            val staging = File(file.parentFile, file.name + ".tmp")
            staging.writeBytes(sealed)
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

    private fun heldFile(account: String): File? = directory(account)?.let { File(it, digest("held\u0000" + account)) }

    private fun deletesAssociated(account: String) = ("deletes\u0000" + account).toByteArray(Charsets.UTF_8)

    private fun heldAssociated(account: String) = ("held\u0000" + account).toByteArray(Charsets.UTF_8)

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
                    put("definite", JsonPrimitive(send.definite))
                    if (send.paused) put("paused", JsonPrimitive(true))
                    send.fraction?.let { put("fraction", JsonPrimitive(it)) }
                    if (send.prepares.isNotEmpty()) put("prepares", strings(send.prepares))
                    if (send.deleting) put("deleting", JsonPrimitive(true))
                    if (send.stopped) put("stopped", JsonPrimitive(true))
                    send.body?.let { put("body", JsonPrimitive(it)) }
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
            number("size")?.takeIf { it >= 0 }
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
            optional(row, "body")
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
    }
}
