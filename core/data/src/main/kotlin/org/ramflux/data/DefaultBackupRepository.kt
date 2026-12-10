// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.net.Uri
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ramflux.sdk.*

internal class DefaultBackupRepository(
    transport: RepositoryTransport,
    private val files: BackupFileStore,
    /** The wall clock in epoch seconds, for the set-time and expiry of unknown-install marks. */
    private val epochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : BackupRepository {
    private val accounts = DefaultAccountsRepository(transport)
    private val events = transport

    /** Private archive path per job id, so export and discard never take a path from the screen. */
    private val paths = HashMap<String, String>()

    /**
     * The unknown-install record (see [unknownInstalls]): job id to the epoch second it was recorded, read once from
     * [files] and kept here even if a write fails. Guarded by [recordLock], which also orders the writes so the file
     * always ends with the latest set.
     */
    private val record = LinkedHashMap<String, Long>()
    private var recordRead = false
    private val recordLock = Any()

    /** Serialises installs, so the record check, the send and the record update of one install are never interleaved. */
    private val installLock = Mutex()

    override suspend fun jobs(account: String?): ClientResult<List<BackupJob>> {
        if (!valid(account)) return invalid()
        return when (val reply = accounts.accountBackupJobs(context(account), SecretBody.fields {})) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> when (val rows = BackupMetadataReader.jobs(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(rows.error.appProblem())
                is CoreResult.Success -> {
                    val jobs = rows.value.map { remember(it) }.sortedByDescending { it.createdAt }
                    settleUnknownInstalls(jobs)
                    ClientResult.Ready(jobs)
                }
            }
        }
    }

    override fun changes(account: String?): Flow<ClientResult<Unit>> = flow {
        if (!valid(account)) {
            emit(invalid())
            return@flow
        }
        val filter = SubscriptionFilter(account, buildJsonObject { put("topics", JsonArray(listOf(JsonPrimitive(BACKUP_JOB_TOPIC)))) })
        events.updates(filter).collect { update ->
            when (update) {
                is CoreUpdate.Events -> {
                    update.body.close()
                    emit(ClientResult.Ready(Unit))
                }
                is CoreUpdate.Failure -> emit(ClientResult.Failed(update.error.appProblem()))
                is CoreUpdate.Terminal -> emit(
                    if (update.kind == "resync_required") ClientResult.Ready(Unit)
                    else ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE))
                )
            }
        }
    }

    override suspend fun create(account: String, passphrase: CharArray): ClientResult<BackupJob> {
        try {
            if (!valid(account) || !ArchivePassphrase.long(passphrase)) return refusedPassphrase()
            val path = files.newArchivePath()
            val body = SecretBody.fields { publicText("output_path", path); chars("passphrase", passphrase) }
            val result = jobOf(accounts.accountBackupCreate(context(account), body))
            if (result !is ClientResult.Ready) files.delete(path)
            return result
        } finally { passphrase.fill('\u0000') }
    }

    override suspend fun export(job: String, destination: Uri): ClientResult<Unit> {
        val path = synchronized(paths) { paths[job] } ?: return invalid()
        if (!files.copyOut(path, destination)) return ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        discard(job)
        return ClientResult.Ready(Unit)
    }

    override suspend fun import(source: Uri): ClientResult<String> = when (val copy = files.copyIn(source, BackupRepository.MAX_IMPORT_BYTES)) {
        is ImportCopy.Copied -> ClientResult.Ready(copy.path)
        ImportCopy.TooLarge -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = TOO_LARGE))
        ImportCopy.Failed -> ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
    }

    override suspend fun verify(account: String?, archive: String, passphrase: CharArray): ClientResult<BackupJob> {
        try {
            if (!valid(account) || archive.isBlank()) return invalid()
            val body = SecretBody.fields { publicText("input_path", archive); chars("passphrase", passphrase) }
            val result = jobOf(accounts.accountRestoreVerify(restoreContext(), body))
            if (result !is ClientResult.Ready) files.delete(archive)
            return result
        } finally { passphrase.fill('\u0000') }
    }

    override suspend fun install(account: String?, job: String, newCode: CharArray?): ClientResult<BackupJob> {
        try {
            if (!valid(account) || !BackupRepository.validJobId(job)) return invalid()
            installLock.withLock {
                val recorded = unknownInstalls()
                // A lost reply is not permission to install again: this job is only followed now, or discarded.
                if (job in recorded) return outcomeUnknown()
                // A full record could not keep this job's outcome if it were lost: refuse it rather than drop another id.
                if (recorded.size >= BackupRepository.MAX_UNKNOWN_INSTALLS) return unknownInstallsFull()
                if (newCode != null) AccountCode.newCodeRefusal(newCode)?.let {
                    return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = it.name.lowercase()))
                }
                // The SDK field keeps its historical name; for a new account its value is the six-digit account code.
                val body = SecretBody.fields {
                    publicText("job_id", job)
                    if (newCode != null) chars("passphrase", newCode)
                }
                val result = try {
                    jobOf(accounts.accountRestoreInstall(restoreContext(), body))
                } catch (t: Throwable) {
                    // The request may have been sent: whatever ended the wait (the caller's cancellation included, which
                    // neither stops nor rolls back an admitted call), the outcome is unknown and the job stays recorded.
                    withContext(NonCancellable) { mark(job) }
                    throw t
                }
                val unknown = result is ClientResult.Unavailable ||
                    (result is ClientResult.Failed && result.problem.outcome == ClientOutcome.UNKNOWN)
                if (unknown) mark(job)
                return result
            }
        } finally { newCode?.fill('\u0000') }
    }

    override suspend fun cancel(account: String?, job: String): ClientResult<BackupJob> {
        if (!valid(account) || job.isBlank()) return invalid()
        val result = jobOf(accounts.accountBackupCancel(context(account), SecretBody.fields { publicText("job_id", job) }))
        if (result is ClientResult.Ready) updateRecord { marks, _ -> marks.remove(job) != null }
        return result
    }

    override suspend fun unknownInstalls(): Set<String> = withContext(Dispatchers.IO) {
        synchronized(recordLock) { liveRecord(epochSeconds()).keys.toSet() }
    }

    /**
     * The record as of [now], read from [files] on first use; call with [recordLock] held. A set-time in the future counts
     * as [now], and a mark recorded [BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS] or more ago is dropped: the core's
     * staging window has ended, so no install of that job can be admitted. Either change is written to [files].
     */
    private fun liveRecord(now: Long): MutableMap<String, Long> {
        if (!recordRead) {
            files.unknownInstalls().entries
                .filter { (id, setAt) -> BackupRepository.validJobId(id) && setAt >= 0 }
                .take(BackupRepository.MAX_UNKNOWN_INSTALLS)
                .forEach { (id, setAt) -> record[id] = setAt }
            recordRead = true
        }
        var changed = false
        for (mark in record.entries) {
            if (mark.value > now) {
                mark.setValue(now)
                changed = true
            }
        }
        if (record.entries.removeAll { now - it.value >= BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS }) changed = true
        if (changed) files.rememberUnknownInstalls(record.toMap())
        return record
    }

    /** Applies [change] to the live record (with the current epoch second) and, when it changed, writes it to [files]. */
    private suspend fun updateRecord(change: (MutableMap<String, Long>, Long) -> Boolean) = withContext(Dispatchers.IO) {
        synchronized(recordLock) {
            val now = epochSeconds()
            if (change(liveRecord(now), now)) files.rememberUnknownInstalls(record.toMap())
        }
    }

    /** Records [job] with an unknown install outcome, set now. */
    private suspend fun mark(job: String) = updateRecord { marks, now ->
        marks[job] = now
        true
    }

    /**
     * Each job of an unknown install outcome is settled on its own, once this successful list read shows it in a state
     * that [BackupJobState.settlesUnknownInstall]; a missing row or a verified one leaves it recorded. Every read also
     * drops the marks whose lifetime has ended (see [liveRecord]).
     */
    private suspend fun settleUnknownInstalls(jobs: List<BackupJob>) {
        val settled = jobs.filter { it.state.settlesUnknownInstall }.map { it.id }.toSet()
        updateRecord { marks, _ -> marks.keys.removeAll(settled) }
    }

    override suspend fun discard(job: String) {
        val path = synchronized(paths) { paths.remove(job) } ?: job.takeIf { files.owns(it) } ?: return
        files.delete(path)
    }

    private fun jobOf(reply: CoreResult<SecretReply>): ClientResult<BackupJob> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> when (val row = BackupMetadataReader.job(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(row.error.appProblem())
            is CoreResult.Success -> ClientResult.Ready(remember(row.value))
        }
    }

    private fun remember(row: BackupJobDisplay): BackupJob {
        // A file that was saved out or discarded is gone: its job no longer offers save or discard.
        val held = files.holds(row.path)
        if (held) synchronized(paths) { paths[row.id] = row.path }
        return BackupJob(
            row.id, if (row.kind == "backup") BackupJobKind.BACKUP else BackupJobKind.RESTORE,
            BackupJobState.valueOf(row.state.uppercase()), row.createdAt, row.finishedAt, row.category,
            row.itemsDone, row.itemsTotal, row.bytesDone, row.bytesTotal,
            row.archiveAccount?.let { BackupArchive(it, row.archiveLabel, row.archiveCreatedAt, row.merge == true) },
            row.installedAccount, row.failure, row.retryable,
            row.counts?.let { BackupCounts(it.contacts, it.conversations, it.messages, it.groups, it.attachments, it.attachmentBytes) },
            row.networking,
            archiveHeld = row.kind == "backup" && row.state == "done" && held,
        )
    }

    private fun context(account: String?) = RepositoryContext(account, UUID.randomUUID().toString())

    /**
     * Restore verify and install are global: the SDK resolves the target account from the archive and job, ignores
     * an account header for scoping, and admits them while another account is app-locked only without one.
     */
    private fun restoreContext() = RepositoryContext(null, UUID.randomUUID().toString())
    private fun valid(account: String?) = account == null || (account.isNotBlank() && account.length <= 128)
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    private fun outcomeUnknown() =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = INSTALL_OUTCOME_UNKNOWN))
    private fun unknownInstallsFull() =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = UNKNOWN_INSTALLS_FULL))
    private fun refusedPassphrase() =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = PASSPHRASE_TOO_SHORT))
}

