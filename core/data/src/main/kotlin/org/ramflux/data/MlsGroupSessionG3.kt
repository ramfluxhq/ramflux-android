// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/*
 * Batch G3 flows on MlsGroupSession:
 * - Banned members list (`group.bans.list`) + unban (`group.member.unban`)
 * - Owner transfer (`group.owner.transfer` with persisted operation_id)
 * - Dissolve (`group.dissolve` with persisted operation_id)
 * - Join cancel (`group.join.cancel` with persisted operation_id)
 * - Group avatar (`group.avatar.get/set/clear`)
 * - Hosted agent group join/leave (`agent.group.join/leave`)
 * - Group agent `/new` reset (`group.send {text: "/new", mentions: [agentAnchor]}`)
 */

/** Persisted operation ids in memory per `(account, scope, target)` so retries reuse the same id until terminal. */
internal object MlsPendingOps {
    private val ids = ConcurrentHashMap<String, String>()

    fun idFor(account: String, scope: String, target: String): String =
        ids.computeIfAbsent("$account\u0000$scope\u0000$target") { UUID.randomUUID().toString() }

    fun clear(account: String, scope: String, target: String) {
        ids.remove("$account\u0000$scope\u0000$target")
    }

    fun clearAccount(account: String) {
        val prefix = "$account\u0000"
        ids.keys.removeAll { it.startsWith(prefix) }
    }
}

/** Cancels a pending outgoing join request (`group.join.cancel`) with a persisted operation_id. */
suspend fun MlsGroupSession.cancelPendingJoin(account: String, requestId: String): ClientResult<MlsJoinCancel> {
    val opId = MlsPendingOps.idFor(account, "join_cancel", requestId)
    val result = repository.cancelJoin(account, requestId, opId)
    if (result is ClientResult.Ready) {
        if (result.value !is MlsJoinCancel.Pending) MlsPendingOps.clear(account, "join_cancel", requestId)
        if (result.value is MlsJoinCancel.Cancelled || result.value is MlsJoinCancel.Joined || result.value is MlsJoinCancel.Refused) {
            loadGroups(account)
        }
    }
    return result
}

/** Current in-memory [MlsBansState] snapshot for instant first-frame display before background refresh. */
fun MlsGroupSession.bansSnapshot(account: String, groupId: String): MlsBansState =
    data.value.accounts[account]?.groups?.get(groupId)?.bans ?: MlsBansState()

/** Reads a page of banned members directly from `group.bans.list` (admin/owner only) and caches page 1 in memory. */
suspend fun MlsGroupSession.loadBans(account: String, groupId: String, cursor: String? = null): ClientResult<MlsGroupPage<MlsBanEntry>> {
    val epoch = epochOf(account)
    val result = repository.bans(account, groupId, cursor)
    if (result is ClientResult.Ready && cursor == null) {
        update(account, epoch) { a ->
            a.withGroup(groupId) { it.copy(bans = MlsBansState(items = result.value.items, loaded = true)) }
        }
    }
    return result
}

/** Unbans [anchor] from [groupId] (`group.member.unban`) and updates the cached bans snapshot. */
suspend fun MlsGroupSession.unbanMember(account: String, groupId: String, anchor: String): ClientResult<MlsUnbanResult> {
    val epoch = epochOf(account)
    val result = repository.unbanMember(account, groupId, anchor)
    if (result is ClientResult.Ready) {
        update(account, epoch) { a ->
            a.withGroup(groupId) { g ->
                if (!g.bans.loaded) {
                    g
                } else {
                    g.copy(bans = g.bans.copy(items = g.bans.items.filterNot { it.anchor == anchor }))
                }
            }
        }
    }
    return result
}

private fun MlsGroupSession.isOwner(account: String, groupId: String): Boolean =
    data.value.accounts[account]?.groups?.get(groupId)?.info?.group?.myRole == MlsGroupRole.OWNER

private fun notOwnerFailure(): ClientResult.Failed =
    ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 0, ClientOutcome.REFUSED, statusName = "not_owner"))

private fun notAdminFailure(): ClientResult.Failed =
    ClientResult.Failed(
        ClientProblem(
            ClientFailureKind.AUTHORIZATION,
            0,
            ClientOutcome.REFUSED,
            statusName = "not_admin",
            check = "not_admin",
        ),
    )

private fun badRequestFailure(): ClientResult.Failed =
    ClientResult.Failed(
        ClientProblem(
            ClientFailureKind.FAILED,
            3,
            ClientOutcome.REFUSED,
            statusName = "bad_request",
            check = "bad_request",
        ),
    )

