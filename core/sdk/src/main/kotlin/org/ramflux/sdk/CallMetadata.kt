// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.sdk

data class CallDisplay(val id: String, val conversation: String, val peer: String, val direction: String, val state: String,
    val sequence: ULong, val generation: ULong, val created: Long, val answered: Long?, val ended: Long?,
    val endReason: String?, val failure: String?, val peerReason: String?) {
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
        return CallDisplay(text("call_id"), text("conversation_id"), text("peer_id"), text("direction"), text("state"),
            f.unsigned(row, "seq"), f.unsigned(row, "media_generation"), requireNotNull(time("created_at")), time("answered_at"), time("ended_at"),
            f.text(row, "end_reason"), f.text(row, "failure_reason"), f.text(row, "peer_reason"))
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
