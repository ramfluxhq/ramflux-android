// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.UUID
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.SearchMetadataReader
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.UnavailableCapability

/** App-facing requests; these are not SDK wire schemas or fabricated projections. */
class LocalSearchQuery(val accountId: String, val text: String, val conversationId: String? = null) {
    override fun toString() = "LocalSearchQuery(<redacted>)"
}
data class SearchHit(
    val conversationId: String,
    val messageId: String,
    val excerpt: String,
    val title: String? = null,
    val groupId: String? = null,
    val timestamp: Long = 0L,
    val isNotepad: Boolean = false,
) {
    override fun toString() = "SearchHit(<redacted>)"
}

data class LocalSearchHit(
    val conversationId: String,
    val messageId: String,
    val snippet: String,
    val title: String? = null,
    val groupId: String? = null,
    val timestamp: Long = 0L,
    val isNotepad: Boolean = false,
) {
    override fun toString() = "LocalSearchHit(<redacted>)"
}

interface LocalSearchRepository {
    suspend fun search(query: LocalSearchQuery): CoreResult<List<SearchHit>>

    suspend fun query(
        accountId: String,
        text: String,
        conversationId: String? = null,
    ): ClientResult<List<LocalSearchHit>> = when (val res = search(LocalSearchQuery(accountId, text, conversationId))) {
        is CoreResult.Success -> ClientResult.Ready(
            res.value.map { hit ->
                LocalSearchHit(
                    conversationId = hit.conversationId,
                    messageId = hit.messageId,
                    snippet = hit.excerpt,
                    title = hit.title,
                    groupId = hit.groupId,
                    timestamp = hit.timestamp,
                    isNotepad = hit.isNotepad || NotepadSpec.isNotepadId(hit.conversationId),
                )
            },
        )
        is CoreResult.Failure -> when (res.error) {
            is CoreError.Unavailable -> ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)
            else -> ClientResult.Failed(res.appProblem())
        }
    }
}

/** Account-local encrypted full-text search over `search.query` (`ramflux-sdk` local search runtime). */
class DefaultLocalSearchRepository(
    transport: RepositoryTransport,
    private val hasMethod: (String) -> Boolean = { org.ramflux.sdk.SdkMethodPolicy.methods[it]?.bridgeAllowed == true }
) : SdkRepository(transport), LocalSearchRepository {
    override suspend fun search(query: LocalSearchQuery): CoreResult<List<SearchHit>> {
        if (!hasMethod("search.query")) {
            return CoreResult.Failure(CoreError.Unavailable(UnavailableCapability.LOCAL_SEARCH))
        }
        val trimmed = query.text.trim()
        if (query.accountId.isBlank() || query.accountId.length > 256 || trimmed.isEmpty() || trimmed.length > 1024) {
            return CoreResult.Failure(CoreError.InvalidArgument(org.ramflux.sdk.Effect.NONE))
        }
        val conversation = query.conversationId?.trim()?.takeIf { it.isNotEmpty() }
        if (conversation != null && conversation.length > 256) {
            return CoreResult.Failure(CoreError.InvalidArgument(org.ramflux.sdk.Effect.NONE))
        }
        val requestId = UUID.randomUUID().toString()
        val body = SecretBody.fields {
            publicText("request_id", requestId)
            chars("query", trimmed.toCharArray())
            conversation?.let { publicText("conversation_id", it) }
            publicUnsigned("limit", DEFAULT_SEARCH_LIMIT)
            publicFlag("include_snippets", true)
        }
        return when (val res = executeSecret("search.query", "search", RepositoryContext(query.accountId), body)) {
            is CoreResult.Failure -> res
            is CoreResult.Success -> when (val decoded = SearchMetadataReader.read(res.value)) {
                is CoreResult.Failure -> decoded
                is CoreResult.Success -> CoreResult.Success(
                    decoded.value.items.map { item ->
                        SearchHit(
                            conversationId = item.conversationId,
                            messageId = item.messageId ?: item.id,
                            excerpt = item.snippet.orEmpty(),
                            title = item.title,
                            groupId = item.groupId,
                            timestamp = item.timestamp ?: 0L,
                            isNotepad = item.isNotepad || NotepadSpec.isNotepadId(item.conversationId),
                        )
                    },
                )
            }
        }
    }

    private companion object {
        const val DEFAULT_SEARCH_LIMIT = 25uL
    }
}

/** Unavailable fallback for isolated unit tests that do not exercise local search. */
class UnavailableLocalSearchRepository : LocalSearchRepository {
    override suspend fun search(query: LocalSearchQuery): CoreResult<List<SearchHit>> =
        CoreResult.Failure(CoreError.Unavailable(UnavailableCapability.LOCAL_SEARCH))
}