/** Transfers group ownership to [toAnchor] (`group.owner.transfer`) with a persisted operation_id. */
suspend fun MlsGroupSession.transferOwner(account: String, groupId: String, toAnchor: String): ClientResult<MlsOwnerTransferResult> {
    if (!isOwner(account, groupId)) return notOwnerFailure()
    val opId = MlsPendingOps.idFor(account, "owner_transfer", "$groupId:$toAnchor")
    val result = repository.transferOwner(account, groupId, toAnchor, opId)
    if (result is ClientResult.Ready) {
        MlsPendingOps.clear(account, "owner_transfer", "$groupId:$toAnchor")
        loadInfo(account, groupId)
        loadMembers(account, groupId)
    } else if (result is ClientResult.Failed) {
        val code = result.problem.statusName ?: result.problem.check
        if (code != "owner_device_unavailable" && code != "operation_pending" && code != "host_unreachable") {
            MlsPendingOps.clear(account, "owner_transfer", "$groupId:$toAnchor")
        }
    }
    return result
}

/** Dissolves [groupId] (`group.dissolve`, owner only) with a persisted operation_id. */
suspend fun MlsGroupSession.dissolveGroup(account: String, groupId: String): ClientResult<MlsGroupCommit> {
    if (!isOwner(account, groupId)) return notOwnerFailure()
    val opId = MlsPendingOps.idFor(account, "dissolve", groupId)
    val result = repository.dissolve(account, groupId, opId)
    if (result is ClientResult.Ready) {
        MlsPendingOps.clear(account, "dissolve", groupId)
        loadInfo(account, groupId)
    } else if (result is ClientResult.Failed) {
        val code = result.problem.statusName ?: result.problem.check
        if (code != "owner_device_unavailable" && code != "operation_pending" && code != "host_unreachable") {
            MlsPendingOps.clear(account, "dissolve", groupId)
        }
    }
    return result
}

/**
 * Updates [groupId]'s E2EE group description (`group.settings.set` with `{"group_id", "description"}` — strictly one
 * settings field per call). Allows clearing to `""`, preserves `\n`, and fails closed on non-admin or invalid/oversized input.
 */
suspend fun MlsGroupSession.setGroupDescription(
    accountId: String,
    groupId: String,
    description: String,
): ClientResult<MlsGroupCommit> {
    val normalized = MlsGroupDescription.normalizeOrNull(description) ?: return badRequestFailure()
    val knownRole = data.value.accounts[accountId]?.groups?.get(groupId)?.info?.group?.myRole
        ?: data.value.accounts[accountId]?.list?.rows?.firstOrNull { it.groupId == groupId }?.myRole
    if (knownRole != null && !MlsAdminRules.isAdmin(knownRole)) return notAdminFailure()
    val epoch = epochOf(accountId)
    val result = repository.setDescription(accountId, groupId, normalized)
    if (result is ClientResult.Ready) {
        update(accountId, epoch) { a ->
            val rev = a.stateRevision + 1L
            a.withGroup(groupId) { g ->
                g.copy(
                    info = g.info.copy(group = g.info.group?.copy(description = normalized)),
                    summaryRevision = rev,
                )
            }.copy(
                list = a.list.copy(
                    rows = a.list.rows.map { row ->
                        if (row.groupId == groupId) row.copy(description = normalized) else row
                    },
                ),
                stateRevision = rev,
            )
        }
        loadInfo(accountId, groupId)
        loadGroups(accountId)
    }
    return result
}

/** Reads the account-local sanitized PNG path and metadata for [groupId]'s avatar (`group.avatar.get`), caching `(avatarId, path)`. */
suspend fun MlsGroupSession.loadAvatar(account: String, groupId: String): ClientResult<MlsGroupAvatarFile> {
    val epoch = epochOf(account)
    val result = repository.avatarGet(account, groupId)
    if (result is ClientResult.Ready) {
        val file = result.value
        val path = file.path?.takeIf { it.isNotBlank() }
        update(account, epoch) { a ->
            val g = a.groups[groupId] ?: MlsGroupData()
            val resolvedId = file.avatar?.avatarId
                ?: g.info.group?.avatar?.avatarId
                ?: a.list.rows.firstOrNull { it.groupId == groupId }?.avatar?.avatarId
            val rev = a.stateRevision + 1L
            if (path == null) {
                if (file.avatar == null) {
                    a.withGroup(groupId) {
                        it.copy(
                            resolvedAvatar = null,
                            info = it.info.copy(avatarId = null, avatarPath = null),
                            summaryRevision = rev,
                        )
                    }.copy(stateRevision = rev)
                } else {
                    a
                }
            } else {
                val effectiveId = resolvedId.orEmpty()
                val resolved = MlsResolvedAvatar(effectiveId, path)
                if (g.resolvedAvatar == resolved && g.info.avatarId == effectiveId && g.info.avatarPath == path) {
                    a
                } else {
                    a.withGroup(groupId) {
                        it.copy(
                            resolvedAvatar = resolved,
                            info = it.info.copy(avatarId = effectiveId.ifEmpty { null }, avatarPath = path),
                            summaryRevision = rev,
                        )
                    }.copy(stateRevision = rev)
                }
            }
        }
    }
    return result
}

