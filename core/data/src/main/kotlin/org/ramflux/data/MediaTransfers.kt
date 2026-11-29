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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Downloads, uploads and deletes for everyone that outlive the screen that started them. They run over the SDK's live
 * gateway session inside this process: leaving a chat keeps them running, locking or closing the session stops them
 * here. The SDK keeps their durable records, so after unlock downloads restart under the same operation ids, deletes for
 * everyone continue from the sealed journal, and the chat outbox resends uploads under theirs.
 *
 * Nothing acts for an account until it opens ([MediaGate], deny by default). It opens only when the session reads its
 * app lock as open for the account the window shows ([ClientSnapshot.shownAccount]), or when it is admitted on purpose
 * (unlock, switch, sign-in) while the lock reads open. It closes on Lock now, on any app-lock state that is not open
 * (locked, a refusal raised by the SDK, or not read yet: on return from the background, at a cold start), when the
 * session leaves OPEN, and on sign-out and removal. Every opening runs one pass ([pass]) for the account. At most
 * [PER_ACCOUNT] imports run at once per account; the rest wait in order.
 */
class MediaTransfers(
    private val media: MediaRepository,
    private val session: ClientSessionRepository,
    private val scope: CoroutineScope,
    private val journal: MediaDeleteJournal = MemoryDeleteJournal(),
) {
    private val gate = media.gate
    private val states = MutableStateFlow<Map<String, TransferState>>(emptyMap())
    private val jobs = HashMap<String, Job>()
    private val permits = HashMap<String, Semaphore>()
    private val uploads = HashMap<String, Deferred<ClientResult<SendReceipt>>>()
    private val uploading = MutableStateFlow(0)
    private val resumed = HashSet<String>()
    private val deletes = HashMap<String, Job>()
    private val passes = HashMap<String, Long>()

    /** Sends whose prepares were recorded, by upload key: their `conversation.send` may have been issued. */
    private val issued = HashSet<String>()

    /** Message ids the sends' own answers carried, by upload key; kept in memory and applied to the journal while open. */
    private val learned = HashMap<String, String>()

    /** Prepares of sends the person paused, by account (read from the sealed outbox at each open, kept current here). */
    private val held = HashMap<String, MutableSet<String>>()
    private val journalLock = Mutex()
    private val rows = MutableStateFlow<Map<String, DeleteJob>>(emptyMap())
    private val opened = MutableStateFlow<Set<String>>(emptySet())

    /** Local hides of removed messages whose account closed before the call, by account (memory only). */
    private val hides = HashMap<String, MutableList<Triple<String, String, String>>>()

    /** The accounts open now; a chat restores its outbox only once its account is in it. */
    val open: StateFlow<Set<String>> = opened.asStateFlow()

    /** Transfer states by [key] or [uploadKey]; a settled entry stays until [forget] or the session closes. */
    val current: StateFlow<Map<String, TransferState>> = states.asStateFlow()

    /** Deletes for everyone not finished yet, by [uploadKey], for the accounts open now. */
    val deleting: StateFlow<Map<String, DeleteJob>> = rows.asStateFlow()

    /** True while at least one import or upload runs or waits; the foreground-service controller follows it. */
    val active: StateFlow<Boolean> = MutableStateFlow(false).also { flag ->
        scope.launch {
            combine(states, uploading) { map, sends -> sends > 0 || map.values.any { it.inFlight } }
                .distinctUntilChanged()
                .collect { flag.value = it }
        }
    }

    init {
        scope.launch { session.status.collect { follow(it) } }
    }

    private fun readable(status: ClientSnapshot) =
        status.phase == ClientPhase.OPEN && !status.suspended && status.appLock == AppLockPhase.OPEN

    private fun follow(status: ClientSnapshot) {
        when {
            status.phase != ClientPhase.OPEN -> closeAll()
            readable(status) -> status.shownAccount?.let { if (gate.epoch(it) == null) openAccount(it) }
            // The app lock (Lock now, the timeout, a lock the SDK raised) and an unread state (return from the background,
            // cold start) close every account open here, not only the one shown: unknown is never open.
            else -> gate.openAccounts().forEach { closeAccount(it) }
        }
    }

    /** Opens [account] in a new epoch and runs its pass once. */
    internal fun openAccount(account: String) {
        journal.admit(account)
        val epoch = gate.open(account)
        media.admit(account)
        opened.update { it + account }
        pass(account, epoch)
    }


    /** Closes [account] at once (before anything else runs), then stops its work here; other accounts are untouched. */
    internal fun closeAccount(account: String) {
        gate.close(account)
        journal.seal(account)
        opened.update { it - account }
        cancelAccount(account)
    }

    private fun closeAll() {
        gate.openAccounts().forEach {
            gate.close(it)
            journal.seal(it)
        }
        opened.value = emptySet()
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
            uploads.values.toList().forEach { it.cancel() }
            uploads.clear()
            deletes.values.toList().forEach { it.cancel() }
            deletes.clear()
            resumed.clear()
            held.clear()
        }
        states.value = emptyMap()
        rows.value = emptyMap()
    }

    /**
     * The pass that runs once per opening of [account], each step only while the account stays open in [epoch]:
     * learned message ids reach the journal, deleted messages whose revoke was pending are revoked again, uploads the SDK
     * lists as paused on its own are resumed (never one the person paused), every delete for everyone continues, and
     * interrupted downloads restart. Queued sends go again from their chat's outbox when it opens.
     */
    private fun pass(account: String, epoch: Long) {
        synchronized(jobs) {
            if (passes[account] == epoch) return
            passes[account] = epoch
        }
        scope.launch {
            val stored = journalLock.withLock { journal.loadDeletes(account) }
            if (!gate.isOpen(account, epoch)) return@launch
            val known = stored.map { job -> learnedFor(job)?.let { job.copy(messageId = it) } ?: job }
            if (known != stored) journalLock.withLock { journal.saveDeletes(account, known) }
            rows.update { map -> map + known.filter { it.outcome != DeleteOutcome.REVOKE_PENDING }.associateBy { uploadKey(account, it.operation) } }
            for (job in known.filter { it.outcome == DeleteOutcome.REVOKE_PENDING }) {
                val message = job.messageId ?: continue
                if (media.revokeSettled(account, epoch, message) && gate.isOpen(account, epoch)) forgetDelete(account, job.operation)
                if (!gate.isOpen(account, epoch)) return@launch
            }
            for ((conversation, message, operation) in synchronized(jobs) { hides.remove(account).orEmpty() }) {
                media.deleteLocally(account, conversation, message, LOCAL_KEY + operation)
                if (!gate.isOpen(account, epoch)) return@launch
            }
            val persisted = journal.heldPrepares(account)
            if (!gate.isOpen(account, epoch)) return@launch
            synchronized(jobs) { held.getOrPut(account) { HashSet() } += persisted }
            val listed = media.refreshListed(account, epoch) ?: return@launch
            val deleting = known.flatMap { it.prepares }.toSet()
            media.resumeListed(account, epoch, listed.filter { it !in deleting }) { isHeld(account, it) }
            if (!gate.isOpen(account, epoch)) return@launch
            known.filter { it.outcome == DeleteOutcome.WORKING }.forEach { launchDelete(account, it.operation) }
            resumePending(account)
        }
    }

    private fun isHeld(account: String, prepare: String) = synchronized(jobs) { held[account]?.contains(prepare) == true }

    /** The person paused or resumed the send with [prepares]; an automatic resume never overrides their pause. */
    fun hold(account: String, prepares: List<String>, paused: Boolean) {
        synchronized(jobs) {
            val set = held.getOrPut(account) { HashSet() }
            if (paused) set += prepares else set -= prepares.toSet()
        }
    }

    /** Starts or joins the import of [attachment] for [account]. */
    fun download(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        val epoch = gate.epoch(account) ?: return
        synchronized(jobs) {
            if (jobs[key]?.isActive == true) return
            states.update { it + (key to TransferState.Queued) }
            val permitsOf = permits.getOrPut(account) { Semaphore(PER_ACCOUNT) }
            jobs[key] = scope.launch {
                val result = permitsOf.withPermit {
                    media.download(account, attachment) { progress -> if (gate.isOpen(account, epoch)) states.update { it + (key to progress) } }
                }
                if (!gate.isOpen(account, epoch)) return@launch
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
     * the account closes; a send of the same [operationId] while one runs here joins it instead of starting a second.
     */
    suspend fun upload(
        account: String,
        destination: MediaDestination,
        caption: String,
        items: List<StagedMedia>,
        operationId: String,
        prepared: suspend (List<String>, String) -> Unit = { _, _ -> },
    ): ClientResult<SendReceipt> {
        val key = uploadKey(account, operationId)
        val send = synchronized(jobs) {
            uploads[key]?.takeIf { it.isActive } ?: scope.async(start = CoroutineStart.LAZY) {
                uploading.update { it + 1 }
                try {
                    media.send(
                        account,
                        destination,
                        caption,
                        items,
                        operationId,
                        { ids, body ->
                            synchronized(jobs) { issued += key }
                            prepared(ids, body)
                        },
                        { message -> learn(account, operationId, message) },
                    ) { progress ->
                        // A pause the person asked for holds until the SDK reports the upload running again.
                        states.update { map ->
                            val keep = map[key] is TransferState.Paused && progress is TransferState.Uploading && progress.fraction == null
                            if (keep) map else map + (key to progress)
                        }
                    }
                } finally {
                    uploading.update { it - 1 }
                    states.update { it - key }
                    synchronized(jobs) { issued -= key }
                }
            }.also { deferred ->
                uploads[key] = deferred
                deferred.invokeOnCompletion { synchronized(jobs) { if (uploads[key] === deferred) uploads.remove(key) } }
            }
        }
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
     * Cancels the send [operationId] while it still prepares: its prepares are read and cancelled and the waiting call
     * stops. False when its prepares were already recorded: its `conversation.send` may have gone, so only a delete for
     * everyone can end it.
     */
    suspend fun cancelUpload(account: String, operationId: String): Boolean {
        val key = uploadKey(account, operationId)
        if (synchronized(jobs) { key in issued }) return false
        // Stopped here only when every prepare it began now reads `fenced`; otherwise only a delete for everyone ends it.
        if (!media.stopUpload(account, operationId)) return false
        synchronized(jobs) { uploads.remove(key) }?.cancel()
        states.update { it - key }
        return true
    }

    /**
     * Records [job] sealed, then deletes it for everyone in this queue's scope, so it goes on when the chat closes and
     * continues at the next open after a lock or restart. False when the record could not be written; then nothing was
     * asked of the SDK.
     */
    suspend fun startDelete(job: DeleteJob): Boolean {
        val account = job.account
        val key = uploadKey(account, job.operation)
        val start = job.copy(outcome = DeleteOutcome.WORKING, messageId = job.messageId ?: learnedFor(job))
        val stored = journalLock.withLock {
            val list = journal.loadDeletes(account).filter { it.operation != job.operation }
            journal.saveDeletes(account, list + start)
        }
        if (stored !is ClientResult.Ready) return false
        rows.update { it + (key to start) }
        launchDelete(account, job.operation)
        return true
    }

    /** Whether the send with [prepares] may start again under a new key (see [NewKey]). */
    suspend fun retireForNewKey(account: String, prepares: List<String>): NewKey = media.retireForNewKey(account, prepares)

    /** Runs the delete [operation] again (Retry): from the read of its prepares, or straight to the delete with a known id. */
    fun retryDelete(account: String, operation: String) {
        val key = uploadKey(account, operation)
        val job = rows.value[key] ?: return
        if (job.outcome == DeleteOutcome.WORKING && synchronized(jobs) { deletes[key]?.isActive == true }) return
        scope.launch {
            record(account, operation) { it.copy(outcome = DeleteOutcome.WORKING) }
            launchDelete(account, operation)
        }
    }

    /**
     * Remove from this phone, after the person confirmed: the record and the row go, with no SDK call (its prepares were
     * cancelled by the delete). A message whose id is known is hidden here the way "Delete from my devices" does.
     */
    suspend fun removeDelete(account: String, operation: String): Boolean {
        val key = uploadKey(account, operation)
        val job = rows.value[key] ?: return false
        if (job.outcome == DeleteOutcome.WORKING) return false
        job.messageId?.let { message ->
            // Gated right before the call; a closed account hides it at its next open instead.
            if (!media.deleteLocally(account, job.conversation, message, LOCAL_KEY + operation) && gate.epoch(account) == null) {
                synchronized(jobs) { hides.getOrPut(account) { ArrayList() } += Triple(job.conversation, message, operation) }
            }
        }
        synchronized(jobs) { deletes.remove(key) }?.cancel()
        forgetDelete(account, operation)
        return true
    }

    private fun launchDelete(account: String, operation: String) {
        val key = uploadKey(account, operation)
        val epoch = gate.epoch(account) ?: return
        synchronized(jobs) {
            if (deletes[key]?.isActive == true) return
            deletes[key] = scope.launch { runDelete(account, operation, epoch) }
        }
    }

    private suspend fun runDelete(account: String, operation: String, epoch: Long) {
        val key = uploadKey(account, operation)
        val job = rows.value[key] ?: return
        val end = media.runDelete(
            job,
            epoch,
            known = { rows.value[key]?.messageId ?: synchronized(jobs) { learned[key] } },
        ) { message -> record(account, operation) { it.copy(messageId = message) } }
        if (!gate.isOpen(account, epoch)) return
        when (end) {
            DeleteEnd.DELETED, DeleteEnd.NEVER_DELIVERED -> forgetDelete(account, operation)
            DeleteEnd.REVOKE_PENDING -> {
                record(account, operation) { it.copy(outcome = DeleteOutcome.REVOKE_PENDING) }
                rows.update { it - key }
            }
            DeleteEnd.STOPPED -> Unit
            DeleteEnd.UNDECIDED -> record(account, operation) { it.copy(outcome = DeleteOutcome.UNDECIDED) }
            DeleteEnd.NOT_DELETED -> record(account, operation) { it.copy(outcome = DeleteOutcome.NOT_DELETED) }
        }
    }

    /** A send's own answer carried [message]: kept in memory, and in the delete record when one exists and the account is open. */
    private fun learn(account: String, operation: String, message: String) {
        val key = uploadKey(account, operation)
        synchronized(jobs) { learned[key] = message }
        if (gate.epoch(account) != null && rows.value[key] != null) scope.launch { record(account, operation) { it.copy(messageId = it.messageId ?: message) } }
    }

    private fun learnedFor(job: DeleteJob): String? = synchronized(jobs) { learned[uploadKey(job.account, job.operation)] }

    private suspend fun record(account: String, operation: String, change: (DeleteJob) -> DeleteJob) {
        val key = uploadKey(account, operation)
        journalLock.withLock {
            val list = journal.loadDeletes(account)
            val next = list.map { if (it.operation == operation) change(it) else it }
            journal.saveDeletes(account, next)
            next.firstOrNull { it.operation == operation }?.let { job ->
                if (job.outcome != DeleteOutcome.REVOKE_PENDING && gate.epoch(account) != null) rows.update { it + (key to job) }
            }
        }
    }

    private suspend fun forgetDelete(account: String, operation: String) {
        val key = uploadKey(account, operation)
        journalLock.withLock { journal.saveDeletes(account, journal.loadDeletes(account).filter { it.operation != operation }) }
        rows.update { it - key }
        synchronized(jobs) { learned.remove(key) }
    }

    /** Cancels the download of [attachment]; its partial data is gone and the item is downloadable again. */
    fun cancel(account: String, attachment: MediaAttachment) {
        val key = key(account, attachment)
        synchronized(jobs) { jobs.remove(key)?.cancel() }
        states.update { it - key }
        scope.launch { media.cancelDownload(account, attachment) }
    }

    /**
     * Downloads that were running when the process stopped start again under their operation ids, so the SDK keeps their
     * verified segments; paused ones show their percent and wait. Once per opening of the account.
     */
    fun resumePending(account: String) {
        val epoch = gate.epoch(account) ?: return
        if (!synchronized(jobs) { resumed.add(account) }) return
        scope.launch {
            val pending = media.pendingDownloads(account)
            if (!gate.isOpen(account, epoch)) return@launch
            pending.forEach { download ->
                val key = key(account, download.attachment)
                if (synchronized(jobs) { jobs[key]?.isActive == true }) return@forEach
                if (download.paused) {
                    states.update { it + (key to TransferState.Paused(download.fraction)) }
                } else {
                    download(account, download.attachment)
                }
            }
        }
    }

    /** Drops a settled state once its owner has taken the result. */
    fun forget(key: String) {
        if (synchronized(jobs) { jobs[key]?.isActive == true }) return
        states.update { it - key }
    }

    /** [account] locks: it closes, and its imports, uploads and deletes stop here until it opens again. */
    fun seal(account: String) = closeAccount(account)

    /** [account] was admitted on purpose (unlock, switch, sign-in); it opens only while the app lock reads open. */
    fun admit(account: String) {
        if (readable(session.status.value) && gate.epoch(account) == null) openAccount(account)
    }

    /**
     * Sign-out and removal: the account closes, its work stops here and is waited for, then the media store cancels what
     * the SDK still holds for it (downloads, and the prepares of its unsent and deleting sends) and erases its files.
     */
    suspend fun purgeAccount(account: String) {
        gate.close(account)
        opened.update { it - account }
        val stopped = cancelAccount(account)
        stopped.forEach { it.join() }
        // The purge alone may read the closed account's journal, for the prepares it cancels before the store goes.
        val prepares = journalLock.withLock {
            journal.admit(account)
            try {
                journal.loadDeletes(account)
            } finally {
                journal.seal(account)
            }
        }.flatMap { it.prepares }
        media.purgeAccount(account, prepares)
    }

    private fun cancelAccount(account: String): List<Job> {
        val prefix = prefix(account)
        val stopped = ArrayList<Job>()
        synchronized(jobs) {
            jobs.entries.filter { it.key.startsWith(prefix) }.forEach { stopped += it.value }
            jobs.keys.removeAll { it.startsWith(prefix) }
            uploads.entries.filter { it.key.startsWith(prefix) }.forEach { stopped += it.value }
            uploads.keys.removeAll { it.startsWith(prefix) }
            deletes.entries.filter { it.key.startsWith(prefix) }.forEach { stopped += it.value }
            deletes.keys.removeAll { it.startsWith(prefix) }
            resumed -= account
            held -= account
        }
        stopped.forEach { it.cancel() }
        states.update { map -> map.filterKeys { !it.startsWith(prefix) } }
        // The captions of deletes in progress are decrypted state: dropped, and read again from the journal at the next open.
        rows.update { map -> map.filterKeys { !it.startsWith(prefix) } }
        return stopped
    }

    companion object {
        const val PER_ACCOUNT = 3

        /** The key of the local hide of a message whose delete for everyone the person gave up. */
        private const val LOCAL_KEY = "remove:"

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
