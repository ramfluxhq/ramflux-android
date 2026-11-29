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
) {
    override fun toString() = "QueuedSend(<redacted>)"
}

/**
 * The chat outbox per conversation: sends that were not admitted by the SDK survive locking and process death, as
 * ciphertext in app-private no-backup storage under a non-exportable Keystore key, and are resumed with their
 * original operation ids on the next open. Admitted and discarded sends leave it.
 */
interface ChatOutboxRepository {
    suspend fun load(account: String, conversation: String): List<QueuedSend>
    suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit>
    /** Removes every queued send of [account], for logout and account removal. */
    suspend fun clearAccount(account: String)
}

/** Files are named by a digest of the account and conversation ids, so no id appears on disk. */
class EncryptedChatOutboxRepository(private val root: File, private val cipher: DraftCipher) : ChatOutboxRepository {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "chat-outbox"), AesGcmDraftCipher.keystore(OUTBOX_ALIAS))

    private val guard = Mutex()
    override suspend fun load(account: String, conversation: String): List<QueuedSend> = io {
        val file = file(account, conversation) ?: return@io emptyList()
        if (!file.isFile) return@io emptyList()
        val plain = try {
            cipher.open(file.readBytes(), associated(account, conversation))
        } catch (_: Exception) {
            // An outbox that no longer opens (key replaced, file damaged) is discarded, never guessed at.
            file.delete()
            return@io emptyList()
        }
        try {
            decode(String(plain, Charsets.UTF_8)).take(MAX_SENDS)
        } catch (_: Exception) {
            file.delete()
            emptyList()
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> = io {
        val file = file(account, conversation) ?: return@io ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        if (sends.isEmpty()) {
            file.delete()
            return@io ClientResult.Ready(Unit)
        }
        val plain = encode(sends.take(MAX_SENDS)).toByteArray(Charsets.UTF_8)
        try {
            val sealed = cipher.seal(plain, associated(account, conversation))
            file.parentFile?.mkdirs()
            val staging = File(file.parentFile, file.name + ".tmp")
            staging.writeBytes(sealed)
            if (!staging.renameTo(file)) {
                staging.delete()
                return@io ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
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
                    if (send.prepares.isNotEmpty()) put("prepares", buildJsonArray { send.prepares.forEach { add(JsonPrimitive(it)) } })
                    if (send.deleting) put("deleting", JsonPrimitive(true))
                    put(
                        "media",
                        buildJsonArray {
                            send.media.forEach { media ->
                                add(
                                    buildJsonObject {
                                        put("path", JsonPrimitive(media.path))
                                        put("file_name", JsonPrimitive(media.fileName))
                                        put("mime", JsonPrimitive(media.mime))
                                        media.width?.let { put("width", JsonPrimitive(it)) }
                                        media.height?.let { put("height", JsonPrimitive(it)) }
                                        media.durationMs?.let { put("duration_ms", JsonPrimitive(it)) }
                                        media.animated?.let { put("animated", JsonPrimitive(it)) }
                                        media.thumbnail?.let { thumb ->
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
                    )
                }
            )
        }
    }.toString()

    private fun decode(text: String): List<QueuedSend> = (Json.parseToJsonElement(text) as JsonArray).map { element ->
        val row = element as JsonObject
        fun string(value: JsonObject, key: String) = requireNotNull((value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content)
        QueuedSend(
            string(row, "id"),
            string(row, "operation"),
            string(row, "text"),
            requireNotNull((row["sent_at"] as? JsonPrimitive)?.longOrNull),
            (row["definite"] as? JsonPrimitive)?.booleanOrNull ?: false,
            ((row["media"] as? JsonArray) ?: JsonArray(emptyList())).map { media ->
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
                    }
                )
            },
            (row["paused"] as? JsonPrimitive)?.booleanOrNull ?: false,
            (row["fraction"] as? JsonPrimitive)?.content?.toFloatOrNull()?.takeIf { it in 0f..1f },
            ((row["prepares"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { prepare ->
                (prepare as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= 256 }
            }.take(MAX_PREPARES),
            (row["deleting"] as? JsonPrimitive)?.booleanOrNull ?: false
        )
    }

    private companion object {
        const val MAX_SENDS = 64
        const val MAX_PREPARES = 16
        const val OUTBOX_ALIAS = "org.ramflux.chat.outbox.v1"
    }
}
