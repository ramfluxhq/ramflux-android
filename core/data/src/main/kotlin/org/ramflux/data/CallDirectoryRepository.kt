// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

enum class CallDirection { INCOMING, OUTGOING, UNKNOWN }
enum class CallPhase { INCOMING_RINGING, OUTGOING_RINGING, CONNECTING, ACTIVE, ENDED, UNKNOWN }
enum class CallAudioRoute(val wire: String) {
    UNAVAILABLE("unavailable"),
    RECEIVER("receiver"),
    SPEAKER("speaker"),
    WIRED("wired"),
}
enum class CallAecState(val wire: String) {
    UNAVAILABLE("unavailable"),
    ENABLED("enabled"),
    BYPASSED("bypassed"),
}
enum class CallMicPermission(val wire: String) {
    UNKNOWN("unknown"),
    GRANTED("granted"),
    DENIED("denied"),
}
data class CallMediaState(
    val callId: String,
    val callSeq: ULong,
    val mediaToken: ULong,
    val ioGeneration: ULong,
    val statusRevision: ULong,
    val phase: String,
    val authorized: Boolean,
    val gateReason: String?,
    val audioActive: Boolean,
    val muted: Boolean,
    val routeGeneration: ULong,
    val route: CallAudioRoute,
    val aec: CallAecState,
    val microphonePermission: CallMicPermission,
    val sampleRateHz: Int,
    val channels: Int,
    val frameSamples: Int,
) {
    override fun toString() = "CallMediaState(<redacted>)"
}
data class CallVideoFrameMeta(
    val frameId: Long,
    val ptsUs: Long,
    val trackRevision: Int,
    val configRevision: Int,
    val rotation: Int,
    val flags: Int,
    val written: Int,
) {
    override fun toString() = "CallVideoFrameMeta(<redacted>)"
}

data class CallVideoStatus(
    val videoTargetBps: Int,
    val keyframeRequestRevision: Int,
    val keyframeAckRevision: Int,
) {
    override fun toString() = "CallVideoStatus(<redacted>)"
}

data class CallVideoState(
    val offered: Boolean = false,
    val negotiated: Boolean = false,
    val localEnabled: Boolean = false,
    val peerEnabled: Boolean = false,
    val localReceiveEnabled: Boolean = false,
    val peerReceiveEnabled: Boolean = false,
    val localRevision: Int = 0,
    val peerRevision: Int = 0,
    val maxRung: Int = 0,
) {
    override fun toString() = "CallVideoState(<redacted>)"
}

sealed interface CallMediaUpdate {
    data class Row(val state: CallMediaState) : CallMediaUpdate
    data object Resync : CallMediaUpdate
}

data class CallRecord(
    val id: String,
    val conversation: String,
    val peer: String,
    val direction: CallDirection,
    val phase: CallPhase,
    val sequence: ULong,
    val mediaGeneration: ULong,
    val created: Long,
    val answered: Long?,
    val ended: Long?,
    val endReason: String?,
    val failure: String?,
    val peerReason: String?,
    val video: CallVideoState = CallVideoState(),
) {
    val videoOffered get() = video.offered
    val videoNegotiated get() = video.negotiated
    val localVideoEnabled get() = video.localEnabled
    val peerVideoEnabled get() = video.peerEnabled
    val canDecline get() = direction == CallDirection.INCOMING && phase == CallPhase.INCOMING_RINGING
    val canHangup get() = phase in setOf(CallPhase.INCOMING_RINGING, CallPhase.OUTGOING_RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE)
    override fun toString() = "CallRecord(<redacted>)"
}
data class CallSignal(val operationId: String, val expected: CallRecord, val decline: Boolean)
interface CallDirectoryRepository {
    suspend fun list(account: String): ClientResult<List<CallRecord>>
    suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord>
    fun pending(account: String): CallSignal?
    fun updates(account: String): Flow<ClientResult<Unit>>
    suspend fun audioAvailability(): ClientResult<Unit>

