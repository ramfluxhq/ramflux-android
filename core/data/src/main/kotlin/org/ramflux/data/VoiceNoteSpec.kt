// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Canonical cross-client voice message specification:
 * allowlisted MIME types, accidental-tap threshold (`< 500 ms`), 64-bar `0..=100` waveform normalization,
 * duration text rounding (`1..=999 ms -> "0:01"`), and monotonic local `voice_played` tracking.
 */
object VoiceNoteSpec {
    const val DEFAULT_WAVEFORM_BARS = 64
    const val MIN_WAVEFORM_BARS = 1
    const val MAX_WAVEFORM_BARS = 100
    const val MIN_DURATION_MS = 500L
    const val MAX_WIRE_DURATION_MS = 86_400_000L

    const val RECORDING_MIME = "audio/mp4"
    const val RECORDING_EXTENSION = ".m4a"

    val VOICE_NOTE_AUDIO_MIMES: Set<String> = setOf(
        "audio/ogg",
        "audio/ogg; codecs=opus",
        "audio/opus",
        "audio/mp4",
        "audio/mp4; codecs=\"mp4a.40.2\"",
        "audio/m4a",
        "audio/x-m4a",
        "audio/aac",
    )

    private val BASE_VOICE_NOTE_MIMES: Set<String> = setOf(
        "audio/ogg",
        "audio/opus",
        "audio/mp4",
        "audio/m4a",
        "audio/x-m4a",
        "audio/aac",
    )

    /** True when [mime] matches the allowlisted voice note audio MIME types. */
    fun isVoiceNoteMime(mime: String?): Boolean {
        val cleaned = mime?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        if (cleaned in VOICE_NOTE_AUDIO_MIMES) return true
        val base = cleaned.substringBefore(';').trim()
        return base in BASE_VOICE_NOTE_MIMES
    }

    /**
     * Downsamples or interpolates raw non-negative amplitude samples (e.g. `MediaRecorder.maxAmplitude` `0..32767`)
     * into [targetBars] (`64` by default) integers normalized strictly to `0..=100`.
     *
     * The scale is absolute with a floor: bars are relative to the clip's peak or [QUIET_REFERENCE_AMPLITUDE], whichever is
     * larger, so a near-silent clip stays a row of low bars instead of being stretched to full height (desktop keeps the
     * same rule with an RMS floor).
     */
    fun normalizeAmplitudes(samples: List<Int>, targetBars: Int = DEFAULT_WAVEFORM_BARS): List<Int> {
        val count = targetBars.coerceIn(MIN_WAVEFORM_BARS, MAX_WAVEFORM_BARS)
        if (samples.isEmpty()) return List(count) { 0 }
        val nonNegative = samples.map { it.coerceAtLeast(0) }
        val globalPeak = nonNegative.maxOrNull() ?: 0
        if (globalPeak <= 0) return List(count) { 0 }

        val buckets = DoubleArray(count)
        if (nonNegative.size == 1) {
            val single = nonNegative[0].toDouble()
            for (i in 0 until count) buckets[i] = single
        } else if (nonNegative.size >= count) {
            for (i in 0 until count) {
                val start = (i * nonNegative.size) / count
                val end = (((i + 1) * nonNegative.size) / count).coerceAtLeast(start + 1).coerceAtMost(nonNegative.size)
                var peak = 0
                var sum = 0L
                for (j in start until end) {
                    val v = nonNegative[j]
                    if (v > peak) peak = v
                    sum += v.toLong()
                }
                val mean = sum.toDouble() / (end - start).coerceAtLeast(1)
                buckets[i] = peak * 0.75 + mean * 0.25
            }
        } else {
            val lastIdx = nonNegative.lastIndex.toDouble()
            for (i in 0 until count) {
                val pos = if (count == 1) 0.0 else (i.toDouble() / (count - 1).toDouble()) * lastIdx
                val lo = pos.toInt().coerceIn(0, nonNegative.lastIndex)
                val hi = (lo + 1).coerceAtMost(nonNegative.lastIndex)
                val frac = pos - lo.toDouble()
                buckets[i] = nonNegative[lo] * (1.0 - frac) + nonNegative[hi] * frac
            }
        }

        val bucketPeak = buckets.maxOrNull() ?: 0.0
        if (bucketPeak <= 0.0) return List(count) { 0 }
        val reference = maxOf(bucketPeak, QUIET_REFERENCE_AMPLITUDE)
        return List(count) { idx ->
            ((buckets[idx] / reference) * 100.0).roundToInt().coerceIn(0, 100)
        }
    }

