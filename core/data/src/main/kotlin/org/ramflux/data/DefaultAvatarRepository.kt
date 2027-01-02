// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.ramflux.sdk.AvatarMetadataReader
import org.ramflux.sdk.AvatarViewMetadata
import org.ramflux.sdk.ContactAvatarMetadata
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.OwnAvatarMetadata
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SubscriptionFilter

/**
 * Own profile avatar (`profile.avatar.*`) and accepted contact avatar (`contact.avatar.get`) repository.
 * Caches decoded PNGs in an account-scoped private cache directory keyed by `(accountId, subjectId, writerEpoch, seq)`.
 */
internal class DefaultAvatarRepository(
    private val transport: RepositoryTransport,
    private val cacheRoot: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : AvatarRepository, AccountScopedStore, AccountActivityListener {

    private data class CacheKey(val account: String, val subject: String, val writerEpoch: String, val seq: ULong)
    private data class CachedOwn(val state: OwnAvatarState, val fetchedAtMs: Long)
    private data class CachedContact(val state: ContactAvatarState, val fetchedAtMs: Long)

    private val memoryPaths = ConcurrentHashMap<CacheKey, String>()
    private val subjectKeys = ConcurrentHashMap<Pair<String, String>, CacheKey>()
    private val ownCache = ConcurrentHashMap<String, CachedOwn>()
    private val contactCache = ConcurrentHashMap<Pair<String, String>, CachedContact>()

    override fun cachedOwn(account: String): OwnAvatarState? {
        if (account.isBlank() || account.length > MAX_ACCOUNT) return null
        val cached = ownCache[account] ?: return null
        if (clock() - cached.fetchedAtMs >= OWN_CACHE_TTL_MS) return null
        val path = cached.state.localPath
        if (cached.state.hasAvatar && path != null && !File(path).isFile) {
            ownCache.remove(account, cached)
            return null
        }
        return cached.state
    }

    override fun cachedContactPath(account: String, contact: String): String? {
        if (account.isBlank() || account.length > MAX_ACCOUNT || contact.isBlank() || contact.length > MAX_CONTACT) {
            return null
        }
        val subjectKey = account to contact
        contactCache[subjectKey]?.let { cached ->
            val path = cached.state.localPath
            if (path != null && File(path).isFile) return path
            if (!cached.state.hasAvatar) return null
        }
        val key = subjectKeys[subjectKey] ?: return null
        val existing = memoryPaths[key] ?: return null
        return existing.takeIf { File(it).isFile } ?: run {
            memoryPaths.remove(key, existing)
            null
        }
    }

    override suspend fun getOwn(account: String, includeBytes: Boolean): ClientResult<OwnAvatarState> {
        if (account.isBlank() || account.length > MAX_ACCOUNT) return invalid()
        val now = clock()
        ownCache[account]?.let { cached ->
            if (now - cached.fetchedAtMs < OWN_CACHE_TTL_MS) {
                val path = cached.state.localPath
                val valid = !cached.state.hasAvatar ||
                    !includeBytes ||
                    (path != null && File(path).isFile)
                if (valid) {
                    return ClientResult.Ready(cached.state)
                }
                ownCache.remove(account, cached)
            }
        }
        val hasLocalDiskFile = includeBytes && hasValidDiskCache(account, OWN_SUBJECT)
        val firstIncludeBytes = includeBytes && !hasLocalDiskFile
        val first = fetchOwn(account, firstIncludeBytes)
        if (first !is ClientResult.Ready) return first
        val resolved = if (includeBytes && !firstIncludeBytes &&
            first.value.hasAvatar &&
            first.value.availability == AvatarAvailability.READY &&
            first.value.localPath == null
        ) {
            val withBytes = fetchOwn(account, includeBytes = true)
            if (withBytes !is ClientResult.Ready) return withBytes
            withBytes.value
        } else {
            first.value
        }
        ownCache[account] = CachedOwn(resolved, clock())
        return ClientResult.Ready(resolved)
    }

    private suspend fun fetchOwn(account: String, includeBytes: Boolean): ClientResult<OwnAvatarState> {
        val body = SecretBody.publicJson(
            "profile.avatar.get",
            buildJsonObject { put("include_bytes", includeBytes) }
        )
        val reply = transport.executeSecret(SecretRequest("profile.avatar.get", "profile", account, null, body))
        return decodeOwn(account, reply)
    }

    override suspend fun setOwn(
        account: String,
        pngBytes: ByteArray,
        expectedRevision: AvatarRevision?,
        operationId: String,
    ): ClientResult<OwnAvatarState> {
        if (account.isBlank() || account.length > MAX_ACCOUNT ||
            pngBytes.isEmpty() || pngBytes.size > AvatarImageCodec.MAX_BYTES ||
            !OPERATION_ID.matches(operationId)
        ) {
            return invalid()
        }
        ownCache.remove(account)
        val rev = expectedRevision ?: AvatarRevision("0", 0uL)
        val encoded = AvatarImageCodec.encodeCanonicalBase64(pngBytes)
        val body = SecretBody.fields {
            publicText("bytes_base64", encoded)
            publicObject("expected_revision") {
                publicText("writer_epoch", rev.writerEpoch)
                publicText("seq", rev.seq.toString())
            }
        }
        val reply = transport.executeSecret(SecretRequest("profile.avatar.set", "profile", account, operationId, body))
        return decodeOwn(account, reply, fallbackBytes = pngBytes).also {
            ownCache.remove(account)
        }
    }

    override suspend fun removeOwn(
        account: String,
        expectedRevision: AvatarRevision,
        operationId: String,
    ): ClientResult<OwnAvatarState> {
        if (account.isBlank() || account.length > MAX_ACCOUNT || !OPERATION_ID.matches(operationId)) return invalid()
        ownCache.remove(account)
        val body = SecretBody.publicJson(
            "profile.avatar.remove",
            buildJsonObject {
                putJsonObject("expected_revision") {
                    put("writer_epoch", expectedRevision.writerEpoch)
                    put("seq", expectedRevision.seq.toString())
                }
            }
        )
        val reply = transport.executeSecret(SecretRequest("profile.avatar.remove", "profile", account, operationId, body))
        return decodeOwn(account, reply).also {
            ownCache.remove(account)
        }
    }

    override suspend fun getContact(account: String, contact: String, includeBytes: Boolean): ClientResult<ContactAvatarState> {
        if (account.isBlank() || account.length > MAX_ACCOUNT || contact.isBlank() || contact.length > MAX_CONTACT) {
            return invalid()
        }
        val subjectKey = account to contact
        val now = clock()
        contactCache[subjectKey]?.let { cached ->
            if (now - cached.fetchedAtMs < CONTACT_CACHE_TTL_MS) {
                val path = cached.state.localPath
                val valid = !cached.state.hasAvatar ||
                    !includeBytes ||
                    (path != null && File(path).isFile)
                if (valid) {
                    return ClientResult.Ready(cached.state)
                }
                contactCache.remove(subjectKey, cached)
            }
        }
        val hasLocalDiskFile = includeBytes && hasValidDiskCache(account, contact)
        val firstIncludeBytes = includeBytes && !hasLocalDiskFile
        val first = fetchContact(account, contact, firstIncludeBytes)
        if (first !is ClientResult.Ready) return first
        val resolved = if (includeBytes && !firstIncludeBytes &&
            first.value.hasAvatar &&
            first.value.availability == AvatarAvailability.READY &&
            first.value.localPath == null
        ) {
            val withBytes = fetchContact(account, contact, includeBytes = true)
            if (withBytes !is ClientResult.Ready) return withBytes
            withBytes.value
        } else {
            first.value
        }
        contactCache[subjectKey] = CachedContact(resolved, clock())
        return ClientResult.Ready(resolved)
    }

    private suspend fun fetchContact(
        account: String,
        contact: String,
        includeBytes: Boolean,
    ): ClientResult<ContactAvatarState> {
        val body = SecretBody.publicJson(
            "contact.avatar.get",
            buildJsonObject {
                put("contact", contact)
                put("include_bytes", includeBytes)
            }
        )
        val reply = transport.executeSecret(SecretRequest("contact.avatar.get", "contact", account, null, body))
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val parsed = AvatarMetadataReader.contact(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(parsed.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(toContactState(account, contact, parsed.value))
            }
        }
    }

    private fun hasValidDiskCache(account: String, subject: String): Boolean {
        val key = subjectKeys[account to subject] ?: return false
        val path = memoryPaths[key] ?: return false
        if (File(path).isFile) return true
        memoryPaths.remove(key, path)
        return false
    }

    override fun ownUpdates(account: String): Flow<OwnAvatarState> {
        if (account.isBlank() || account.length > MAX_ACCOUNT) return emptyFlow()
        return transport.updates(
            SubscriptionFilter(
                account,
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive(OWN_AVATAR_CHANGED_TOPIC)) }
                }
            )
        ).mapNotNull { update ->
            if (update is CoreUpdate.Events) {
                AvatarMetadataReader.ownEvent(update.body)?.let { meta ->
                    ownCache.remove(account)
                    if (!meta.avatar.hasAvatar) evictSubject(account, OWN_SUBJECT)
                    toOwnState(account, meta, null)
                }
            } else {
                null
            }
        }
    }

    override fun evictContact(account: String, contact: String) {
        evictSubject(account, contact)
    }

    override suspend fun purgeAccount(account: String) {
        clearMemory(account)
        accountDir(account).deleteRecursively()
    }

    override suspend fun appLocked(account: String?) {
        if (account == null) {
            memoryPaths.clear()
            subjectKeys.clear()
            ownCache.clear()
            contactCache.clear()
        } else {
            clearMemory(account)
        }
    }

    override suspend fun appUnlocked() = Unit

    override suspend fun accountLocked(account: String) {
        clearMemory(account)
    }

    override suspend fun switched(active: String?) {
        val keys = memoryPaths.keys.filter { it.account != active }
        keys.forEach { memoryPaths.remove(it) }
        val subjects = subjectKeys.keys.filter { it.first != active }
        subjects.forEach { subjectKeys.remove(it) }
        val ownAccounts = ownCache.keys.filter { it != active }
        ownAccounts.forEach { ownCache.remove(it) }
        val contacts = contactCache.keys.filter { it.first != active }
        contacts.forEach { contactCache.remove(it) }
    }

    private fun decodeOwn(account: String, reply: CoreResult<SecretReply>, fallbackBytes: ByteArray? = null): ClientResult<OwnAvatarState> =
        when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> when (val parsed = AvatarMetadataReader.own(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(parsed.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(toOwnState(account, parsed.value, fallbackBytes))
            }
        }

    private fun toOwnState(account: String, meta: OwnAvatarMetadata, fallbackBytes: ByteArray?): OwnAvatarState {
        val rev = AvatarRevision(meta.avatar.revision.writerEpoch, meta.avatar.revision.seq)
        val availability = meta.avatar.toAvailability()
        val path = if (!meta.avatar.hasAvatar || availability == AvatarAvailability.NONE) {
            evictSubject(account, OWN_SUBJECT)
            null
        } else {
            val bytes = meta.bytesBase64?.let { AvatarImageCodec.decodeCanonicalBase64(it) } ?: fallbackBytes
            resolveCache(account, OWN_SUBJECT, rev, bytes)
        }
        return OwnAvatarState(rev, meta.avatar.hasAvatar, availability, meta.publication, path)
    }

    private fun toContactState(account: String, contact: String, meta: ContactAvatarMetadata): ContactAvatarState {
        val rev = AvatarRevision(meta.avatar.revision.writerEpoch, meta.avatar.revision.seq)
        val availability = meta.avatar.toAvailability()
        val path = if (!meta.avatar.hasAvatar || availability != AvatarAvailability.READY) {
            evictSubject(account, contact)
            null
        } else {
            val bytes = meta.bytesBase64?.let { AvatarImageCodec.decodeCanonicalBase64(it) }
            resolveCache(account, contact, rev, bytes)
        }
        return ContactAvatarState(contact, rev, meta.avatar.hasAvatar, availability, path)
    }

    private fun resolveCache(account: String, subject: String, rev: AvatarRevision, pngBytes: ByteArray?): String? {
        val key = CacheKey(account, subject, rev.writerEpoch, rev.seq)
        val previous = subjectKeys.put(account to subject, key)
        if (previous != null && previous != key) {
            memoryPaths.remove(previous)?.let { File(it).delete() }
        }
        memoryPaths[key]?.let { existing ->
            if (File(existing).isFile) return existing
            memoryPaths.remove(key)
        }
        val file = cacheFile(account, subject, rev)
        if (pngBytes != null && pngBytes.isNotEmpty()) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeBytes(pngBytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(pngBytes)
                    tmp.delete()
                }
            }.onFailure { return null }
        }
        if (!file.isFile) return null
        val path = file.absolutePath
        memoryPaths[key] = path
        return path
    }

    private fun evictSubject(account: String, subject: String) {
        if (subject == OWN_SUBJECT) {
            ownCache.remove(account)
        } else {
            contactCache.remove(account to subject)
        }
        subjectKeys.remove(account to subject)?.let { key ->
            memoryPaths.remove(key)?.let { File(it).delete() }
        }
        val prefix = "${sha256Hex(subject)}_"
        accountDir(account).listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    private fun clearMemory(account: String) {
        memoryPaths.keys.filter { it.account == account }.forEach { memoryPaths.remove(it) }
        subjectKeys.keys.filter { it.first == account }.forEach { subjectKeys.remove(it) }
        ownCache.remove(account)
        contactCache.keys.filter { it.first == account }.forEach { contactCache.remove(it) }
    }

    private fun accountDir(account: String): File = File(cacheRoot, sha256Hex(account))

    private fun cacheFile(account: String, subject: String, rev: AvatarRevision): File =
        File(accountDir(account), "${sha256Hex(subject)}_${sha256Hex(rev.writerEpoch)}_${rev.seq}.png")

    private fun AvatarViewMetadata.toAvailability(): AvatarAvailability = when (availability) {
        "ready" -> AvatarAvailability.READY
        "pending" -> AvatarAvailability.PENDING
        else -> AvatarAvailability.NONE
    }

    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))

    private companion object {
        const val OWN_SUBJECT = "__own__"
        const val OWN_AVATAR_CHANGED_TOPIC = "profile.avatar.changed"
        const val MAX_ACCOUNT = 4096
        const val MAX_CONTACT = 4096
        const val OWN_CACHE_TTL_MS = 60_000L
        const val CONTACT_CACHE_TTL_MS = 60_000L
        val OPERATION_ID = Regex("[a-z0-9-]{1,128}")

        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