/** Sets [groupId]'s avatar from a finished `attachment.prepare.*` id (`kind: "group"`, `image/png`, 64..512 px, <= 40,960 B). */
suspend fun MlsGroupSession.setAvatar(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> {
    val epoch = epochOf(account)
    val result = repository.avatarSet(account, groupId, prepareId)
    if (result is ClientResult.Ready) {
        val nextAvatar = result.value.avatar
        val nextId = nextAvatar?.avatarId
        update(account, epoch) { a ->
            val rev = a.stateRevision + 1L
            a.withGroup(groupId) { g ->
                val keepResolved = g.resolvedAvatar?.takeIf { nextId != null && it.avatarId == nextId }
                g.copy(
                    resolvedAvatar = keepResolved,
                    info = g.info.copy(
                        group = g.info.group?.copy(avatar = nextAvatar),
                        avatarId = nextId,
                        avatarPath = keepResolved?.path,
                    ),
                    summaryRevision = rev,
                )
            }.copy(
                list = a.list.copy(
                    rows = a.list.rows.map { row ->
                        if (row.groupId == groupId) row.copy(avatar = nextAvatar) else row
                    },
                ),
                stateRevision = rev,
            )
        }
        loadAvatar(account, groupId)
        loadInfo(account, groupId)
        loadGroups(account)
    }
    return result
}

/** Clears [groupId]'s avatar (`group.avatar.clear`, admin/owner only). */
suspend fun MlsGroupSession.clearAvatar(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> {
    val epoch = epochOf(account)
    val result = repository.avatarClear(account, groupId)
    if (result is ClientResult.Ready) {
        update(account, epoch) { a ->
            val rev = a.stateRevision + 1L
            a.withGroup(groupId) { g ->
                g.copy(
                    resolvedAvatar = null,
                    info = g.info.copy(
                        group = g.info.group?.copy(avatar = null),
                        avatarId = null,
                        avatarPath = null,
                    ),
                    summaryRevision = rev,
                )
            }.copy(
                list = a.list.copy(
                    rows = a.list.rows.map { row ->
                        if (row.groupId == groupId) row.copy(avatar = null) else row
                    },
                ),
                stateRevision = rev,
            )
        }
        loadInfo(account, groupId)
        loadGroups(account)
    }
    return result
}

/** Joins a hosted agent to a group (`agent.group.join`, custodian owner only, persisted operation_id). */
suspend fun MlsGroupSession.agentJoinGroup(account: String, agentId: String, invite: String): ClientResult<MlsAgentGroupResult> {
    val opId = MlsPendingOps.idFor(account, "agent_join", agentId)
    val result = repository.agentJoin(account, agentId, invite, opId)
    if (result is ClientResult.Ready || (result is ClientResult.Failed && (result.problem.statusName ?: result.problem.check) != "operation_pending")) {
        MlsPendingOps.clear(account, "agent_join", agentId)
    }
    return result
}

/** Removes a hosted agent from [groupId] (`agent.group.leave`, custodian owner only). */
suspend fun MlsGroupSession.agentLeaveGroup(account: String, agentId: String, groupId: String): ClientResult<MlsAgentGroupResult> =
    repository.agentLeave(account, agentId, groupId)

/** Uploads a static square PNG (`64..512 px`, `<= 40,960` B) via `attachment.prepare.*` (`kind: "group"`) and calls `group.avatar.set`. */
suspend fun MlsGroupSession.uploadAvatar(account: String, groupId: String, pngBytes: ByteArray): ClientResult<MlsGroupAvatarSet> {
    val prepared = when (val res = repository.prepareGroupFile(account, groupId, "avatar.png", "image/png", pngBytes)) {
        is ClientResult.Ready -> res.value
        is ClientResult.Failed -> return res
        is ClientResult.Unavailable -> return res
    }
    return setAvatar(account, groupId, prepared)
}

/** Uploads a group attachment via `attachment.prepare.*` (`kind: "group"`) and posts it via `group.send {prepares}`. */
suspend fun MlsGroupSession.sendAttachment(
    account: String,
    groupId: String,
    fileName: String,
    mime: String,
    bytes: ByteArray,
    caption: String? = null,
    mentions: List<String> = emptyList(),
    width: Int? = null,
    height: Int? = null,
    animated: Boolean? = null,
    thumbnail: MediaThumbnail? = null,
    replyTo: String? = null,
    durationMs: Long? = null,
    voiceNote: Boolean = false,
    waveform: List<Int>? = null,
): ClientResult<MlsGroupSend> {
    val prepared = when (
        val res = if (voiceNote || durationMs != null || waveform != null) {
            repository.prepareGroupFile(
                account,
                groupId,
                fileName,
                mime,
                bytes,
                width = width,
                height = height,
                animated = animated,
                thumbnail = thumbnail,
                durationMs = durationMs,
                voiceNote = voiceNote,
                waveform = waveform,
            )
        } else {
            repository.prepareGroupFile(
                account,
                groupId,
                fileName,
                mime,
                bytes,
                width = width,
                height = height,
                animated = animated,
                thumbnail = thumbnail,
            )
        }
    ) {
        is ClientResult.Ready -> res.value
        is ClientResult.Failed -> return res
        is ClientResult.Unavailable -> return res
    }
    val sent = repository.sendWithPrepares(
        account,
        groupId,
        listOf(prepared),
        text = caption,
        replyTo = replyTo,
        mentions = mentions,
    )
    val sentValue = (sent as? ClientResult.Ready)?.value
    val sendState = sentValue?.state
    if (sent is ClientResult.Ready) {
        if (sentValue != null && sentValue.postId.isNotBlank() &&
            sendState !is MlsGroupPostState.Failed && sendState !is MlsGroupPostState.RateLimited
        ) {
            repository.cacheSentGroupAttachment(
                account = account,
                groupId = groupId,
                postId = sentValue.postId,
                index = 0,
                fileName = fileName,
                mime = mime,
                bytes = bytes,
                voiceNote = voiceNote,
            )
        }
        val epoch = epochOf(account)
        if (sendState !is MlsGroupPostState.Failed && sendState !is MlsGroupPostState.RateLimited) {
            syncAfterRefresh(account, epoch, groupId, forceRefresh = true)
        } else if (sendState is MlsGroupPostState.RateLimited) {
            scheduleInfo(account, epoch, groupId)
        }
    }
    return sent
}

/** Marks an incoming group voice note played monotonically in memory, durable local store, and Core (`group.voice_played`). */
suspend fun MlsGroupSession.markVoicePlayed(account: String, groupId: String, postId: String): ClientResult<Unit> {
    val epoch = epochOf(account)
    update(account, epoch) { a ->
        a.withGroup(groupId) { g ->
            g.copy(timeline = g.timeline.copy(window = g.timeline.window.applyVoicePlayed(postId)))
        }
    }
    return repository.markVoicePlayed(account, groupId, postId)
}

/** Runs on-device TinyASR voice-note transcription (`conversation.transcribe_voice`) and updates the live MLS timeline state. */
suspend fun MlsGroupSession.transcribeVoiceNote(
    account: String,
    groupId: String,
    postId: String,
    uiLocale: String = java.util.Locale.getDefault().toLanguageTag(),
    languageHint: String = "auto",
    force: Boolean = false,
    localAudioPath: String? = null,
): ClientResult<VoiceTranscriptRecord> {
    val epoch = epochOf(account)
    update(account, epoch) { a ->
        a.withGroup(groupId) { g ->
            val current = g.timeline.transcriptStates[postId]
            val loading = if (current is VoiceTranscriptUiState.Loading && current.phase != null) {
                current
            } else {
                VoiceTranscriptUiState.Loading(null)
            }
            g.copy(timeline = g.timeline.copy(transcriptStates = g.timeline.transcriptStates + (postId to loading)))
        }
    }
    val resolvedAudioPath = localAudioPath ?: repository.cachedGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = 0,
        fileName = "voice",
        mime = "audio/mp4",
        expectedSize = null,
        voiceNote = true,
    )
    val result = if (resolvedAudioPath != null) {
        repository.transcribeVoiceNote(
            account = account,
            groupId = groupId,
            postId = postId,
            uiLocale = uiLocale,
            languageHint = languageHint,
            force = force,
            operationId = newId(),
            localAudioPath = resolvedAudioPath,
        )
    } else {
        repository.transcribeVoiceNote(
            account = account,
            groupId = groupId,
            postId = postId,
            uiLocale = uiLocale,
            languageHint = languageHint,
            force = force,
            operationId = newId(),
        )
    }
    update(account, epoch) { a ->
        a.withGroup(groupId) { g ->
            if (postId in g.timeline.window.deleted) return@withGroup g
            when (result) {
                is ClientResult.Ready -> {
                    val settled = result.value.toUiState()
                    g.copy(
                        timeline = g.timeline.copy(
                            window = g.timeline.window.applyVoiceTranscript(postId, result.value),
                            transcriptStates = g.timeline.transcriptStates + (postId to settled),
                        ),
                    )
                }
                is ClientResult.Failed -> {
                    val code = MediaRefusals.code(result.problem) ?: result.problem.statusName ?: result.problem.check
                    g.copy(
                        timeline = g.timeline.copy(
                            transcriptStates = g.timeline.transcriptStates + (postId to VoiceTranscriptUiState.Failed(code)),
                        ),
                    )
                }
                is ClientResult.Unavailable -> g.copy(
                    timeline = g.timeline.copy(
                        transcriptStates = g.timeline.transcriptStates + (
                            postId to VoiceTranscriptUiState.Failed(result.reason.name.lowercase(java.util.Locale.ROOT))
                        ),
                    ),
                )
            }
        }
    }
    return result
}

/** Downloads a group attachment via `attachment.import.*` to local app-private storage and returns its absolute file path. */
suspend fun MlsGroupSession.downloadAttachment(
    account: String,
    groupId: String,
    postId: String,
    index: Int,
    fileName: String? = null,
    mime: String? = null,
    expectedSize: Long? = null,
    voiceNote: Boolean = false,
): ClientResult<String> = if (voiceNote) {
    val typed = repository.importGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
        voiceNote = true,
    )
    if (typed !is ClientResult.Unavailable) {
        typed
    } else {
        repository.importGroupAttachment(
            account = account,
            groupId = groupId,
            postId = postId,
            index = index,
            fileName = fileName,
            mime = mime,
            expectedSize = expectedSize,
        )
    }
} else {
    repository.importGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
    )
}

