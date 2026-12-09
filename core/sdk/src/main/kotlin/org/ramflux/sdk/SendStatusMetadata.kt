// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** One unfinished prepare-backed send returned by `conversation.send.pending` (plaintext intent text is never retained). */
data class PendingSendDisplay(
    val operationId: String,
    val clientMessageId: String,
    val phase: String,
    val drainPaused: Boolean,
    val live: Boolean,
    val expiresAt: Long,
    val conversationId: String,
    val prepareIds: List<String>,
) {
    override fun toString() = "PendingSendDisplay(<redacted>)"
}

/** One page of unfinished sends from `conversation.send.pending`. */
data class PendingSendPageDisplay(val sends: List<PendingSendDisplay>, val nextCursor: String?) {
    override fun toString() = "PendingSendPageDisplay(count=${sends.size})"
}

/** One attachment entry inside a `conversation.send.status` reply. */
data class SendAttachmentStateDisplay(val index: Int, val prepareState: String?)

/** Outcome readback of one send operation from `conversation.send.status`. */
data class SendStatusDisplay(
    val phase: String,
    val delivered: Boolean?,
    val effects: String?,
    val cancelled: Boolean,
    val messageId: String?,
    val attachments: List<SendAttachmentStateDisplay>,
    val errorCode: String? = null,
) {
    val isFailed: Boolean get() = phase == "failed"
    val isCompleted: Boolean get() = delivered == true || phase == "completed"

    override fun toString() = "SendStatusDisplay(phase=$phase, delivered=$delivered, cancelled=$cancelled)"
}

/** Bounded readers for `conversation.send.pending` and `conversation.send.status` secret replies. */
object SendStatusMetadataReader {
    private val PENDING_PHASES = setOf("reserved", "preparing", "uploading", "wrapping", "delivering", "submitting", "pending")
    private val STATUS_PHASES = setOf(
        "uncommitted", "committed", "granted", "admitted", "delivering", "submitting", "pending", "cleaning", "completed", "failed"
    )

    fun pending(reply: SecretReply): CoreResult<PendingSendPageDisplay> = try {
        reply.useOnce { raw ->
            val f = DisplayFields(raw)
            val rows = f.rows("sends", 64).map { row ->
                val phase = requireNotNull(f.text(row, "phase", true))
                require(phase in PENDING_PHASES)
                val intent = requireNotNull(f.field(row, "intent")).also { require(it.kind == 123) }
                val prepares = f.field(intent, "prepares")?.takeIf { it.kind == 91 }?.children?.map { item ->
                    requireNotNull(f.text(item, "prepare_id", true))
                }.orEmpty()
                PendingSendDisplay(
                    operationId = requireNotNull(f.text(row, "operation_id", true)),
                    clientMessageId = requireNotNull(f.text(row, "client_message_id", true)),
                    phase = phase,
                    drainPaused = f.boolean(row, "drain_paused"),
                    live = f.boolean(row, "live"),
                    expiresAt = requireNotNull(f.optionalUnsigned(row, "expires_at")),
                    conversationId = requireNotNull(f.text(intent, "conversation_id", true)),
                    prepareIds = prepares,
                )
            }
            CoreResult.Success(PendingSendPageDisplay(rows, f.text(f.root, "next_cursor")))
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    fun status(reply: SecretReply): CoreResult<SendStatusDisplay> = try {
        reply.useOnce { raw ->
            val f = DisplayFields(raw)
            val phase = requireNotNull(f.text(f.root, "phase", true))
            require(phase in STATUS_PHASES)
            val attachments = f.field(f.root, "attachments")?.takeIf { it.kind == 91 }?.children?.map { item ->
                val idx = f.unsigned(item, "index").toInt()
                SendAttachmentStateDisplay(idx, f.text(item, "prepare_state"))
            }.orEmpty()
            CoreResult.Success(
                SendStatusDisplay(
                    phase = phase,
                    delivered = f.optionalBoolean(f.root, "delivered"),
                    effects = f.text(f.root, "effects"),
                    cancelled = f.optionalBoolean(f.root, "cancelled") == true,
                    messageId = f.text(f.root, "message_id")?.takeIf { it.isNotEmpty() },
                    attachments = attachments,
                    errorCode = f.text(f.root, "error_code")?.takeIf { it.isNotEmpty() && it.length <= 256 },
                )
            )
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }
}
