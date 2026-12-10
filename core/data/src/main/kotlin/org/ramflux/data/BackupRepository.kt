// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.net.Uri
import java.nio.CharBuffer
import java.text.Normalizer
import kotlinx.coroutines.flow.Flow

enum class BackupJobKind { BACKUP, RESTORE }

enum class BackupJobState(val terminal: Boolean = false) {
    PREPARING, WRITING, VERIFYING, VERIFIED, INSTALLING, DONE(true), FAILED(true), CANCELLED(true);

    /** Work is in progress; a verified restore only waits for the person (or its staging to expire). */
    val running: Boolean get() = !terminal && this != VERIFIED

    /**
     * A list read showing a job of an unknown install outcome in this state settles that job (glossary rule 7): installing,
     * done or failed, or cancelled (a cancel of it succeeded, here or elsewhere). Verified settles nothing, and neither
     * does a row that is missing or a list read that failed.
     */
    val settlesUnknownInstall: Boolean get() = this == INSTALLING || this == DONE || this == FAILED || this == CANCELLED
}

/** Per-category content counts of an archive (`counts`), shown as facts before install. */
data class BackupCounts(
    val contacts: Long,
    val conversations: Long,
    val messages: Long,
    val groups: Long,
    val attachments: Long,
    val attachmentBytes: Long,
)

/** What a verified archive holds, before it is installed. [merge] is true when its account exists here. */
data class BackupArchive(val account: String, val label: String?, val createdAt: Long?, val merge: Boolean)

data class BackupJob(
    val id: String,
    val kind: BackupJobKind,
    val state: BackupJobState,
    val createdAt: Long,
    val finishedAt: Long?,
    /** The SDK's progress category (`identity`, `messages`, ...), shown as the current step. */
    val category: String,
    val itemsDone: Long,
    val itemsTotal: Long?,
    val bytesDone: Long,
    val bytesTotal: Long?,
    val archive: BackupArchive?,
    val installedAccount: String?,
    /** The SDK's failure code (`wrong_passphrase`, `insufficient_space`, ...). */
    val failure: String?,
    val retryable: Boolean,
    val counts: BackupCounts? = null,
    /** The installed account's networking (`networking_pending` is a successful content result; `live`). */
    val networking: String? = null,
    /** A finished backup whose private file is still on this phone (not yet saved out or discarded). */
    val archiveHeld: Boolean = false,
) {
    val networkingPending: Boolean get() = networking == NETWORKING_PENDING

    companion object {
        const val NETWORKING_PENDING = "networking_pending"
    }
}

/**
 * Backup and restore on this phone (`account.backup.create/jobs/cancel`, `account.restore.verify/install`).
 *
 * Archives exist only in app-private no-backup storage: a new backup is written there and handed to the
 * user with [export] (Storage Access Framework, create document), after which the private file is removed;
 * an archive to restore is copied in with [import] under [MAX_IMPORT_BYTES], checked before and during the
 * copy, and removed by [discard] when its job ends. [account] is null on a fresh install (no account yet):
 * jobs then follow the SDK's account-less backup-job stream.
 * [verify] and [install] are sent without an account header whatever [account] is: they are global, and
 * the SDK admits them while another account is app-locked only without one.
 */
interface BackupRepository {
    suspend fun jobs(account: String?): ClientResult<List<BackupJob>>

    /** Emits on every job change; the caller rereads [jobs]. */
    fun changes(account: String?): Flow<ClientResult<Unit>>

    /**
     * The archive passphrase is the archive's own secret (at least [MIN_ARCHIVE_PASSPHRASE] Unicode scalars after NFC, see
     * [ArchivePassphrase]); the SDK keeps the common-passphrase list. Wiped before return.
     */
    suspend fun create(account: String, passphrase: CharArray): ClientResult<BackupJob>

    /** Copies the finished archive of [job] to [destination] and removes the private copy. */
    suspend fun export(job: String, destination: Uri): ClientResult<Unit>

    /** Copies [source] into private storage; returns its private handle for [verify]. */
    suspend fun import(source: Uri): ClientResult<String>
    suspend fun verify(account: String?, archive: String, passphrase: CharArray): ClientResult<BackupJob>

    /**
     * Installs a verified restore. Merging into an existing account needs no code; restoring as a new
     * account sets its six-digit [newCode] (wiped before return).
     */
    suspend fun install(account: String?, job: String, newCode: CharArray?): ClientResult<BackupJob>
    suspend fun cancel(account: String?, job: String): ClientResult<BackupJob>

