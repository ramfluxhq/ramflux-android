// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.sdk

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * One MLS group info row (`group.list`, `group.info`). [logSeq] is the group log head (`last_log_seq`); [members] is the
 * roster count; [role] is this account's role (`owner`, `admin` or `member`).
 */
data class GroupDisplay(val id: String, val name: String?, val logSeq: ULong, val members: Int, val role: String)

/** One `group.members` row: the member's stable [anchor], its display name, role, AI marker and devices. */
data class GroupMemberDisplay(val anchor: String, val display: String?, val role: String, val ai: Boolean, val devices: List<String>, val me: Boolean)
data class GroupAuthorityDisplay(val principal: String, val root: String, val device: String, val authorized: Boolean, val account: String)

/** One pending join request (`group.requests.list`); times are seconds. */
data class GroupRequestDisplay(val id: String, val anchor: String, val display: String?, val requestedAt: Long, val expires: Long)

/** A page of rows with the SDK's opaque continuation cursor. */
data class GroupPageDisplay<T>(val rows: List<T>, val cursor: String?)

/**
 * One `group.history` row. A post has a [postId] and an [author]; a service row (`membership`, `settings`, `void`,
 * `dissolved`) has neither and names its [service] action. [logSeq] is null for an own post not yet appended; times are
 * seconds.
 */
data class GroupPostDisplay(
    val postId: String?,
    val logSeq: ULong?,
    val appendedAt: Long?,
    val kind: String,
    val body: String?,
    val state: String,
    val authorAnchor: String?,
    val authorName: String?,
    val authorAi: Boolean,
    val own: Boolean,
    val attachments: Int,
    val service: String?,
) {
    override fun toString() = "GroupPostDisplay(<redacted>)"
}

/** A `group.history` page in log order; [more] means older rows exist before [rows]. */
data class GroupHistoryDisplay(val rows: List<GroupPostDisplay>, val floor: ULong?, val more: Boolean) {
    override fun toString() = "GroupHistoryDisplay(<redacted>)"
}

/**
 * A `group.send` answer: the post id and its send state (`sent`, `uploading`, `queued`, `delayed_privacy`,
 * `rate_limited` or `failed`); [reason] is the `failed` reason.
 */
data class GroupSendDisplay(val postId: String, val state: String, val reason: String?)

/** The group a mutation named, and whether the SDK accepted it only as pending. */
data class GroupOutcomeDisplay(val group: String, val waiting: Boolean)

object GroupMetadataReader {
    /** Row bound of the paged group lists; the SDK pages at most 200 rows and the 1 MiB frame (`ByteJson`) runs out first. */
    const val MAX_ROWS = 10_000

    suspend fun list(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default) = ListReplyDecoder.decode(reply, dispatcher) { f, chunks ->
        val rows = chunks.map(f.rows("groups", MAX_ROWS)) { group(f, it) }
        require(rows.map { it.id }.distinct().size == rows.size)
        GroupPageDisplay(rows, cursor(f))
    }

    fun info(reply: SecretReply) = decode(reply) { f -> group(f, f.root) }

    suspend fun members(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default) = ListReplyDecoder.decode(reply, dispatcher) { f, chunks ->
        val rows = chunks.map(f.rows("rows", MAX_ROWS)) { row ->
            val devices = f.field(row, "devices")?.let { f.texts(row, "devices", MAX_ROWS, 0, 4096) } ?: emptyList()
            GroupMemberDisplay(text(f, row, "anchor"), f.text(row, "display"), text(f, row, "role"),
                f.optionalBoolean(row, "ai_flag") == true, devices, f.optionalBoolean(row, "is_me") == true)
        }
        require(rows.map { it.anchor }.distinct().size == rows.size)
        GroupPageDisplay(rows, cursor(f))
    }

    fun authority(reply: SecretReply) = decode(reply) { f ->
        val authorized = f.boolean(f.root, "local_device_authorized")
        // Missing native authority evidence is display-only, never permission inferred from a device name.
        val blocked = f.field(f.root, "authority_blocked") == null || f.boolean(f.root, "authority_blocked")
        GroupAuthorityDisplay(text(f, f.root, "principal_id"), text(f, f.root, "principal_commitment"), text(f, f.root, "device_id"), authorized && !blocked, text(f, f.root, "local_account_id"))
    }

    suspend fun requests(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default) = ListReplyDecoder.decode(reply, dispatcher) { f, chunks ->
        val rows = chunks.map(f.rows("requests", MAX_ROWS)) { row ->
            GroupRequestDisplay(text(f, row, "request_id"), f.text(row, "anchor").orEmpty(), f.text(row, "display"),
                seconds(f.optionalUnsigned(row, "requested_at")) ?: 0, requireNotNull(seconds(f.optionalUnsigned(row, "expires_at"))))
        }
        require(rows.map { it.id }.distinct().size == rows.size)
        GroupPageDisplay(rows, cursor(f))
    }

