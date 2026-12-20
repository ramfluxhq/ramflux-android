// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.DiagMetadataReader
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretRequest

/**
 * Produces a strictly sanitized diagnostic export bundle (`ramflux.client.diag_export.v1`) capped at
 * [MAX_EXPORT_BYTES] (2 MiB).
 *
 * Security invariants:
 * - Only reads `.ndjson` files returned by `diag.export` whose path is strictly a single filename
 *   segment inside `<dataRoot>/diag/` (rejects path traversal, subdirectories, non-`.ndjson` files,
 *   and symlinks).
 * - Never includes account IDs, principal IDs, display names, usernames, `target_delivery_id`,
 *   `session_id`, raw `incarnation`, device IDs, contacts, messages, or keys.
 */
internal class DiagnosticsExporter(
    private val transport: RepositoryTransport,
    private val dataRootProvider: () -> File? = { null },
    private val appVersion: String = "unknown",
    private val appBuild: Long = 0L,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxExportBytes: Int = MAX_EXPORT_BYTES
) {
    private data class ExportedNdjsonFile(
        val path: String,
        val truncated: Boolean,
        val lines: MutableList<String>
    )

    suspend fun export(account: String?): ClientResult<ByteArray> = withContext(io) {
        val snapshotResult = transport.executeSecret(
            SecretRequest("diag.snapshot", "diag", null, null, SecretBody.fields {})
        )
        val diagSnapshot = when (snapshotResult) {
            is CoreResult.Failure -> return@withContext ClientResult.Failed(snapshotResult.error.appProblem())
            is CoreResult.Success -> when (val parsed = DiagMetadataReader.diagJson(snapshotResult.value)) {
                is CoreResult.Failure -> return@withContext ClientResult.Failed(parsed.error.appProblem())
                is CoreResult.Success -> parsed.value
            }
        }

        val exportResult = transport.executeSecret(
            SecretRequest("diag.export", "diag", null, null, SecretBody.fields {})
        )
        val rawDiagExport = when (exportResult) {
            is CoreResult.Failure -> return@withContext ClientResult.Failed(exportResult.error.appProblem())
            is CoreResult.Success -> when (val parsed = DiagMetadataReader.diagJson(exportResult.value)) {
                is CoreResult.Failure -> return@withContext ClientResult.Failed(parsed.error.appProblem())
                is CoreResult.Success -> parsed.value
            }
        }

        val rawFiles = (rawDiagExport["files"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { prim -> prim.isString }?.contentOrNull }
            .orEmpty()
        val validRelativePaths = rawFiles.filter(::isValidDiagRelativePath).distinct().sorted()
        val sanitizedDiagExport = sanitizeDiagExport(rawDiagExport, validRelativePaths)

        var accountSummary: JsonElement = JsonNull
        var accountSummaryError: String? = null
        if (!account.isNullOrBlank() && account.length <= MAX_ACCOUNT_LENGTH) {
            when (
                val statusResult = transport.executeSecret(
                    SecretRequest(
                        "account.status",
                        "account",
                        account,
                        null,
                        SecretBody.publicJson("account.status", JsonObject(emptyMap()))
                    )
                )
            ) {
                is CoreResult.Failure -> {
                    accountSummary = JsonNull
                    accountSummaryError = statusResult.error.statusName ?: "error_${statusResult.error.code}"
                }
                is CoreResult.Success -> {
                    when (val parsed = DiagMetadataReader.accountNetworkingSummary(statusResult.value)) {
                        is CoreResult.Failure -> {
                            accountSummary = JsonNull
                            accountSummaryError = "invalid_response"
                        }
                        is CoreResult.Success -> {
                            accountSummary = parsed.value
                        }
                    }
                }
            }
        }

        val exportedAtUtc = Instant.ofEpochMilli(clock()).truncatedTo(ChronoUnit.SECONDS).toString()
        val dataRoot = dataRootProvider()
        val validatedDiskFiles = if (dataRoot != null) {
            validRelativePaths.mapNotNull { rel ->
                resolveValidatedDiagFile(dataRoot, rel)?.let { file -> rel to file }
            }
        } else {
            emptyList()
        }

        val basePayload = encodeBundle(
            exportedAtUtc = exportedAtUtc,
            truncated = true,
            diagSnapshot = diagSnapshot,
            diagExport = sanitizedDiagExport,
            accountSummary = accountSummary,
            accountSummaryError = accountSummaryError,
            ndjsonFiles = emptyList()
        )
        if (basePayload.size > maxExportBytes) {
            return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
        }

        var remainingBudget = (maxExportBytes - basePayload.size - FRAMING_RESERVE_BYTES).coerceAtLeast(0)
        var anyTruncated = false
        val collectedNewestFirst = mutableListOf<ExportedNdjsonFile>()

        // Walk newest -> oldest so size capping drops the oldest files/lines first while keeping recent telemetry.
        for ((relPath, file) in validatedDiskFiles.asReversed()) {
            val fileHeaderCost = fileHeaderBytes(relPath)
            if (remainingBudget <= fileHeaderCost) {
                if (file.length() > 0L) anyTruncated = true
                continue
            }
            val (tailLines, diskTruncated) = readTailLines(file, maxExportBytes.toLong())
            var fileTruncated = diskTruncated
            if (diskTruncated) anyTruncated = true
            val keptReversed = mutableListOf<String>()
            var fileBudget = remainingBudget - fileHeaderCost
            for (index in tailLines.lastIndex downTo 0) {
                val line = tailLines[index]
                val encodedCost = encodedLineBytes(line)
                if (encodedCost <= fileBudget) {
                    keptReversed += line
                    fileBudget -= encodedCost
                } else {
                    fileTruncated = true
                    anyTruncated = true
                    break
                }
            }
            if (keptReversed.isNotEmpty() || tailLines.isEmpty()) {
                keptReversed.reverse()
                val used = (remainingBudget - fileBudget).coerceAtLeast(fileHeaderCost)
                remainingBudget = (remainingBudget - used).coerceAtLeast(0)
                collectedNewestFirst += ExportedNdjsonFile(relPath, fileTruncated, keptReversed)
            } else {
                anyTruncated = true
            }
        }

        val orderedFiles = collectedNewestFirst.asReversed().toMutableList()
        var encoded = encodeBundle(
            exportedAtUtc = exportedAtUtc,
            truncated = anyTruncated,
            diagSnapshot = diagSnapshot,
            diagExport = sanitizedDiagExport,
            accountSummary = accountSummary,
            accountSummaryError = accountSummaryError,
            ndjsonFiles = orderedFiles
        )

        // Exact hard ceiling enforcement in case multi-byte escaping exceeded the conservative estimate.
        while (encoded.size > maxExportBytes && orderedFiles.isNotEmpty()) {
            anyTruncated = true
            val oldest = orderedFiles.first()
            if (oldest.lines.isNotEmpty()) {
                val dropCount = (oldest.lines.size / 2).coerceAtLeast(1)
                repeat(dropCount) { oldest.lines.removeAt(0) }
                if (oldest.lines.isEmpty()) {
                    orderedFiles.removeAt(0)
                } else {
                    orderedFiles[0] = oldest.copy(truncated = true)
                }
            } else {
                orderedFiles.removeAt(0)
            }
            encoded = encodeBundle(
                exportedAtUtc = exportedAtUtc,
                truncated = true,
                diagSnapshot = diagSnapshot,
                diagExport = sanitizedDiagExport,
                accountSummary = accountSummary,
                accountSummaryError = accountSummaryError,
                ndjsonFiles = orderedFiles
            )
        }

        if (encoded.size > maxExportBytes) {
            return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
        }
        ClientResult.Ready(encoded)
    }

    private fun encodeBundle(
        exportedAtUtc: String,
        truncated: Boolean,
        diagSnapshot: JsonObject,
        diagExport: JsonObject,
        accountSummary: JsonElement,
        accountSummaryError: String?,
        ndjsonFiles: List<ExportedNdjsonFile>
    ): ByteArray = buildJsonObject {
        put("schema", JsonPrimitive(SCHEMA))
        put("platform", JsonPrimitive(PLATFORM))
        put("app_version", JsonPrimitive(appVersion))
        put("app_build", JsonPrimitive(appBuild))
        put("exported_at_utc", JsonPrimitive(exportedAtUtc))
        put("truncated", JsonPrimitive(truncated))
        put("diag_snapshot", diagSnapshot)
        put("diag_export", diagExport)
        put("account_networking_summary", accountSummary)
        accountSummaryError?.let { put("account_networking_summary_error", JsonPrimitive(it)) }
        put(
            "ndjson_files",
            buildJsonArray {
                for (entry in ndjsonFiles) {
                    add(
                        buildJsonObject {
                            put("path", JsonPrimitive(entry.path))
                            put("truncated", JsonPrimitive(entry.truncated))
                            put(
                                "lines",
                                buildJsonArray {
                                    for (line in entry.lines) {
                                        add(JsonPrimitive(line))
                                    }
                                }
                            )
                        }
                    )
                }
            }
        )
    }.toString().toByteArray(Charsets.UTF_8)

    private fun sanitizeDiagExport(raw: JsonObject, validPaths: List<String>): JsonObject = buildJsonObject {
        for ((key, value) in raw) {
            if (key == "files") {
                put("files", JsonArray(validPaths.map(::JsonPrimitive)))
            } else {
                put(key, value)
            }
        }
        if ("files" !in raw) {
            put("files", JsonArray(validPaths.map(::JsonPrimitive)))
        }
    }

    private fun fileHeaderBytes(relativePath: String): Int =
        JsonPrimitive(relativePath).toString().toByteArray(Charsets.UTF_8).size + FILE_OBJECT_OVERHEAD_BYTES

    private fun encodedLineBytes(line: String): Int =
        JsonPrimitive(line).toString().toByteArray(Charsets.UTF_8).size + 1

    /**
     * Reads up to the trailing [maxBytes] of [file] so a corrupted/giant log on disk can never OOM
     * the process, returning `(lines, wasTruncated)`.
     */
    private fun readTailLines(file: File, maxBytes: Long): Pair<List<String>, Boolean> {
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (length <= 0L) return emptyList<String>() to false
        val truncatedOnDisk = length > maxBytes
        val bytesToRead = length.coerceAtMost(maxBytes).toInt()
        val raw = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (truncatedOnDisk) {
                    raf.seek(length - bytesToRead)
                }
                val buf = ByteArray(bytesToRead)
                raf.readFully(buf)
                buf
            }
        }.getOrNull() ?: return emptyList<String>() to truncatedOnDisk

        val text = raw.decodeToString()
        val rawLines = text.split('\n')
        val startIdx = if (truncatedOnDisk && rawLines.size > 1) 1 else 0
        val lines = ArrayList<String>(rawLines.size)
        for (index in startIdx until rawLines.size) {
            val cleaned = rawLines[index].trimEnd('\r')
            if (cleaned.isNotEmpty()) {
                lines += cleaned
            }
        }
        return lines to truncatedOnDisk
    }

    companion object {
        const val SCHEMA = "ramflux.client.diag_export.v1"
        const val PLATFORM = "android"
        const val MAX_EXPORT_BYTES = 2 * 1024 * 1024
        private const val DIAG_PREFIX = "diag/"
        private const val NDJSON_SUFFIX = ".ndjson"
        private const val MAX_ACCOUNT_LENGTH = 4096
        private const val FRAMING_RESERVE_BYTES = 64
        private const val FILE_OBJECT_OVERHEAD_BYTES = 48

        /** Strict lexical validation: `diag/<single-segment>.ndjson`, no traversal, no subdirectories, no NUL. */
        internal fun isValidDiagRelativePath(relativePath: String): Boolean {
            if (!relativePath.startsWith(DIAG_PREFIX)) return false
            val fileName = relativePath.removePrefix(DIAG_PREFIX)
            if (fileName.length <= NDJSON_SUFFIX.length || !fileName.endsWith(NDJSON_SUFFIX)) return false
            if (".." in fileName || '/' in fileName || '\\' in fileName || '\u0000' in fileName) return false
            return true
        }

        /**
         * Resolves [relativePath] strictly within `<dataRoot>/diag/` after both lexical and canonical
         * containment checks (rejecting symlinks and any path escaping `<dataRoot>/diag/`).
         */
        internal fun resolveValidatedDiagFile(dataRoot: File, relativePath: String): File? {
            if (!isValidDiagRelativePath(relativePath)) return null
            return runCatching {
                val diagDir = File(dataRoot, "diag").canonicalFile
                if (!diagDir.isDirectory) return@runCatching null
                val fileName = relativePath.removePrefix(DIAG_PREFIX)
                val candidate = File(diagDir, fileName)
                if (!candidate.exists() || Files.isSymbolicLink(candidate.toPath()) || !candidate.isFile) {
                    return@runCatching null
                }
                val canonicalFile = candidate.canonicalFile
                if (canonicalFile.parentFile != diagDir) return@runCatching null
                if (!canonicalFile.toPath().startsWith(diagDir.toPath())) return@runCatching null
                canonicalFile
            }.getOrNull()
        }
    }
}