/** Returns the local cached file path of a previously downloaded group attachment, or null if not cached on disk. */
fun MlsGroupSession.cachedAttachment(
    account: String,
    groupId: String,
    postId: String,
    index: Int,
    fileName: String? = null,
    mime: String? = null,
    expectedSize: Long? = null,
    voiceNote: Boolean = false,
): String? = if (voiceNote) {
    repository.cachedGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
        voiceNote = true,
    ) ?: repository.cachedGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
    )
} else {
    repository.cachedGroupAttachment(
        account = account,
        groupId = groupId,
        postId = postId,
        index = index,
        fileName = fileName,
        mime = mime,
        expectedSize = expectedSize,
    )
}

/** Creates an invite link immediately and returns it (used for direct contact invites after group creation). */
suspend fun MlsGroupSession.createInviteNow(
    account: String,
    groupId: String,
    maxUses: Int,
    ttlSecs: Long,
): ClientResult<MlsGroupInvite> = repository.createInvite(account, groupId, maxUses, ttlSecs)

/**
 * Resets a hosted agent's shared group history:
 * sends clean `text: "/new"` with structured `mentions: [agentAnchor]`.
 * Callers MUST gate this to group owner, group admin, or agent custodian and show an explicit confirmation dialog first.
 */
suspend fun MlsGroupSession.resetGroupAgent(account: String, groupId: String, agentAnchor: String): ClientResult<MlsGroupSend> {
    val sent = repository.send(account, groupId, "/new", replyTo = null, mentions = listOf(agentAnchor))
    val sendState = (sent as? ClientResult.Ready)?.value?.state
    if (sent is ClientResult.Ready) {
        val epoch = epochOf(account)
        if (sendState !is MlsGroupPostState.Failed && sendState !is MlsGroupPostState.RateLimited) {
            syncAfterRefresh(account, epoch, groupId, forceRefresh = true)
        } else if (sendState is MlsGroupPostState.RateLimited) {
            scheduleInfo(account, epoch, groupId)
        }
    }
    return sent
}
