// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC
// Generated from the pinned SDK method policy.

package org.ramflux.data

import kotlinx.serialization.json.JsonObject
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretReply

interface GroupsRepository {
    suspend fun archive(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun bansList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun catch_up(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun create(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun hide(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun history(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun avatarGet(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun avatarSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun avatarClear(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun info(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun inviteCreate(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun inviteList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun inviteRevoke(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun join(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun joinPending(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun joinCancel(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun leave(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun list(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun mark_read(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun voice_played(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun memberBan(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun memberRemove(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun memberUnban(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun members(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun messageDelete(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun messageEdit(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun messageReact(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun pin(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun purge(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun refresh(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun requestsApprove(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun requestsDecline(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun requestsList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply>
    suspend fun roleSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun ownerTransfer(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun dissolve(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun send(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun settingsSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
    suspend fun void(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply>
}

class DefaultGroupsRepository(transport: RepositoryTransport) : SdkRepository(transport), GroupsRepository {
    override suspend fun archive(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.archive", "group", context, body)

    override suspend fun bansList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.bans.list", "group", context, SecretBody.publicJson("group.bans.list", body))

    override suspend fun catch_up(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.catch_up", "group", context, body)

    override suspend fun create(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.create", "group", context, body)

    override suspend fun hide(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.hide", "group", context, body)

    override suspend fun history(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.history", "group", context, SecretBody.publicJson("group.history", body))

    override suspend fun avatarGet(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.avatar.get", "group", context, SecretBody.publicJson("group.avatar.get", body))

    override suspend fun avatarSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.avatar.set", "group", context, body)

    override suspend fun avatarClear(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.avatar.clear", "group", context, body)

    override suspend fun info(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.info", "group", context, SecretBody.publicJson("group.info", body))

    override suspend fun inviteCreate(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.invite.create", "group", context, body)

    override suspend fun inviteList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.invite.list", "group", context, SecretBody.publicJson("group.invite.list", body))

    override suspend fun inviteRevoke(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.invite.revoke", "group", context, body)

    override suspend fun join(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.join", "group", context, body)

    override suspend fun joinPending(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.join.pending", "group", context, SecretBody.publicJson("group.join.pending", body))

    override suspend fun joinCancel(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.join.cancel", "group", context, body)

    override suspend fun leave(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.leave", "group", context, body)

    override suspend fun list(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.list", "group", context, SecretBody.publicJson("group.list", body))

    override suspend fun mark_read(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.mark_read", "group", context, body)

    override suspend fun voice_played(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.voice_played", "group", context, body)

    override suspend fun memberBan(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.member.ban", "group", context, body)

    override suspend fun memberRemove(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.member.remove", "group", context, body)

    override suspend fun memberUnban(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.member.unban", "group", context, body)

    override suspend fun members(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.members", "group", context, SecretBody.publicJson("group.members", body))

    override suspend fun messageDelete(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.message.delete", "group", context, body)

    override suspend fun messageEdit(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.message.edit", "group", context, body)

    override suspend fun messageReact(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.message.react", "group", context, body)

    override suspend fun pin(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.pin", "group", context, body)

    override suspend fun purge(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.purge", "group", context, body)

    override suspend fun refresh(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.refresh", "group", context, SecretBody.publicJson("group.refresh", body))

    override suspend fun requestsApprove(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.requests.approve", "group", context, body)

    override suspend fun requestsDecline(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.requests.decline", "group", context, body)

    override suspend fun requestsList(context: RepositoryContext, body: JsonObject): CoreResult<SecretReply> =
        executeSecret("group.requests.list", "group", context, SecretBody.publicJson("group.requests.list", body))

    override suspend fun roleSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.role.set", "group", context, body)

    override suspend fun ownerTransfer(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.owner.transfer", "group", context, body)

    override suspend fun dissolve(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.dissolve", "group", context, body)

    override suspend fun send(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.send", "group", context, body)

    override suspend fun settingsSet(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.settings.set", "group", context, body)

    override suspend fun void(context: RepositoryContext, body: SecretBody): CoreResult<SecretReply> =
        executeSecret("group.void", "group", context, body)
}
