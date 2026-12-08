// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import java.io.ByteArrayOutputStream
import org.ramflux.data.CallVideoResult

/**
 * H.264 Annex-B <-> AVCC (4-byte big-endian length-prefixed NALU) conversion and status tracking
 * for the mobile C ABI v2 video frame bridge (`ramflux_v2_video_submit` / `take` / `status`).
 *
 * Raw H.264 bytes are never logged and access units are strictly bounded to [MAX_AU_BYTES].
 */
object H264AvccCodec {
    const val MAX_AU_BYTES: Int = 48_000
    const val FLAG_IDR: Int = 1
    const val FLAG_CONFIG: Int = 2

    private const val NALU_TYPE_MASK = 0x1F
    private const val NALU_TYPE_IDR = 5
    private const val NALU_TYPE_SPS = 7
    private const val NALU_TYPE_PPS = 8

    data class AvccFrame(
        val bytes: ByteArray,
        val flags: Int,
        val isIdr: Boolean,
        val hasConfig: Boolean,
        val configNalus: List<ByteArray>
    ) {
        override fun toString() = "AvccFrame(<redacted>)"
    }

    /** Splits an Annex-B byte stream (3-byte or 4-byte start codes) into individual raw NALUs. */
    fun splitAnnexBNalus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<ByteArray> {
        if (offset < 0 || length <= 0 || offset > data.size || length > data.size - offset) return emptyList()
        val end = offset + length
        val starts = ArrayList<Pair<Int, Int>>(4)
        var i = offset
        while (i + 2 < end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i to 3)
                    i += 3
                    continue
                }
                if (i + 3 < end && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i to 4)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()
        val nalus = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val payloadStart = starts[idx].first + starts[idx].second
            val payloadEnd = if (idx + 1 < starts.size) starts[idx + 1].first else end
            if (payloadEnd > payloadStart) {
                nalus.add(data.copyOfRange(payloadStart, payloadEnd))
            }
        }
        return nalus
    }

    /**
     * Converts an Annex-B H.264 access unit into 4-byte big-endian length-prefixed AVCC format.
     *
     * When an IDR slice is present and [prependConfigOnIdr] is true, any missing SPS/PPS NALUs
     * from [cachedConfigNalus] are prepended and `FLAG_IDR | FLAG_CONFIG` is set.
     * Returns `null` if no valid NALUs exist or if the encoded AVCC unit exceeds [maxBytes].
     */
    fun annexBToAvcc(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        cachedConfigNalus: List<ByteArray> = emptyList(),
        prependConfigOnIdr: Boolean = true,
        maxBytes: Int = MAX_AU_BYTES
    ): AvccFrame? {
        if (maxBytes <= 0 || maxBytes > MAX_AU_BYTES) return null
        val parsed = splitAnnexBNalus(data, offset, length)
        if (parsed.isEmpty()) return null

        var hasIdr = false
        var hasSpsOrPps = false
        val extractedConfig = ArrayList<ByteArray>(2)
        for (nalu in parsed) {
            when (naluType(nalu)) {
                NALU_TYPE_IDR -> hasIdr = true
                NALU_TYPE_SPS, NALU_TYPE_PPS -> {
                    hasSpsOrPps = true
                    extractedConfig.add(nalu)
                }
            }
        }

        val ordered = ArrayList<ByteArray>(parsed.size + cachedConfigNalus.size)
        if (hasIdr && prependConfigOnIdr && !hasSpsOrPps && cachedConfigNalus.isNotEmpty()) {
            ordered.addAll(cachedConfigNalus)
            hasSpsOrPps = true
        }
        ordered.addAll(parsed)

        var totalSize = 0L
        for (nalu in ordered) {
            if (nalu.isEmpty()) continue
            totalSize += 4L + nalu.size.toLong()
            if (totalSize > maxBytes.toLong()) return null
        }
        if (totalSize <= 0L) return null

        val out = ByteArray(totalSize.toInt())
        var pos = 0
        for (nalu in ordered) {
            if (nalu.isEmpty()) continue
            val len = nalu.size
            out[pos] = ((len ushr 24) and 0xFF).toByte()
            out[pos + 1] = ((len ushr 16) and 0xFF).toByte()
            out[pos + 2] = ((len ushr 8) and 0xFF).toByte()
            out[pos + 3] = (len and 0xFF).toByte()
            pos += 4
            nalu.copyInto(out, pos)
            pos += len
        }
        val flags = (if (hasIdr) FLAG_IDR else 0) or (if (hasSpsOrPps) FLAG_CONFIG else 0)
        return AvccFrame(
            bytes = out,
            flags = flags,
            isIdr = hasIdr,
            hasConfig = hasSpsOrPps,
            configNalus = extractedConfig
        )
    }

    /**
     * Converts a 4-byte big-endian length-prefixed AVCC access unit into Annex-B format with
     * 4-byte start codes (`00 00 00 01`). Returns `null` if truncated, empty, or over [maxBytes].
     */
    fun avccToAnnexB(data: ByteArray, length: Int = data.size, maxBytes: Int = MAX_AU_BYTES): ByteArray? {
        if (length <= 0 || length > data.size || length > maxBytes) return null
        val out = ByteArrayOutputStream(length)
        var pos = 0
        var naluCount = 0
        while (pos < length) {
            if (pos + 4 > length) return null
            val naluLen = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            pos += 4
            if (naluLen <= 0 || naluLen > length - pos) return null
            out.write(0)
            out.write(0)
            out.write(0)
            out.write(1)
            out.write(data, pos, naluLen)
            pos += naluLen
            naluCount++
        }
        return if (naluCount > 0) out.toByteArray() else null
    }

    fun naluType(nalu: ByteArray): Int = if (nalu.isEmpty()) -1 else nalu[0].toInt() and NALU_TYPE_MASK
}

