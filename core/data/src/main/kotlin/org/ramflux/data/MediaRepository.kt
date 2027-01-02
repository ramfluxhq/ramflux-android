// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File

/**
 * A normalised outbox file ready for `attachment.prepare.*`; [fileName] is what recipients see. The metadata travels in
 * `attachment.prepare.finish`: [width] and [height] of the sent pixels, [durationMs] of a video, [animated] for images
 * (null for video and files) and a [thumbnail] made on this device from the sender's own media.
 */
data class StagedMedia(
    val file: File,
    val fileName: String,
    val mime: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val animated: Boolean? = null,
    val thumbnail: MediaThumbnail? = null,
    val voiceNote: Boolean = false,
    val waveform: List<Int>? = null,
) {
    /** Bytes of the staged file, read once when it was staged. */
    val size: Long = file.length()
    override fun toString() = "StagedMedia(<redacted>)"
}

/**
 * What a media send hands to its commit point once every prepare exists: the prepare ids in item order, the generation
 * of each, and the exact `conversation.send` request. The request goes only after the commit stored all of it.
 */
class PreparedSend(val prepares: List<String>, val generations: List<Long>, val body: String) {
    override fun toString() = "PreparedSend(<redacted>)"
}

/** The stop of one running send, asked for with [MediaRepository.requestStop]. */
interface SendStop {
    /**
     * Waits until the send has stopped at a checkpoint (it begins, uploads and finishes nothing more), then reads and,
     * unless already `cleaning` or `fenced`, cancels every prepare it began, including one whose begin answered after the
     * stop was asked for. True only when every one now reads `fenced` or is unknown to the SDK.
     */
    suspend fun settle(): Boolean
}

/** Where a send goes: a direct conversation (the peer is addressed by the conversation id) or a group. */
data class MediaDestination(val conversation: String, val group: String?) {
    override fun toString() = "MediaDestination(<redacted>)"
}

/** Decrypted bytes this device holds for one conversation. */
data class ConversationUsage(val conversation: String, val bytes: Long) {
    override fun toString() = "ConversationUsage(<redacted>)"
}

/** The media store of one account: decrypted originals by conversation plus staged outgoing files. */
data class MediaStorage(val total: Long, val outbox: Long, val conversations: List<ConversationUsage>) {
    override fun toString() = "MediaStorage(<redacted>)"
}

/**
 * The automatic eviction policy (media design 5.7). Decrypted originals are never removed silently:
 * after the 24-hour relay window the local copy may be the only one, so they go only when the person
 * clears them, the message is erased or the account is removed. Staged outgoing files older than the
 * prepare hard deadline can no longer be sent and are removed; decoded images live only in memory and
 * are dropped on lock and memory pressure.
 */
object MediaRetention {
    const val OUTBOX_MAX_AGE_MS = 24L * 60 * 60 * 1000
}

/** Streaming plaintext digest the SDK checks in `attachment.prepare.finish` (unkeyed BLAKE3, 64 hex). */
interface PlaintextDigest {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hex(): String
}

/**
 * Encrypted attachments through the SDK (media design 3.1, 3.2, 5.5-5.7). Decrypted originals live only
 * in the app-private no-backup media store, keyed by account, message id and index, never by the
 * sender's file name.
 */
interface MediaRepository {
    /** Which accounts this store may act for; see [MediaGate]. */
    val gate: MediaGate

    /** The decrypted original when this device already holds it. */
    fun localFile(account: String, attachment: MediaAttachment): File?

    /** [localFile] for many attachments, off the main thread. */
    suspend fun locate(account: String, attachments: List<MediaAttachment>): List<File?> = attachments.map { localFile(account, it) }

