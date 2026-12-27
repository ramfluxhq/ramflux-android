// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.IdentityDirectoryMetadataReader

/** Whitelisted peer directory record decoded from `identity.directory`. */
data class IdentitySummary(
    val id: String,
    val principal: String? = null,
    val name: String? = null,
    val root: String? = null,
    val ai: Boolean = false,
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "IdentitySummary(<redacted>)"
}

data class IdentityDirectoryPage(
    val rows: List<IdentitySummary>,
    val nextCursor: String?
)

interface IdentityDirectoryRepository {
    suspend fun page(account: String, cursor: String? = null, limit: Int = PAGE_LIMIT): ClientResult<IdentityDirectoryPage>

    companion object {
        const val PAGE_LIMIT = 100
    }
}

/** Fallback repository for tests and previews that do not wire an identity directory. */
object UnavailableIdentityDirectory : IdentityDirectoryRepository {
    override suspend fun page(account: String, cursor: String?, limit: Int): ClientResult<IdentityDirectoryPage> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
}

internal class DefaultIdentityDirectoryRepository(
    transport: RepositoryTransport,
    private val decoding: CoroutineDispatcher = Dispatchers.Default
) : IdentityDirectoryRepository {
    private val source = DefaultAccountsRepository(transport)

    override suspend fun page(account: String, cursor: String?, limit: Int): ClientResult<IdentityDirectoryPage> {
        if (account.isBlank() || account.length > MAX_ACCOUNT || limit !in 1..MAX_LIMIT || (cursor?.length ?: 0) > MAX_CURSOR) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        val body = buildJsonObject {
            put("limit", limit)
            cursor?.let { put("cursor", it) }
        }
        return when (val reply = source.identityDirectory(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val decoded = IdentityDirectoryMetadataReader.read(reply.value, decoding)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(
                    IdentityDirectoryPage(
                        rows = decoded.value.rows.map { row ->
                            IdentitySummary(
                                id = row.id,
                                principal = row.principal,
                                name = row.name,
                                root = row.root,
                                ai = row.ai,
                                voiceCallCapable = row.voiceCallCapable
                            )
                        },
                        nextCursor = decoded.value.nextCursor?.takeIf { it.isNotEmpty() && it.length <= MAX_CURSOR }
                    )
                )
            }
        }
    }

    private companion object {
        const val MAX_ACCOUNT = 4_096
        const val MAX_CURSOR = 8_192
        const val MAX_LIMIT = 100
    }
}
