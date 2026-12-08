// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

data class AvatarRevisionMetadata(val writerEpoch: String, val seq: ULong) {
    override fun toString() = "AvatarRevisionMetadata(<redacted>)"
}

data class AvatarViewMetadata(
    val revision: AvatarRevisionMetadata,
    val hasAvatar: Boolean,
    val availability: String,
    val mime: String?,
    val byteLen: Int,
    val width: Int,
    val height: Int,
) {
    override fun toString() = "AvatarViewMetadata(<redacted>)"
}

data class OwnAvatarMetadata(
    val avatar: AvatarViewMetadata,
    val publication: String,
    val bytesBase64: String?,
) {
    override fun toString() = "OwnAvatarMetadata(<redacted>)"
}

data class ContactAvatarMetadata(
    val avatar: AvatarViewMetadata,
    val bytesBase64: String?,
) {
    override fun toString() = "ContactAvatarMetadata(<redacted>)"
}

object AvatarMetadataReader {
    fun own(reply: SecretReply): CoreResult<OwnAvatarMetadata> = decode(reply) { f -> ownNode(f, f.root) }

    fun ownJson(body: JsonObject): CoreResult<OwnAvatarMetadata> = try {
        val avatarObj = body["avatar"] as? JsonObject ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val revObj = avatarObj["revision"] as? JsonObject ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val writerEpoch = (revObj["writer_epoch"] as? JsonPrimitive)?.contentOrNull
            ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val seqStr = (revObj["seq"] as? JsonPrimitive)?.contentOrNull
            ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val seq = seqStr.toULongOrNull() ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val hasAvatar = (avatarObj["has_avatar"] as? JsonPrimitive)?.booleanOrNull
            ?: return CoreResult.Failure(CoreError.InvalidResponse())
        val availability = (avatarObj["availability"] as? JsonPrimitive)?.contentOrNull
            ?: if (hasAvatar) "ready" else "none"
        val mime = (avatarObj["mime"] as? JsonPrimitive)?.contentOrNull
        val byteLen = (avatarObj["byte_len"] as? JsonPrimitive)?.intOrNull ?: 0
        val width = (avatarObj["width"] as? JsonPrimitive)?.intOrNull ?: 0
        val height = (avatarObj["height"] as? JsonPrimitive)?.intOrNull ?: 0
        val publication = (body["publication"] as? JsonPrimitive)?.contentOrNull ?: "published"
        val bytesBase64 = (body["bytes_base64"] as? JsonPrimitive)?.contentOrNull
        CoreResult.Success(
            OwnAvatarMetadata(
                avatar = AvatarViewMetadata(AvatarRevisionMetadata(writerEpoch, seq), hasAvatar, availability, mime, byteLen, width, height),
                publication = publication,
                bytesBase64 = bytesBase64,
            )
        )
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    }

    fun contact(reply: SecretReply): CoreResult<ContactAvatarMetadata> = decode(reply) { f ->
        ContactAvatarMetadata(
            avatar = viewNode(f, requireNotNull(f.field(f.root, "avatar"))),
            bytesBase64 = f.text(f.root, "bytes_base64"),
        )
    }

    fun ownEvent(reply: SecretReply): OwnAvatarMetadata? = try {
        reply.useOnce { raw ->
            val f = DisplayFields(raw)
            if (f.text(f.root, "method") != "profile.avatar.changed") return@useOnce null
            val body = f.field(f.root, "body") ?: return@useOnce null
            ownNode(f, body)
        }
    } catch (_: Exception) { null }
    finally { reply.close() }

    private fun ownNode(f: DisplayFields, node: ByteJson.Node): OwnAvatarMetadata = OwnAvatarMetadata(
        avatar = viewNode(f, requireNotNull(f.field(node, "avatar"))),
        publication = f.text(node, "publication") ?: "published",
        bytesBase64 = f.text(node, "bytes_base64"),
    )

    private fun viewNode(f: DisplayFields, node: ByteJson.Node): AvatarViewMetadata {
        val rev = requireNotNull(f.field(node, "revision"))
        val writerEpoch = requireNotNull(f.text(rev, "writer_epoch", true))
        val seq = f.unsigned(rev, "seq")
        val hasAvatar = f.boolean(node, "has_avatar")
        val availability = f.text(node, "availability") ?: if (hasAvatar) "ready" else "none"
        return AvatarViewMetadata(
            revision = AvatarRevisionMetadata(writerEpoch, seq),
            hasAvatar = hasAvatar,
            availability = availability,
            mime = f.text(node, "mime"),
            byteLen = f.unsigned(node, "byte_len").toInt(),
            width = f.unsigned(node, "width").toInt(),
            height = f.unsigned(node, "height").toInt(),
        )
    }

    private fun <T> decode(reply: SecretReply, body: (DisplayFields) -> T): CoreResult<T> = try {
        reply.useOnce { CoreResult.Success(body(DisplayFields(it))) }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
}