    /** Imports and stores one attachment; [progress] receives each state change. Cancellation cancels the import. */
    suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit = {}): TransferState

    /**
     * Prepares every staged file, then sends them with [caption] as one message (1 to 16 items). [prepared] is the commit
     * point: it receives the prepares and the exact `conversation.send` request once all exist, and `conversation.send`
     * is issued only when it answers Ready (it stored them). Any other answer ends the send with that failure and nothing
     * reaches the peer. [delivered] receives the message id the send's answer carries, whatever its delivery state.
     */
    suspend fun send(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
        prepared: suspend (PreparedSend) -> ClientResult<Unit> = { ClientResult.Ready(Unit) },
        delivered: (String) -> Unit = {},
        progress: (TransferState) -> Unit = {},
    ): ClientResult<SendReceipt>

    /** Retires the relay grants of an erased message; delete for everyone also retires them in the SDK. */
    suspend fun revoke(account: String, message: String): ClientResult<Unit>

    /** Removes every stored and derived file of [message] (tombstone, local delete, revoke). */
    suspend fun purge(account: String, message: String)

    /**
     * Cancels the downloads the SDK holds for [account] and the sends' [prepares], and removes every media file of it
     * (sign-out, account removal); nothing recreates a folder of the account until it is admitted again.
     */
    suspend fun purgeAccount(account: String, prepares: Map<String, Long> = emptyMap())

    /** [account] opened again (unlock, sign-in): a purge no longer keeps its folders from being created. */
    fun admit(account: String) = Unit

    /** Bytes held in the media store of [account]. */
    suspend fun usage(account: String): Long

    /** The app-private folder where outgoing files are staged before prepare. */
    fun outbox(account: String): File?

    /**
     * Copies a decrypted original into the outbox so it can be sent again with a new key (forwarding,
     * media design 6 rule 8); null when it cannot be copied.
     */
    suspend fun copyToOutbox(account: String, source: File, fileName: String, mime: String): StagedMedia? = null

    /**
     * Atomically persists settled outbound attachments into the account's verified private media store under
     * canonical `(messageId, index)` before their outbox staging files are deleted.
     */
    suspend fun persistOutbound(account: String, conversation: String, messageId: String, items: List<StagedMedia>) = Unit

    /** Usage by conversation for the storage screen, read off the main thread. */
    suspend fun storage(account: String): MediaStorage = MediaStorage(usage(account), 0, emptyList())

    /** Decrypted bytes this device holds for [conversation] alone, read off the main thread. */
    suspend fun conversationStorageBytes(account: String, conversation: String): Long =
        storage(account).conversations.firstOrNull { it.conversation == conversation }?.bytes ?: 0L

    /** Most recently cached [MediaStorage] snapshot for [account] in this process, if available. */
    fun cachedStorage(account: String): MediaStorage? = null

    /** Removes every decrypted original of [conversation] (storage screen, after confirmation). */
    suspend fun purgeConversation(account: String, conversation: String) = Unit

    /** Applies [MediaRetention] at [nowMs]; returns the bytes removed. */
    suspend fun evict(account: String, nowMs: Long): Long = 0

    /**
     * Pauses or resumes the running upload of the send [operationId] (`attachment.transfer.pause/resume`). A pause made
     * here is the person's; any other pause the SDK reports for the send is resumed while the account is open.
     */
    suspend fun pauseUpload(account: String, operationId: String, paused: Boolean): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Pauses or resumes the running download of [attachment]; the choice is kept across process death. */
    suspend fun pauseDownload(account: String, attachment: MediaAttachment, paused: Boolean): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * Asks the send [operationId] running in this process to stop at its next checkpoint (after a begin answers, after
     * each chunk, before the finish, at the commit point). Null when no send of it runs here.
     */
    fun requestStop(account: String, operationId: String): SendStop? = null

    /** Whether a stop was asked for the send [operationId] running here. */
    fun stopRequested(account: String, operationId: String): Boolean = false

    /** [requestStop] and [SendStop.settle] in one; false when the send does not run here. */
    suspend fun stopUpload(account: String, operationId: String): Boolean = requestStop(account, operationId)?.settle() ?: false

    /** Whether the send with [prepares] may start again under a new key: cancel by the skip rule, then decide. */
    suspend fun retireForNewKey(account: String, prepares: List<String>): NewKey = NewKey.UNKNOWN

    /** One run of the delete procedure for [job] in [epoch] (see [DefaultMediaRepository.runDelete]). */
    suspend fun runDelete(job: DeleteJob, epoch: Long, known: () -> String?, learn: suspend (String) -> Unit): DeleteEnd = DeleteEnd.STOPPED

    /** Asks `attachment.revoke` again for a message deleted for everyone; true once nothing is pending. */
    suspend fun revokeSettled(account: String, epoch: Long, message: String): Boolean = false

    /** Hides [message] on this device only, as "Delete from my devices" does. */
    suspend fun deleteLocally(account: String, conversation: String, message: String, operationId: String): Boolean = false

    /** Upload prepares the SDK lists as paused for [account], read in [epoch]; null when the account closed meanwhile. */
    suspend fun refreshListed(account: String, epoch: Long): Set<String>? = emptySet()

    /** Resumes uploads the SDK paused on its own; a prepare [held] by the person is left (and paused again if needed). */
    suspend fun resumeListed(account: String, epoch: Long, prepares: Collection<String>, held: (String) -> Boolean) = Unit

    /** Cancels the download of [attachment] (`attachment.import.cancel`); its partial data is gone. */
    suspend fun cancelDownload(account: String, attachment: MediaAttachment) = Unit

    /** `attachment.limits`, read once per account session; [MediaLimits.DEFAULT] before the SDK offers it. */
    suspend fun limits(account: String): MediaLimits = MediaLimits.DEFAULT

    /** The live import of [attachment] for range reads while it downloads; null when none runs. */
    fun reader(account: String, attachment: MediaAttachment): ImportReader? = null

    /** Downloads that were running or paused when the process last stopped, to resume after unlock. */
    suspend fun pendingDownloads(account: String): List<PendingDownload> = emptyList()
}

