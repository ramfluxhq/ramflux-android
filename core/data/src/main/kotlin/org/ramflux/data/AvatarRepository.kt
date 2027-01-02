// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

data class AvatarRevision(val writerEpoch: String, val seq: ULong) {
    override fun toString() = "AvatarRevision(<redacted>)"
}

enum class AvatarAvailability { READY, PENDING, NONE }

data class OwnAvatarState(
    val revision: AvatarRevision,
    val hasAvatar: Boolean,
    val availability: AvatarAvailability,
    val publication: String,
    val localPath: String?,
) {
    override fun toString() = "OwnAvatarState(<redacted>)"
}

data class ContactAvatarState(
    val contact: String,
    val revision: AvatarRevision,
    val hasAvatar: Boolean,
    val availability: AvatarAvailability,
    val localPath: String?,
) {
    override fun toString() = "ContactAvatarState(<redacted>)"
}

interface AvatarRepository {
    suspend fun getOwn(account: String, includeBytes: Boolean = true): ClientResult<OwnAvatarState>
    suspend fun setOwn(
        account: String,
        pngBytes: ByteArray,
        expectedRevision: AvatarRevision?,
        operationId: String,
    ): ClientResult<OwnAvatarState>
    suspend fun removeOwn(
        account: String,
        expectedRevision: AvatarRevision,
        operationId: String,
    ): ClientResult<OwnAvatarState>
    suspend fun getContact(
        account: String,
        contact: String,
        includeBytes: Boolean = true,
    ): ClientResult<ContactAvatarState>
    fun ownUpdates(account: String): Flow<OwnAvatarState> = emptyFlow()
    fun evictContact(account: String, contact: String) = Unit

    /** Cached own avatar state in memory for instant first-frame display, if still valid. */
    fun cachedOwn(account: String): OwnAvatarState? = null

    /** Cached local decoded file path for [contact], if present in memory and on disk. */
    fun cachedContactPath(account: String, contact: String): String? = null
}

/** Fallback for unit tests that do not exercise avatars. */
object NoOpAvatarRepository : AvatarRepository {
    override suspend fun getOwn(account: String, includeBytes: Boolean): ClientResult<OwnAvatarState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    override suspend fun setOwn(
        account: String,
        pngBytes: ByteArray,
        expectedRevision: AvatarRevision?,
        operationId: String,
    ): ClientResult<OwnAvatarState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    override suspend fun removeOwn(
        account: String,
        expectedRevision: AvatarRevision,
        operationId: String,
    ): ClientResult<OwnAvatarState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    override suspend fun getContact(
        account: String,
        contact: String,
        includeBytes: Boolean,
    ): ClientResult<ContactAvatarState> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
}
