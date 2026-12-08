// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/**
 * Finalized numeric native video admission results from C header `RamfluxV2VideoResult`.
 * Existing generic ABI codes (such as `1` InvalidArgument or `26` Closed) retain their meanings.
 */
enum class VideoResult(val code: Int, val wireName: String) {
    ADMITTED(0, "Admitted"),
    DROPPED(32, "Dropped"),
    KEYFRAME_NEEDED(33, "KeyframeNeeded"),
    TOO_FAST(34, "TooFast"),
    INVALID_FRAME(35, "InvalidFrame"),
    NOT_ENABLED(36, "NotEnabled"),
    HANDLE_CLOSED(37, "HandleClosed"),
    BUSY(38, "Busy"),
    BANDWIDTH_LIMITED(39, "BandwidthLimited");

    companion object {
        fun of(code: Int): VideoResult? = entries.firstOrNull { it.code == code }
    }
}