/** Result of evaluating a polled `RamfluxV2VideoStatus` snapshot. */
data class VideoStatusAction(
    val newBitrateBps: Int? = null,
    val requestSyncFrame: Boolean = false
)

/** Reaction to a native `videoSubmit` return code (`RamfluxV2VideoResult` `0`, `32..39`). */
data class VideoSubmitAction(
    val requestSyncFrame: Boolean = false,
    val newBitrateBps: Int? = null,
    val pauseSubmit: Boolean = false,
    val stopPump: Boolean = false
)

/**
 * Tracks encoder bitrate adaptation, peer keyframe request revisions from
 * `ramflux_v2_video_status`, and submit/read reactions for `RamfluxV2VideoResult` (`0`, `32..39`).
 */
class VideoStatusTracker(
    private val minBitrateBps: Int = 150_000,
    private val maxBitrateBps: Int = 2_500_000,
    private val initialBitrateBps: Int = 500_000
) {
    private var lastAppliedBitrate: Int = 0
    private var lastHandledKeyframeRevision: Long = 0L

    fun reset() {
        lastAppliedBitrate = 0
        lastHandledKeyframeRevision = 0L
    }

    fun onStatus(videoTargetBps: Int, keyframeRequestRevision: Int): VideoStatusAction {
        val targetBitrate = if (videoTargetBps > 0) {
            val clamped = videoTargetBps.coerceIn(minBitrateBps, maxBitrateBps)
            if (clamped != lastAppliedBitrate) {
                lastAppliedBitrate = clamped
                clamped
            } else {
                null
            }
        } else {
            null
        }
        val requestRev = keyframeRequestRevision.toUInt().toLong()
        val needsSync = requestRev > lastHandledKeyframeRevision
        if (needsSync) {
            lastHandledKeyframeRevision = requestRev
        }
        return VideoStatusAction(
            newBitrateBps = targetBitrate,
            requestSyncFrame = needsSync
        )
    }

    /**
     * Maps a native `videoSubmit` return code (`0`, `32..39`, or generic ABI status) into an
     * encoder/pump reaction without tearing down on transient refusals.
     */
    fun onSubmitResult(code: Int): VideoSubmitAction = when (CallVideoResult.of(code)) {
        CallVideoResult.ADMITTED -> VideoSubmitAction()
        CallVideoResult.DROPPED -> VideoSubmitAction(requestSyncFrame = true)
        CallVideoResult.KEYFRAME_NEEDED -> VideoSubmitAction(requestSyncFrame = true)
        CallVideoResult.TOO_FAST -> VideoSubmitAction()
        CallVideoResult.INVALID_FRAME -> VideoSubmitAction()
        CallVideoResult.NOT_ENABLED -> VideoSubmitAction(pauseSubmit = true)
        CallVideoResult.HANDLE_CLOSED -> VideoSubmitAction(stopPump = true)
        CallVideoResult.BUSY -> VideoSubmitAction()
        CallVideoResult.BANDWIDTH_LIMITED -> {
            val current = if (lastAppliedBitrate > 0) lastAppliedBitrate else initialBitrateBps
            val stepped = ((current * 3) / 4).coerceIn(minBitrateBps, maxBitrateBps)
            val applied = if (stepped != lastAppliedBitrate) {
                lastAppliedBitrate = stepped
                stepped
            } else {
                null
            }
            VideoSubmitAction(requestSyncFrame = true, newBitrateBps = applied)
        }
        null -> if (code == CLOSED_ABI_STATUS) VideoSubmitAction(stopPump = true) else VideoSubmitAction()
    }

    /** Returns `true` when `videoTake` or `videoStatus` reports a retired/closed media handle. */
    fun shouldStopPumpOnRead(code: Int): Boolean = CallVideoResult.of(code) == CallVideoResult.HANDLE_CLOSED || code == CLOSED_ABI_STATUS

    companion object {
        const val CLOSED_ABI_STATUS: Int = 26
    }
}
