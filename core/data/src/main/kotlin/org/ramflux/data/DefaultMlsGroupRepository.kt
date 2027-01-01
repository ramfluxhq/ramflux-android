// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.digests.Blake3Digest
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.MessageHistoryMetadataReader
import org.ramflux.sdk.MlsGroupMetadataReader
import org.ramflux.sdk.SdkMethodPolicy
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SubscriptionFilter
import org.ramflux.sdk.VoiceTranscriptUpdated

/**
 * The native MLS groups repository wired to Core `a690777a446d` through [DefaultGroupsRepository] and [DefaultAgentsRepository].
 * Local reads (`group.list/info/members/history/invite.list/join.pending`) work offline; mutating calls carry a frame
 * `operation_id`, and the seven op/deadline methods (`group.join`, `group.join.cancel`, `group.requests.decline`,
 * `group.role.set`, `group.owner.transfer`, `group.dissolve`, `agent.group.join`) carry `deadline_ms = now + 30 s`.
 * Strict bodies (`group.join`, `group.join.cancel`, `group.requests.decline`) never send extra keys.
 */
internal class DefaultMlsGroupRepository(
    private val transport: RepositoryTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newOpId: () -> String = { UUID.randomUUID().toString() },
    private val downloadRoot: File = File(System.getProperty("java.io.tmpdir", "/tmp"), "ramflux-mls-attachments"),
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val voicePlayedStore: LocalVoicePlayedStore = LocalVoicePlayedStore(),
    private val hasMethod: (String) -> Boolean = { SdkMethodPolicy.methods.containsKey(it) },
) : MlsGroupRepository, AccountScopedStore {
    private val groups = DefaultGroupsRepository(transport)
    private val conversations = DefaultConversationsRepository(transport)
    private val agents = DefaultAgentsRepository(transport)
    private val attachments = DefaultAttachmentsRepository(transport)
    private val attachmentsEnabled = ConcurrentHashMap.newKeySet<String>()

    /** Read from the pinned method table, so the leave text follows the core this build links, not a build flag. */
    override val ownerTransfer: Boolean = ownerTransferInCore()

    override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> {
        if (!valid(account)) return invalid()
        val body = buildJsonObject {
            put("limit", LIST_LIMIT)
            cursor?.let { putCursor(it) }
        }
        return runDecoded(groups.list(RepositoryContext(account), body), MlsGroupMetadataReader::list) { page ->
            MlsGroupPage(page.groups.map(MlsGroupMapping::group), page.cursor)
        }
    }

    override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = buildJsonObject { put("group_id", groupId) }
        return runDecoded(groups.info(RepositoryContext(account), body), MlsGroupMetadataReader::info, MlsGroupMapping::group)
    }

    override suspend fun create(account: String, name: String, approval: Boolean): ClientResult<MlsGroupCreated> =
        create(account, name, approval, "")

    override suspend fun create(
        account: String,
        name: String,
        approval: Boolean,
        description: String,
    ): ClientResult<MlsGroupCreated> {
        if (!valid(account) || name.isBlank()) return invalid()
        val normalizedDescription = MlsGroupDescription.normalizeOrNull(description) ?: return badRequest()
        val body = SecretBody.fields {
            chars("name", name.toCharArray())
            publicUnsigned("tier", DEFAULT_TIER)
            publicFlag("approval", approval)
            if (normalizedDescription.isNotEmpty()) {
                chars("description", normalizedDescription.toCharArray())
            }
        }
        return runDecoded(groups.create(mutatingContext(account), body), MlsGroupMetadataReader::created) {
            MlsGroupCreated(it.groupId, MlsGroupMapping.invite(it.invite))
        }
    }

    override suspend fun createInvite(account: String, groupId: String, maxUses: Int, ttlSecs: Long): ClientResult<MlsGroupInvite> {
        if (!valid(account) || !valid(groupId) || maxUses <= 0 || ttlSecs <= 0L) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicUnsigned("max_uses", maxUses.toULong())
            publicUnsigned("ttl_s", ttlSecs.toULong())
        }
        return runDecoded(groups.inviteCreate(mutatingContext(account), body), MlsGroupMetadataReader::invite, MlsGroupMapping::invite)
    }

    override suspend fun invites(account: String, groupId: String): ClientResult<List<MlsGroupInvite>> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = buildJsonObject { put("group_id", groupId) }
        return runDecoded(groups.inviteList(RepositoryContext(account), body), MlsGroupMetadataReader::invites) { list ->
            list.map(MlsGroupMapping::invite)
        }
    }

    override suspend fun revokeInvite(account: String, groupId: String, inviteId: String): ClientResult<Unit> {
        if (!valid(account) || !valid(groupId) || !valid(inviteId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("invite_id", inviteId)
        }
        return runDecoded(groups.inviteRevoke(mutatingContext(account), body), MlsGroupMetadataReader::state) { Unit }
    }

    override suspend fun join(account: String, link: String): ClientResult<MlsGroupJoin> {
        if (!valid(account) || link.isBlank()) return invalid()
        // Strict body: group.join accepts only `link` (no extra keys).
        val body = SecretBody.fields { chars("link", link.toCharArray()) }
        return runDecoded(groups.join(deadlineContext(account), body), MlsGroupMetadataReader::join, MlsGroupMapping::join)
    }

    override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> {
        if (!valid(account)) return invalid()
        return runDecoded(groups.joinPending(RepositoryContext(account), buildJsonObject {}), MlsGroupMetadataReader::pending) { list ->
            list.map(MlsGroupMapping::pending)
        }
    }

    override suspend fun cancelJoin(account: String, requestId: String, operationId: String): ClientResult<MlsJoinCancel> {
        if (!valid(account) || !valid(requestId) || !valid(operationId)) return invalid()
        // Strict body: group.join.cancel accepts only `request_id` (no extra keys).
        val body = SecretBody.fields { publicText("request_id", requestId) }
        return runDecoded(
            groups.joinCancel(deadlineContext(account, operationId), body),
            MlsGroupMetadataReader::joinCancelled,
            MlsGroupMapping::joinCancel,
        )
    }

    override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = buildJsonObject {
            put("group_id", groupId)
            put("limit", MEMBERS_LIMIT)
            cursor?.let { putCursor(it) }
        }
        return runDecoded(groups.members(RepositoryContext(account), body), MlsGroupMetadataReader::members) { page ->
            MlsGroupPage(page.rows.map(MlsGroupMapping::member), page.cursor)
        }
    }

    override suspend fun history(
        account: String,
        groupId: String,
        afterLogSeq: Long?,
        beforeLogSeq: Long?,
        limit: Int,
    ): ClientResult<MlsGroupHistory> {
        if (!valid(account) || !valid(groupId) || limit <= 0) return invalid()
        val body = buildJsonObject {
            put("group_id", groupId)
            afterLogSeq?.let { put("after_log_seq", it) }
            beforeLogSeq?.let { put("before_log_seq", it) }
            put("limit", limit)
        }
        return runDecoded(groups.history(RepositoryContext(account), body), MlsGroupMetadataReader::history) { decoded ->
            val cleanGroup = normalizeGroupId(groupId)
            val mapped = MlsGroupMapping.history(decoded)
            mapped.copy(
                posts = mapped.posts.map { post ->
                    if (post.attachments.none { it.voiceNote && !it.voicePlayed }) {
                        post
                    } else if (post.author?.isMe == true || voicePlayedStore.isPlayed(account, cleanGroup, post.postId)) {
                        post.copy(attachments = post.attachments.map { if (it.voiceNote) it.copy(voicePlayed = true) else it })
                    } else {
                        post
                    }
                },
            )
        }
    }

    override suspend fun send(
        account: String,
        groupId: String,
        text: String,
        replyTo: String?,
        mentions: List<String>,
    ): ClientResult<MlsGroupSend> {
        if (!valid(account) || !valid(groupId) || text.isEmpty() || mentions.size > MAX_MENTIONS) return invalid()
        val opCtx = mutatingContext(account)
        val res = retrySecretOnBackpressure {
            val body = SecretBody.fields {
                publicText("group_id", groupId)
                chars("text", text.toCharArray())
                replyTo?.takeIf { it.isNotEmpty() }?.let { publicText("reply_to", it) }
                if (mentions.isNotEmpty()) charArrays("mentions", mentions.map { it.toCharArray() }.toTypedArray())
            }
            groups.send(opCtx, body)
        }
        return runDecoded(res, MlsGroupMetadataReader::sent, MlsGroupMapping::sent)
    }

    override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = buildJsonObject { put("group_id", groupId) }
        return runDecoded(groups.refresh(RepositoryContext(account), body), MlsGroupMetadataReader::refreshed) { Unit }
    }

    override suspend fun refreshAll(account: String): ClientResult<Unit> {
        if (!valid(account)) return invalid()
        return runDecoded(groups.refresh(RepositoryContext(account), buildJsonObject {}), MlsGroupMetadataReader::refreshed) { Unit }
    }

    override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
        if (!valid(account) || !valid(groupId) || logSeq < 0L) return invalid()
        val ctx = RepositoryContext(account)
        val res = retrySecretOnBackpressure {
            val body = SecretBody.fields {
                publicText("group_id", groupId)
                publicUnsigned("log_seq", logSeq.toULong())
            }
            groups.mark_read(ctx, body)
        }
        return runDecoded(res, MlsGroupMetadataReader::marked, MlsGroupMapping::read)
    }

    override suspend fun delete(account: String, groupId: String, postId: String): ClientResult<MlsGroupSend> {
        if (!valid(account) || !valid(groupId) || !valid(postId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("post_id", postId)
        }
        return runDecoded(groups.messageDelete(mutatingContext(account), body), MlsGroupMetadataReader::deleted, MlsGroupMapping::sent)
            .also { res ->
                if (res is ClientResult.Ready) {
                    val cleanGroup = normalizeGroupId(groupId)
                    withContext(Dispatchers.IO) { purgePostAttachmentCache(account, cleanGroup, postId) }
                }
            }
    }

    override suspend fun editPost(
        account: String,
        groupId: String,
        postId: String,
        text: String,
        expectedRevision: Long,
    ): ClientResult<MlsGroupEdit> {
        if (!valid(account) || !valid(groupId) || !valid(postId) || text.isEmpty() || expectedRevision < 0L) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("post_id", postId)
            chars("text", text.toCharArray())
            publicUnsigned("expected_revision", expectedRevision.toULong())
        }
        return runDecoded(groups.messageEdit(mutatingContext(account), body), MlsGroupMetadataReader::edited, MlsGroupMapping::edit)
    }

    override suspend fun reactPost(
        account: String,
        groupId: String,
        postId: String,
        token: String,
        remove: Boolean,
    ): ClientResult<MlsGroupReact> {
        if (!valid(account) || !valid(groupId) || !valid(postId) || !ChatReaction.accepts(token)) {
            return invalid()
        }
        val opCtx = mutatingContext(account)
        val res = retrySecretOnBackpressure {
            val body = SecretBody.fields {
                publicText("group_id", groupId)
                publicText("post_id", postId)
                publicText("token", token)
                if (remove) publicFlag("remove", true)
            }
            groups.messageReact(opCtx, body)
        }
        return runDecoded(res, MlsGroupMetadataReader::reacted, MlsGroupMapping::react)
    }

    override suspend fun leave(account: String, groupId: String): ClientResult<Unit> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = SecretBody.fields { publicText("group_id", groupId) }
        return runDecoded(groups.leave(mutatingContext(account), body), MlsGroupMetadataReader::left) { ok ->
            if (!ok) throw IllegalArgumentException("leave state")
        }
    }

    override suspend fun requests(account: String, groupId: String, cursor: String?, limit: Int): ClientResult<MlsGroupPage<MlsJoinRequest>> {
        if (!valid(account) || !valid(groupId) || limit <= 0) return invalid()
        val body = buildJsonObject {
            put("group_id", groupId)
            put("limit", limit)
            cursor?.let { putCursor(it) }
        }
        return runDecoded(groups.requestsList(RepositoryContext(account), body), MlsGroupMetadataReader::requests) { page ->
            MlsGroupPage(page.rows.map(MlsGroupMapping::request), page.cursor)
        }
    }

    override suspend fun approveRequest(account: String, groupId: String, requestId: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || !valid(requestId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("request_id", requestId)
        }
        return runDecoded(groups.requestsApprove(mutatingContext(account), body), MlsGroupMetadataReader::approved) { res ->
            if (!res.committed && !res.pending) throw IllegalArgumentException("approve state")
            MlsGroupCommit(res.logSeq ?: 0L, pending = res.pending)
        }
    }

    override suspend fun declineRequest(account: String, groupId: String, requestId: String): ClientResult<Unit> {
        if (!valid(account) || !valid(groupId) || !valid(requestId)) return invalid()
        // Strict body: group.requests.decline accepts only `group_id` + `request_id`.
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("request_id", requestId)
        }
        return runDecoded(groups.requestsDecline(deadlineContext(account), body), MlsGroupMetadataReader::declined) { ok ->
            if (!ok) throw IllegalArgumentException("decline state")
        }
    }

    override suspend fun setRole(account: String, groupId: String, anchor: String, role: MlsGroupRole): ClientResult<MlsGroupCommit> {
        val wireRole = when (role) {
            MlsGroupRole.ADMIN -> "admin"
            MlsGroupRole.MEMBER -> "member"
            else -> return invalid()
        }
        if (!valid(account) || !valid(groupId) || !valid(anchor)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("anchor", anchor)
            publicText("role", wireRole)
        }
        return runDecoded(groups.roleSet(deadlineContext(account), body), MlsGroupMetadataReader::committed) { res ->
            if (!res.committed) throw IllegalArgumentException("role state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun removeMember(account: String, groupId: String, anchor: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || !valid(anchor)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("anchor", anchor)
        }
        return runDecoded(groups.memberRemove(mutatingContext(account), body), MlsGroupMetadataReader::committed) { res ->
            if (!res.committed) throw IllegalArgumentException("remove state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun banMember(account: String, groupId: String, anchor: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || !valid(anchor)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("anchor", anchor)
        }
        return runDecoded(groups.memberBan(mutatingContext(account), body), MlsGroupMetadataReader::committed) { res ->
            if (!res.committed) throw IllegalArgumentException("ban state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun unbanMember(account: String, groupId: String, anchor: String): ClientResult<MlsUnbanResult> {
        if (!valid(account) || !valid(groupId) || !valid(anchor)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("anchor", anchor)
        }
        return runDecoded(groups.memberUnban(mutatingContext(account), body), MlsGroupMetadataReader::unbanned, MlsGroupMapping::unban)
    }

    override suspend fun bans(account: String, groupId: String, cursor: String?, limit: Int): ClientResult<MlsGroupPage<MlsBanEntry>> {
        if (!valid(account) || !valid(groupId) || limit <= 0) return invalid()
        val body = buildJsonObject {
            put("group_id", groupId)
            put("limit", limit)
            cursor?.let { putCursor(it) }
        }
        return runDecoded(groups.bansList(RepositoryContext(account), body), MlsGroupMetadataReader::bans) { page ->
            MlsGroupPage(page.rows.map(MlsGroupMapping::ban), page.cursor)
        }
    }

    override suspend fun transferOwner(
        account: String,
        groupId: String,
        toAnchor: String,
        operationId: String,
    ): ClientResult<MlsOwnerTransferResult> {
        if (!valid(account) || !valid(groupId) || !valid(toAnchor) || !valid(operationId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("to", toAnchor)
        }
        return runDecoded(
            groups.ownerTransfer(deadlineContext(account, operationId), body),
            MlsGroupMetadataReader::ownerTransferred,
            MlsGroupMapping::ownerTransfer,
        )
    }

    override suspend fun dissolve(account: String, groupId: String, operationId: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || !valid(operationId)) return invalid()
        val body = SecretBody.fields { publicText("group_id", groupId) }
        return runDecoded(groups.dissolve(deadlineContext(account, operationId), body), MlsGroupMetadataReader::dissolved) { res ->
            if (!res.dissolved) throw IllegalArgumentException("dissolve state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun setName(account: String, groupId: String, name: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || name.isBlank()) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            chars("name", name.toCharArray())
        }
        return runDecoded(groups.settingsSet(mutatingContext(account), body), MlsGroupMetadataReader::applied) { res ->
            if (!res.committed) throw IllegalArgumentException("settings state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun setDescription(account: String, groupId: String, description: String): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val normalizedDescription = MlsGroupDescription.normalizeOrNull(description) ?: return badRequest()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            chars("description", normalizedDescription.toCharArray())
        }
        return runDecoded(groups.settingsSet(mutatingContext(account), body), MlsGroupMetadataReader::applied) { res ->
            if (!res.committed) throw IllegalArgumentException("settings state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun setApproval(account: String, groupId: String, approval: Boolean): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicFlag("approval", approval)
        }
        return runDecoded(groups.settingsSet(mutatingContext(account), body), MlsGroupMetadataReader::applied) { res ->
            if (!res.committed) throw IllegalArgumentException("settings state")
            MlsGroupCommit(res.logSeq ?: 0L)
        }
    }

    override suspend fun setPush(account: String, groupId: String, push: MlsGroupPush): ClientResult<MlsGroupPush> {
        val wirePush = when (push) {
            MlsGroupPush.MENTIONS_REPLIES -> "mentions_replies"
            MlsGroupPush.ALL -> "all"
            MlsGroupPush.NONE -> "none"
            MlsGroupPush.UNKNOWN -> return invalid()
        }
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("push", wirePush)
        }
        return runDecoded(groups.settingsSet(RepositoryContext(account), body), MlsGroupMetadataReader::applied) { res ->
            if (!res.committed) throw IllegalArgumentException("push state")
            push
        }
    }

    override suspend fun skipCatchUp(account: String, groupId: String): ClientResult<MlsCatchUpResult> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicFlag("skip", true)
        }
        return runDecoded(groups.catch_up(mutatingContext(account), body), MlsGroupMetadataReader::catchUp) { res ->
            if (res.state == org.ramflux.sdk.MlsCatchUpState.REJOINING) MlsCatchUpResult.Rejoining
            else MlsCatchUpResult.Running(res.done, res.total)
        }
    }

    override suspend fun voidCommit(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupCommit> {
        if (!valid(account) || !valid(groupId) || logSeq < 0L) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicUnsigned("log_seq", logSeq.toULong())
        }
        return runDecoded(groups.void(mutatingContext(account), body), MlsGroupMetadataReader::voided) { res ->
            if (!res.voided) throw IllegalArgumentException("void state")
            MlsGroupCommit(logSeq)
        }
    }

    override suspend fun avatarGet(account: String, groupId: String): ClientResult<MlsGroupAvatarFile> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = buildJsonObject { put("group_id", groupId) }
        return runDecoded(groups.avatarGet(RepositoryContext(account), body), MlsGroupMetadataReader::avatarGet, MlsGroupMapping::avatarFile)
    }

    override suspend fun avatarSet(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> {
        if (!valid(account) || !valid(groupId) || !valid(prepareId)) return invalid()
        val body = SecretBody.fields {
            publicText("group_id", groupId)
            publicText("image", prepareId)
        }
        return runDecoded(groups.avatarSet(mutatingContext(account), body), MlsGroupMetadataReader::avatarSet) { res ->
            if (!res.applied) throw IllegalArgumentException("avatar set state")
            MlsGroupMapping.avatarSet(res)
        }
    }

    override suspend fun avatarClear(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> {
        if (!valid(account) || !valid(groupId)) return invalid()
        val body = SecretBody.fields { publicText("group_id", groupId) }
        return runDecoded(groups.avatarClear(mutatingContext(account), body), MlsGroupMetadataReader::avatarSet) { res ->
            if (!res.applied) throw IllegalArgumentException("avatar clear state")
            MlsGroupMapping.avatarSet(res)
        }
    }

    override suspend fun agentJoin(
        account: String,
        agentId: String,
        invite: String,
        operationId: String,
    ): ClientResult<MlsAgentGroupResult> {
        if (!valid(account) || !valid(agentId) || invite.isBlank() || !valid(operationId)) return invalid()
        val body = SecretBody.fields {
            publicText("agent_id", agentId)
            chars("invite", invite.toCharArray())
        }
        return runDecoded(
            agents.agentGroupJoin(deadlineContext(account, operationId), body),
            MlsGroupMetadataReader::agentGroup,
            MlsGroupMapping::agentGroup,
        )
    }

    override suspend fun agentLeave(account: String, agentId: String, groupId: String): ClientResult<MlsAgentGroupResult> {
        if (!valid(account) || !valid(agentId) || !valid(groupId)) return invalid()
        val body = SecretBody.fields {
            publicText("agent_id", agentId)
            publicText("group_id", groupId)
        }
        return runDecoded(
            agents.agentGroupLeave(mutatingContext(account), body),
            MlsGroupMetadataReader::agentGroup,
            MlsGroupMapping::agentGroup,
        )
    }

    override suspend fun prepareGroupFile(
        account: String,
        groupId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        width: Int?,
        height: Int?,
        animated: Boolean?,
        thumbnail: MediaThumbnail?,
    ): ClientResult<String> = prepareGroupFile(
        account = account,
        groupId = groupId,
        fileName = fileName,
        mime = mime,
        bytes = bytes,
        width = width,
        height = height,
        animated = animated,
        thumbnail = thumbnail,
        durationMs = null,
        voiceNote = false,
        waveform = null,
    )

    override suspend fun prepareGroupFile(
        account: String,
        groupId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        width: Int?,
        height: Int?,
        animated: Boolean?,
        thumbnail: MediaThumbnail?,
        durationMs: Long?,
        voiceNote: Boolean,
        waveform: List<Int>?,
    ): ClientResult<String> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || fileName.isBlank() || mime.isBlank() || bytes.isEmpty()) return invalid()
        ensureAttachmentsEnabled(account)?.let { return it }
        val opId = newOpId()
        val beginCtx = RepositoryContext(account, opId)
        val begun = when (
            val res = retrySecretOnBackpressure {
                val beginBody = SecretBody.fields {
                    publicText("operation_id", opId)
                    publicText("kind", "group")
                    publicText("group_id", cleanGroup)
                    chars("file_name", fileName.toCharArray())
                    publicText("mime", mime)
                }
                attachments.prepareBegin(beginCtx, beginBody)
            }
        ) {
            is CoreResult.Failure -> return failed(res)
            is CoreResult.Success -> when (val decoded = MlsGroupMetadataReader.prepareBegin(res.value)) {
                is CoreResult.Failure -> return failed(decoded)
                is CoreResult.Success -> decoded.value
            }
        }
        if (begun.state == "cleaning" || begun.state == "fenced") {
            return ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "cancelled",
                    check = "cancelled",
                ),
            )
        }
        if (begun.state != "accepting") return ClientResult.Ready(begun.prepareId)
        val chunkLimit = begun.maxChunk?.coerceAtMost(CHUNK_BYTES.toLong())?.toInt() ?: CHUNK_BYTES
        val digest = Blake3Digest()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunkLimit, bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            digest.update(slice, 0, slice.size)
            val encoded = Base64.getUrlEncoder().withoutPadding().encode(slice)
            slice.fill(0)
            val charsTemplate = CharArray(encoded.size) { encoded[it].toInt().toChar() }
            encoded.fill(0)
            val chunkRes = try {
                retrySecretOnBackpressure {
                    val charsCopy = charsTemplate.copyOf()
                    val chunkBody = SecretBody.fields {
                        publicText("prepare_id", begun.prepareId)
                        publicUnsigned("generation", begun.generation.toULong())
                        publicUnsigned("offset", offset.toULong())
                        chars("data_base64", charsCopy)
                    }
                    attachments.prepareChunk(RepositoryContext(account), chunkBody)
                }
            } finally {
                charsTemplate.fill('\u0000')
            }
            when (chunkRes) {
                is CoreResult.Failure -> return failed(chunkRes)
                is CoreResult.Success -> chunkRes.value.close()
            }
            offset = end
        }
        val digestBytes = ByteArray(digest.digestSize)
        digest.doFinal(digestBytes, 0)
        val digestHex = digestBytes.joinToString("") { "%02x".format(it) }
        val finishJson = buildJsonObject {
            put("prepare_id", begun.prepareId)
            put("generation", begun.generation)
            put("plaintext_length", bytes.size.toLong())
            put("plaintext_digest", digestHex)
            if (voiceNote) {
                put("voice_note", true)
                val validDuration = (durationMs ?: VoiceNoteSpec.MIN_DURATION_MS)
                    .coerceIn(1L, VoiceNoteSpec.MAX_WIRE_DURATION_MS)
                put("duration_ms", validDuration)
                val bars = VoiceNoteSpec.sanitizeWireWaveform(waveform)
                put("waveform", buildJsonArray { bars.forEach { add(it) } })
            } else {
                if (width != null && height != null && width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION) {
                    put("width", width)
                    put("height", height)
                }
                durationMs?.takeIf { it > 0L }?.let { put("duration_ms", it.toString()) }
                animated?.let { put("animated", it) }
                thumbnail?.takeIf {
                    (it.mime == "image/jpeg" || it.mime == "image/webp") &&
                        it.width in 1..THUMBNAIL_EDGE && it.height in 1..THUMBNAIL_EDGE &&
                        it.bytes.isNotEmpty() && it.bytes.size <= StickerGuard.THUMB_MAX_BYTES
                }?.let { thumb ->
                    put(
                        "thumbnail",
                        buildJsonObject {
                            put("mime_type", thumb.mime)
                            put("width", thumb.width)
                            put("height", thumb.height)
                            put("encoded_image_base64", Base64.getUrlEncoder().withoutPadding().encodeToString(thumb.bytes))
                        },
                    )
                }
            }
        }
        val finishJsonString = finishJson.toString()
        return when (
            val res = retrySecretOnBackpressure {
                val finishBody = SecretBody.takeJson(finishJsonString.toByteArray(Charsets.UTF_8))
                attachments.prepareFinish(RepositoryContext(account), finishBody)
            }
        ) {
            is CoreResult.Failure -> failed(res)
            is CoreResult.Success -> {
                res.value.close()
                ClientResult.Ready(begun.prepareId)
            }
        }
    }

    override suspend fun sendWithPrepares(
        account: String,
        groupId: String,
        prepareIds: List<String>,
        text: String?,
        replyTo: String?,
        mentions: List<String>,
    ): ClientResult<MlsGroupSend> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || prepareIds.isEmpty() || prepareIds.size > MAX_ATTACHMENTS || mentions.size > MAX_MENTIONS) {
            return invalid()
        }
        val json = buildJsonObject {
            put("group_id", cleanGroup)
            text?.takeIf { it.isNotEmpty() }?.let { put("text", it) }
            put("prepares", buildJsonArray { prepareIds.forEach { id -> add(buildJsonObject { put("prepare_id", id) }) } })
            replyTo?.takeIf { it.isNotEmpty() }?.let { put("reply_to", it) }
            if (mentions.isNotEmpty()) put("mentions", buildJsonArray { mentions.forEach { add(it) } })
        }
        val jsonString = json.toString()
        val opCtx = mutatingContext(account)
        val res = retrySecretOnBackpressure {
            val body = SecretBody.takeJson(jsonString.toByteArray(Charsets.UTF_8))
            groups.send(opCtx, body)
        }
        return runDecoded(res, MlsGroupMetadataReader::sent, MlsGroupMapping::sent)
    }

    override suspend fun markVoicePlayed(account: String, groupId: String, postId: String): ClientResult<Unit> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || !valid(postId)) return invalid()
        voicePlayedStore.markPlayed(account, cleanGroup, postId)
        val body = buildJsonObject {
            put("group_id", cleanGroup)
            put("post_id", postId)
        }
        val rpc = groups.executeOptionalClassified(
            method = GROUP_VOICE_PLAYED_METHOD,
            sdkApi = "account",
            context = RepositoryContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null, is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> if (rpc.error is CoreError.UnsupportedVersion) {
                ClientResult.Ready(Unit)
            } else {
                failed(rpc)
            }
        }
    }

    override suspend fun transcribeVoiceNote(
        account: String,
        groupId: String,
        postId: String,
        uiLocale: String,
        languageHint: String,
        force: Boolean,
        operationId: String,
    ): ClientResult<VoiceTranscriptRecord> =
        transcribeVoiceNote(account, groupId, postId, uiLocale, languageHint, force, operationId, null)

    override suspend fun transcribeVoiceNote(
        account: String,
        groupId: String,
        postId: String,
        uiLocale: String,
        languageHint: String,
        force: Boolean,
        operationId: String,
        localAudioPath: String?,
    ): ClientResult<VoiceTranscriptRecord> {
        val cleanGroup = normalizeGroupId(groupId)
        val cleanPost = postId.trim()
        if (!valid(account) || !valid(cleanGroup) || !valid(cleanPost) || !valid(operationId)) return invalid()
        val cleanHint = languageHint.trim().ifEmpty { "auto" }.take(32)
        val cleanLocale = uiLocale.trim().ifEmpty { "en" }.take(64)
        val safeAudioPath = withContext(Dispatchers.IO) {
            VoiceCacheIntegrity.canonicalLocalAudioPath(localAudioPath)
        }
        val body = buildJsonObject {
            put("conversation_id", "mls:$cleanGroup")
            put("group_id", cleanGroup)
            put("message_id", cleanPost)
            put("post_id", cleanPost)
            put("language_hint", cleanHint)
            put("ui_locale", cleanLocale)
            put("force", force)
            if (safeAudioPath != null) {
                put("local_audio_path", safeAudioPath)
            }
        }
        val rpc = conversations.executeOptionalClassifiedReply(
            method = CONVERSATION_TRANSCRIBE_VOICE_METHOD,
            sdkApi = "conversation",
            context = RepositoryContext(account, operationId, deadlineUnixMs = clock() + TRANSCRIBE_DEADLINE_MS),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Failure -> failed(rpc)
            is CoreResult.Success -> when (val decoded = MessageHistoryMetadataReader.voiceTranscript(rpc.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(decoded.value.toRecord())
            }
        }
    }

    override suspend fun setArchived(account: String, groupId: String, archived: Boolean): ClientResult<Unit> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup)) return invalid()
        val body = buildJsonObject {
            put("group_id", cleanGroup)
            put("archived", archived)
        }
        val rpc = groups.executeOptionalClassified(
            method = GROUP_ARCHIVE_METHOD,
            sdkApi = "group",
            context = mutatingContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> failed(rpc)
        }
    }

    override suspend fun setHidden(account: String, groupId: String, hidden: Boolean): ClientResult<Unit> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup)) return invalid()
        val body = buildJsonObject {
            put("group_id", cleanGroup)
            put("hidden", hidden)
        }
        val rpc = groups.executeOptionalClassified(
            method = GROUP_HIDE_METHOD,
            sdkApi = "group",
            context = mutatingContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> failed(rpc)
        }
    }

    override suspend fun purgeGroup(account: String, groupId: String): ClientResult<Unit> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup)) return invalid()
        val body = buildJsonObject {
            put("group_id", cleanGroup)
        }
        val rpc = groups.executeOptionalClassified(
            method = GROUP_PURGE_METHOD,
            sdkApi = "group",
            context = mutatingContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Success -> {
                withContext(Dispatchers.IO) {
                    runCatching { attachmentGroupDir(account, cleanGroup).deleteRecursively() }
                }
                ClientResult.Ready(Unit)
            }
            is CoreResult.Failure -> failed(rpc)
        }
    }

    override suspend fun setPinned(account: String, groupId: String, pinned: Boolean): ClientResult<Unit> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup)) return invalid()
        val body = buildJsonObject {
            put("group_id", cleanGroup)
            put("pinned", pinned)
        }
        val rpc = groups.executeOptionalClassified(
            method = GROUP_PIN_METHOD,
            sdkApi = "group",
            context = mutatingContext(account),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Success -> ClientResult.Ready(Unit)
            is CoreResult.Failure -> failed(rpc)
        }
    }

    override suspend fun savePostToNotepad(
        account: String,
        groupId: String,
        postId: String,
        sourceLabel: String?,
        operationId: String,
    ): ClientResult<SavedNoteReceipt> {
        val cleanGroup = normalizeGroupId(groupId)
        val cleanPost = postId.trim()
        if (!valid(account) || !valid(cleanGroup) || !valid(cleanPost) || !valid(operationId) || NotepadSpec.isNotepadId(cleanGroup)) {
            return invalid()
        }
        val cleanLabel = NotepadSpec.sanitizeSourceLabel(sourceLabel)
        val body = buildJsonObject {
            put("source_conversation_id", "mls:$cleanGroup")
            put("group_id", cleanGroup)
            put("post_id", cleanPost)
            cleanLabel?.let { put("source_label", it) }
        }
        val rpc = conversations.executeOptionalClassifiedReply(
            method = CONVERSATION_SAVE_TO_NOTEPAD_METHOD,
            sdkApi = "conversation",
            context = mutatingContext(account, operationId),
            body = body,
            hasMethod = hasMethod,
        )
        return when (rpc) {
            null -> ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
            is CoreResult.Failure -> failed(rpc)
            is CoreResult.Success -> when (val decoded = MessageHistoryMetadataReader.savedToNotepad(rpc.value)) {
                is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(
                    SavedNoteReceipt(
                        conversationId = decoded.value.conversationId,
                        messageId = decoded.value.messageId,
                        mediaCount = decoded.value.mediaCount,
                    ),
                )
            }
        }
    }

    override suspend fun purgeAccount(account: String) {
        attachmentsEnabled.remove(account)
        voicePlayedStore.purgeAccount(account)
        if (!valid(account)) return
        withContext(Dispatchers.IO) {
            File(downloadRoot, sha256Hex(account)).deleteRecursively()
        }
    }

    override fun cachedGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
    ): String? = cachedGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
        voiceNote = VoiceNoteSpec.isVoiceNoteMime(mime),
    )

    override fun cachedGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
        voiceNote: Boolean,
    ): String? {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || !valid(postId) || index < 0) return null
        val requireAudio = voiceNote || VoiceNoteSpec.isVoiceNoteMime(mime)
        return findCachedFile(account, cleanGroup, postId, index, fileName, mime, expectedSize, requireAudio)?.absolutePath
    }

    override suspend fun cacheSentGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        bytes: ByteArray,
        voiceNote: Boolean,
    ): ClientResult<String> = withContext(Dispatchers.IO) {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || !valid(postId) || index < 0 || bytes.isEmpty()) return@withContext invalid()
        val requireAudio = voiceNote || VoiceNoteSpec.isVoiceNoteMime(mime)
        if (requireAudio && !VoiceCacheIntegrity.hasValidAudioHeader(bytes)) return@withContext invalid()
        val dir = attachmentGroupDir(account, cleanGroup)
        if (!dir.exists() && !dir.mkdirs()) return@withContext storageFailure()
        val ext = safeExtension(fileName, mime)
        val target = File(dir, "${sha256Hex(postId)}-$index$ext")
        val part = File(dir, "${target.name}.part")
        try {
            FileOutputStream(part).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val blake3Hex = VoiceCacheIntegrity.blake3Hex(bytes)
            if (!part.renameTo(target)) return@withContext storageFailure()
            writeMlsDigestSidecar(target, bytes.size.toLong(), blake3Hex)
            ClientResult.Ready(target.absolutePath)
        } catch (cancelled: CancellationException) {
            part.delete()
            throw cancelled
        } catch (_: IOException) {
            part.delete()
            storageFailure()
        } finally {
            if (part.exists()) part.delete()
        }
    }

    override suspend fun importGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
    ): ClientResult<String> = importGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
        voiceNote = VoiceNoteSpec.isVoiceNoteMime(mime),
    )

    override suspend fun importGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
        voiceNote: Boolean,
    ): ClientResult<String> {
        val cleanGroup = normalizeGroupId(groupId)
        if (!valid(account) || !valid(cleanGroup) || !valid(postId) || index < 0) return invalid()
        val requireAudio = voiceNote || VoiceNoteSpec.isVoiceNoteMime(mime)
        val cached = withContext(Dispatchers.IO) {
            findCachedFile(account, cleanGroup, postId, index, fileName, mime, expectedSize, requireAudio)
        }
        if (cached != null) return ClientResult.Ready(cached.absolutePath)

        val enableFailure = ensureAttachmentsEnabled(account)
        if (enableFailure != null && !isOfflineOrTransientEnableFailure(enableFailure)) {
            return enableFailure
        }
        val opId = newOpId()
        val beginBody = SecretBody.fields {
            publicText("operation_id", opId)
            publicText("group_id", cleanGroup)
            publicText("post_id", postId)
            publicUnsigned("index", index.toULong())
        }
        val begun = when (val res = attachments.importBegin(RepositoryContext(account, opId), beginBody)) {
            is CoreResult.Failure -> return failed(res)
            is CoreResult.Success -> when (val decoded = MlsGroupMetadataReader.importBegin(res.value)) {
                is CoreResult.Failure -> return failed(decoded)
                is CoreResult.Success -> decoded.value
            }
        }
        val importId = begun.importId
        var generation = begun.generation
        var state = begun.state
        var plaintextLength = begun.plaintextLength ?: expectedSize?.takeIf { it > 0L }
        var polls = 0
        while (state != "ready") {
            if (state in IMPORT_TERMINAL_FAILURE_STATES) return importTerminalFailure(state)
            if (state !in IMPORT_POLLABLE_STATES) return importTerminalFailure(state)
            if (polls >= MAX_IMPORT_STATUS_POLLS) return importTimeoutFailure()
            pause(IMPORT_STATUS_POLL_MS)
            polls += 1
            val statusBody = buildJsonObject { put("import_id", importId) }
            val status = when (val res = attachments.importStatus(RepositoryContext(account), statusBody)) {
                is CoreResult.Failure -> return failed(res)
                is CoreResult.Success -> when (val decoded = MlsGroupMetadataReader.importStatus(res.value)) {
                    is CoreResult.Failure -> return failed(decoded)
                    is CoreResult.Success -> decoded.value
                }
            }
            state = status.state
            status.generation?.let { generation = it }
            status.plaintextLength?.let { plaintextLength = it }
        }

        val resolvedMime = mime ?: begun.mime
        val ext = safeExtension(fileName ?: begun.fileName, resolvedMime)
        val written = streamImportToCache(
            account = account,
            groupId = cleanGroup,
            postId = postId,
            index = index,
            importId = importId,
            generation = generation,
            plaintextLength = plaintextLength,
            extension = ext,
            requireAudioHeader = requireAudio || VoiceNoteSpec.isVoiceNoteMime(resolvedMime),
        )
        if (written !is ClientResult.Ready) return written

        val finishBody = SecretBody.fields { publicText("import_id", importId) }
        when (val finished = attachments.importFinish(RepositoryContext(account), finishBody)) {
            is CoreResult.Success -> finished.value.close()
            is CoreResult.Failure -> Unit
        }
        return written
    }

    private suspend fun streamImportToCache(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        importId: String,
        generation: Long,
        plaintextLength: Long?,
        extension: String,
        requireAudioHeader: Boolean,
    ): ClientResult<String> = withContext(Dispatchers.IO) {
        val dir = attachmentGroupDir(account, groupId)
        if (!dir.exists() && !dir.mkdirs()) return@withContext storageFailure()
        val target = File(dir, "${sha256Hex(postId)}-$index$extension")
        val part = File(dir, "${target.name}.part")
        val digest = Blake3Digest()
        var offset = 0L
        var totalWritten = 0L
        var done = false
        try {
            FileOutputStream(part).use { out ->
                while (!done) {
                    val readBody = SecretBody.fields {
                        publicText("import_id", importId)
                        publicUnsigned("generation", generation.toULong())
                        publicUnsigned("offset", offset.toULong())
                        publicUnsigned("max_bytes", CHUNK_BYTES.toULong())
                    }
                    val chunk = when (val res = attachments.importRead(RepositoryContext(account), readBody)) {
                        is CoreResult.Failure -> return@withContext failed(res)
                        is CoreResult.Success -> when (val decoded = MlsGroupMetadataReader.importRead(res.value)) {
                            is CoreResult.Failure -> return@withContext failed(decoded)
                            is CoreResult.Success -> decoded.value
                        }
                    }
                    val bytes = chunk.bytes
                    try {
                        if (chunk.offset != null && chunk.offset != offset) {
                            return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
                        }
                        if (bytes.isNotEmpty()) {
                            digest.update(bytes, 0, bytes.size)
                            out.write(bytes)
                            offset += bytes.size.toLong()
                            totalWritten += bytes.size.toLong()
                        }
                        val reachedLength = plaintextLength != null && offset >= plaintextLength
                        if (chunk.eof || reachedLength) {
                            done = true
                        } else if (bytes.isEmpty()) {
                            return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
                        }
                    } finally {
                        bytes.fill(0)
                    }
                }
                out.flush()
                out.fd.sync()
            }
            if (totalWritten <= 0L || (plaintextLength != null && plaintextLength > 0L && totalWritten != plaintextLength)) {
                return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
            }
            if (requireAudioHeader && !VoiceCacheIntegrity.hasValidAudioHeader(part)) {
                return@withContext ClientResult.Failed(CoreError.InvalidResponse().appProblem())
            }
            val digestBytes = ByteArray(digest.digestSize)
            digest.doFinal(digestBytes, 0)
            val blake3Hex = digestBytes.joinToString("") { "%02x".format(it) }
            if (!part.renameTo(target)) {
                return@withContext storageFailure()
            }
            writeMlsDigestSidecar(target, totalWritten, blake3Hex)
            ClientResult.Ready(target.absolutePath)
        } catch (cancelled: CancellationException) {
            part.delete()
            throw cancelled
        } catch (_: IOException) {
            part.delete()
            storageFailure()
        } finally {
            if (part.exists()) part.delete()
        }
    }

    private fun attachmentGroupDir(account: String, groupId: String): File =
        File(File(downloadRoot, sha256Hex(account)), sha256Hex(groupId))

    private fun purgePostAttachmentCache(account: String, cleanGroup: String, postId: String) {
        val dir = attachmentGroupDir(account, cleanGroup)
        if (!dir.isDirectory) return
        val prefix = "${sha256Hex(postId)}-"
        dir.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { runCatching { it.delete() } }
    }

    private fun mlsDigestSidecar(target: File): File = File(target.parentFile, target.name + VoiceCacheIntegrity.DIGEST_SUFFIX)

    private fun evictMlsCorrupt(target: File, sidecar: File) {
        runCatching { target.delete() }
        runCatching { sidecar.delete() }
    }

    private fun writeMlsDigestSidecar(target: File, byteLength: Long, blake3Hex: String) {
        val sidecar = mlsDigestSidecar(target)
        val tmp = File(target.parentFile, "${sidecar.name}.tmp")
        val payload = VoiceCacheIntegrity.encodeSidecarPayload(byteLength, blake3Hex).toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(sidecar)) tmp.delete()
        } catch (_: Exception) {
            tmp.delete()
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun readMlsDigestSidecar(sidecar: File): Pair<Long, String>? {
        if (!VoiceCacheIntegrity.isRegularFile(sidecar)) return null
        return runCatching {
            VoiceCacheIntegrity.decodeSidecarPayload(sidecar.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun verifyMlsCachedCandidate(candidate: File, expected: Long?, requireAudioHeader: Boolean): Boolean {
        if (!candidate.exists()) return false
        val sidecar = mlsDigestSidecar(candidate)
        if (!VoiceCacheIntegrity.isRegularFile(candidate)) {
            evictMlsCorrupt(candidate, sidecar)
            return false
        }
        val len = candidate.length()
        if (len <= 0L || (expected != null && len != expected)) {
            evictMlsCorrupt(candidate, sidecar)
            return false
        }
        if (requireAudioHeader && !VoiceCacheIntegrity.hasValidAudioHeader(candidate)) {
            evictMlsCorrupt(candidate, sidecar)
            return false
        }
        if (sidecar.exists()) {
            val recorded = readMlsDigestSidecar(sidecar)
            val actual = VoiceCacheIntegrity.blake3File(candidate)
            if (recorded == null || actual == null || recorded.first != actual.first || recorded.second != actual.second) {
                evictMlsCorrupt(candidate, sidecar)
                return false
            }
        } else {
            val actual = VoiceCacheIntegrity.blake3File(candidate)
            if (actual == null || actual.first != len) {
                evictMlsCorrupt(candidate, sidecar)
                return false
            }
            writeMlsDigestSidecar(candidate, actual.first, actual.second)
        }
        return true
    }

    private fun findCachedFile(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
        requireAudioHeader: Boolean,
    ): File? {
        val dir = attachmentGroupDir(account, groupId)
        if (!dir.isDirectory) return null
        val baseName = "${sha256Hex(postId)}-$index"
        val expected = expectedSize?.takeIf { it > 0L }

        if (fileName != null || mime != null) {
            val preferred = File(dir, "$baseName${safeExtension(fileName, mime)}")
            if (verifyMlsCachedCandidate(preferred, expected, requireAudioHeader)) return preferred
        }
        return dir.listFiles()?.firstOrNull { candidate ->
            !candidate.name.endsWith(".part") &&
                !candidate.name.endsWith(".tmp") &&
                !candidate.name.endsWith(VoiceCacheIntegrity.DIGEST_SUFFIX) &&
                (candidate.name == baseName || candidate.name.startsWith("$baseName.")) &&
                verifyMlsCachedCandidate(candidate, expected, requireAudioHeader)
        }
    }

    private fun isOfflineOrTransientEnableFailure(failure: ClientResult<Nothing>): Boolean {
        val problem = (failure as? ClientResult.Failed)?.problem ?: return false
        return VoiceCacheIntegrity.isOfflineOrTransientEnableProblem(problem)
    }

    private fun importTerminalFailure(state: String): ClientResult<Nothing> = ClientResult.Failed(
        ClientProblem(
            ClientFailureKind.FAILED,
            1,
            ClientOutcome.REFUSED,
            statusName = state,
            check = state,
        ),
    )

    private fun importTimeoutFailure(): ClientResult<Nothing> = ClientResult.Failed(
        ClientProblem(
            ClientFailureKind.UNAVAILABLE,
            14,
            ClientOutcome.UNKNOWN,
            statusName = "import_timeout",
            check = "import_timeout",
            retryable = true,
        ),
    )

    private fun storageFailure(): ClientResult<Nothing> = ClientResult.Failed(
        ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE),
    )

    /** Pins the account's relay authority via `attachment.enable { from_node: true }` once per account and process. */
    private suspend fun ensureAttachmentsEnabled(account: String): ClientResult<Nothing>? {
        if (account in attachmentsEnabled) return null
        val ctx = RepositoryContext(account)
        return when (
            val res = retrySecretOnBackpressure {
                val body = SecretBody.fields { publicFlag("from_node", true) }
                attachments.enable(ctx, body)
            }
        ) {
            is CoreResult.Success -> {
                res.value.close()
                attachmentsEnabled += account
                null
            }
            is CoreResult.Failure -> {
                val failure = failed(res)
                val problem = (failure as? ClientResult.Failed)?.problem
                if (problem?.statusName == "duplicate_operation" || problem?.check == "duplicate_operation") {
                    attachmentsEnabled += account
                    null
                } else {
                    failure
                }
            }
        }
    }

    private suspend fun retrySecretOnBackpressure(
        call: suspend () -> CoreResult<SecretReply>,
    ): CoreResult<SecretReply> {
        var attempt = 0
        while (true) {
            val res = call()
            if (res is CoreResult.Failure && isBackpressureFailure(res) && attempt < BACKPRESSURE_RETRY_DELAYS_MS.size) {
                pause(BACKPRESSURE_RETRY_DELAYS_MS[attempt])
                attempt += 1
                continue
            }
            return res
        }
    }

    private fun isBackpressureFailure(failure: CoreResult.Failure): Boolean {
        val status = failure.error.statusName
        val reason = failure.error.reasonCode
        if (status == ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE || reason == ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE) {
            return true
        }
        val parsed = MlsGroupMetadataReader.refusal(reason ?: status, failure.details)
        return parsed.code == ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
    }

    override fun events(account: String): Flow<MlsGroupSignal> = flow {
        if (!valid(account)) return@flow
        val filter = SubscriptionFilter(
            account,
            buildJsonObject {
                put(
                    "topics",
                    buildJsonArray {
                        add(TOPIC)
                        add(VoiceTranscriptUpdated.TOPIC)
                    },
                )
            },
        )
        var lastSeq: Long? = null
        transport.updates(filter).collect { update ->
            when (update) {
                // The payload is parsed once and dropped; it is never logged.
                is CoreUpdate.Events -> {
                    val parsed = MlsGroupMetadataReader.event(update.body) ?: return@collect
                    val seq = parsed.seq
                    if (seq != null) {
                        val prev = lastSeq
                        if (prev != null && seq <= prev) return@collect
                        lastSeq = seq
                    }
                    MlsGroupMapping.signal(parsed)?.let { emit(it) }
                }
                is CoreUpdate.Failure -> Unit
                is CoreUpdate.Terminal -> if (update.kind == "resync_required") {
                    transport.resetEvents(update.subscriptionGeneration)
                    emit(MlsGroupSignal.Resync)
                }
            }
        }
    }

    private fun mutatingContext(account: String, opId: String = newOpId()) = RepositoryContext(account, operationId = opId)

    private fun deadlineContext(account: String, opId: String = newOpId()) =
        RepositoryContext(account, operationId = opId, deadlineUnixMs = clock() + OP_DEADLINE_MS)

    private inline fun <R, T> runDecoded(
        result: CoreResult<SecretReply>,
        decode: (SecretReply) -> CoreResult<R>,
        map: (R) -> T,
    ): ClientResult<T> = when (result) {
        is CoreResult.Failure -> failed(result)
        is CoreResult.Success -> when (val decoded = decode(result.value)) {
            is CoreResult.Failure -> ClientResult.Failed(decoded.error.appProblem())
            is CoreResult.Success -> try {
                ClientResult.Ready(map(decoded.value))
            } catch (_: IllegalArgumentException) {
                ClientResult.Failed(CoreError.InvalidResponse().appProblem())
            }
        }
    }

    private fun failed(failure: CoreResult.Failure): ClientResult<Nothing> {
        if (failure.error is CoreError.UnsupportedVersion) {
            return ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
        }
        val base = failure.appProblem()
        val parsed = MlsGroupMetadataReader.refusal(failure.error.reasonCode ?: failure.error.statusName, failure.details)
        val code = parsed.code.takeUnless { it == "unknown" } ?: base.statusName ?: base.check
        val retryAfter = parsed.retryAfterSecs
            ?: base.retryAfterSecs
            ?: parsed.detail.takeIf { code == "host_unreachable" || code == "rate_limited" }
        return ClientResult.Failed(
            base.copy(
                statusName = code,
                check = code,
                detail = parsed.detail ?: base.detail,
                retryAfterSecs = retryAfter,
                retryable = parsed.retryable || base.retryable,
            ),
        )
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putCursor(cursor: String) {
        if (cursor.startsWith("{")) {
            val parsed = runCatching { Json.parseToJsonElement(cursor) as? JsonObject }.getOrNull()
            if (parsed != null) put("cursor", parsed) else put("cursor", cursor)
        } else {
            put("cursor", cursor)
        }
    }

    private fun normalizeGroupId(groupId: String): String = groupId.removePrefix("mls:")

    private fun valid(value: String) = value.isNotBlank() && value.length <= 4096

    private fun invalid(): ClientResult<Nothing> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))

    private fun badRequest(): ClientResult<Nothing> = ClientResult.Failed(
        ClientProblem(
            ClientFailureKind.FAILED,
            3,
            ClientOutcome.REFUSED,
            statusName = "bad_request",
            check = "bad_request",
        ),
    )

    companion object {
        const val TOPIC = "group.event"
        private const val GROUP_VOICE_PLAYED_METHOD = "group.voice_played"
        private const val CONVERSATION_TRANSCRIBE_VOICE_METHOD = "conversation.transcribe_voice"
        private const val TRANSCRIBE_DEADLINE_MS = 180_000L
        private const val GROUP_ARCHIVE_METHOD = "group.archive"
        private const val GROUP_HIDE_METHOD = "group.hide"
        private const val GROUP_PURGE_METHOD = "group.purge"
        private const val GROUP_PIN_METHOD = "group.pin"
        private const val CONVERSATION_SAVE_TO_NOTEPAD_METHOD = "conversation.save_to_notepad"
        private const val DEFAULT_TIER = 1000UL
        private const val LIST_LIMIT = 50
        private const val MEMBERS_LIMIT = 100
        private const val MAX_MENTIONS = 50
        private const val MAX_ATTACHMENTS = 16
        private const val CHUNK_BYTES = 65_536
        private const val IMPORT_STATUS_POLL_MS = 250L
        private const val MAX_IMPORT_STATUS_POLLS = 120
        private const val OP_DEADLINE_MS = 30_000L
        private const val MAX_DIMENSION = 16_384
        private const val THUMBNAIL_EDGE = 320
        private val BACKPRESSURE_RETRY_DELAYS_MS = longArrayOf(250L, 600L, 1_300L, 2_500L)

        private val IMPORT_TERMINAL_FAILURE_STATES = setOf("failed", "expired", "revoked", "cancelled")
        private val IMPORT_POLLABLE_STATES = setOf("pending", "downloading", "range_ready")

        private val MIME_EXTENSIONS = mapOf(
            "image/png" to ".png",
            "image/jpeg" to ".jpg",
            "image/jpg" to ".jpg",
            "image/webp" to ".webp",
            "image/gif" to ".gif",
            "image/heic" to ".heic",
            "image/heif" to ".heif",
            "image/avif" to ".avif",
            "video/mp4" to ".mp4",
            "video/webm" to ".webm",
            "video/quicktime" to ".mov",
            "video/x-m4v" to ".m4v",
            "video/x-matroska" to ".mkv",
            "video/3gpp" to ".3gp",
            "audio/mp4" to ".m4a",
            "audio/m4a" to ".m4a",
            "audio/x-m4a" to ".m4a",
            "audio/mpeg" to ".mp3",
            "audio/ogg" to ".ogg",
            "audio/opus" to ".opus",
            "audio/wav" to ".wav",
            "audio/x-wav" to ".wav",
            "audio/aac" to ".aac",
            "application/pdf" to ".pdf",
            "text/plain" to ".txt",
            "text/csv" to ".csv",
            "text/markdown" to ".md",
            "application/json" to ".json",
            "application/zip" to ".zip",
            "application/gzip" to ".gz",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to ".docx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to ".xlsx",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" to ".pptx",
        )

        private val SAFE_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "avif",
            "mp4", "webm", "mov", "m4v", "mkv", "3gp",
            "m4a", "mp3", "ogg", "opus", "wav", "aac",
            "pdf", "txt", "csv", "md", "json", "zip", "gz", "tar",
            "docx", "xlsx", "pptx", "doc", "xls", "ppt",
        )

        internal fun safeExtension(fileName: String?, mime: String?): String {
            val fromMime = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.let { MIME_EXTENSIONS[it] }
            if (fromMime != null) return fromMime
            val leaf = fileName?.substringAfterLast('/')?.substringAfterLast('\\')
            val ext = leaf?.substringAfterLast('.', "")?.trim()?.lowercase(Locale.ROOT)
            if (ext != null && ext in SAFE_EXTENSIONS) return ".$ext"
            return ".bin"
        }

        private fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

/** The core method that transfers group ownership. The old (non-MLS) group API has a method of this name too. */
internal const val OWNER_TRANSFER_METHOD = "group.owner.transfer"

/**
 * A method that exists only in the MLS group API (the old API has no catch-up). The MLS calls share the `group.` prefix with the
 * old ones, so the transfer method alone cannot tell them apart.
 */
internal const val MLS_API_MARKER_METHOD = "group.catch_up"

/**
 * Whether the pinned core's method table offers MLS ownership transfer (see [MlsGroupRepository.ownerTransfer]). The text follows
 * the method table: the old `group.owner.transfer` alone does not count, so the table must also hold the MLS-only marker method.
 * Until core ships MLS ownership transfer, the leave screens show the fallback text.
 */
internal fun ownerTransferIn(methods: Set<String>): Boolean = MLS_API_MARKER_METHOD in methods && OWNER_TRANSFER_METHOD in methods

/** The switch read from the method table this build links. */
fun ownerTransferInCore(): Boolean = ownerTransferIn(SdkMethodPolicy.methods.keys)