    /** `call.invite` for a direct conversation; the SDK refuses while another call is live. */
    suspend fun invite(
        account: String,
        conversation: String,
        operationId: String,
        video: Boolean = false,
    ): ClientResult<CallRecord> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.answer` for a ringing incoming call; the record must still be the one shown. */
    suspend fun answer(
        account: String,
        call: CallRecord,
        operationId: String,
        video: Boolean = false,
    ): ClientResult<CallRecord> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * `call.media.set_video`: notify the SDK that local camera video was explicitly toggled by the user.
     * Returns the updated [CallRecord] (carrying Core's authoritative `video.localRevision` and consent flags).
     */
    suspend fun setVideo(account: String, callId: String, enabled: Boolean): ClientResult<CallRecord> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.open`: open the in-process voice media session for [callId] at [expectedSeq]. */
    suspend fun mediaOpen(account: String, callId: String, expectedSeq: ULong): ClientResult<CallMediaState> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.status`: read the current `M` row for [mediaToken]. */
    suspend fun mediaStatus(account: String, mediaToken: ULong): ClientResult<CallMediaState> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.audio_route`: report OS audio route, AEC, and mic permission (rotates `io_generation`). */
    suspend fun mediaAudioRoute(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        routeGeneration: ULong,
        route: CallAudioRoute,
        aec: CallAecState,
        microphonePermission: CallMicPermission,
    ): ClientResult<CallMediaState> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.audio_active`: activate or deactivate audio capture/render. */
    suspend fun mediaAudioActive(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        active: Boolean,
    ): ClientResult<CallMediaState> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.set_muted`: inform the SDK of mute state changes. */
    suspend fun mediaSetMuted(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        muted: Boolean,
    ): ClientResult<CallMediaState> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.media.close`: close and drain the in-process media session. */
    suspend fun mediaClose(account: String, mediaToken: ULong): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Real-time SPSC PCM capture (960 samples, 48 kHz mono s16 native-endian). Zero allocations. */
    fun mediaCapture(mediaToken: ULong, ioGeneration: ULong, pcm: ShortArray, samples: Int = 960): Int = 1

    /** Real-time SPSC PCM render (960 samples, 48 kHz mono s16 native-endian). Zero allocations. */
    fun mediaRender(mediaToken: ULong, ioGeneration: ULong, pcm: ShortArray, samples: Int = 960): Int = 1

    /** Submit one H.264 AVCC access unit (<= 48,000 B) into the live in-process video engine. */
    fun videoSubmit(
        account: String,
        callId: String,
        frameId: Long,
        ptsUs: Long,
        trackRevision: Int,
        configRevision: Int,
        rotation: Int,
        flags: Int,
        au: ByteArray,
        auLen: Int,
    ): Int = 1

    /**
     * Take one complete H.264 AVCC access unit out of the live engine.
     * [metaOut] receives `[frameId, ptsUs, trackRevision, configRevision, rotation, flags, written]`.
     */
    fun videoTake(account: String, callId: String, metaOut: LongArray, auOut: ByteArray): Int = 1

    /**
     * Read video bitrate target and keyframe request/ack revisions.
     * [statusOut] receives `[videoTargetBps, keyframeRequestRevision, keyframeAckRevision]`.
     */
    fun videoStatus(account: String, callId: String, statusOut: IntArray): Int = 1

    /** Emits `call.media.changed` `M` rows and terminal resync signals for [account] so the engine tracks `io_generation` and authorization transitions. */
    fun mediaUpdates(account: String): Flow<CallMediaUpdate> = emptyFlow()
}

/** Finalized numeric results returned by the native 1:1 video frame bridge (`RamfluxV2VideoResult`). */
enum class CallVideoResult(val code: Int) {
    ADMITTED(0),
    DROPPED(32),
    KEYFRAME_NEEDED(33),
    TOO_FAST(34),
    INVALID_FRAME(35),
    NOT_ENABLED(36),
    HANDLE_CLOSED(37),
    BUSY(38),
    BANDWIDTH_LIMITED(39);

    companion object {
        fun of(code: Int): CallVideoResult? = entries.firstOrNull { it.code == code }
    }
}