/** A live import handle the player reads from while the download runs. Bytes stay in memory. */
interface ImportReader {
    /** Plaintext length of the attachment. */
    val length: Long

    /**
     * Up to [max] bytes (at most 512 KiB) from [offset]; a segment not downloaded yet is fetched and verified first.
     * Throws [java.io.IOException] with the refusal code (never an id) when the SDK refuses.
     */
    suspend fun read(offset: Long, max: Int): ByteArray

    /** The contiguous verified prefix in bytes (`accepted_through`), or null when unknown. */
    suspend fun verified(): Long?
}

/** A download to resume after unlock; [fraction] from `attachment.transfer.list` when the SDK still holds it. */
data class PendingDownload(val attachment: MediaAttachment, val paused: Boolean, val fraction: Float?) {
    override fun toString() = "PendingDownload(<redacted>)"
}

class UnavailableMediaRepository : MediaRepository {
    override val gate = MediaGate()
    override fun localFile(account: String, attachment: MediaAttachment): File? = null
    override suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit): TransferState =
        TransferState.Failed(0, retryable = false)
    override suspend fun send(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
        prepared: suspend (PreparedSend) -> ClientResult<Unit>,
        delivered: (String) -> Unit,
        progress: (TransferState) -> Unit,
    ): ClientResult<SendReceipt> = ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun revoke(account: String, message: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun purge(account: String, message: String) = Unit
    override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) = Unit
    override suspend fun usage(account: String): Long = 0
    override fun outbox(account: String): File? = null
}

/** Why a picked item could not be staged; each maps to its own message. */
enum class StageRefusal { UNREADABLE, VIDEO_TOO_LONG, VIDEO_TOO_LARGE, METADATA_NOT_REMOVED }

sealed interface StageResult {
    data class Staged(val media: StagedMedia) : StageResult
    data class Refused(val reason: StageRefusal) : StageResult
}

/** Stages picker results into the account outbox (platform code; see core/media). Uris are opaque strings. */
interface MediaStager {
    /** Re-encodes an image from its pixels; null when it cannot be decoded within the caps. */
    suspend fun image(account: String, uri: String): StagedMedia?

    /** Copies a document byte for byte; null when it cannot be read or exceeds the client cap. */
    suspend fun file(account: String, uri: String): StagedMedia?

    /**
     * Anything the photo picker returns: still images are re-encoded, GIF and animated WebP keep their
     * bytes under the animation cap, videos are transcoded to the caps; [progress] reports local work.
     */
    suspend fun visual(account: String, uri: String, progress: (Float) -> Unit = {}): StageResult =
        image(account, uri)?.let { StageResult.Staged(it) } ?: StageResult.Refused(StageRefusal.UNREADABLE)

    /** [image] for a photo the system camera wrote into the app's capture folder; the capture is deleted afterwards. */
    suspend fun camera(account: String, uri: String): StagedMedia? = image(account, uri)

    /**
     * Stages a bundled static RGBA WebP sticker directly into the account outbox, bypassing photo
     * re-encoding so transparency, deterministic filename and WebP thumbnail are preserved verbatim.
     */
    suspend fun sticker(account: String, packId: String, stickerId: String): StagedMedia? = null

    /** Drops decoded images held in memory (lock, account change). */
    fun dropMemory()
}

object NoMediaStager : MediaStager {
    override suspend fun image(account: String, uri: String): StagedMedia? = null
    override suspend fun file(account: String, uri: String): StagedMedia? = null
    override fun dropMemory() = Unit
}

/** Implemented by the message repository, which owns the one SDK transport of the composition root. */
interface AttachmentHost {
    fun repositoryTransport(): RepositoryTransport
}
