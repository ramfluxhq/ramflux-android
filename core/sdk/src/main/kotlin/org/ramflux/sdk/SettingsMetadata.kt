// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** One `device.list` row; [label] is the private name the account gave the device (at most 64 UTF-8 bytes), if any. */
data class DeviceMetadata(
    val id: String,
    val local: Boolean,
    val epoch: ULong,
    val label: String? = null,
    val isPrimary: Boolean = false,
)
data class SyncMetadata(val secureSessions: String, val sync: String?, val node: String?, val lastRun: Long?)
object SettingsMetadataReader {
    fun devices(reply: SecretReply): CoreResult<List<DeviceMetadata>> = consume(reply) { fields ->
        fields.rows("devices", 256).map { row -> DeviceMetadata(requireNotNull(fields.text(row, "device_id", true)),
            fields.boolean(row, "is_local"), fields.unsigned(row, "device_epoch"),
            fields.text(row, "label")?.takeIf { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= DEVICE_LABEL_BYTES },
            fields.optionalBoolean(row, "is_primary") ?: false) }.also { rows ->
            require(rows.map { it.id }.distinct().size == rows.size && rows.count { it.local } <= 1)
        }
    }
    fun sync(reply: SecretReply): CoreResult<SyncMetadata> = consume(reply) { fields ->
        fun sample(key: String): String? {
            val sample = fields.field(fields.root, key) ?: throw IllegalArgumentException("missing sample")
            if (sample.kind == 110) return null
            val body = fields.field(sample, "body") ?: throw IllegalArgumentException("missing sample body")
            return fields.text(body, "state", true)
        }
        require(fields.field(fields.root, "last_run") != null)
        SyncMetadata(requireNotNull(fields.text(fields.root, "secure_sessions", true)), sample("sync_status"), sample("node_health"),
            fields.optionalSigned(fields.root, "last_run"))
    }
    /** `contact.requests.policy.get` / `.set`: `"manual"` or `"auto_accept"`, nothing else. */
    fun requestPolicy(reply: SecretReply): CoreResult<String> = consume(reply) { fields ->
        requireNotNull(fields.text(fields.root, "contact_requests", true)).also { require(it == "manual" || it == "auto_accept") }
    }
    /** `call.settings.get` / `.set`: `{"always_relay": bool}`. */
    fun callAlwaysRelay(reply: SecretReply): CoreResult<Boolean> = consume(reply) { fields ->
        fields.boolean(fields.root, "always_relay")
    }
    /** Core's bound on a device label (`device_label.rs` `MAX_LABEL_BYTES`); a longer one is not shown. */
    private const val DEVICE_LABEL_BYTES = 64
    private fun <T> consume(reply: SecretReply, block: (DisplayFields) -> T): CoreResult<T> = try {
        reply.useOnce { CoreResult.Success(block(DisplayFields(it))) }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
}
