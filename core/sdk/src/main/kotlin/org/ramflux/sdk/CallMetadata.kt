// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

data class CallVideoDisplay(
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
    override fun toString() = "CallVideoDisplay(<redacted>)"
}

data class CallDisplay(
    val id: String,
    val conversation: String,
    val peer: String,
    val direction: String,
    val state: String,
    val sequence: ULong,
    val generation: ULong,
    val created: Long,
    val answered: Long?,
    val ended: Long?,
    val endReason: String?,
    val failure: String?,
    val peerReason: String?,
    val video: CallVideoDisplay = CallVideoDisplay(),
) {
    val videoOffered: Boolean get() = video.offered
    val videoNegotiated: Boolean get() = video.negotiated
    val localVideoEnabled: Boolean get() = video.localEnabled
    val peerVideoEnabled: Boolean get() = video.peerEnabled
    override fun toString() = "CallDisplay(<redacted>)"
}

data class CallMediaDisplay(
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
    val route: String,
    val aec: String,
    val microphonePermission: String,
    val sampleRateHz: Int,
    val channels: Int,
    val frameSamples: Int,
) {
    override fun toString() = "CallMediaDisplay(<redacted>)"
}

data class CallMediaCloseDisplay(val mediaToken: ULong, val phase: String, val drained: Boolean) {
    override fun toString() = "CallMediaCloseDisplay(<redacted>)"
}

sealed interface CallEventDisplay {
    data class CallChanged(val call: CallDisplay) : CallEventDisplay
    data class MediaChanged(val media: CallMediaDisplay) : CallEventDisplay
}

object CallMetadataReader {
    fun list(reply: SecretReply) = decode(reply) { f -> f.rows("calls", 1000).map { row -> record(f, row) }.also { rows ->
        require(rows.map { it.id }.distinct().size == rows.size)
    } }
    fun record(reply: SecretReply) = decode(reply) { record(it, it.root) }
    fun media(reply: SecretReply) = decode(reply) { mediaRow(it, it.root) }
    fun mediaClose(reply: SecretReply) = decode(reply) { f ->
        CallMediaCloseDisplay(
            mediaToken = f.unsigned(f.root, "media_token"),
            phase = requireNotNull(f.text(f.root, "phase", true)),
            drained = f.boolean(f.root, "drained"),
        )
    }
    fun event(reply: SecretReply): CallEventDisplay? = try {
        reply.useOnce { raw ->
            val f = DisplayFields(raw)
            val method = f.text(f.root, "method")
            val body = f.field(f.root, "body") ?: return@useOnce null
            when (method) {
                "call.changed" -> CallEventDisplay.CallChanged(record(f, body))
                "call.media.changed" -> CallEventDisplay.MediaChanged(mediaRow(f, body))
                else -> null
            }
        }
    } catch (_: Exception) { null }
    finally { reply.close() }

    private fun record(f: DisplayFields, row: ByteJson.Node): CallDisplay {
        fun text(key: String) = requireNotNull(f.text(row, key, true))
        fun time(key: String): Long? = f.optionalSigned(row, key)?.also { require(it in 0L..253402300799L) }
        val direction = text("direction")
        val peer = f.text(row, "peer_id")
            ?: (if (direction == "incoming") f.text(row, "caller_principal_id") else f.text(row, "callee_principal_id"))
            ?: f.text(row, "caller_principal_id")
            ?: f.text(row, "callee_principal_id")
            ?: ""
        val sequence = if (f.field(row, "seq")?.takeIf { it.kind != 110 } != null) f.unsigned(row, "seq") else 0uL
        val generation = if (f.field(row, "media_generation")?.takeIf { it.kind != 110 } != null) f.unsigned(row, "media_generation") else 0uL
        val videoObj = f.field(row, "video")?.takeIf { it.kind == 123 }
        val video = if (videoObj != null) {
            CallVideoDisplay(
                offered = f.optionalBoolean(videoObj, "offered") ?: false,
                negotiated = f.optionalBoolean(videoObj, "negotiated") ?: false,
                localEnabled = f.optionalBoolean(videoObj, "local_enabled") ?: false,
                peerEnabled = f.optionalBoolean(videoObj, "peer_enabled") ?: false,
                localReceiveEnabled = f.optionalBoolean(videoObj, "local_receive_enabled") ?: false,
                peerReceiveEnabled = f.optionalBoolean(videoObj, "peer_receive_enabled") ?: false,
                localRevision = f.optionalUnsigned(videoObj, "local_revision")?.toInt() ?: 0,
                peerRevision = f.optionalUnsigned(videoObj, "peer_revision")?.toInt() ?: 0,
                maxRung = f.optionalUnsigned(videoObj, "max_rung")?.toInt() ?: 0,
            )
        } else {
            val negotiated = f.optionalBoolean(row, "video_negotiated") ?: false
            CallVideoDisplay(
                offered = negotiated,
                negotiated = negotiated,
                localEnabled = f.optionalBoolean(row, "local_video_enabled") ?: false,
                peerEnabled = f.optionalBoolean(row, "peer_video_enabled") ?: false,
            )
        }
        return CallDisplay(
            id = text("call_id"),
            conversation = text("conversation_id"),
            peer = peer,
            direction = direction,
            state = text("state"),
            sequence = sequence,
            generation = generation,
            created = requireNotNull(time("created_at")),
            answered = time("answered_at"),
            ended = time("ended_at"),
            endReason = f.text(row, "end_reason"),
            failure = f.text(row, "failure_reason"),
            peerReason = f.text(row, "peer_reason"),
            video = video,
        )
    }
    private fun mediaRow(f: DisplayFields, row: ByteJson.Node): CallMediaDisplay {
        fun text(key: String) = requireNotNull(f.text(row, key, true))
        val pcm = requireNotNull(f.field(row, "pcm"))
        return CallMediaDisplay(
            callId = text("call_id"),
            callSeq = f.unsigned(row, "call_seq"),
            mediaToken = f.unsigned(row, "media_token"),
            ioGeneration = f.unsigned(row, "io_generation"),
            statusRevision = f.unsigned(row, "status_revision"),
            phase = text("phase"),
            authorized = f.boolean(row, "authorized"),
            gateReason = f.text(row, "gate_reason"),
            audioActive = f.boolean(row, "audio_active"),
            muted = f.boolean(row, "muted"),
            routeGeneration = f.unsigned(row, "route_generation"),
            route = text("route"),
            aec = text("aec"),
            microphonePermission = text("microphone_permission"),
            sampleRateHz = f.unsigned(pcm, "sample_rate_hz").toInt(),
            channels = f.unsigned(pcm, "channels").toInt(),
            frameSamples = f.unsigned(pcm, "frame_samples").toInt(),
        )
    }
    private fun <T> decode(reply: SecretReply, body: (DisplayFields) -> T): CoreResult<T> = try {
        reply.useOnce { CoreResult.Success(body(DisplayFields(it))) }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
}
