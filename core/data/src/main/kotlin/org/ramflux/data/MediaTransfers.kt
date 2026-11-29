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
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Downloads, uploads and deletes for everyone that outlive the screen that started them. They run over the SDK's live
 * gateway session inside this process: leaving a chat keeps them running, locking or closing the session stops them
 * here. The SDK keeps their durable records, so after unlock [resumePending] restarts downloads under the same operation
 * ids and the chat outbox resends uploads under theirs.
 *
 * An account that locks or leaves ([seal], [purgeAccount]) has its work stopped here and nothing new starts for it until
 * it is admitted again ([admit]). At most [PER_ACCOUNT] imports run at once per account; the rest wait in order.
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
    private val deletes = HashMap<String, Deferred<Boolean>>()
    private val sealed = HashSet<String>()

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
        // The app lock fences the account in the SDK while the session stays open: its media work stops here too, and
        // the app unlock admits it again.
        scope.launch {
            var lockedAccount: String? = null
            session.status.collect { status ->
                val open = status.phase == ClientPhase.OPEN
                if (open && status.appLock == AppLockPhase.LOCKED) {
                    status.appLockAccount?.takeIf { it != lockedAccount }?.let { account ->
                        lockedAccount = account
                        seal(account)
                    }
                } else if (open && status.appLock == AppLockPhase.OPEN) {
                    lockedAccount?.let { admit(it) }
                    lockedAccount = null
                } else if (!open) {
                    lockedAccount = null
                }
            }
        }
    }

    /** Starts or joins the import of [attachment] for [account]. */
    fun download(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        synchronized(jobs) {
            if (jobs[key]?.isActive == true || account in sealed) return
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
        prepared: suspend (List<String>) -> Unit = {},
    ): ClientResult<SendReceipt> {
        val key = uploadKey(account, operationId)
        val send = scope.async(start = CoroutineStart.LAZY) {
            uploading.update { it + 1 }
            try {
                media.send(account, destination, caption, items, operationId, prepared) { progress ->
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

    /** Cancels the send [operationId] while it still prepares: its prepares are cancelled and the waiting call stops. */
    suspend fun cancelUpload(account: String, operationId: String) {
        val key = uploadKey(account, operationId)
        media.stopUpload(account, operationId)
        synchronized(jobs) { uploads.remove(key) }?.cancel()
        states.update { it - key }
    }

    /**
     * Stops the send [operationId] running here (its prepares are cancelled, which after commit retires the grants) and
     * waits for its own result, so a message it delivered just before is still known. Null when none ran here or its
     * result did not come in time.
     */
    suspend fun stopUpload(account: String, operationId: String): ClientResult<SendReceipt>? {
        val key = uploadKey(account, operationId)
        val running = synchronized(jobs) { uploads[key] } ?: return null
        media.stopUpload(account, operationId)
        return withTimeoutOrNull(STOP_WAIT_MS) {
            try {
                running.await()
            } catch (_: kotlinx.coroutines.CancellationException) {
                null
            }
        }
    }

    /**
     * Deletes for everyone a send that started uploading, in this queue's scope so it goes on when the chat closes; a
     * second call for the same send joins the first. True when it is finished: the message never reached anyone, or it
     * was delivered and [erase] deleted it for everyone. False when it could not be decided or deleted now.
     */
    suspend fun deleteSend(
        account: String,
        destination: MediaDestination,
        caption: String,
        prepares: List<String>,
        operationId: String,
        erase: suspend (String) -> Boolean,
    ): Boolean {
        val key = DELETE_PREFIX + uploadKey(account, operationId)
        val job = synchronized(jobs) {
            if (account in sealed) return false
            deletes[key]?.takeIf { !it.isCancelled } ?: scope.async(start = CoroutineStart.LAZY) {
                var knownNotSent = false
                when (val own = stopUpload(account, operationId)) {
                    is ClientResult.Ready -> return@async erase(own.value.messageId)
                    is ClientResult.Failed -> knownNotSent = own.problem.outcome != ClientOutcome.UNKNOWN &&
                        own.problem.kind != ClientFailureKind.UNAVAILABLE
                    else -> Unit
                }
                when (val found = media.resolveDelete(account, destination, caption, prepares, operationId, knownNotSent)) {
                    DeleteResolution.NeverSent -> true
                    is DeleteResolution.Sent -> erase(found.messageId)
                    DeleteResolution.Undecided -> false
                }
            }.also { deletes[key] = it }
        }
        job.start()
        val done = job.await()
        synchronized(jobs) { if (deletes[key] === job) deletes.remove(key) }
        return done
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
        if (!synchronized(jobs) { account !in sealed && resumed.add(account) }) return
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

    /** [account] locks: its imports, uploads and deletes stop here and nothing acts for it until [admit]. */
    fun seal(account: String) {
        media.seal(account)
        cancelAccount(account, seal = true)
    }

    /** [account] is open again (unlock, sign-in). */
    fun admit(account: String) {
        synchronized(jobs) { sealed -= account }
        media.admit(account)
    }

    /**
     * Sign-out and removal: the account's work stops here and is waited for, then the media store cancels what the SDK
     * still holds for it and erases its files. Nothing of the account starts again until it is admitted.
     */
    suspend fun purgeAccount(account: String) {
        media.seal(account)
        val stopped = cancelAccount(account, seal = true)
        stopped.forEach { it.join() }
        media.purgeAccount(account)
    }

    private fun cancelAccount(account: String, seal: Boolean): List<Job> {
        val prefix = prefix(account)
        val stopped = ArrayList<Job>()
        synchronized(jobs) {
            if (seal) sealed += account
            jobs.entries.filter { it.key.startsWith(prefix) }.forEach { stopped += it.value }
            jobs.keys.removeAll { it.startsWith(prefix) }
            uploads.entries.filter { it.key.startsWith(prefix) }.forEach { stopped += it.value }
            uploads.keys.removeAll { it.startsWith(prefix) }
            deletes.entries.filter { it.key.startsWith(DELETE_PREFIX + prefix) }.forEach { stopped += it.value }
            deletes.keys.removeAll { it.startsWith(DELETE_PREFIX + prefix) }
            resumed -= account
        }
        stopped.forEach { it.cancel() }
        states.update { map -> map.filterKeys { !it.startsWith(prefix) } }
        return stopped
    }

    private fun cancelAll() {
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
            uploads.values.toList().forEach { it.cancel() }
            uploads.clear()
            deletes.values.toList().forEach { it.cancel() }
            deletes.clear()
            resumed.clear()
        }
        states.value = emptyMap()
    }

    companion object {
        const val PER_ACCOUNT = 3
        private const val DELETE_PREFIX = "delete:"

        /** How long a stopped send is waited for before its outcome counts as unknown. */
        private const val STOP_WAIT_MS = 30_000L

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
