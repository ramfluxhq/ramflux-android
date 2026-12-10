// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Archives live in `noBackupFilesDir/backups`: app-private, excluded from cloud and device-transfer backup,
 * never in shared storage. Stale files left by a killed process are removed when the store is created.
 */
internal class AndroidBackupFileStore(context: Context) : BackupFileStore {
    private val resolver = context.contentResolver
    private val directory = File(context.noBackupFilesDir, "backups").apply {
        mkdirs()
        listFiles()?.forEach { it.delete() }
    }

    override fun newArchivePath(): String = File(directory, UUID.randomUUID().toString() + ".rfbackup").absolutePath

    override suspend fun copyOut(path: String, destination: Uri): Boolean = withContext(Dispatchers.IO) {
        if (!owns(path)) return@withContext false
        runCatching {
            File(path).inputStream().use { input ->
                (resolver.openOutputStream(destination, "wt") ?: return@runCatching false).use { output ->
                    copyBounded(input, output, Long.MAX_VALUE) { ensureActive() } != null
                }
            }
        }.getOrDefault(false)
    }

    override suspend fun copyIn(source: Uri, limit: Long): ImportCopy = withContext(Dispatchers.IO) {
        // The declared size is checked first; the copy itself counts bytes, since a provider may not report it.
        val declared = runCatching {
            resolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()
        if (declared != null && declared > limit) return@withContext ImportCopy.TooLarge
        val target = File(newArchivePath())
        val outcome = runCatching {
            (resolver.openInputStream(source) ?: return@runCatching ImportCopy.Failed).use { input ->
                target.outputStream().use { output ->
                    copyBounded(input, output, limit) { ensureActive() } ?: return@runCatching ImportCopy.TooLarge
                }
            }
            ImportCopy.Copied(target.absolutePath)
        }.getOrDefault(ImportCopy.Failed)
        if (outcome !is ImportCopy.Copied) target.delete()
        outcome
    }

    override fun delete(path: String) {
        if (owns(path)) File(path).delete()
    }

    override fun owns(path: String): Boolean = runCatching {
        File(path).canonicalFile.parentFile == directory.canonicalFile
    }.getOrDefault(false)

    override fun holds(path: String): Boolean = owns(path) && runCatching { File(path).isFile }.getOrDefault(false)

    /** Outside [directory], which is emptied on start: the record must survive a relaunch. */
    private val unknownInstallRecord = UnknownInstallRecord(File(context.noBackupFilesDir, UNKNOWN_INSTALL_FILE))

    override fun unknownInstalls(): Map<String, Long> = unknownInstallRecord.read()

    override fun rememberUnknownInstalls(marks: Map<String, Long>) = unknownInstallRecord.write(marks)
}

private const val UNKNOWN_INSTALL_FILE = "restore-install-unknown"

/**
 * The private record of restore jobs whose install outcome is unknown (glossary rule 7): one line per job, its id, a tab
 * and the epoch second it was recorded; at most [BackupRepository.MAX_UNKNOWN_INSTALLS] lines, ids that pass
 * [BackupRepository.validJobId] and set-times of at most [MAX_SET_TIME_DIGITS] decimal digits, nothing else (no secrets,
 * paths or codes). It is written whole to a temporary file and then renamed over the record, so a crash never leaves half
 * a record.
 *
 * A read error counts as no record, and a failed write leaves only the repository's memory copy. Both fail open on
 * purpose: the SDK runs in this process over JNI, so an install request still pending when the process dies dies with
 * it, and after a relaunch no earlier install can be admitted late. The same holds for a process death between a lost
 * reply and the write.
 */
internal class UnknownInstallRecord(private val file: File) {
    fun read(): Map<String, Long> = runCatching {
        if (!file.isFile || file.length() > MAX_RECORD_BYTES) return@runCatching emptyMap()
        val marks = LinkedHashMap<String, Long>()
        for (line in file.readLines()) {
            if (marks.size >= BackupRepository.MAX_UNKNOWN_INSTALLS) break
            val (id, setAt) = parseMark(line.trim()) ?: continue
            if (id !in marks) marks[id] = setAt
        }
        marks.toMap()
    }.getOrDefault(emptyMap())

    /** Replaces the record with [marks]; a set outside the bounds is not written at all (never written in part). */
    fun write(marks: Map<String, Long>) {
        if (marks.size > BackupRepository.MAX_UNKNOWN_INSTALLS || !marks.all { (id, setAt) -> validMark(id, setAt) }) return
        runCatching {
            val next = File(file.parentFile, file.name + ".tmp")
            if (marks.isEmpty()) {
                file.delete()
                next.delete()
            } else {
                next.writeText(marks.entries.joinToString(separator = "\n", postfix = "\n") { (id, setAt) -> "$id\t$setAt" })
                if (!next.renameTo(file)) next.delete()
            }
        }
    }

    private fun parseMark(line: String): Pair<String, Long>? {
        val parts = line.split('\t')
        if (parts.size != 2) return null
        val (id, digits) = parts
        if (digits.isEmpty() || digits.length > MAX_SET_TIME_DIGITS || !digits.all { it in '0'..'9' }) return null
        val setAt = digits.toLongOrNull() ?: return null
        return if (validMark(id, setAt)) id to setAt else null
    }

    private fun validMark(id: String, setAt: Long) = BackupRepository.validJobId(id) && setAt >= 0
}

/** The longest set-time written: a non-negative `Long` in decimal. */
private const val MAX_SET_TIME_DIGITS = 19

/** One line per mark (id, tab, set-time, newline), for the largest record the client writes. */
private const val MAX_RECORD_BYTES = BackupRepository.MAX_UNKNOWN_INSTALLS * (BackupRepository.MAX_JOB_ID + 1L + MAX_SET_TIME_DIGITS + 1L)

/**
 * Copies [input] to [output] and returns the byte count, or null as soon as more than [limit] bytes arrive
 * (nothing past the limit is written). [check] runs before every chunk, for cancellation.
 */
internal fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, limit: Long, check: () -> Unit = {}): Long? {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        check()
        val read = input.read(buffer)
        if (read < 0) return total
        total += read
        if (total > limit) return null
        output.write(buffer, 0, read)
    }
}
