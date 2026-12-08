// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** A `username.status` reply (or a submit reply): the state, the bound name when one is held, and the directory's reason. */
data class UsernameStatus(val state: String, val name: String?, val reason: String?)

/** Reads the username fields of a status reply. The claimed name is `binding.name`; a top-level `name` is accepted too. */
object UsernameStatusReader {
    private val STATES = setOf("empty", "pending", "committed", "aborted")

    /** The claimed name; absent when none is claimed. */
    fun name(reply: SecretReply): String? = read(reply)?.name

    /** The status of a claim or a poll; null when the reply names no known state. */
    fun status(reply: SecretReply): UsernameStatus? = read(reply)

    private fun read(reply: SecretReply): UsernameStatus? = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val root = fields.root
            val state = optionalText(fields, root, "state")?.takeIf { it in STATES }
            if (state == null) null else {
                val binding = fields.field(root, "binding")?.takeIf { it.kind == 123 }
                val name = (binding?.let { optionalText(fields, it, "name") } ?: optionalText(fields, root, "name"))
                    ?.takeIf { it.isNotBlank() && it.length <= 64 }
                UsernameStatus(state, name, optionalText(fields, root, "reason_code") ?: optionalText(fields, root, "reason"))
            }
        }
    } catch (_: Exception) {
        null
    } finally {
        reply.close()
    }

    private fun optionalText(fields: DisplayFields, row: ByteJson.Node, key: String): String? = try {
        fields.text(row, key)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Who may start a direct message to this account (`account.reach.get` / `set`). */
enum class AccountReachMode(val wire: String) {
    CONTACTS_ONLY("contacts_only"),
    OPEN("open");

    companion object {
        fun fromWire(value: String?): AccountReachMode? = entries.firstOrNull { it.wire == value }
    }
}

/** This account's open-account messaging reach state (`account.reach.get` / `set`). */
data class AccountReachState(val mode: AccountReachMode, val revision: Long)

object AccountReachReader {
    fun read(reply: SecretReply): AccountReachState? = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val root = fields.root
            val mode = AccountReachMode.fromWire(optionalText(fields, root, "mode"))
            val revision = fields.optionalUnsigned(root, "revision") ?: 0L
            mode?.let { AccountReachState(it, revision) }
        }
    } catch (_: Exception) {
        null
    } finally {
        reply.close()
    }

    /** Extracts `conversation_id` from a `conversation.start` reply if present. */
    fun conversationId(reply: SecretReply): String? = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            optionalText(fields, fields.root, "conversation_id")?.takeIf { it.isNotBlank() }
        }
    } catch (_: Exception) {
        null
    } finally {
        reply.close()
    }

    private fun optionalText(fields: DisplayFields, row: ByteJson.Node, key: String): String? = try {
        fields.text(row, key)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** What the directory publishes for an `@name` (`username.resolve`): the display name, bio, and whether open messaging is enabled. */
data class UsernameMatch(val name: String, val displayName: String?, val bio: String?, val reachOpen: Boolean = false)

object UsernameMatchReader {
    /** The match, or null when the reply does not name the username. */
    fun read(reply: SecretReply): UsernameMatch? = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val root = fields.root
            val name = optionalText(fields, root, "name")?.takeIf { it.isNotBlank() && it.length <= 64 }
            val profile = fields.field(root, "profile")?.takeIf { it.kind == 123 }
            val body = profile?.let { fields.field(it, "body") }?.takeIf { it.kind == 123 }
            val reach = fields.field(root, "reach")?.takeIf { it.kind == 123 }
            val reachPolicy = reach?.let { fields.field(it, "policy") }?.takeIf { it.kind == 123 }
            val reachBody = reachPolicy?.let { fields.field(it, "body") }?.takeIf { it.kind == 123 }
            val reachOpen = reachBody?.let { optionalText(fields, it, "mode") } == AccountReachMode.OPEN.wire
            if (name == null) null else UsernameMatch(
                name,
                body?.let { optionalText(fields, it, "display_name") }?.takeIf { it.isNotBlank() },
                body?.let { optionalText(fields, it, "bio") }?.takeIf { it.isNotBlank() },
                reachOpen,
            )
        }
    } catch (_: Exception) {
        null
    } finally {
        reply.close()
    }

    private fun optionalText(fields: DisplayFields, row: ByteJson.Node, key: String): String? = try {
        fields.text(row, key)
    } catch (_: IllegalArgumentException) {
        null
    }
}
