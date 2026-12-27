// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC
// Generated from the pinned SDK method policy.

package org.ramflux.data

import kotlinx.serialization.json.JsonObject
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretReply

interface CallsRepository {
    suspend fun answer(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun hangup(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun invite(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun list(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun mediaAudio_active(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaAudio_route(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaClose(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaOpen(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaSet_muted(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaSet_translation(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaSet_video(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun mediaStatus(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun reject(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun settingsGet(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun settingsSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun transportClose(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun transportPush_frame(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun transportPush_pcm(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun transportStatus(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun transportTake_pcm(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun transportVideo_submit(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun transportVideo_take(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun transportVideo_status(context: RepositoryContext, body: JsonObject): CoreResult<JsonObject>
}

class DefaultCallsRepository(transport: RepositoryTransport) : SdkRepository(transport), CallsRepository {
    override suspend fun answer(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.answer", "call", context, body)

    override suspend fun hangup(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.hangup", "call", context, body)

    override suspend fun invite(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.invite", "call", context, body)

    override suspend fun list(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("call.list", "call", context, SecretBody.publicJson("call.list", body))

    override suspend fun mediaAudio_active(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.audio_active", "call", context, body)

    override suspend fun mediaAudio_route(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.audio_route", "call", context, body)

    override suspend fun mediaClose(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.close", "call", context, body)

    override suspend fun mediaOpen(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.open", "call", context, body)

    override suspend fun mediaSet_muted(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.set_muted", "call", context, body)

    override suspend fun mediaSet_translation(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.set_translation", "call", context, body)

    override suspend fun mediaSet_video(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.set_video", "call", context, body)

    override suspend fun mediaStatus(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.media.status", "call", context, body)

    override suspend fun reject(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.reject", "call", context, body)

    override suspend fun settingsGet(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("call.settings.get", "call", context, SecretBody.publicJson("call.settings.get", body))

    override suspend fun settingsSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.settings.set", "call", context, body)

    override suspend fun transportClose(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.transport.close", "call", context, body)

    override suspend fun transportPush_frame(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.transport.push_frame", "call", context, body)

    override suspend fun transportPush_pcm(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.transport.push_pcm", "call", context, body)

    override suspend fun transportStatus(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("call.transport.status", "call", context, SecretBody.publicJson("call.transport.status", body))

    override suspend fun transportTake_pcm(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("call.transport.take_pcm", "call", context, SecretBody.publicJson("call.transport.take_pcm", body))

    override suspend fun transportVideo_submit(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("call.transport.video_submit", "call", context, body)

    override suspend fun transportVideo_take(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("call.transport.video_take", "call", context, SecretBody.publicJson("call.transport.video_take", body))

    override suspend fun transportVideo_status(context: RepositoryContext, body: JsonObject): CoreResult<JsonObject> =
        execute("call.transport.video_status", "call", context, body)
}
