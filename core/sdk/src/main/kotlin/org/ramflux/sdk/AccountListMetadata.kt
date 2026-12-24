// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** Only account.list display metadata is allowed into immutable display values. Never a ceremony. */
data class AccountListEntry(
    val id: String,
    val label: String?,
    val state: String,
    val localDeviceIsPrimary: Boolean = false,
    val canDeleteAccount: Boolean = false,
    val accountDeleteMode: String = ACCOUNT_DELETE_MODE_UNAVAILABLE,
    val accountDeleteUnavailableReason: String? = null,
)
data class AccountListMetadata(val accounts: List<AccountListEntry>, val activeAccountId: String?)
data class AccountDeleteCapabilityMetadata(
    val localDeviceIsPrimary: Boolean,
    val canDeleteAccount: Boolean,
    val accountDeleteMode: String,
    val accountDeleteUnavailableReason: String?,
)

object AccountListMetadataReader {
    fun read(reply: SecretReply): CoreResult<AccountListMetadata> = try {
        reply.useOnce { raw ->
            val parser = ByteJson(raw)
            val root = parser.parse()
            fun text(row: ByteJson.Node, key: String, required: Boolean = false): String? {
                val node = parser.field(row, key)
                if (node == null || node.kind == 110) {
                    require(!required)
                    return null
                }
                val chars = parser.chars(node)
                return try {
                    require(chars.size <= 4096 && (!required || chars.isNotEmpty()))
                    chars.concatToString()
                } finally { chars.fill('\u0000') }
            }
            fun optionalBool(row: ByteJson.Node, key: String): Boolean? {
                val node = parser.field(row, key) ?: return null
                return when (node.kind) {
                    116 -> true
                    102 -> false
                    110 -> null
                    else -> throw IllegalArgumentException("invalid boolean")
                }
            }
            val rows = parser.field(root, "account_details") ?: throw IllegalArgumentException("missing account metadata")
            require(rows.kind == 91 && rows.children.size <= 256)
            // Every account on this device, open or locked (`account.list`, `bus/account_local.rs`): `display_name` is the
            // profile name of a custody account or the label of an index account, empty when it has neither.
            val entries = rows.children.map { row ->
                AccountListEntry(
                    id = requireNotNull(text(row, "id", true)),
                    label = text(row, "display_name")?.takeIf { it.isNotEmpty() },
                    state = requireNotNull(text(row, "state", true)),
                    localDeviceIsPrimary = optionalBool(row, "local_device_is_primary") ?: false,
                    canDeleteAccount = optionalBool(row, "can_delete_account") ?: false,
                    accountDeleteMode = text(row, "account_delete_mode") ?: ACCOUNT_DELETE_MODE_UNAVAILABLE,
                    accountDeleteUnavailableReason = text(row, "account_delete_unavailable_reason"),
                )
            }
            require(entries.map { it.id }.distinct().size == entries.size)
            CoreResult.Success(AccountListMetadata(entries, text(root, "active_account_id")))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /** The `networking` field of an `account.status` reply (`live`, `networking_pending`, ...). */
    fun networking(reply: SecretReply): CoreResult<String> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            CoreResult.Success(requireNotNull(fields.text(fields.root, "networking", true)))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /**
     * The `local_device_authorized` flag of an `account.status` reply: whether this device may act for the account. A
     * restored account starts without it until phrase recovery. Null when the reply leaves it out.
     */
    fun localDeviceAuthorized(reply: SecretReply): CoreResult<Boolean?> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            CoreResult.Success(fields.optionalBoolean(fields.root, "local_device_authorized"))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /**
     * Whether an `account.status` reply describes a restored account that needs phrase recovery of its networking:
     * `networking` is `networking_pending` and `local_device_authorized` is exactly false (left out is not false).
     */
    fun networkingRecoveryNeeded(reply: SecretReply): CoreResult<Boolean> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val networking = requireNotNull(fields.text(fields.root, "networking", true))
            val authorized = fields.optionalBoolean(fields.root, "local_device_authorized")
            CoreResult.Success(networking == NETWORKING_PENDING && authorized == false)
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /**
     * The `local_account_id` and `principal_commitment` of an `account.status` reply, used to derive direct
     * conversation ids without a group-directory dependency.
     */
    fun principalCommitment(reply: SecretReply): CoreResult<Pair<String, String>> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val account = requireNotNull(fields.text(fields.root, "local_account_id", true))
            val root = requireNotNull(fields.text(fields.root, "principal_commitment", true))
            CoreResult.Success(account to root)
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
    /** Account deletion capability fields reported by `account.status`. */
    fun deleteCapability(reply: SecretReply): CoreResult<AccountDeleteCapabilityMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val isPrimary = fields.optionalBoolean(fields.root, "local_device_is_primary") ?: false
            val canDelete = fields.optionalBoolean(fields.root, "can_delete_account") ?: false
            val mode = fields.text(fields.root, "account_delete_mode") ?: ACCOUNT_DELETE_MODE_UNAVAILABLE
            val reason = fields.text(fields.root, "account_delete_unavailable_reason")
            CoreResult.Success(AccountDeleteCapabilityMetadata(isPrimary, canDelete, mode, reason))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /** The account's home `node_id` reported by `account.status`, or null when unattached. */
    fun homeNodeId(reply: SecretReply): CoreResult<String?> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            CoreResult.Success(fields.text(fields.root, "node_id")?.takeIf { it.isNotEmpty() })
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
}

private const val NETWORKING_PENDING = "networking_pending"
const val ACCOUNT_DELETE_MODE_UNAVAILABLE = "unavailable"