/** The SDK's backup-job stream topic (`ramflux-sdk` `backup/model.rs` `BACKUP_JOB_TOPIC`). */
internal const val BACKUP_JOB_TOPIC = "account.backup.job.changed"

/** Client-side refusal names, alongside the SDK's own (`wrong_passphrase`, ...). */
const val TOO_LARGE = "too_large"
const val WEAK_PASSPHRASE = "weak_passphrase"

/** The SDK's archive passphrase refusals (`passphrase/policy_error.rs`); the client pre-checks only the length. */
const val PASSPHRASE_TOO_SHORT = "too_short"
const val PASSPHRASE_TOO_COMMON = "too_common"

/** Client-side refusal: the repeated archive passphrase differs. */
const val PASSPHRASE_MISMATCH = "passphrase_mismatch"

/** Client-side refusal: this job's earlier install outcome is unknown, so it is never installed again (glossary rule 7). */
const val INSTALL_OUTCOME_UNKNOWN = "install_outcome_unknown"

/**
 * Client-side refusal: [BackupRepository.MAX_UNKNOWN_INSTALLS] restores already have an unknown install outcome, so no
 * other job is installed until one of them settles or is discarded (glossary rule 7). Nothing was sent.
 */
const val UNKNOWN_INSTALLS_FULL = "unknown_installs_full"

/** The SDK's install preflight refusal: a fresh install needs its new six-digit code; the verified job stays. */
const val RESTORE_SETUP_REQUIRED = "restore_setup_required"

/** The SDK refused `account.backup.jobs` because this device/scope cannot access backups (for example, a secondary device). */
const val BACKUP_CAPABILITY_DENIED = "CapabilityDenied"