    /** Removes the private archive of a finished job (or an import that was never verified). */
    suspend fun discard(job: String)

    /**
     * The restore jobs whose install outcome is unknown (a lost reply, a timeout, a transport error after the request was
     * sent). [install] adds each such job, kept in private no-backup storage so a relaunch still knows them, and refuses
     * every further install of a recorded job ([INSTALL_OUTCOME_UNKNOWN]) without sending it. At most
     * [MAX_UNKNOWN_INSTALLS] are kept: when that many are recorded, [install] refuses every other job
     * ([UNKNOWN_INSTALLS_FULL]) instead of dropping one. Each job leaves the record on its own, once [jobs] reads it in a
     * state that [BackupJobState.settlesUnknownInstall], once [cancel] of it succeeds, or
     * [UNKNOWN_INSTALL_LIFETIME_SECONDS] after it was recorded (the core's staging window has then ended).
     */
    suspend fun unknownInstalls(): Set<String>

    companion object {
        const val MAX_IMPORT_BYTES = 256L * 1024 * 1024
        const val MIN_ARCHIVE_PASSPHRASE = 15

        /** Job ids recorded with an unknown install outcome at once; a new install is refused while this many are. */
        const val MAX_UNKNOWN_INSTALLS = 16

        /** The longest job id the client sends or records. */
        const val MAX_JOB_ID = 128

        /**
         * How long a job stays recorded with an unknown install outcome: the core fails a verified job whose staging is
         * older than 30 minutes (`backup/registry.rs` `VERIFIED_LIFETIME_SECONDS`), so after this window plus a 5-minute
         * margin no install of it can be admitted any more (glossary rule 7).
         */
        const val UNKNOWN_INSTALL_LIFETIME_SECONDS = 35L * 60

        /**
         * A job id the client sends and records: 1 to [MAX_JOB_ID] printable ASCII characters (`!` to `~`), so its length
         * in characters is its length in bytes on disk.
         */
        fun validJobId(id: String): Boolean = id.isNotEmpty() && id.length <= MAX_JOB_ID && id.all { it in '!'..'~' }
    }
}

/** Client pre-check of the archive passphrase length; the SDK stays the authority (`too_short`, `too_common`). */
object ArchivePassphrase {
    /**
     * Unicode scalars of [chars] after NFC, as the SDK counts them, never UTF-16 units. Input already in NFC (what keyboards
     * produce) is counted exactly without copying the secret. Normalizing other input would copy the secret into an immutable
     * string, so [nfc] is false and its code points stand in; the SDK's own `too_short` refusal then decides.
     */
    fun scalars(chars: CharArray): Int = Character.codePointCount(chars, 0, chars.size)

    /** True when [chars] is already NFC, so [scalars] is the SDK's exact count. */
    fun nfc(chars: CharArray): Boolean = Normalizer.isNormalized(CharBuffer.wrap(chars), Normalizer.Form.NFC)

    fun long(chars: CharArray): Boolean = scalars(chars) >= BackupRepository.MIN_ARCHIVE_PASSPHRASE
}

/** Private archive files; the Android implementation uses `noBackupFilesDir` and the content resolver. */
interface BackupFileStore {
    /** A new private path for the SDK to write a backup to. */
    fun newArchivePath(): String
    suspend fun copyOut(path: String, destination: Uri): Boolean

    /** Copies [source] to a new private path, refusing more than [limit] bytes before and during the copy. */
    suspend fun copyIn(source: Uri, limit: Long): ImportCopy
    fun delete(path: String)

    /** True only for a path inside this store's private directory. */
    fun owns(path: String): Boolean

    /** True when [path] is inside this store's private directory and the file is still there. */
    fun holds(path: String): Boolean

    /**
     * The restore jobs recorded with [rememberUnknownInstalls], each with the epoch second it was recorded, read from
     * private no-backup storage; empty when none.
     */
    fun unknownInstalls(): Map<String, Long>

    /** Replaces the record of restores whose install outcome is unknown with [marks] (job id to epoch second); empty removes it. */
    fun rememberUnknownInstalls(marks: Map<String, Long>)
}

sealed interface ImportCopy {
    data class Copied(val path: String) : ImportCopy
    data object TooLarge : ImportCopy
    data object Failed : ImportCopy
}
