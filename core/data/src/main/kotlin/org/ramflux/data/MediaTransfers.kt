// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Downloads and uploads that outlive the screen that started them (media design 5.6, 5.10; common rules 4.1, 4.2).
 * Both run over the SDK's live gateway session inside this process: leaving a chat keeps them running, locking or
 * closing the session stops them here. The SDK keeps their durable records, so after unlock [resumePending] restarts
 * downloads under the same operation ids and the chat outbox resends uploads under theirs.
 *
 * At most [PER_ACCOUNT] imports run at once per account; the rest wait in order.
 */
class MediaTransfers(
    private val media: MediaRepository,
    session: ClientSessionRepository,
    private val scope: CoroutineScope,
) {
    private val states = MutableStateFlow<Map<String, TransferState>>(emptyMap())
    private val jobs = HashMap<String, Job>()
    private val permits = HashMap<String, Semaphore>()
    private val uploads = HashMap<String, Deferred<ClientResult<SendReceipt>>>()
    private val uploading = MutableStateFlow(0)
    private val resumed = HashSet<String>()

    /** Transfer states by [key] or [uploadKey]; a settled entry stays until [forget] or the session closes. */
    val current: StateFlow<Map<String, TransferState>> = states.asStateFlow()

    /** True while at least one import or upload runs or waits; the foreground-service controller follows it. */
    val active: StateFlow<Boolean> = MutableStateFlow(false).also { flag ->
        scope.launch {
            combine(states, uploading) { map, sends -> sends > 0 || map.values.any { it.inFlight } }
                .distinctUntilChanged()
                .collect { flag.value = it }
        }
    }

    init {
        scope.launch {
            session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
                if (phase != ClientPhase.OPEN) cancelAll()
            }
        }
    }

    /** Starts or joins the import of [attachment] for [account]. */
    fun download(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        synchronized(jobs) {
            if (jobs[key]?.isActive == true) return
            states.update { it + (key to TransferState.Queued) }
            val gate = permits.getOrPut(account) { Semaphore(PER_ACCOUNT) }
            jobs[key] = scope.launch {
                val result = gate.withPermit {
                    media.download(account, attachment) { progress -> states.update { it + (key to progress) } }
                }
                if (result == TransferState.Revoked) media.purge(account, attachment.messageId)
                states.update { it + (key to result) }
                synchronized(jobs) { jobs.remove(key) }
            }
        }
    }

    /** Pauses a running download; the SDK makes no relay read until [resume]. The choice survives process death. */
    fun pause(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        val fraction = states.value[key].fraction
        states.update { it + (key to TransferState.Paused(fraction)) }
        scope.launch { media.pauseDownload(account, attachment, true) }
    }

    /** Resumes a paused download: the live import continues, or a stopped one starts again from its verified segments. */
    fun resume(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        val running = synchronized(jobs) { jobs[key]?.isActive == true }
        val fraction = states.value[key].fraction
        if (running) {
            states.update {
                it + (key to if (attachment.kind == MediaKind.VIDEO) TransferState.Playable(fraction) else TransferState.Downloading(fraction))
            }
            scope.launch { media.pauseDownload(account, attachment, false) }
        } else {
            scope.launch {
                media.pauseDownload(account, attachment, false)
                download(account, attachment)
            }
        }
    }

    /**
     * Sends [items] as one message in this queue's scope and waits for the result; [current] holds its state under
     * [uploadKey]. A caller that goes away (the chat closes) stops waiting, but the upload goes on until it completes or
     * the session closes; a retry under the same [operationId] lets the SDK resume it from its acknowledged slices.
     */
    suspend fun upload(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
    ): ClientResult<SendReceipt> {
        val key = uploadKey(account, operationId)
        val send = scope.async(start = CoroutineStart.LAZY) {
            uploading.update { it + 1 }
            try {
                media.send(account, destination, caption, items, operationId) { progress ->
                    // A pause the person asked for holds until the SDK reports the upload running again.
                    states.update { map ->
                        val held = map[key] is TransferState.Paused && progress is TransferState.Uploading && progress.fraction == null
                        if (held) map else map + (key to progress)
                    }
                }
            } finally {
                uploading.update { it - 1 }
                states.update { it - key }
            }
        }
        synchronized(jobs) { uploads[key] = send }
        send.invokeOnCompletion { synchronized(jobs) { if (uploads[key] === send) uploads.remove(key) } }
        send.start()
        return send.await()
    }

    /** True while the send [operationId] runs in this process (pause and resume reach it through the SDK). */
    fun uploadRunning(account: String, operationId: String): Boolean =
        synchronized(jobs) { uploads[uploadKey(account, operationId)]?.isActive == true }

    /** Pauses a running upload; false when none runs here (the caller keeps the pause in its outbox entry). */
    suspend fun pauseUpload(account: String, operationId: String): Boolean {
        if (!uploadRunning(account, operationId)) return false
        val key = uploadKey(account, operationId)
        states.update { it + (key to TransferState.Paused(it[key].fraction)) }
        return media.pauseUpload(account, operationId, true) is ClientResult.Ready
    }

    /** Resumes a running upload; false when none runs here, and the caller sends again under the same operation id. */
    suspend fun resumeUpload(account: String, operationId: String): Boolean {
        if (!uploadRunning(account, operationId)) return false
        val key = uploadKey(account, operationId)
        states.update { it + (key to TransferState.Uploading(it[key].fraction)) }
        return media.pauseUpload(account, operationId, false) is ClientResult.Ready
    }

    /**
     * Cancels the send [operationId]: its prepares are cancelled first (after commit that retires the grants), then the
     * waiting call. Returns the message id when the SDK had reported one, so the caller can delete it for everyone.
     */
    suspend fun cancelUpload(account: String, operationId: String): String? {
        val key = uploadKey(account, operationId)
        val message = media.cancelUpload(account, operationId)
        synchronized(jobs) { uploads.remove(key) }?.cancel()
        states.update { it - key }
        return message
    }

    /** Cancels the download of [attachment]; its partial data is gone and the item is downloadable again. */
    fun cancel(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        synchronized(jobs) { jobs.remove(key)?.cancel() }
        states.update { it - key }
        scope.launch { media.cancelDownload(account, attachment) }
    }

    /**
     * After the account opened (once per session): downloads that were running when the process stopped start again
     * under their operation ids, so the SDK keeps their verified segments; paused ones show their percent and wait.
     */
    fun resumePending(account: String) {
        if (!synchronized(jobs) { resumed.add(account) }) return
        scope.launch {
            media.pendingDownloads(account).forEach { pending ->
                val key = key(account, pending.attachment)
                if (synchronized(jobs) { jobs[key]?.isActive == true }) return@forEach
                if (pending.paused) {
                    states.update { it + (key to TransferState.Paused(pending.fraction)) }
                } else {
                    download(account, pending.attachment)
                }
            }
        }
    }

    /** Drops a settled state once its owner has taken the result. */
    fun forget(key: String) {
        if (synchronized(jobs) { jobs[key]?.isActive == true }) return
        states.update { it - key }
    }

    private fun cancelAll() {
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
            uploads.values.toList().forEach { it.cancel() }
            uploads.clear()
            resumed.clear()
        }
        states.value = emptyMap()
    }

    companion object {
        const val PER_ACCOUNT = 3

        fun prefix(account: String) = "$account|"

        fun key(account: String, attachment: MediaAttachment) = prefix(account) + attachment.messageId + "/" + attachment.index

        /** The state key of a send; local message ids never collide with SDK message ids. */
        fun uploadKey(account: String, operationId: String) = prefix(account) + "upload:" + operationId
    }
}

private val TransferState.inFlight: Boolean
    get() = this == TransferState.Queued || this is TransferState.Downloading || this is TransferState.Playable

/** The last known fraction of a state, kept when it pauses or resumes. */
val TransferState?.fraction: Float?
    get() = when (this) {
        is TransferState.Preparing -> fraction
        is TransferState.Uploading -> fraction
        is TransferState.Downloading -> fraction
        is TransferState.Playable -> fraction
        is TransferState.Paused -> fraction
        else -> null
    }
