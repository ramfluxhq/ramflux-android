// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.Locale
import org.bouncycastle.crypto.digests.Blake3Digest

/**
 * Local on-disk BLAKE3 corruption-detection sidecars (`.digest`) and audio container magic checks
 * (`OggS`, ISO-BMFF `ftyp`, `RIFF`/`WAVE`) for app-private cached voice notes and media attachments,
 * plus offline `attachment.enable` fall-through classification.
 *
 * Stored `.digest` sidecars are self-computed at local ingest (or backfilled on legacy files after
 * container magic verification) and therefore detect local file corruption or truncation; cryptographic
 * verification against the encrypted wire manifest `plaintext_digest` is enforced by the core SDK
 * (`ramflux-sdk`) during import and offline `TinyASR` transcription (`conversation.transcribe_voice`).
 */
object VoiceCacheIntegrity {
    const val DIGEST_SUFFIX = ".digest"
    const val MAX_AUTO_PRECACHE_BYTES = 16L * 1024L * 1024L

    private const val HEADER_PEEK_BYTES = 32
    private const val HASH_BUFFER_BYTES = 65_536
    private const val SIDECAR_VERSION = "v1"
    private const val BLAKE3_HEX_LEN = 64

    private val OGGS = byteArrayOf(0x4F, 0x67, 0x67, 0x53) // "OggS"
    private val FTYP = byteArrayOf(0x66, 0x74, 0x79, 0x70) // "ftyp"
    private val RIFF = byteArrayOf(0x52, 0x49, 0x46, 0x46) // "RIFF"
    private val WAVE = byteArrayOf(0x57, 0x41, 0x56, 0x45) // "WAVE"

    private val OFFLINE_ENABLE_TOKENS = setOf(
        "networkingpending",
        "offline",
        "unavailable",
        "authorityunavailable",
        "notready",
        "streamclosed",
        "hostunreachable",
        "transport",
        "closed",
        "deadlineexceeded"
    )

    /**
     * True when [head] (up to [length] bytes) starts with a recognized voice-note audio container signature:
     * `OggS` (Opus/Vorbis), ISO-BMFF `ftyp` (`.m4a`/`.mp4` AAC), or `RIFF`...`WAVE` (`.wav`).
     */
    fun hasValidAudioHeader(head: ByteArray, length: Int = head.size): Boolean {
        val len = length.coerceIn(0, head.size)
        if (len >= 4 && matchesAt(head, 0, OGGS)) {
            return true
        }
        if (len >= 12 && matchesAt(head, 4, FTYP)) {
            val boxSize = uint32Be(head, 0)
            if (boxSize == 0L || boxSize == 1L || boxSize >= 12L) {
                return true
            }
        }
        if (len >= 12 && matchesAt(head, 0, RIFF) && matchesAt(head, 8, WAVE)) {
            return true
        }
        return false
    }

    /** True when [file] is a regular non-symlink file with non-empty bytes and a valid audio container header. */
    fun hasValidAudioHeader(file: File): Boolean {
        if (!isRegularFile(file) || file.length() <= 0L) return false
        return try {
            val buf = ByteArray(HEADER_PEEK_BYTES)
            val read = FileInputStream(file).use { input ->
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n < 0) break
                    total += n
                }
                total
            }
            read > 0 && hasValidAudioHeader(buf, read)
        } catch (_: Exception) {
            false
        }
    }

    /** True when [file] exists as a regular file and is not a symbolic link. */
    fun isRegularFile(file: File): Boolean = try {
        file.exists() && !Files.isSymbolicLink(file.toPath()) && file.isFile
    } catch (_: Exception) {
        false
    }

    /** Computes the unkeyed 256-bit BLAKE3 lowercase hex digest of [bytes]. */
    fun blake3Hex(bytes: ByteArray): String {
        val digest = Blake3Digest()
        if (bytes.isNotEmpty()) {
            digest.update(bytes, 0, bytes.size)
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out.joinToString("") { "%02x".format(it) }
    }

    /** Streams [file] through BLAKE3, returning `(byteLength, blake3Hex)` or `null` if unreadable or empty. */
    fun blake3File(file: File): Pair<Long, String>? {
        if (!isRegularFile(file)) return null
        return try {
            val digest = Blake3Digest()
            var total = 0L
            FileInputStream(file).use { input ->
                val buf = ByteArray(HASH_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        digest.update(buf, 0, read)
                        total += read
                    }
                }
            }
            if (total <= 0L) return null
            val out = ByteArray(digest.digestSize)
            digest.doFinal(out, 0)
            total to out.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeSidecarPayload(byteLength: Long, blake3Hex: String): String =
        "$SIDECAR_VERSION:$byteLength:${blake3Hex.lowercase(Locale.ROOT)}"

    fun decodeSidecarPayload(raw: String): Pair<Long, String>? {
        val parts = raw.trim().split(':')
        if (parts.size != 3 || parts[0] != SIDECAR_VERSION) return null
        val len = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        val hex = parts[2].lowercase(Locale.ROOT)
        if (hex.length != BLAKE3_HEX_LEN || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return len to hex
    }

    fun isOfflineOrTransientEnableCode(raw: String?): Boolean {
        val normalized = raw?.trim()?.lowercase(Locale.ROOT)?.replace("_", "") ?: return false
        return normalized in OFFLINE_ENABLE_TOKENS
    }

    /**
     * True when an `attachment.enable` refusal represents an offline or transient transport/readiness condition
     * (never an app-lock or permanent policy refusal), allowing `attachment.import.begin` to probe Core's local stores.
     */
    fun isOfflineOrTransientEnableProblem(problem: ClientProblem): Boolean {
        if (problem.isAppLocked()) return false
        val statusLower = problem.statusName?.trim()?.lowercase(Locale.ROOT)
        val checkLower = problem.check?.trim()?.lowercase(Locale.ROOT)
        if (statusLower == "locked" || statusLower == "app_locked" || checkLower == "locked" || checkLower == "app_locked") {
            return false
        }
        return problem.kind == ClientFailureKind.UNAVAILABLE ||
            isOfflineOrTransientEnableCode(MediaRefusals.code(problem)) ||
            isOfflineOrTransientEnableCode(problem.statusName) ||
            isOfflineOrTransientEnableCode(problem.check)
    }

    /**
     * Resolves [rawPath] to a canonical, non-symlink regular file path acceptable to Core's
     * `is_safe_local_disk_audio_path` (`O_NOFOLLOW` + `manifest.plaintext_digest` BLAKE3 check).
     */
    fun canonicalLocalAudioPath(rawPath: String?): String? {
        val trimmed = rawPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val raw = File(trimmed)
        if (!isRegularFile(raw) || raw.length() <= 0L) return null
        val canonical = try {
            raw.canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (!isRegularFile(canonical) || canonical.length() <= 0L) return null
        val path = canonical.path
        if (path.isEmpty() ||
            path.length > 4096 ||
            !path.startsWith("/") ||
            path.startsWith("//") ||
            path.any { it.isISOControl() } ||
            path.split('/', '\\').any { it == "." || it == ".." }
        ) {
            return null
        }
        return path
    }

    private fun matchesAt(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset + expected.size > data.size) return false
        for (i in expected.indices) {
            if (data[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun uint32Be(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
}