    /**
     * Sanitizes a wire or staged `waveform` into [targetBars] (`64`) integers clamped strictly to `0..=100`.
     * Preserves already-normalized `0..=100` scale without re-stretching quiet clips to 100.
     */
    fun sanitizeWireWaveform(bars: List<Int>?, targetBars: Int = DEFAULT_WAVEFORM_BARS): List<Int> {
        val count = targetBars.coerceIn(MIN_WAVEFORM_BARS, MAX_WAVEFORM_BARS)
        if (bars.isNullOrEmpty()) return List(count) { DEFAULT_IDLE_BAR }
        val clamped = bars.take(MAX_WAVEFORM_BARS).map { it.coerceIn(0, 100) }
        if (clamped.size == count) return clamped
        if (clamped.size == 1) return List(count) { clamped[0] }
        return if (clamped.size > count) {
            List(count) { i ->
                val start = (i * clamped.size) / count
                val end = (((i + 1) * clamped.size) / count).coerceAtLeast(start + 1).coerceAtMost(clamped.size)
                var peak = 0
                for (j in start until end) {
                    if (clamped[j] > peak) peak = clamped[j]
                }
                peak.coerceIn(0, 100)
            }
        } else {
            val lastIdx = clamped.lastIndex.toDouble()
            List(count) { i ->
                val pos = if (count == 1) 0.0 else (i.toDouble() / (count - 1).toDouble()) * lastIdx
                val lo = pos.toInt().coerceIn(0, clamped.lastIndex)
                val hi = (lo + 1).coerceAtMost(clamped.lastIndex)
                val frac = pos - lo.toDouble()
                (clamped[lo] * (1.0 - frac) + clamped[hi] * frac).roundToInt().coerceIn(0, 100)
            }
        }
    }

    /**
     * Formats [durationMs] into Western-digit `M:SS` (or `H:MM:SS` >= 1 hour).
     * `durationMs` in `1..=999` rounds up to `"0:01"`.
     */
    fun formatDurationText(durationMs: Long): String {
        val totalSecs = when {
            durationMs <= 0L -> 0L
            durationMs < 1_000L -> 1L
            else -> durationMs / 1_000L
        }
        val hours = totalSecs / 3_600L
        val minutes = (totalSecs % 3_600L) / 60L
        val seconds = totalSecs % 60L
        return buildString {
            if (hours > 0L) {
                append(hours)
                append(':')
                append(minutes.toString().padStart(2, '0'))
            } else {
                append(minutes)
            }
            append(':')
            append(seconds.toString().padStart(2, '0'))
        }
    }

    /** Resolves preview duration string from `duration_ms` (preferred, enforcing `1..=999 -> "0:01"`) or `duration_text`. */
    fun resolvePreviewDuration(durationMs: Long?, durationText: String?): String? {
        if (durationMs != null && durationMs > 0L) {
            return formatDurationText(durationMs.coerceAtMost(MAX_WIRE_DURATION_MS))
        }
        val text = durationText?.trim()?.takeIf { it.isNotEmpty() && it.length <= 16 } ?: return null
        return if (text == "0:00") "0:01" else text
    }

    private const val DEFAULT_IDLE_BAR = 24

    /**
     * The amplitude (of `0..32767`, about -18 dBFS) that maps to a full bar when the clip is quieter than it. Room noise
     * (a few hundred) stays under 15 %; normal speech peaks above it and keeps the clip's own dynamic range.
     */
    const val QUIET_REFERENCE_AMPLITUDE = 4096.0
}

/**
 * Durable monotonic local tracker for played incoming voice notes (`message.voice_played` / `group.voice_played`).
 * Stores only SHA-256 digests of `(scope, targetId)` under account-digested files in `noBackupFilesDir`,
 * so zero message, conversation, or group identifiers ever touch disk in cleartext.
 */
class LocalVoicePlayedStore(private val root: File? = null) : AccountScopedStore {
    private val memory = ConcurrentHashMap<String, MutableSet<String>>()

    fun isPlayed(account: String, scope: String, id: String): Boolean {
        if (account.isBlank() || id.isBlank()) return false
        val accountKey = sha256(account)
        val entryHash = sha256("$scope\u0000$id")
        val set = memory.computeIfAbsent(accountKey) { loadFromDisk(accountKey) }
        return entryHash in set
    }

    /** Marks `(scope, id)` played; returns `true` when newly marked, `false` if already recorded. */
    fun markPlayed(account: String, scope: String, id: String): Boolean {
        if (account.isBlank() || id.isBlank()) return false
        val accountKey = sha256(account)
        val entryHash = sha256("$scope\u0000$id")
        val set = memory.computeIfAbsent(accountKey) { loadFromDisk(accountKey) }
        val added = set.add(entryHash)
        if (added && root != null) {
            persistToDisk(accountKey, set)
        }
        return added
    }

    override suspend fun purgeAccount(account: String) {
        if (account.isBlank()) return
        val accountKey = sha256(account)
        memory.remove(accountKey)
        val dir = root ?: return
        withContext(Dispatchers.IO) {
            runCatching { File(dir, accountKey).delete() }
        }
    }

    private fun loadFromDisk(accountKey: String): MutableSet<String> {
        val set = ConcurrentHashMap.newKeySet<String>()
        val dir = root ?: return set
        val file = File(dir, accountKey)
        if (!file.isFile) return set
        runCatching {
            file.useLines { lines ->
                lines.take(MAX_STORED_ENTRIES).forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.length == 64) set.add(trimmed)
                }
            }
        }
        return set
    }

    private fun persistToDisk(accountKey: String, entries: Set<String>) {
        val dir = root ?: return
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val snapshot = entries.take(MAX_STORED_ENTRIES).joinToString("\n")
            val target = File(dir, accountKey)
            val tmp = File(dir, "$accountKey.tmp")
            tmp.writeText(snapshot)
            if (!tmp.renameTo(target)) {
                tmp.delete()
            }
        }
    }

    private companion object {
        const val MAX_STORED_ENTRIES = 4_096

        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