    suspend fun history(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default) = ListReplyDecoder.decode(reply, dispatcher) { f, chunks ->
        val rows = chunks.map(f.rows("posts", MAX_ROWS)) { row -> post(f, row) }
        val floor = f.field(f.root, "floor_log_seq")?.takeIf { it.kind != 110 }?.let { f.unsigned(f.root, "floor_log_seq") }
        GroupHistoryDisplay(rows, floor, f.optionalBoolean(f.root, "more") == true)
    }

    /** `group.send`: the post id and the send state; an unknown state is refused. */
    fun sent(reply: SecretReply) = decode(reply) { f ->
        val state = text(f, f.root, "state")
        require(state in SEND_STATES)
        val params = f.field(f.root, "params")?.takeIf { it.kind == 123 }
        GroupSendDisplay(text(f, f.root, "post_id"), state, params?.let { f.text(it, "reason") })
    }

    /** `group.create`: the new group's id. */
    fun created(reply: SecretReply) = decode(reply) { f -> GroupOutcomeDisplay(text(f, f.root, "group_id"), false) }

    /** A member mutation (`group.leave`, `group.member.remove`, `group.role.set`): the state the SDK reported. */
    fun outcome(reply: SecretReply, expected: String) = decode(reply) { f ->
        val state = text(f, f.root, "state")
        require(state in setOf("left", "committed", "unchanged", "applied", "pending"))
        GroupOutcomeDisplay(expected, state == "pending")
    }

    private fun post(f: DisplayFields, row: ByteJson.Node): GroupPostDisplay {
        val kind = text(f, row, "kind")
        val logSeq = f.field(row, "log_seq")?.takeIf { it.kind != 110 }?.let { f.unsigned(row, "log_seq") }
        val appended = seconds(f.optionalUnsigned(row, "appended_at"))
        val author = f.field(row, "author")?.takeIf { it.kind == 123 }
        if (kind !in POST_KINDS) {
            return GroupPostDisplay(null, logSeq, appended, kind, null, "visible", null, null, false, false, 0, serviceAction(f, row, kind))
        }
        val attachments = f.field(row, "attachments")?.takeIf { it.kind == 91 }?.children?.size ?: 0
        return GroupPostDisplay(
            text(f, row, "post_id"), logSeq, appended, kind,
            if (kind == "card") null else f.text(row, "body"),
            text(f, row, "state"),
            author?.let { f.text(it, "anchor") }, author?.let { f.text(it, "display") },
            author?.let { f.optionalBoolean(it, "ai_flag") } == true, author?.let { f.optionalBoolean(it, "is_me") } == true,
            attachments, null,
        )
    }

    /** The chat's service wording for a group service row; the row's people stay out of the line. */
    private fun serviceAction(f: DisplayFields, row: ByteJson.Node, kind: String): String = when (kind) {
        "membership" -> {
            val changes = f.field(row, "changes")?.takeIf { it.kind == 91 }?.children.orEmpty().mapNotNull { f.text(it, "change") }
            when {
                changes.isNotEmpty() && changes.all { it == "joined" } -> "member_added"
                changes.isNotEmpty() && changes.all { it in setOf("left", "removed", "banned") } -> "member_removed"
                else -> "other"
            }
        }
        "settings" -> if (f.field(row, "name") != null) "name_changed" else "other"
        else -> "other"
    }

    private fun group(f: DisplayFields, row: ByteJson.Node): GroupDisplay {
        val members = f.unsigned(row, "members")
        require(members <= MAX_ROWS.toULong() * 100u)
        return GroupDisplay(text(f, row, "group_id"), f.text(row, "name")?.takeIf { it.isNotEmpty() }, f.unsigned(row, "last_log_seq"),
            members.toInt(), f.text(row, "my_role") ?: "member")
    }

    private fun cursor(f: DisplayFields): String? = f.text(f.root, "cursor")?.takeIf { it.isNotEmpty() && it.length <= 4096 }
    private fun seconds(ms: Long?): Long? = ms?.let { it / 1000 }
    private fun text(f: DisplayFields, row: ByteJson.Node, key: String) = requireNotNull(f.text(row, key, true))
    private fun <T> decode(reply: SecretReply, body: (DisplayFields) -> T): CoreResult<T> = try {
        reply.useOnce { CoreResult.Success(body(DisplayFields(it))) }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    private val POST_KINDS = setOf("text", "attachment", "card")
    private val SEND_STATES = setOf("sent", "uploading", "queued", "delayed_privacy", "rate_limited", "failed")
}
