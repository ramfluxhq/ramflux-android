// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Whitelisted peer identity entry from `identity.directory` (`identities` snapshot rows).
 * Key material, device resume tokens, and safety numbers are never materialized here.
 */
data class IdentityDirectoryEntry(
    val id: String,
    val principal: String? = null,
    val name: String? = null,
    val root: String? = null,
    val ai: Boolean = false,
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "IdentityDirectoryEntry(<redacted>)"
}

data class IdentityDirectoryMetadata(
    val rows: List<IdentityDirectoryEntry>,
    val nextCursor: String?
)

object IdentityDirectoryMetadataReader {
    const val MAX_ROWS = 4_096

    suspend fun read(
        reply: SecretReply,
        dispatcher: CoroutineDispatcher = Dispatchers.Default
    ): CoreResult<IdentityDirectoryMetadata> = try {
        kotlinx.coroutines.withContext(dispatcher) {
            reply.useOnce { raw ->
                val fields = DisplayFields(raw)
                val rows = fields.rows("identities", MAX_ROWS).mapNotNull { row ->
                    if (runCatching { fields.optionalBoolean(row, "is_self") }.getOrNull() == true) {
                        return@mapNotNull null
                    }
                    val id = requireNotNull(fields.text(row, "id", true))
                    val principal = fields.text(row, "principal_id")?.takeIf { it.isNotBlank() }
                    val name = fields.text(row, "display_name")?.takeIf { it.isNotBlank() }
                    val root = (
                        fields.text(row, "root_commitment")
                            ?: fields.text(row, "principal_commitment")
                            ?: fields.text(row, "contact_identity_commitment")
                        )?.takeIf { it.isNotBlank() }
                    IdentityDirectoryEntry(
                        id = id,
                        principal = principal,
                        name = name,
                        root = root,
                        ai = aiMarker(fields, row),
                        voiceCallCapable = runCatching { fields.optionalBoolean(row, "voice_call_capable") }.getOrNull() == true
                    )
                }
                require(rows.map { it.id }.distinct().size == rows.size)
                CoreResult.Success(
                    IdentityDirectoryMetadata(
                        rows = rows,
                        nextCursor = fields.text(fields.root, "next_cursor")
                    )
                )
            }
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }
}
